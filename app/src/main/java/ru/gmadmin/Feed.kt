package ru.gmadmin

import org.json.JSONArray
import org.json.JSONObject

/**
 * Журнал чтения для самодиагностики: что именно видит бот и что он с этим сделал.
 * Хранит последние строки чата из любого источника (доступность, экран, лог) с пометкой результата.
 */
object Feed {
    class Item(val t: Long, val src: String, val text: String, val tag: String)
    private val items = ArrayDeque<Item>()
    private val lock = Any()
    private val counts = HashMap<String, Int>()      // источник → сколько строк чата прочитано
    private val lastAt = HashMap<String, Long>()
    @Volatile var caught = 0                          // репортов и форм поймано за сессию
    @Volatile var noise = 0                           // строк без признаков чата (интерфейс и т.п.)

    private val chatLike = Regex("\\[\\s*\\d{1,4}\\s*\\]|[A\\u0410]\\s*[DO\\u041e\\u0411B0]\\s*[M\\u041c]|К-во|репорт")
    fun looksChat(s: String) = chatLike.containsMatchIn(s)

    fun add(src: String, text: String, tag: String) {
        val t = text.trim().take(200)
        if (t.isEmpty()) return
        synchronized(lock) {
            counts[src] = (counts[src] ?: 0) + 1
            lastAt[src] = System.currentTimeMillis()
            if (tag == "репорт" || tag == "форма" || tag == "гос.волна") caught++
            // подряд идущие одинаковые строки (чат на экране не меняется) не раздувают журнал
            val last = items.lastOrNull()
            if (last != null && last.text == t && last.src == src) return
            items.addLast(Item(System.currentTimeMillis(), src, t, tag))
            while (items.size > 40) items.removeFirst()
        }
    }

    fun count(src: String) = synchronized(lock) { counts[src] ?: 0 }
    fun ageSec(src: String): Long = synchronized(lock) { val a = lastAt[src] ?: return -1L; (System.currentTimeMillis() - a) / 1000 }

    fun json(n: Int = 14): JSONArray = synchronized(lock) {
        val a = JSONArray()
        items.toList().takeLast(n).reversed().forEach { a.put(JSONObject().put("t", it.t).put("s", it.src).put("x", it.text).put("g", it.tag)) }
        a
    }

    fun reset() = synchronized(lock) { items.clear(); counts.clear(); lastAt.clear(); caught = 0; noise = 0 }
}
