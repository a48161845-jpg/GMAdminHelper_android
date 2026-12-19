package ru.gmadmin

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.util.concurrent.Executors

/**
 * Чтение чата без записи экрана. Служба доступности берёт текст, который игра отдаёт системе,
 * собирает строки в порядке сверху вниз, склеивает переносы и отдаёт тому же разбору, что и остальные источники.
 * Ничего не хранит и никуда не отправляет. Если игра текст не отдаёт, диагностика (экран «Чтение») скажет об этом прямо.
 */
class ChatAccess : AccessibilityService() {
    companion object {
        @Volatile var inst: ChatAccess? = null
        @Volatile var scans = 0
        @Volatile var lines = 0                 // строк чата передано в разбор
        @Volatile var lastLine = ""
        @Volatile var lastAt = 0L               // когда последний раз встретилась строка, похожая на чат
        @Volatile var lastPkg = ""              // пакет последнего окна, из которого пришло событие
        @Volatile var lastEventAt = 0L
        @Volatile var textNodes = 0             // текстовых узлов в последнем просмотре
        @Volatile var emptyScans = 0            // подряд просмотров без единого текста
        @Volatile var lastDump = ""
        @Volatile var lastDumpAt = 0L
        @Volatile var lastError = ""
        private val skipPkg = setOf("com.android.systemui", "com.android.launcher", "com.android.launcher3", "com.sec.android.app.launcher", "com.miui.home", "com.google.android.apps.nexuslauncher", "com.huawei.android.launcher", "com.oppo.launcher", "com.bbk.launcher2")

        /** Диагноз простым языком: код + что делать. */
        fun health(): Pair<String, String> {
            if (inst == null) return "off" to "Служба доступности не включена: Настройки телефона → Спец. возможности → GM Admin Helper."
            if (lastEventAt == 0L) return "wait" to "Служба включена, но от игры пока ничего не приходило. Откройте игру и дождитесь сообщений в чате."
            val chatAge = if (lastAt == 0L) -1L else (System.currentTimeMillis() - lastAt) / 1000
            if (chatAge in 0..60) return "ok" to "Работает: строки чата читаются."
            if (emptyScans >= 4 && textNodes == 0) return "notext" to "Игра ($lastPkg) не отдаёт текст системе: на экране нет ни одного текстового элемента. Для такой игры нужен режим «Запись экрана» (распознавание по картинке)."
            if (textNodes > 0) return "nochat" to "Служба видит текст ($textNodes элементов), но среди него нет строк чата. Нажмите «Снять дамп экрана», чтобы увидеть, что именно отдаёт игра, или включите «Запись экрана»."
            return "wait" to "Пока нет данных. Откройте игру и дождитесь сообщений в чате."
        }
    }

    private val h = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private var pending = false
    private var lastScan = 0L
    private var hinted = false

    override fun onServiceConnected() { inst = this; super.onServiceConnected() }
    override fun onInterrupt() {}
    override fun onUnbind(intent: android.content.Intent?): Boolean { inst = null; return super.onUnbind(intent) }
    override fun onDestroy() { inst = null; try { worker.shutdownNow() } catch (e: Throwable) {}; super.onDestroy() }

    // Раньше отбрасывался любой пакет со словом «launcher» — у игр с лаунчером в имени пакета чат не читался вообще.
    private fun ownOrSystem(pkg: String) = pkg == packageName || pkg in skipPkg || pkg.contains("inputmethod")

    override fun onAccessibilityEvent(e: AccessibilityEvent?) {
        if (e == null || !Store.accessOn) return
        val pkg = e.packageName?.toString() ?: return
        if (ownOrSystem(pkg)) return
        val want = Store.accessPkg
        if (want.isNotEmpty() && !pkg.equals(want, true)) return
        lastPkg = pkg; lastEventAt = System.currentTimeMillis()
        if (pending) return
        pending = true
        val wait = maxOf(60L, 220L - (System.currentTimeMillis() - lastScan))
        h.postDelayed({ pending = false; scan() }, wait)
    }

    private fun areaRect(): Rect? {
        if (!Store.accessArea || !Store.cropSet) return null     // рамка работает только если её задали вручную
        val c = Store.crop
        if (c.size < 4) return null
        val dm = resources.displayMetrics
        val r = Rect((c[0] * dm.widthPixels).toInt() - 12, (c[1] * dm.heightPixels).toInt() - 12, (c[2] * dm.widthPixels).toInt() + 12, (c[3] * dm.heightPixels).toInt() + 12)
        return if (r.width() < 40 || r.height() < 20) null else r
    }

    private class T(val top: Int, val left: Int, val text: String)

    private fun roots(): List<AccessibilityNodeInfo> {
        val roots = ArrayList<AccessibilityNodeInfo>()
        try { windows?.forEach { w -> w.root?.let { roots.add(it) } } } catch (e: Throwable) {}
        if (roots.isEmpty()) rootInActiveWindow?.let { roots.add(it) }
        return roots
    }

    private fun scan() {
        if (!Store.accessOn) return
        lastScan = System.currentTimeMillis()
        val got = ArrayList<List<String>>()
        var nodesTotal = 0
        try {
            val area = areaRect()
            for (root in roots()) {
                val pkg = root.packageName?.toString() ?: ""
                if (ownOrSystem(pkg)) continue
                if (Store.accessPkg.isNotEmpty() && !pkg.equals(Store.accessPkg, true)) continue
                val ts = ArrayList<T>()
                walk(root, area, ts, intArrayOf(900), 0)
                nodesTotal += ts.size
                ts.sortWith(compareBy<T>({ it.top / 8 }, { it.left }))
                val ls = ArrayList<String>()
                for (t in ts) for (ln in t.text.split('\n')) { val s = ln.trim(); if (s.isNotEmpty()) ls.add(s) }
                got.add(ls)
            }
            roots().forEach { try { it.recycle() } catch (e: Throwable) {} }
        } catch (e: Throwable) { lastError = e.message ?: e.toString(); Diag.log(this, "доступность: $lastError") }
        scans++
        textNodes = nodesTotal
        if (nodesTotal == 0) emptyScans++ else emptyScans = 0
        if (emptyScans == 10 && !hinted && !ownOrSystem(lastPkg)) { hinted = true; try { android.widget.Toast.makeText(this, "GM: игра не отдаёт текст чата. Включите «Запись экрана» в приложении (Главная → Чтение чата).", android.widget.Toast.LENGTH_LONG).show() } catch (e: Throwable) {} }
        if (nodesTotal > 0) hinted = false
        if (got.isEmpty()) return
        worker.execute {
            for (ls in got) for (rec in Catch.join(ls)) {
                try {
                    if (!Feed.looksChat(rec)) { Feed.noise++; continue }
                    lines++; lastLine = rec; lastAt = System.currentTimeMillis()
                    val ok = Catch.line(rec)
                    val k = Catch.takeKind()
                    Feed.add("доступность", rec, if (k.isNotEmpty()) k else if (ok) "служебная" else "не репорт")
                } catch (e: Throwable) { lastError = e.message ?: e.toString(); Diag.log(this, "разбор (доступность): $lastError") }
            }
        }
    }

    private fun walk(n: AccessibilityNodeInfo, area: Rect?, out: MutableList<T>, budget: IntArray, depth: Int) {
        if (budget[0] <= 0 || depth > 45) return
        budget[0]--
        try {
            val t = (n.text ?: n.contentDescription)?.toString()
            if (!t.isNullOrBlank() && !n.isPassword) {
                val r = Rect(); n.getBoundsInScreen(r)
                if (area == null || Rect.intersects(r, area)) out.add(T(r.top, r.left, t))
            }
            for (i in 0 until n.childCount) {
                val c = n.getChild(i) ?: continue
                walk(c, area, out, budget, depth + 1)
                try { c.recycle() } catch (e: Throwable) {}
                if (budget[0] <= 0) break
            }
        } catch (e: Throwable) {}
    }

    // ---------- дамп экрана для диагностики ----------
    /** Через [sec] секунд записывает всё, что отдаёт текущее окно: успеть переключиться в игру. */
    fun dumpLater(sec: Int) {
        lastDump = "Дамп будет снят через $sec с. Переключитесь в игру…"
        h.postDelayed({ lastDump = dumpNow(); lastDumpAt = System.currentTimeMillis() }, sec * 1000L)
    }

    fun dumpNow(): String {
        val sb = StringBuilder()
        try {
            val rs = roots()
            if (rs.isEmpty()) return "Служба не видит ни одного окна."
            var total = 0
            for (root in rs) {
                val pkg = root.packageName?.toString() ?: "?"
                sb.append("=== окно: ").append(pkg).append(if (ownOrSystem(pkg)) " (пропускается)" else "").append('\n')
                val cnt = intArrayOf(0)
                dumpNode(root, sb, 0, cnt, 500)
                total += cnt[0]
                sb.append("  узлов с текстом: ").append(cnt[0]).append('\n')
            }
            sb.insert(0, "Дамп экрана, текстовых узлов всего: $total\n")
            if (total == 0) sb.append("\nНи в одном окне нет текста: игра не отдаёт его системе.")
            rs.forEach { try { it.recycle() } catch (e: Throwable) {} }
        } catch (e: Throwable) { sb.append("ошибка: ").append(e.message) }
        return sb.toString()
    }

    private fun dumpNode(n: AccessibilityNodeInfo, sb: StringBuilder, depth: Int, cnt: IntArray, limit: Int) {
        if (cnt[0] >= limit || depth > 45) return
        try {
            val t = (n.text ?: n.contentDescription)?.toString()
            if (!t.isNullOrBlank()) {
                cnt[0]++
                val r = Rect(); n.getBoundsInScreen(r)
                sb.append("  [").append(r.left).append(',').append(r.top).append(" ").append(r.width()).append('x').append(r.height()).append("] ")
                    .append((n.className?.toString() ?: "").substringAfterLast('.')).append(": ").append(t.replace('\n', '↵').take(160)).append('\n')
            }
            for (i in 0 until n.childCount) { val c = n.getChild(i) ?: continue; dumpNode(c, sb, depth + 1, cnt, limit); try { c.recycle() } catch (e: Throwable) {} }
        } catch (e: Throwable) {}
    }
}
