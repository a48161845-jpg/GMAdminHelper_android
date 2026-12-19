package ru.gmadmin

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import java.util.TimeZone

/**
 * События (по времени МСК и точному слову в репорте), автопилот, триггеры-слова и справочные данные
 * (координаты точек телепорта, словари Т9, экспорт наказаний в CSV). Все списки задаются в приложении,
 * встроенных значений нет.
 */
object Auto {
    @Volatile private var app: Context? = null
    private val h = Handler(Looper.getMainLooper())
    fun init(c: Context) { app = c.applicationContext }

    class Ev(val id: String, val name: String, val kw: String, val from: String, val to: String, val reply: String, val grants: List<String>)

    private val lineRe = Regex("^(.+?)\\[(\\d+)\\]:\\s*(.*?)(?:\\s*\\[К-во репорта:?\\s*\\d+\\s*\\])?\\s*$")
    private val idsRe = Regex("(?<![\\d.,\\[])(\\d{1,4})(?![\\d\\]]|[.,]\\d)")
    private val tailRe = Regex(":\\s*(\\d{1,3})\\s*\\]\\s*$")

    private fun norm(s: String) = s.trim().lowercase().replace('ё', 'е').replace(Regex("\\s+"), " ")

    /** «Ник[ID]: текст [К-во репорта: N]» → (ник, ID, текст). */
    fun parseLine(line: String): Triple<String, String, String>? {
        val m = lineRe.find(line) ?: return null
        return Triple(m.groupValues[1].trim(), m.groupValues[2], m.groupValues[3].trim())
    }

    // ---------- время по Москве ----------
    private fun mskMinutes(): Int {
        val c = Calendar.getInstance(TimeZone.getTimeZone("Europe/Moscow"))
        return c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE)
    }
    private fun mins(s: String): Int? {
        val m = Regex("^\\s*(\\d{1,2}):(\\d{2})\\s*$").find(s) ?: return null
        val a = m.groupValues[1].toInt(); val b = m.groupValues[2].toInt()
        return if (a > 23 || b > 59) null else a * 60 + b
    }
    private fun inWindow(f: String, t: String): Boolean {
        val a = mins(f) ?: return false
        val b = mins(t) ?: return false
        val n = mskMinutes()
        return if (a <= b) n in a..b else (n >= a || n <= b)
    }

    // ---------- события ----------
    private fun grantsOf(o: JSONObject): List<String> {
        val out = ArrayList<String>()
        if (o.optBoolean("skinEnabled") && o.optString("skinId").isNotBlank()) out.add("/setskin {id} " + o.optString("skinId").trim())
        if (o.optBoolean("hpEnabled") && o.optString("hpAmount").isNotBlank()) out.add("/hp {id} " + o.optString("hpAmount").trim())
        if (o.optBoolean("armorEnabled") && o.optString("armorAmount").isNotBlank()) out.add("/arm {id} " + o.optString("armorAmount").trim())
        if (o.optBoolean("weaponEnabled") && o.optString("weaponId").isNotBlank()) {
            val am = o.optString("weaponAmmo").trim().ifEmpty { "100" }
            out.add("/givegun {id} " + o.optString("weaponId").trim() + " " + am)
        }
        return out
    }

    fun events(c: Context): List<Ev> {
        val out = ArrayList<Ev>()
        try {
            val a = JSONArray(Cfg.get(c, "events").ifEmpty { "[]" })
            for (i in 0 until a.length()) {
                val o = a.optJSONObject(i) ?: continue
                if (!o.optBoolean("enabled", true)) continue
                out.add(Ev(o.optString("id", i.toString()), o.optString("name"), o.optString("keyword"), o.optString("from"), o.optString("to"), o.optString("replyText"), grantsOf(o)))
            }
        } catch (e: Exception) { Diag.log(c, "события: " + e.message) }
        return out
    }

    fun activeEvents(c: Context): List<Ev> = events(c).filter { inWindow(it.from, it.to) }

    fun eventFor(c: Context, body: String): Ev? {
        val b = norm(body)
        if (b.isEmpty()) return null
        return activeEvents(c).firstOrNull { it.kw.isNotBlank() && norm(it.kw) == b }
    }

    fun eventOf(c: Context, line: String): Ev? {
        val p = parseLine(line) ?: return null
        return eventFor(c, p.third)
    }

    /** Если на команду не хватает прав — вместо неё уходит запрос в админ-чат. */
    fun gate(cmd: String): String {
        val n = cmd.removePrefix("/").trim().split(" ")[0].lowercase()
        val need = Store.lv[n] ?: 1
        return if (Store.lvl < need) Store.reqTpl.replace("{cmd}", cmd) else cmd
    }

    /** Цепочка для события: ответ автору репорта и выдачи ему же. */
    fun chain(ev: Ev, rep: String): List<String> {
        val out = ArrayList<String>()
        if (ev.reply.isNotBlank()) out.add(gate("/ans $rep ${ev.reply.trim()}"))
        for (g in ev.grants) out.add(gate(g.replace("{id}", rep)))
        return out
    }

    fun activeJson(c: Context): String {
        val a = JSONArray()
        for (e in activeEvents(c)) a.put(JSONObject().put("id", e.id).put("name", e.name).put("kw", e.kw).put("from", e.from).put("to", e.to))
        return a.toString()
    }

    /** Для панели: {name, chain:[…]} или пустая строка, если репорт не по событию. */
    fun eventJson(c: Context, line: String): String {
        val p = parseLine(line) ?: return ""
        val ev = eventFor(c, p.third) ?: return ""
        val a = JSONArray(); chain(ev, p.second).forEach { a.put(it) }
        return JSONObject().put("name", ev.name).put("chain", a).toString()
    }

    // ---------- триггеры ----------
    private class Trig(val word: String, val follow: Boolean, val text: String)

    private fun triggerFor(c: Context, body: String): Trig? {
        val b = norm(body)
        try {
            val a = JSONArray(Cfg.get(c, "triggers").ifEmpty { "[]" })
            for (i in 0 until a.length()) {
                val o = a.optJSONObject(i) ?: continue
                if (!o.optBoolean("enabled", true)) continue
                val w = norm(o.optString("word"))
                if (w.isEmpty()) continue
                if (Regex("(?<![\\p{L}\\p{N}_])" + Regex.escape(w)).containsMatchIn(b))
                    return Trig(w, o.optBoolean("follow"), o.optString("answerText").trim())
            }
        } catch (e: Exception) { Diag.log(c, "триггеры: " + e.message) }
        return null
    }

    // ---------- новый репорт: автопилот событий и триггеры ----------
    fun onReport(line: String) {
        val c = app ?: return
        val p = parseLine(line) ?: return
        val rep = p.second; val body = p.third
        val ev = eventFor(c, body)
        if (ev != null) {
            if (Store.evAuto) later(1200L) { fire(c, line, p.first, rep, chain(ev, rep), false) }
            return
        }
        if (Store.trigOn) {
            val t = triggerFor(c, body) ?: return
            later(Store.trigDelay.toLong()) {
                val items = ArrayList<String>()
                if (t.follow) {
                    val tgt = idsRe.findAll(body).map { it.groupValues[1] }.firstOrNull { it != rep } ?: rep
                    items.add(gate("/sp $tgt"))
                }
                if (t.text.isNotEmpty()) items.add(gate("/ans $rep ${t.text}"))
                fire(c, line, p.first, rep, items, true, t.follow)
            }
        }
    }

    /** Отправить сразу (с главного потока): автопринятие гос. волны и подобное. */
    fun sendNow(items: List<String>) { h.post { try { Store.enqueue(items, true) } catch (e: Throwable) {} } }

    private fun later(ms: Long, f: () -> Unit) { h.postDelayed({ try { f() } catch (e: Throwable) { app?.let { Diag.log(it, "авто: " + e.message) } } }, ms) }

    private fun fire(c: Context, line: String, nick: String, rep: String, items: List<String>, trigger: Boolean, follow: Boolean = false) {
        if (items.isEmpty()) return
        if (line !in Store.queue) return                                    // репорт уже закрыли
        if (line in Store.answered && !(trigger && Store.trigAns)) return    // уже ответил другой админ
        Store.answered.add(line); Inbox.save(); Store.onQueue?.invoke()
        if (follow) Store.nextRep = rep
        Store.enqueue(items, true)
        val n = tailRe.find(line)?.groupValues?.get(1) ?: ""
        Journal.add(c, "rep", "Ответ $nick[$rep]", null, "rep|$rep|$n", 600000L)
        Store.onRefresh?.invoke()
    }

    // ---------- справочные данные ----------
    private var coords: JSONObject? = null
    private fun num(v: Double) = if (v == Math.floor(v) && Math.abs(v) < 1e9) v.toLong().toString() else v.toString()

    fun asset(c: Context, name: String): String {
        if (!(name == "tp_coords.json" || (name.startsWith("t9_") && name.endsWith(".txt")))) return ""
        return try { c.assets.open(name).bufferedReader(Charsets.UTF_8).use { it.readText() } } catch (e: Exception) { "" }
    }

    @Synchronized private fun loadCoords(c: Context): JSONObject? {
        if (coords == null) coords = try { JSONObject(asset(c, "tp_coords.json")) } catch (e: Exception) { null }
        return coords
    }

    /** «x y z» точки телепорта № n или пустая строка. */
    fun tp(c: Context, n: Int): String {
        val a = loadCoords(c)?.optJSONArray(n.toString()) ?: return ""
        if (a.length() < 3) return ""
        return num(a.optDouble(0)) + " " + num(a.optDouble(1)) + " " + num(a.optDouble(2))
    }
    fun tpMax(c: Context): Int = loadCoords(c)?.length() ?: 0

    /** Журнал наказаний в CSV: Дата, Время, Команда, Игрок, Срок, Причина. */
    fun punCsv(c: Context): String {
        val sb = StringBuilder("\uFEFFДата,Время,Команда,Игрок,Срок,Причина\n")
        val re = Regex("^/(\\S+)\\s+(\\S+)(?:\\s+(\\d+))?(?:\\s+(.*))?$")
        fun q(s: String) = "\"" + s.replace("\"", "\"\"") + "\""
        try {
            val a = JSONArray(Journal.list(c))
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                if (o.optString("k") != "pun") continue
                val t = o.optString("l").replace(Regex("\\s\\|\\s\\S+$"), "").trim()
                val m = re.find(t)
                if (m != null) sb.append(q(o.optString("d"))).append(',').append(q(o.optString("t"))).append(',')
                    .append(q("/" + m.groupValues[1])).append(',').append(q(m.groupValues[2])).append(',')
                    .append(q(m.groupValues[3])).append(',').append(q(m.groupValues[4])).append('\n')
                else sb.append(q(o.optString("d"))).append(',').append(q(o.optString("t"))).append(',').append(q(t)).append(",,,\n")
            }
        } catch (e: Exception) { Diag.log(c, "csv: " + e.message) }
        return sb.toString()
    }
}

/** История буфера обмена (по желанию, выключена по умолчанию): обычные записи живут 6 часов, закреплённые — пока не удалишь. */
object Clips {
    private const val KEY = "clips"
    private val lock = Any()
    private const val TTL = 6L * 3600_000L

    private fun load(c: Context): JSONArray = try { val s = Cfg.get(c, KEY); if (s.isEmpty()) JSONArray() else JSONArray(s) } catch (e: Exception) { JSONArray() }

    private fun fresh(a: JSONArray): JSONArray {
        val now = System.currentTimeMillis(); val out = JSONArray()
        for (i in 0 until a.length()) { val o = a.getJSONObject(i); if (o.optInt("s") == 1 || now - o.optLong("ts") < TTL) out.put(o) }
        return out
    }

    fun add(c: Context, text: String) {
        val t = text.trim()
        if (t.isEmpty() || t.length > 400) return
        synchronized(lock) {
            val a = fresh(load(c)); val out = JSONArray()
            for (i in 0 until a.length()) { val o = a.getJSONObject(i); if (o.optString("t") != t || o.optInt("s") == 1) out.put(o) }
            out.put(JSONObject().put("t", t).put("ts", System.currentTimeMillis()).put("s", 0))
            val cut = JSONArray(); val from = maxOf(0, out.length() - 40)
            for (i in from until out.length()) cut.put(out.get(i))
            Cfg.set(c, KEY, cut.toString())
        }
    }

    fun json(c: Context): String = synchronized(lock) { fresh(load(c)).toString() }

    fun mark(c: Context, ts: Long, saved: Boolean) = synchronized(lock) {
        val a = load(c)
        for (i in 0 until a.length()) { val o = a.getJSONObject(i); if (o.optLong("ts") == ts) o.put("s", if (saved) 1 else 0) }
        Cfg.set(c, KEY, a.toString())
    }

    fun del(c: Context, ts: Long) = synchronized(lock) {
        val a = load(c); val out = JSONArray()
        for (i in 0 until a.length()) { val o = a.getJSONObject(i); if (o.optLong("ts") != ts) out.put(o) }
        Cfg.set(c, KEY, out.toString())
    }
}
