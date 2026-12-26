package ru.gmadmin

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient

/**
 * GM keyboard input method.
 *
 * The command panel remains in panel.html, but the IME itself is native:
 * - the framework owns a stable FrameLayout input view;
 * - the WebView is only a child, never the input view itself;
 * - if WebView fails, a native typing keyboard is shown instead;
 * - all IME lifecycle transitions are written to Diag.
 */
class GmIme : InputMethodService() {
    private val main = Handler(Looper.getMainLooper())
    private var inputRoot: FrameLayout? = null
    private var panelWeb: WebView? = null
    private var panelReady = false
    private var fallbackShown = false
    private var heightPercent = 38
    private var flushWait = 0
    private var lastSentAt = 0L
    private var inputStartAt = 0L
    private var admArmed = false
    private var admEmpty = true
    private var english = false
    private var clipManager: ClipboardManager? = null

    private val flushRunnable = Runnable { flushNext() }

    private fun log(event: String) {
        Diag.log(this, "IME/$event")
    }

    private fun error(event: String, error: Throwable) {
        Diag.log(this, "IME/$event: " + Log.getStackTraceString(error))
    }

    private fun heightPx(percent: Int): Int {
        val p = percent.coerceIn(22, 75)
        return (resources.displayMetrics.heightPixels * p / 100f).toInt().coerceAtLeast(160)
    }

    /**
     * Родитель input view внутри IME — wrap_content. match_parent в таком родителе
     * даёт высоту 0 (WebView с height:100% схлопывается), а window.setLayout
     * этот measure spec не исправляет: панель невидима и не получает нажатия.
     * Нужна явная высота в пикселях — тогда дочерний WebView меряется EXACTLY.
     */
    private fun applyHeight(percent: Int) {
        heightPercent = percent.coerceIn(22, 75)
        val px = heightPx(heightPercent)
        val root = inputRoot ?: return
        val lp = root.layoutParams ?: FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, px
        )
        if (lp.width == ViewGroup.LayoutParams.MATCH_PARENT && lp.height == px) return
        lp.width = ViewGroup.LayoutParams.MATCH_PARENT
        lp.height = px
        root.layoutParams = lp
        log("height=$heightPercent% px=$px")
    }

    override fun setInputView(view: View) {
        super.setInputView(view)
        // setInputView заново ставит WRAP_CONTENT и обнуляет высоту
        if (view === inputRoot) applyHeight(heightPercent)
    }

    override fun onEvaluateFullscreenMode(): Boolean = false

    override fun onCreate() {
        super.onCreate()
        log("onCreate package=$packageName sdk=${Build.VERSION.SDK_INT}")
        try {
            clipManager = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipManager?.addPrimaryClipChangedListener(clipWatch)
            log("clipboard listener attached")
        } catch (e: Throwable) {
            error("clipboard listener attach failed", e)
        }
    }

    override fun onCreateInputView(): View {
        log("onCreateInputView")
        return try {
            buildInputRoot()
        } catch (e: Throwable) {
            error("create input view failed", e)
            buildFallbackRoot("Не удалось создать панель: ${e.javaClass.simpleName}")
        }
    }

    private fun buildInputRoot(): View {
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.rgb(6, 9, 18))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        inputRoot = root
        fallbackShown = false
        panelReady = false
        panelWeb?.let { old -> (old.parent as? ViewGroup)?.removeView(old); old.destroy() }   // иначе после поворота копятся живые панели

        val web = WebView(this)
        panelWeb = web
        web.setBackgroundColor(Color.rgb(6, 9, 18))
        // Фокус у WebView внутри IME рвёт InputConnection с полем игры: onFinishInputView
        // обнуляет ввод, и клавиши перестают писать в чат.
        web.isFocusable = false
        web.isFocusableInTouchMode = false
        web.settings.javaScriptEnabled = true
        web.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)   // ZTE и другие любят выгружать фоновую отрисовку
        web.settings.domStorageEnabled = true
        web.settings.textZoom = 100
        web.settings.allowFileAccess = true
        web.settings.allowContentAccess = false
        web.settings.allowFileAccessFromFileURLs = false
        web.settings.allowUniversalAccessFromFileURLs = false
        web.isLongClickable = false
        web.addJavascriptInterface(Bridge(this, "kb"), "Android")
        web.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                val line = "IME/JS ${message.messageLevel()}: ${message.message()} line=${message.lineNumber()}"
                Diag.log(this@GmIme, line)
                if (message.messageLevel() == ConsoleMessage.MessageLevel.ERROR && !panelReady) {
                    main.post { showFallback("Ошибка JavaScript панели. Подробности записаны в журнал.") }
                }
                return true
            }
        }
        web.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                log("panel page started url=$url")
            }

            override fun onPageCommitVisible(view: WebView, url: String) {
                log("panel commit visible url=$url")
            }

            override fun onPageFinished(view: WebView, url: String) {
                log("panel page loaded url=$url")
                // onPageFinished ещё не означает, что JavaScript-панель действительно запустилась.
                val bootCheck = """
                    (function() {
                      try {
                        if (typeof window.gmReload !== 'function') {
                          return {bootError:'gmReload is missing',ready:document.readyState,
                            app:!!document.getElementById('app'),scripts:Array.from(document.scripts).map(s=>s.src)};
                        }
                        window.gmReload();
                        if (typeof window.gmShow === 'function') window.gmShow();
                        return {reload:'function',show:typeof window.gmShow,
                          ready:document.readyState,app:!!document.getElementById('app'),
                          body:!!document.body,bodyHeight:document.body?document.body.scrollHeight:0,
                          appHeight:document.getElementById('app')?document.getElementById('app').clientHeight:0,
                          scripts:Array.from(document.scripts).map(s=>s.src)};
                      } catch(e) {
                        return {bootError:String(e),stack:e.stack||''};
                      }
                    })()
                """.trimIndent()
                view.evaluateJavascript(bootCheck) { result ->
                    log("panel boot diagnostics=$result")
                    if (result == null || result.contains("\"bootError\"") ||
                        result.contains("\"reload\":\"missing\"") ||
                        !result.contains("\"reload\":\"function\"")) {
                        panelReady = false
                        showFallback("Панель не запустилась. Подробности — в журнале диагностики.")
                    } else {
                        panelReady = true
                        log("panel boot verified")
                        view.postDelayed({
                            log("panel view size=${view.width}x${view.height} root=${inputRoot?.width}x${inputRoot?.height} shown=${view.isShown}")
                        }, 300)
                    }
                }
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                val detail = "IME/WebView error code=${error.errorCode} description=${error.description} url=${request.url} mainFrame=${request.isForMainFrame}"
                Diag.log(this@GmIme, detail)
                if (request.isForMainFrame || request.url.toString().endsWith("/core.js")) {
                    main.post { showFallback("Не удалось запустить панель GM. Работает резервная клавиатура.") }
                }
            }

            override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                log("WebView renderer gone crashed=${detail.didCrash()} priority=${detail.rendererPriorityAtExit()}")
                main.post { showFallback("WebView завершился с ошибкой. Используй резервную клавиатуру.") }
                return true
            }
        }

        root.addView(web, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ))
        try {
            window?.window?.navigationBarColor = Color.rgb(6, 9, 18)
        } catch (e: Throwable) {
            error("navigation bar color failed", e)
        }
        web.loadUrl("file:///android_asset/panel.html")
        log("WebView created; loading panel.html")
        return root
    }

    private fun buildFallbackRoot(message: String): View {
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.rgb(6, 9, 18))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        inputRoot = root
        panelWeb = null
        fallbackShown = true
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(6, 5, 6, 5)
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val status = TextView(this).apply {
            text = message
            setTextColor(Color.WHITE)
            textSize = 11f
            typeface = Typeface.DEFAULT
            maxLines = 2
        }
        header.addView(status, LinearLayout.LayoutParams(0, 40, 1f))
        val retry = Button(this).apply {
            text = "↻"
            setOnClickListener { log("fallback retry pressed"); rebuildPanel() }
        }
        header.addView(retry, LinearLayout.LayoutParams(48, 40))
        column.addView(header)

        val rows = if (english) {
            listOf("qwertyuiop", "asdfghjkl", "zxcvbnm")
        } else {
            listOf("йцукенгшщзх", "фывапролджэ", "ячсмитьбю")
        }
        rows.forEachIndexed { index, chars ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
            }
            if (index == 2) {
                addKey(row, "⇧", 0.9f) { english = !english; showFallback("Раскладка переключена") }
            }
            chars.forEach { ch ->
                addKey(row, ch.toString(), 1f) { commitRaw(ch.toString()) }
            }
            if (index == 2) addKey(row, "⌫", 1.1f) { backspace(1) }
            column.addView(row, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            ).apply { bottomMargin = 3 })
        }

        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        addKey(bottom, "?123", 1f) { english = !english; showFallback("Раскладка переключена") }
        addKey(bottom, ",", 0.7f) { commitRaw(",") }
        addKey(bottom, "Пробел", 3.2f) { commitRaw(" ") }
        addKey(bottom, ".", 0.7f) { commitRaw(".") }
        addKey(bottom, "↵", 1.1f) { pressEnter() }
        column.addView(bottom, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        root.addView(column, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ))
        log("native fallback shown: $message")
        return root
    }

    private fun addKey(row: LinearLayout, label: String, weight: Float, action: () -> Unit) {
        val button = Button(this).apply {
            text = label
            textSize = if (label.length > 1) 11f else 17f
            isAllCaps = false
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.rgb(29, 42, 69))
            setPadding(0, 0, 0, 0)
            setOnClickListener {
                try { action() } catch (e: Throwable) { error("native key '$label' failed", e) }
            }
        }
        row.addView(button, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, weight).apply {
            marginStart = 2
            marginEnd = 2
        })
    }

    private fun showFallback(message: String) {
        if (fallbackShown || inputRoot == null) return
        log("switching to native fallback: $message")
        try {
            panelWeb?.let { old ->
                (old.parent as? ViewGroup)?.removeView(old)
                old.stopLoading()
                old.removeJavascriptInterface("Android")
                old.destroy()
            }
        } catch (e: Throwable) {
            error("WebView destroy failed", e)
        }
        panelWeb = null
        val replacement = buildFallbackRoot(message)
        inputRoot = replacement as? FrameLayout
        setInputView(replacement)
    }

    private fun rebuildPanel() {
        try {
            panelWeb?.let { it.stopLoading(); it.destroy() }
            panelWeb = null
            inputRoot = null
            fallbackShown = false
            val view = buildInputRoot()
            setInputView(view)
            log("panel rebuilt")
        } catch (e: Throwable) {
            error("panel rebuild failed", e)
            showFallback("Ошибка перезапуска панели")
        }
    }

    private fun commitRaw(text: String) {
        val connection = currentInputConnection
        if (connection == null) {
            log("commit ignored: inputConnection=null length=${text.length}")
            return
        }
        try {
            connection.commitText(text, 1)
            admEmpty = false
            log("commit ok length=${text.length}")
        } catch (e: Throwable) {
            error("commitText failed", e)
        }
    }

    private val commitFn: (String, Boolean) -> Unit = { text, send ->
        commitRaw(text)
        if (send) pressEnter()
    }

    private var notBefore = 0L
    private fun scheduleFlush(delay: Long) {
        main.removeCallbacks(flushRunnable)
        main.postDelayed(flushRunnable, maxOf(delay, notBefore - android.os.SystemClock.uptimeMillis()))
    }

    private fun nudgeFlush() {
        if (Store.imeCommit != null && Store.out.isNotEmpty()) scheduleFlush(180)
    }

    private fun flushNext() {
        main.removeCallbacks(flushRunnable)
        if (Store.imeCommit == null || Store.out.isEmpty()) return
        val now = System.currentTimeMillis()
        val settle = 200 - (now - inputStartAt)
        if (settle > 0) { scheduleFlush(settle); return }
        val since = now - lastSentAt
        if (since < Store.gap) { scheduleFlush(Store.gap - since); return }
        val connection = currentInputConnection
        if (connection == null) {
            if (flushWait++ < 60) scheduleFlush(150) else log("outbox paused: inputConnection remained null")
            return
        }
        flushWait = 0
        val item = Store.out.firstOrNull() ?: return
        try {
            if (item.second) {          // старый недописанный текст не должен уйти вместе с командой
                connection.performContextMenuAction(android.R.id.selectAll)
                connection.deleteSurroundingText(10000, 10000)
            }
            connection.commitText(item.first, 1)
            Store.out.remove(item)
            Store.touchQueue()
            admEmpty = false
            log("outbox commit ok length=${item.first.length} remaining=${Store.out.size}")
        } catch (e: Throwable) {
            error("outbox commit failed", e)
            scheduleFlush(200)
            return
        }
        if (item.second) {
            pressEnter()
            lastSentAt = System.currentTimeMillis()
            admEmpty = true
        }
        Store.onOutbox?.invoke(Store.out.isNotEmpty())
        if (Store.out.isNotEmpty()) {
            if (item.second) notBefore = android.os.SystemClock.uptimeMillis() + maxOf(Store.gap.toLong(), 900L)
            scheduleFlush(if (item.second) maxOf(Store.gap.toLong(), 900L) else 120)
        } else if (item.second) admRearm(450)
    }

    private fun clearAll() {
        val connection = currentInputConnection ?: run { log("clear ignored: inputConnection=null"); return }
        try {
            connection.beginBatchEdit()
            connection.deleteSurroundingText(10000, 10000)
            connection.performContextMenuAction(android.R.id.selectAll)
            connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL))
            connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DEL))
            connection.endBatchEdit()
            admEmpty = true
            log("clear field done")
        } catch (e: Throwable) {
            error("clear field failed", e)
        }
    }

    override fun onBindInput() {
        super.onBindInput()
        log("onBindInput")
    }

    override fun onStartInput(info: EditorInfo?, restarting: Boolean) {
        super.onStartInput(info, restarting)
        val packageName = info?.packageName ?: "null"
        log("onStartInput package=$packageName restarting=$restarting inputType=${info?.inputType} imeOptions=${info?.imeOptions}")
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        val foreign = info?.packageName != packageName
        if (fallbackShown && !restarting) main.post { rebuildPanel() }      // резервная клавиатура не навсегда
        inputStartAt = System.currentTimeMillis()
        flushWait = 0
        admEmpty = true
        log("onStartInputView package=${info?.packageName} foreign=$foreign restarting=$restarting connection=${currentInputConnection != null}")

        Store.imeRaw = { text ->
            if (Store.admPrefix.isNotEmpty() && admArmed) {
                if (text.startsWith("/")) admArmed = false else admInsert()
            }
            commitRaw(text)
        }
        Store.imeAdm = { enabled ->
            if (enabled) { admArmed = true; admInsert() } else admArmed = false
        }
        Store.imeDelete = { count -> backspace(count) }
        Store.imeHide = { main.post { requestHideSelf(0) } }
        Store.imeEnter = { pressEnter(); admEmpty = true; Store.admPrefix = ""; admArmed = false }
        Store.imeClear = { clearAll(); admRearm(200) }
        Store.imeResize = { percent -> main.post { applyHeight(percent) } }
        Store.imeCommit = if (foreign) commitFn else null
        Store.imeFlush = if (foreign) ({ scheduleFlush(250) }) else null
        applyHeight(Cfg.kbHeightPercent(this))
        if (foreign) admRearm(300)
        try { clipWatch.onPrimaryClipChanged() } catch (e: Throwable) { error("clipboard initial read failed", e) }
        if (foreign && Store.out.isNotEmpty()) scheduleFlush(250)
        panelWeb?.postDelayed({ panelWeb?.evaluateJavascript("window.gmReload&&gmReload()", null) }, 120)
    }

    override fun onWindowShown() {
        super.onWindowShown()
        applyHeight(heightPercent)
        log("onWindowShown connection=${currentInputConnection != null} panelReady=$panelReady fallback=$fallbackShown")
        panelWeb?.evaluateJavascript("window.gmShow&&gmShow()", null)
        nudgeFlush()
    }

    override fun onWindowHidden() {
        log("onWindowHidden package=${currentInputEditorInfo?.packageName} panelReady=$panelReady fallback=$fallbackShown connection=${currentInputConnection != null}")
        panelWeb?.evaluateJavascript("window.gmHide&&gmHide()", null)
        super.onWindowHidden()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        val info = currentInputEditorInfo
        log("onFinishInputView finishing=$finishingInput queued=${Store.out.size} package=${info?.packageName} inputType=${info?.inputType} connection=${currentInputConnection != null} panelReady=$panelReady fallback=$fallbackShown root=${inputRoot?.width}x${inputRoot?.height} web=${panelWeb?.width}x${panelWeb?.height}")
        main.removeCallbacks(flushRunnable)
        Store.admPrefix = ""; admArmed = false
        Store.imeCommit = null
        if (Store.out.isNotEmpty()) { Store.imeFlush = null; main.postDelayed({ if (Store.imeCommit == null) ReportService.inst?.openChat() }, 600) }
        Store.imeRaw = null
        Store.imeDelete = null
        Store.imeEnter = null
        Store.imeFlush = null
        Store.imeClear = null
        Store.imeResize = null
        super.onFinishInputView(finishingInput)
        if (Store.out.isNotEmpty()) ReportService.inst?.openChat(600)
    }

    override fun onUnbindInput() {
        log("onUnbindInput")
        super.onUnbindInput()
    }

    private fun backspace(count: Int) {
        val connection = currentInputConnection ?: run { log("backspace ignored: inputConnection=null"); return }
        try {
            val n = count.coerceIn(1, 50)
            connection.beginBatchEdit()
            repeat(n) {
                // Большинство игровых EditText корректнее обрабатывают deleteSurroundingText,
                // чем синтетический KEYCODE_DEL из сторонней IME.
                val deleted = try { connection.deleteSurroundingTextInCodePoints(1, 0) }
                    catch (_: Throwable) { false }
                if (!deleted) {
                    val fallback = connection.deleteSurroundingText(1, 0)
                    if (!fallback) {
                        connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL))
                        connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DEL))
                    }
                }
            }
            connection.endBatchEdit()
            log("backspace count=$n")
        } catch (e: Throwable) {
            error("backspace failed", e)
        }
    }

    private fun admInsert() {
        val prefix = Store.admPrefix
        if (prefix.isEmpty() || !admArmed || Store.out.isNotEmpty()) return
        val connection = currentInputConnection ?: run { log("admin prefix delayed: inputConnection=null"); return }
        admArmed = false
        if (admEmpty) {
            connection.commitText("$prefix ", 1)
            admEmpty = false
            log("admin prefix inserted")
        }
    }

    private fun admRearm(delay: Long) {
        if (Store.admPrefix.isEmpty()) return
        admArmed = true
        main.postDelayed({ admInsert() }, delay)
    }

    private fun pressEnter() {
        val connection = currentInputConnection ?: run { log("enter ignored: inputConnection=null"); return }
        try {
            val action = (currentInputEditorInfo?.imeOptions ?: 0) and EditorInfo.IME_MASK_ACTION
            val ok = if (action != EditorInfo.IME_ACTION_NONE && action != EditorInfo.IME_ACTION_UNSPECIFIED) {
                connection.performEditorAction(action)
            } else {
                connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
                connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
            }
            log("enter sent action=$action result=$ok")
        } catch (e: Throwable) {
            error("enter failed", e)
        }
    }

    private val clipWatch = ClipboardManager.OnPrimaryClipChangedListener {
        try {
            val manager = clipManager ?: return@OnPrimaryClipChangedListener
            val secret = manager.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true
            val text = manager.primaryClip?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)?.coerceToText(this)?.toString()?.trim().orEmpty()
            if (!secret && text.isNotEmpty() && text.length <= 1000) {
                val old = try { org.json.JSONArray(Cfg.get(this, "clip")) } catch (_: Throwable) { org.json.JSONArray() }
                val updated = org.json.JSONArray().put(text)
                for (i in 0 until old.length()) {
                    if (updated.length() < 30 && old.optString(i) != text) updated.put(old.optString(i))
                }
                Cfg.set(this, "clip", updated.toString())
                log("clipboard item stored length=${text.length}")
            } else if (secret) {
                log("clipboard sensitive item ignored")
            }
        } catch (e: Throwable) {
            error("clipboard listener failed", e)
        }
    }

    override fun onDestroy() {
        log("onDestroy")
        main.removeCallbacksAndMessages(null)
        try { clipManager?.removePrimaryClipChangedListener(clipWatch) } catch (e: Throwable) { error("clipboard listener detach failed", e) }
        clipManager = null
        try {
            panelWeb?.stopLoading()
            panelWeb?.removeJavascriptInterface("Android")
            panelWeb?.destroy()
        } catch (e: Throwable) {
            error("WebView destroy failed", e)
        }
        panelWeb = null
        inputRoot = null
        super.onDestroy()
    }
}
