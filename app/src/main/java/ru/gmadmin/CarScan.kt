package ru.gmadmin

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import org.json.JSONObject
import kotlin.math.sqrt

/** Подписи /dl голубые: всё голубое становится чёрным, остальное белым. */
fun carCrop(src: Bitmap): Bitmap {
    val w = src.width
    val h = src.height * 65 / 100
    val px = IntArray(w * h)
    src.getPixels(px, 0, w, 0, src.height * 15 / 100, w, h)
    for (i in px.indices) {
        val c = px[i]
        px[i] = if (Color.blue(c) > 140 && Color.blue(c) - Color.red(c) > 50) Color.BLACK else Color.WHITE
    }
    return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
}

class Car(val id: String?, val xyz: List<Double>)

/** Из двух строк Pos и sPos берётся последняя: она читается надёжнее. */
fun parseCar(raw: String): Car? {
    val num = """(-?\d+\.\s?\d+)"""
    val m = Regex("$num[,\\s]+$num[,\\s]+$num").findAll(raw).lastOrNull() ?: return null
    val id = Regex("""[il1]d\D{0,3}(\d+)""").find(raw)?.groupValues?.get(1)
    return Car(id, m.groupValues.drop(1).map { it.replace(" ", "").toDouble() })
}

/** Ближайшая из готовых точек: номер, координаты строкой, расстояние в метрах. */
fun nearestPoint(c: Context, at: List<Double>): Triple<String, String, Int> {
    val o = JSONObject(c.assets.open("points.js").bufferedReader().readText().substringAfter('=').trim().removeSuffix(";"))
    var best = Triple("", "", Double.MAX_VALUE)
    for (k in o.keys()) {
        val v = o.getString(k).split(" ").map { it.toDouble() }
        val d = sqrt((0..2).sumOf { (v[it] - at[it]) * (v[it] - at[it]) })
        if (d < best.third) best = Triple(k, o.getString(k), d)
    }
    return Triple(best.first, best.second, best.third.toInt())
}
