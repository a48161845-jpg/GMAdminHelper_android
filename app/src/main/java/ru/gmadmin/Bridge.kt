package ru.gmadmin

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
import android.webkit.JavascriptInterface
import org.json.JSONArray
import org.json.JSONObject

/** Мост между веб-панелью (клавиатура / экран приложения) и приложением. */
class Bridge(private val c: Context, private val m: String, private val onAct: ((String) -> Unit)? = null) {
    private val h = Handler(Looper.getMainLooper())

    /** Ключи, которые можно сохранять из веб-части (больше ничего страница записать не может). */
    private val dataKeys = setOf("cfg", "rules", "reasons", "cmds", "answers", "btns", "wpop", "wspec", "clip", "trig")

    @JavascriptInterface fun mode(): String = m
    /** Текст из буфера обмена (ник, ID, форма) — чтобы вставлять в поля клавиатуры. */
    @JavascriptInterface fun paste(): String = try {
        val cm = c.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(c)?.toString()?.take(300) ?: ""
    } catch (e: Throwable) { "" }
    @JavascriptInterface fun copy(t: String) {
        try { (c.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("cmd", t)) } catch (e: Throwable) { Diag.log(c, "буфер: " + e.message) }
    }

    // ---- данные (правила, команды, настройки) ----
    /** Проверяет последний релиз GitHub и сразу возвращает свежий APK URL (без устаревшего кэша). */
    @Suppress("DEPRECATION")
    @JavascriptInterface fun update(): String {
        val repo = c.getString(R.string.update_repo)
        if (repo.isEmpty()) return ""
        var con: java.net.HttpURLConnection? = null
        return try {
            con = (java.net.URL("https://api.github.com/repos/$repo/releases/latest").openConnection() as java.net.HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = 5000
                requestMethod = "GET"
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "GMAdminHelper-Android")
            }
            if (con.responseCode != java.net.HttpURLConnection.HTTP_OK) throw IllegalStateException("GitHub API: HTTP ${con.responseCode}")
            val o = JSONObject(con.inputStream.bufferedReader().use { it.readText() })
            val assets = o.optJSONArray("assets") ?: JSONArray()
            var apkUrl = ""
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val name = asset.optString("name")
                val url = asset.optString("browser_download_url")
                if (name.endsWith(".apk", ignoreCase = true) && url.startsWith("https://github.com/")) {
                    apkUrl = url
                    break
                }
            }
            if (apkUrl.isEmpty()) throw IllegalStateException("В последнем релизе нет APK")
            val code = o.optString("tag_name").removePrefix("v").toIntOrNull()
                ?: throw IllegalStateException("Некорректный номер версии релиза")
            val s = JSONObject().put("code", code).put("url", apkUrl).put("notes", o.optString("body")).toString()
            Cfg.set(c, "upd", s)
            if (code > c.packageManager.getPackageInfo(c.packageName, 0).versionCode) s else ""
        } catch (e: Exception) {
            Diag.log(c, "проверка обновления: " + (e.message ?: e.javaClass.simpleName))
            try {
                val cached = Cfg.get(c, "upd")
                if (JSONObject(cached).getInt("code") > c.packageManager.getPackageInfo(c.packageName, 0).versionCode) cached else ""
            } catch (_: Exception) { "" }
        } finally {
            con?.disconnect()
        }
    }

    /** Скачивание запускается только после явного нажатия «Загрузить обновление». */
    @JavascriptInterface fun install(u: String) {
        val url = u.trim()
        if (!url.startsWith("https://github.com/") || !url.endsWith(".apk")) {
            h.post { android.widget.Toast.makeText(c, "Некорректная ссылка на APK", android.widget.Toast.LENGTH_LONG).show() }
            return
        }
        // Android требует отдельно разрешить установку APK для конкретного приложения.
        if (android.os.Build.VERSION.SDK_INT >= 26 && !c.packageManager.canRequestPackageInstalls()) {
            h.post {
                android.widget.Toast.makeText(c, "Разреши установку неизвестных приложений для GM Admin Helper и нажми загрузку ещё раз", android.widget.Toast.LENGTH_LONG).show()
                try {
                    c.startActivity(Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        android.net.Uri.parse("package:" + c.packageName)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (e: Throwable) { Diag.log(c, "настройка установки APK: " + e.message) }
            }
            return
        }
        h.post { android.widget.Toast.makeText(c, "Начинаю загрузку обновления…", android.widget.Toast.LENGTH_SHORT).show() }
        Thread {
            var downloadId = -1L
            try {
                val dm = c.getSystemService(Context.DOWNLOAD_SERVICE) as android.app.DownloadManager
                val request = android.app.DownloadManager.Request(android.net.Uri.parse(url))
                    .setTitle("Обновление GM Admin Helper")
                    .setDescription("Загрузка APK")
                    .setMimeType("application/vnd.android.package-archive")
                    .setNotificationVisibility(android.app.DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                    .setAllowedOverMetered(true)
                    .setAllowedOverRoaming(true)
                    .setDestinationInExternalFilesDir(c, null, "update-" + System.currentTimeMillis() + ".apk")
                downloadId = dm.enqueue(request)
                var completed = false
                for (i in 1..300) {
                    Thread.sleep(1000)
                    dm.query(android.app.DownloadManager.Query().setFilterById(downloadId)).use { cursor ->
                        if (!cursor.moveToFirst()) throw IllegalStateException("Загрузка не найдена в Download Manager")
                        when (cursor.getInt(cursor.getColumnIndexOrThrow(android.app.DownloadManager.COLUMN_STATUS))) {
                            android.app.DownloadManager.STATUS_SUCCESSFUL -> completed = true
                            android.app.DownloadManager.STATUS_FAILED -> {
                                val reason = cursor.getInt(cursor.getColumnIndexOrThrow(android.app.DownloadManager.COLUMN_REASON))
                                throw IllegalStateException("Download Manager: ошибка $reason")
                            }
                        }
                    }
                    if (completed) break
                }
                if (!completed) throw IllegalStateException("Истекло время ожидания загрузки")
                val file = dm.getUriForDownloadedFile(downloadId)
                    ?: throw IllegalStateException("APK загружен, но Android не вернул файл")
                h.post {
                    try {
                        val intent = Intent(Intent.ACTION_VIEW)
                            .setDataAndType(file, "application/vnd.android.package-archive")
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        c.startActivity(intent)
                    } catch (e: Throwable) {
                        Diag.log(c, "запуск установщика APK: " + e.message)
                        android.widget.Toast.makeText(c, "Не удалось открыть установщик: " + (e.message ?: "ошибка"), android.widget.Toast.LENGTH_LONG).show()
                    }
                }
            } catch (e: Throwable) {
                if (downloadId != -1L) try {
                    (c.getSystemService(Context.DOWNLOAD_SERVICE) as android.app.DownloadManager).remove(downloadId)
                } catch (_: Throwable) {}
                Diag.log(c, "обновление APK: " + (e.message ?: e.javaClass.simpleName))
                h.post { android.widget.Toast.makeText(c, "Не удалось загрузить обновление: " + (e.message ?: "ошибка"), android.widget.Toast.LENGTH_LONG).show() }
            }
        }.start()
    }

    /** Отклик клавиши: вибрация (мс) и щелчок. */
    @Suppress("DEPRECATION")
    @JavascriptInterface fun tap(ms: Int, sound: Boolean) {
        Fx.vibrate(c, ms)
        if (sound) Fx.click(c)
    }

    /** Проверка сигнала нового репорта из настроек. */
    @JavascriptInterface fun alertTest() { h.post { Cfg.apply(c); Fx.alert(c) } }

    /** Прочитать наказания с экрана после /getinfo (делает служба окон). */
    @JavascriptInterface fun scanPun(who: String) { h.post { Store.onScanPun?.invoke(who) } }

    /** Как после установки: настройки, свои команды и ответы, журнал. Вшитое в APK остаётся. */
    @JavascriptInterface fun resetAll() {
        h.post { (c.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager).clearApplicationUserData() }
    }

    /** Отправить установленный APK: копия кладётся в «Загрузки», оттуда её видят мессенджеры. */
    @JavascriptInterface fun shareApp() {
        Thread {
            try {
                if (android.os.Build.VERSION.SDK_INT < 29) throw IllegalStateException("нужен Android 10")
                val v = android.content.ContentValues()
                v.put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, "GMAdminHelper-" + System.currentTimeMillis() / 1000 + ".apk")
                v.put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "application/vnd.android.package-archive")
                val uri = c.contentResolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, v)!!
                c.contentResolver.openOutputStream(uri)!!.use { out -> java.io.File(c.packageCodePath).inputStream().use { it.copyTo(out) } }
                val send = Intent(Intent.ACTION_SEND).setType("application/vnd.android.package-archive")
                    .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                h.post { c.startActivity(Intent.createChooser(send, "Отправить приложение").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            } catch (e: Exception) {
                h.post { android.widget.Toast.makeText(c, "Не удалось отправить: " + e.message, android.widget.Toast.LENGTH_LONG).show() }
            }
        }.start()
    }

    /** Список приложений без ограничений батареи: там приложение нужно разрешить, иначе прошивка его выгружает. */
    @JavascriptInterface fun battery() {
        h.post {
            try { c.startActivity(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            catch (e: Exception) { android.widget.Toast.makeText(c, "Открой настройки батареи телефона вручную", android.widget.Toast.LENGTH_LONG).show() }
        }
    }

    @JavascriptInterface fun pickTap() {
        h.post {
            val s = ReportService.inst
            if (s != null) s.pickPoints()
            else android.widget.Toast.makeText(c, "Сначала включи службу специальных возможностей", android.widget.Toast.LENGTH_LONG).show()
        }
    }

    /** Клавиатура закрывается, чтобы не заслонять подписи, и служба окон читает машину. */
    @JavascriptInterface fun scanCar(player: String, car: String) {
        h.post { Store.imeHide?.invoke(); Store.onScanCar?.invoke(player, car) }
    }

    @JavascriptInterface fun getData(k: String): String = if (k in dataKeys) Cfg.get(c, k) else ""
    @JavascriptInterface fun setData(k: String, v: String) { if (k in dataKeys) { Cfg.set(c, k, v); if (k == "cmds") Store.lv = Cfg.cmdLevels(c) } }
    @JavascriptInterface fun cfgChanged() { Cfg.apply(c) }
    @JavascriptInterface fun setAuto(v: Boolean) { Cfg.setAuto(c, v) }

    /** Резервная копия: все данные одной строкой (то же, что пишется в файл). */
    @JavascriptInterface fun exportAll(): String = Backup.json(c)
    @JavascriptInterface fun importAll(json: String): Boolean = Backup.restore(c, json)
    @JavascriptInterface fun backupInfo(): String = Backup.info(c)

    // ---- журнал ----
    @JavascriptInterface fun jList(): String = Journal.list(c)
    @JavascriptInterface fun jAdd(k: String, l: String) { Journal.add(c, k, l) }
    /** Запись с id, созданным в панели: панель показывает её сразу, а удалять потом можно по тому же id. */
    @JavascriptInterface fun jAddId(id: String, k: String, l: String) { Journal.add(c, k, l, id) }
    /** То же, но с ключом: такая же запись за последние win мс не добавляется (двойное нажатие, тот же репорт из панели и окна). */
    @JavascriptInterface fun jAddK(id: String, k: String, l: String, key: String, win: Long) { Journal.add(c, k, l, id, key, win) }
    @JavascriptInterface fun jDel(id: String) { Journal.del(c, id) }
    @JavascriptInterface fun jReplace(json: String) { Journal.replace(c, json) }

    // ---- вывод в чат игры ----
    /** Цепочка текстов. 1 — поле чата открыто, первый вписан сразу; 2 — ждут открытия поля. */
    @JavascriptInterface fun typeSeq(json: String, send: Boolean): Int {
        val items = ArrayList<String>()
        try {
            val a = JSONArray(json)
            for (i in 0 until a.length()) items.add(a.getString(i))
        } catch (e: Exception) { return 0 }
        if (items.isEmpty()) return 0
        val ready = Store.imeFlush != null
        h.post { Store.enqueue(items, send) }
        return if (ready) 1 else 2
    }
    @JavascriptInterface fun outCount(): Int = Store.out.size
    @JavascriptInterface fun cancelOut() { Store.out.clear(); Store.onOutbox?.invoke(false) }

    /** Стереть весь текст в поле чата и сбросить очередь ожидающих команд. */
    @JavascriptInterface fun clearField() {
        Store.out.clear()
        h.post { Store.imeClear?.invoke(); Store.onOutbox?.invoke(false) }
    }
    /** Высота панели клавиатуры, % экрана (разная для панели и для набора букв). */
    @JavascriptInterface fun resize(pct: Int) { val f = Store.imeResize ?: return; h.post { f(pct) } }

    /** Набор букв клавиатуры ABC: пишет в любое активное поле. */
    @JavascriptInterface fun raw(t: String): Boolean { val f = Store.imeRaw ?: return false; h.post { f(t) }; return true }
    @JavascriptInterface fun del(n: Int) { val f = Store.imeDelete ?: return; h.post { f(n) } }
    @JavascriptInterface fun admMode(p: String) { Store.admPrefix = p.trim(); val f = Store.imeAdm; h.post { f?.invoke(Store.admPrefix.isNotEmpty()) } }
    @JavascriptInterface fun admPref(): String = Store.admPrefix
    @JavascriptInterface fun enter() { val f = Store.imeEnter ?: return; h.post { f() } }

    // ---- репорты и запросы ----
    /** Репорты; ответ уже отправлен — строка с меткой «✓<TAB>». Панель их не теряет, пока не закроешь. */
    @JavascriptInterface fun queue(): String = Store.queue.joinToString("\n") { (if (it in Store.answered) "\u2713\t" else "") + it }
    @JavascriptInterface fun ack(l: String) { Store.queue.remove(l); Store.answered.remove(l); Inbox.save(); Store.onQueue?.invoke() }
    @JavascriptInterface fun repDone(l: String) { if (Store.queue.contains(l)) { Store.answered.add(l); Inbox.save(); Store.onQueue?.invoke() } }
    @JavascriptInterface fun reqs(): String = Store.reqs.joinToString("\n")
    @JavascriptInterface fun reqAck(cmd: String) { Store.reqs.removeAll { it.endsWith("\t" + cmd) }; Inbox.save(); Store.onQueue?.invoke() }

    @JavascriptInterface fun switchIme() {
        h.post { (c.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).showInputMethodPicker() }
    }

    // ---- экран приложения ----
    @JavascriptInterface fun act(name: String) { val f = onAct ?: return; h.post { f(name) } }
    /** Открыть ссылку (канал с обновлениями) в браузере или Telegram. Только http/https; интернет приложению для этого не нужен. */
    @JavascriptInterface fun openLink(u: String) {
        val s = u.trim()
        if (!s.startsWith("https://") && !s.startsWith("http://")) return
        h.post {
            try {
                val i = Intent(Intent.ACTION_VIEW, android.net.Uri.parse(s)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                c.startActivity(i)
            } catch (e: Throwable) { Diag.log(c, "ссылка: " + e.message) }
        }
    }
    @JavascriptInterface fun status(): String {
        val o = JSONObject()
        o.put("overlay", try { Settings.canDrawOverlays(c) } catch (e: Throwable) { false })
        o.put("ime", try {
            (c.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).enabledInputMethodList.any { it.packageName == c.packageName }
        } catch (e: Throwable) { false })
        o.put("imeSel", try {
            (Settings.Secure.getString(c.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD) ?: "").startsWith(c.packageName + "/")
        } catch (e: Throwable) { false })
        o.put("bubble", OverlayService.running)
        o.put("catcher", if (Store.catchA11y) ReportService.inst != null && Store.catchOn && OverlayService.running else CaptureService.inst != null)
        o.put("a11y", Store.catchA11y)
        o.put("ocr", if (Store.catchA11y) "спец. возможности" else Store.ocrState)
        o.put("runs", Store.ocrRuns)
        o.put("skips", Store.ocrSkips)
        o.put("pend", Inbox.pending())
        o.put("ver", try { c.packageManager.getPackageInfo(c.packageName, 0).versionName } catch (e: Throwable) { "" })
        return o.toString()
    }
    @JavascriptInterface fun lastOcr(): String = Store.lastOcr + (if (Store.ocrErr.isNotEmpty()) "\n\nПоследняя ошибка: " + Store.ocrErr else "")

    // ---- область чтения (её же меняет оверлей на экране игры) ----
    @JavascriptInterface fun cropGet(): String { Cfg.apply(c); return Cfg.cropString() }
    @JavascriptInterface fun cropSet(v: String): Boolean {
        val p = v.split(",").mapNotNull { it.trim().toFloatOrNull() }
        if (p.size != 4 || p[2] - p[0] < 0.02f || p[3] - p[1] < 0.02f) return false
        Cfg.setCrop(c, p[0], p[1], p[2], p[3]); return true
    }

    // ---- лог чата игры ----
    @JavascriptInterface fun logUse(p: String) { LogWatcher.use(c, p) }
    @JavascriptInterface fun logOff() { LogWatcher.off(c) }
    @JavascriptInterface fun logInfo(): String {
        val o = JSONObject()
        o.put("state", Store.logState)
        o.put("src", Store.logSrc)
        o.put("lines", Store.logLines)
        val t = JSONArray()
        synchronized(Store.logTail) { for (s in Store.logTail) t.put(s) }
        o.put("tail", t)
        return o.toString()
    }

    @JavascriptInterface fun diag(): String = Diag.get(c)
    @JavascriptInterface fun diagClear() { Diag.clear(c) }

    // ---- время работы помощника ----
    @JavascriptInterface fun play(): String = try { Playtime.json(c) } catch (e: Throwable) { Diag.log(c, "время работы: " + e.message); "{}" }
}

/** Вибрация и звук. Вибрация идёт как «будильник»: обычную Android у фоновых служб молча отбрасывает. */
object Fx {
    private var loaded = false
    @Suppress("DEPRECATION")
    fun vibrate(c: Context, ms: Int) {
        if (ms <= 0) return
        try {
            val v = c.getSystemService(Context.VIBRATOR_SERVICE) as android.os.Vibrator
            // Для клавиш используем обычный тактильный канал, не USAGE_ALARM:
            // некоторые прошивки Samsung не воспроизводят alarm-вибрацию как отклик касания.
            v.vibrate(android.os.VibrationEffect.createOneShot(
                ms.coerceIn(30, 80).toLong(),
                255
            ), android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_NOTIFICATION).build())
        } catch (e: Exception) { Diag.log(c, "вибрация: " + e.message) }
    }
    fun click(c: Context) {
        try {
            val am = c.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
            if (!loaded) { am.loadSoundEffects(); loaded = true }      // без этого щелчок молчит, если в системе выключены звуки нажатий
            am.playSoundEffect(android.media.AudioManager.FX_KEY_CLICK, 0.25f)
        } catch (e: Exception) { Diag.log(c, "щелчок: " + e.message) }
    }
    fun alert(c: Context) {
        vibrate(c, Store.vibMs)
        if (Store.repSnd) try {
            android.media.RingtoneManager.getRingtone(c, android.media.RingtoneManager.getDefaultUri(android.media.RingtoneManager.TYPE_NOTIFICATION))?.play()
        } catch (e: Exception) { Diag.log(c, "сигнал: " + e.message) }
    }
}
