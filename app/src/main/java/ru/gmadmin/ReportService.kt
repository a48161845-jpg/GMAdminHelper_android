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
    private var gamePkg = ""                 // приложение, в котором пойманы репорты
    private var scanPkg = ""
    private val main = Handler(android.os.Looper.getMainLooper())

    // ---------- тестовый режим: открыть чат касанием ----------
    /** Чат открылся, а клавиатура нет — тап по самому полю ввода. */
    private val tapField = Runnable {
        try {
            if (!needChat() || !gameOnScreen()) return@Runnable
            val root = rootInActiveWindow ?: return@Runnable
            val field = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: editable(root, 0) ?: return@Runnable
            val r = Rect(); field.getBoundsInScreen(r)
            if (!r.isEmpty) tapAt(r.exactCenterX(), r.exactCenterY())
        } catch (e: Throwable) { fail(e) }
    }

    private val tapChat = Runnable {
        try {
            if (!needChat() || !gameOnScreen()) return@Runnable
            val dm = metrics()
            val c = Store.crop
            val p = points()
            val x = p?.get(0) ?: if (Store.tapX > 0) Store.tapX / 100f else (c[0] + c[2]) / 2f
            val y = p?.get(1) ?: if (Store.tapY > 0) Store.tapY / 100f else (c[1] + c[3]) / 2f
            tapAt(x * dm.widthPixels, y * dm.heightPixels)
            if (p == null) main.postDelayed(tapField, 900)
            else main.postDelayed({ if (needChat() && gameOnScreen()) { val m = metrics(); tapAt(p[2] * m.widthPixels, p[3] * m.heightPixels) } }, 900)
        } catch (e: Throwable) { fail(e) }
    }
    /** Открыть чат, если включён тестовый режим и в очереди есть команда на отправку. Повторные вызовы склеиваются. */
    private var tries = 0
    private val retry = object : Runnable {
        override fun run() {
            if (Store.out.isEmpty() || tries++ >= 100) return
            val flush = Store.imeFlush
            if (flush != null) flush() else if (needChat()) tapChat.run()
            main.postDelayed(this, 2500)
        }
    }

    fun openChat(delay: Long = 150) {
        main.removeCallbacks(retry); tries = 0; main.postDelayed(retry, delay + 2500)
        main.removeCallbacks(tapChat); main.removeCallbacks(tapField)
        if (Store.testTap || points() != null) main.postDelayed(tapChat, delay)
    }

    private fun needChat() = (Store.testTap || points() != null) && Store.autoSend && Store.imeFlush == null && Store.out.firstOrNull()?.second == true &&
        (android.provider.Settings.Secure.getString(contentResolver, android.provider.Settings.Secure.DEFAULT_INPUT_METHOD) ?: "").startsWith("$packageName/")

    private fun gameOnScreen() = gamePkg.isNotEmpty() && rootInActiveWindow?.packageName?.toString() == gamePkg

    private fun editable(n: AccessibilityNodeInfo, depth: Int): AccessibilityNodeInfo? {
        if (n.isEditable) return n
        if (depth < 40) for (i in 0 until n.childCount) { val f = editable(n.getChild(i) ?: continue, depth + 1); if (f != null) return f }
        return null
    }

    private fun points(): List<Float>? = Cfg.get(this, "tapPts").split(",").mapNotNull { it.toFloatOrNull() }.takeIf { it.size == 4 }

    /** Плавающая кнопка → в игре два касания: чем открыть чат и где поле ввода. */
    fun pickPoints() {
        val wm = getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager
        fun lp(size: Int) = android.view.WindowManager.LayoutParams(size, size,
            android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, android.graphics.PixelFormat.TRANSLUCENT)
        val start = android.widget.Button(this).apply { text = "Открой игру и нажми сюда" }
        start.setOnClickListener {
            wm.removeView(start)
            val got = ArrayList<Float>()
            val veil = android.widget.TextView(this).apply {
                setBackgroundColor(0x66000000); setTextColor(-1); textSize = 18f; gravity = android.view.Gravity.CENTER
                text = "1/2: коснись места, которое открывает чат"
            }
            veil.setOnTouchListener { v, e ->
                if (e.action == android.view.MotionEvent.ACTION_UP) {
                    val m = metrics(); got.add(e.rawX / m.widthPixels); got.add(e.rawY / m.heightPixels)
                    if (got.size == 4) { Cfg.set(this, "tapPts", got.joinToString(",")); wm.removeView(v) }
                    else {
                        wm.removeView(v)
                        main.postDelayed({ tapAt(got[0] * m.widthPixels, got[1] * m.heightPixels) }, 200)
                        main.postDelayed({ wm.addView(v, lp(-1)) }, 1200)
                        veil.text = "2/2: коснись поля ввода чата"
                    }
                }
                true
            }
            wm.addView(veil, lp(-1))
        }
        try { wm.addView(start, lp(-2)) } catch (e: Throwable) { fail(e) }
    }

    /** Текст из середины экрана через спец. возможности (Android 11+). null — прочитать не удалось. */
    @android.annotation.TargetApi(30)
    fun readCenter(prep: (android.graphics.Bitmap) -> android.graphics.Bitmap = ::penaltyCrop, lang: String = "rus", cb: (String?) -> Unit) {
        takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
            override fun onSuccess(r: ScreenshotResult) {
                val buf = r.hardwareBuffer
                val full = android.graphics.Bitmap.wrapHardwareBuffer(buf, r.colorSpace)?.copy(android.graphics.Bitmap.Config.ARGB_8888, false)
                buf.close()
                Thread {
                    var text: String? = null
                    val t = com.googlecode.tesseract.android.TessBaseAPI()
                    try {
                        val f = java.io.File(filesDir, "tessdata/$lang.traineddata")
                        if (!f.exists()) { f.parentFile?.mkdirs(); assets.open("tessdata/$lang.traineddata").use { i -> f.outputStream().use { o -> i.copyTo(o) } } }
                        if (full != null && t.init(filesDir.absolutePath, lang)) {
                            if (lang == "eng") t.pageSegMode = 11        // разрозненные подписи по всему экрану
                            t.setImage(prep(full))
                            text = t.getUTF8Text()
                        }
                    } catch (e: Throwable) { fail(e) } finally { t.recycle() }
                    main.post { cb(text) }
                }.start()
            }
            override fun onFailure(errorCode: Int) { cb(null) }
        })
    }

    private fun tapAt(x: Float, y: Float) {
        val path = android.graphics.Path().apply { moveTo(x, y) }
        dispatchGesture(android.accessibilityservice.GestureDescription.Builder()
            .addStroke(android.accessibilityservice.GestureDescription.StrokeDescription(path, 0, 60)).build(), null, null)
    }

    private fun metrics(): DisplayMetrics {
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        (getSystemService(Context.DISPLAY_SERVICE) as DisplayManager).getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(dm)
        return dm
    }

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
        gamePkg = Cfg.get(this, "gamePkg")
        thread = HandlerThread("gm-reports").also { it.start() }
        h = Handler(thread!!.looper)
        inst = this
        h?.post(tick)
    }

    override fun onAccessibilityEvent(e: AccessibilityEvent?) { if (e?.packageName != packageName) request() }
    override fun onInterrupt() {}

    override fun onDestroy() {
        inst = null
        main.removeCallbacksAndMessages(null)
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
            scanPkg = root.packageName?.toString() ?: ""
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
                if (scanPkg.isNotEmpty() && scanPkg != gamePkg) { gamePkg = scanPkg; Cfg.set(this, "gamePkg", gamePkg) }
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
