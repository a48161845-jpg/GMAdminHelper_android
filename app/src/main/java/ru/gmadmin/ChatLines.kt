package ru.gmadmin

/** Сборка записей чата из текстовых элементов игры. Без Android — только разбор строк. */
object ChatLines {
    class Rec(val time: String, var body: String, val adm: Boolean, var extra: Int = 0)
    class Report(val name: String, val id: String, val msg: String, val count: String?)

    private val color = Regex("\\{[0-9A-Fa-f]{6}\\}")
    private val timeOnly = Regex("^\\[?(\\d{1,2}:\\d{2}(?::\\d{2})?)\\]?$")
    private val lead = Regex("^\\[?(\\d{1,2}:\\d{2}(?::\\d{2})?)\\]?\\s+")
    private val head = Regex("^([A-Za-zА-Яа-яЁё0-9_]{3,32})\\s*\\[(\\d{1,4})\\]\\s*:\\s*(.*)$")
    private val tail = Regex("\\[\\s*к-?во\\s+репорта\\s*:?\\s*(\\d+)\\s*\\]", RegexOption.IGNORE_CASE)
    private val junk = listOf(
        Regex("вы истощены!?", RegexOption.IGNORE_CASE), Regex("посетите закусочную!?", RegexOption.IGNORE_CASE)
    )
    // строки, которые не продолжают репорт
    private val stop = Regex("^(\\(\\(|\\[[FRАA]\\]|\\[Арзамас|осталось:|скидки|гонка за|золотой билет)|крикнул|\\|\\s*\\d*\\s*уровень", RegexOption.IGNORE_CASE)

    fun split(lines: List<String>): List<Rec> {
        val out = ArrayList<Rec>()
        var time = ""
        var cur: Rec? = null      // репорт, к которому ещё может прийти продолжение
        for (raw in lines) {
            var s = color.replace(raw, "").trim()
            if (s.isEmpty()) continue
            val only = timeOnly.find(s)
            if (only != null) { time = only.groupValues[1]; cur = null; continue }
            lead.find(s)?.let { time = it.groupValues[1]; s = s.substring(it.value.length) }
            when {
                s.startsWith("<ADM>") -> { out.add(Rec(time, s, true)); cur = null; time = "" }
                head.containsMatchIn(s) -> { val r = Rec(time, s, false); out.add(r); cur = r; time = "" }
                else -> {
                    val r = cur
                    if (r != null && r.extra < 2 && !tail.containsMatchIn(r.body) && !stop.containsMatchIn(s) && !s.startsWith("Администратор ")) {
                        r.body += " $s"; r.extra++
                    } else cur = null
                }
            }
        }
        return out
    }

    fun report(body: String): Report? {
        val m = head.find(body) ?: return null
        var msg = m.groupValues[3]
        val t = tail.find(msg)
        if (t != null) msg = msg.substring(0, t.range.first)
        for (j in junk) msg = j.replace(msg, "")
        msg = msg.replace(Regex("\\s{2,}"), " ").trim()
        if (msg.isEmpty() || Regex("^\\|?\\s*\\d*\\s*уровень").containsMatchIn(msg)) return null
        return Report(m.groupValues[1], m.groupValues[2], msg, t?.groupValues?.get(1))
    }
}
