package ru.gmadmin

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

/**
 * Ловля репортов через «Специальные возможности»: берёт готовый текст чата из окна игры
 * в выбранной области. Без записи экрана и распознавания: текст точный, батарея не тратится на картинку.
 * Проверка идёт по событиям изменения экрана (плюс редкая страховочная).
 */
class ReportService : AccessibilityService() {
    companion object {
        @Volatile var inst: ReportService? = null
        private const val HOT_MS = 250L        // чат на экране
        private const val COLD_MS = 2000L      // чата не видно
        private const val DAY = 86_340_000L    // репорт со временем в чате помним сутки
        private const val SHORT = 120_000L     // без времени — 2 минуты
    }

    private var thread: HandlerThread? = null
    private var h: Handler? = null
    @Volatile private var lastScan = 0L
    @Volatile private var hot = false
    private var lastText = ""
    private var seen = LinkedHashMap<String, Long>()
    private var onScreen = HashSet<String>()
    private var errAt = 0L

    private val scan = Runnable { try { doScan() } catch (e: Throwable) { fail(e) } }
    private val tick = object : Runnable {
        override fun run() {
            request()
            h?.postDelayed(this, if (hot) 600L else 3000L)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        Cfg.apply(this)
        load()
        thread = HandlerThread("gm-reports").also { it.start() }
        h = Handler(thread!!.looper)
        inst = this
        h?.post(tick)
    }

    override fun onAccessibilityEvent(e: AccessibilityEvent?) { if (e?.packageName != packageName) request() }
    override fun onInterrupt() {}

    override fun onDestroy() {
        inst = null
        h?.removeCallbacksAndMessages(null)
        thread?.quitSafely()
        h = null
        super.onDestroy()
    }

    private fun active() = Store.catchA11y && Store.catchOn && OverlayService.running

    /** Не чаще, чем раз в HOT_MS/COLD_MS; последнее изменение не теряется — проверка откладывается. */
    private fun request() {
        val hh = h ?: return
        if (!active() || hh.hasMessages(1)) return
        val wait = (lastScan + (if (hot) HOT_MS else COLD_MS) - SystemClock.uptimeMillis()).coerceAtLeast(0)
        hh.sendMessageDelayed(android.os.Message.obtain(hh, scan).apply { what = 1 }, wait)
    }

    private fun doScan() {
        h?.removeMessages(1)
        lastScan = SystemClock.uptimeMillis()
        if (!active() || !(getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive) return

        // размер берём каждый раз: поворот, планшет, складной экран
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        (getSystemService(Context.DISPLAY_SERVICE) as DisplayManager).getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(dm)
        val c = Store.crop
        val area = Rect((c[0] * dm.widthPixels).toInt(), (c[1] * dm.heightPixels).toInt(),
            (c[2] * dm.widthPixels).toInt(), (c[3] * dm.heightPixels).toInt())

        val lines = ArrayList<String>()
        var budget = 4000
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 60 || budget-- <= 0) return
            val r = Rect()
            n.getBoundsInScreen(r)
            if (!r.isEmpty && Rect.intersects(r, area)) {
                val t = n.text?.takeIf { it.isNotEmpty() } ?: n.contentDescription
                if (!t.isNullOrEmpty()) for (s in t.toString().split('\n')) if (s.isNotBlank()) lines.add(s.trim())
            }
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
        }
        // только окна приложений: свои окна (репорт поверх игры) и клавиатуру не читаем
        var apps = 0
        for (w in windows) {
            if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            val root = w.root ?: continue
            if (root.packageName == packageName) continue
            apps++
            walk(root, 0)
        }
        if (apps == 0) rootInActiveWindow?.let { if (it.packageName != packageName) walk(it, 0) }

        val text = lines.joinToString("\n")
        if (text == lastText) return
        lastText = text
        Store.lastOcr = text.takeLast(3000)
        handle(ChatLines.split(lines))
    }

    private fun handle(records: List<ChatLines.Rec>) {
        hot = records.isNotEmpty()
        val now = System.currentTimeMillis()
        val visible = HashSet<String>()
        var changed = false
        var retry = false
        for (r in records) {
            if (r.adm) {
                val key = r.time + "|adm|" + r.body.lowercase()
                visible.add(key)
                if (!wasSeen(key, r.time, now)) { Catch.adm(r.body, now); seen[key] = now; changed = true }
                continue
            }
            val rep = ChatLines.report(r.body) ?: continue
            if (Store.strict && rep.count == null) continue
            if (rep.id.toInt() > Store.maxId || rep.name.equals(Store.myNick, true)) continue
            val prefix = r.time + "|" + rep.name + "[" + rep.id + "]|"
            val msg = rep.msg.lowercase()
            // тот же репорт, в том числе прочитанный не целиком (строка ещё дорисовывалась)
            val old = seen.keys.firstOrNull {
                if (!it.startsWith(prefix)) false else {
                    val m = it.substring(prefix.length)
                    m == msg || (minOf(m.length, msg.length) >= 12 && (m.startsWith(msg) || msg.startsWith(m)))
                }
            }
            if (old != null && wasSeen(old, r.time, now)) { visible.add(old); seen[old] = now; continue }
            val tail = rep.count?.let { " [К-во репорта: $it]" } ?: ""
            if (Catch.addReport("${rep.name}[${rep.id}]: ${rep.msg.take(160)}$tail")) {
                seen[prefix + msg] = now; visible.add(prefix + msg); changed = true
            } else retry = true        // пауза или «по одному»: возьмём, когда освободится
        }
        onScreen = visible
        if (retry) lastText = ""
        if (changed) save()
    }

    /** Уже обработано: всё ещё висит на экране или не истёк срок памяти. */
    private fun wasSeen(key: String, time: String, now: Long): Boolean {
        val at = seen[key] ?: return false
        return key in onScreen || now - at < (if (time.isEmpty()) SHORT else DAY)
    }

    private fun load() {
        for (l in Cfg.get(this, "a11ySeen").split('\n')) {
            val i = l.indexOf('\t')
            if (i > 0) seen[l.substring(i + 1)] = l.substring(0, i).toLongOrNull() ?: continue
        }
    }

    private fun save() {
        if (seen.size > 300) seen = LinkedHashMap(seen.entries.sortedBy { it.value }.takeLast(250).associate { it.key to it.value })
        Cfg.set(this, "a11ySeen", seen.entries.joinToString("\n") { "${it.value}\t${it.key}" })
    }

    private fun fail(e: Throwable) {
        val now = SystemClock.uptimeMillis()
        if (now - errAt > 60_000) { errAt = now; Diag.log(this, "ловец (спец. возможности): " + e) }
    }
}
