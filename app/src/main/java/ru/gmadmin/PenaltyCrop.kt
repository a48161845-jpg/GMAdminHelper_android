package ru.gmadmin

import android.graphics.Bitmap
import android.graphics.Color

/** Окно «Активные наказания игрока»: центр экрана, светлый текст на тёмном → чёрный на белом. */
fun penaltyCrop(src: Bitmap): Bitmap {
    val w = src.width * 38 / 100
    val h = src.height * 29 / 100
    val part = Bitmap.createBitmap(src, src.width * 31 / 100, src.height * 355 / 1000, w, h)
    val px = IntArray(w * h)
    part.getPixels(px, 0, w, 0, 0, w, h)
    for (i in px.indices) {
        val c = px[i]
        val bright = maxOf(Color.red(c), Color.green(c)) > 170
        px[i] = if (bright) Color.BLACK else Color.WHITE
    }
    return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
}

/** Только строки под «Аккаунт …». null — окна наказаний на экране нет. */
fun penaltyText(raw: String): String? {
    val lines = raw.lines().map { it.trim() }.filter { it.isNotEmpty() }
    val at = lines.indexOfFirst { it.contains("ккаунт") }
    if (at < 0) return null
    return lines.drop(at + 1).filter { l -> l.count { it.isLetterOrDigit() } >= 4 }.joinToString("; ").take(110)
}
