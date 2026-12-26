package ru.gmadmin

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import org.json.JSONObject
import kotlin.math.sqrt

/** Подписи /dl голубые: всё голубое становится чёрным. Увеличение помогает мелким цифрам. */
fun carCrop(src: Bitmap, attempt: Int): Bitmap {
    val part = Bitmap.createBitmap(src, 0, src.height * 15 / 100, src.width, src.height * 65 / 100)
    val big = Bitmap.createScaledBitmap(part, part.width * 3 / 2, part.height * 3 / 2, true)
    val w = big.width; val h = big.height
    val px = IntArray(w * h)
    big.getPixels(px, 0, w, 0, 0, w, h)
    val (blue, diff) = if (attempt % 2 == 0) 140 to 50 else 115 to 38
    for (i in px.indices) {
        val c = px[i]
        px[i] = if (Color.blue(c) > blue && Color.blue(c) - Color.red(c) > diff) Color.BLACK else Color.WHITE
    }
    return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
}

class Car(val id: String?, val xyz: List<Double>)

/** Первая тройка чисел — Pos. sPos (спавн) идёт ниже и берётся только чтобы вернуть потерянный минус. */
fun parseCar(raw: String): Car? {
    val num = """(-?\d+(?:[.°·]|-(?=\d{3}))\s?\d+)"""
    val all = Regex("$num[,\\s]+$num[,\\s]+$num").findAll(raw).map { m ->
        m.groupValues.drop(1).map { v ->
            val neg = v.startsWith("-")
            val d = v.removePrefix("-").replace(Regex("[°·-]"), ".").replace(" ", "").toDouble()
            if (neg) -d else d
        }
    }.toList()
    val pos = all.firstOrNull() ?: return null
    val spawn = all.getOrNull(1)
    val xyz = pos.mapIndexed { i, v ->
        val s = spawn?.get(i)
        if (s != null && s < 0 && v > 0 && kotlin.math.abs(v + s) < 5) -v else v
    }
    val id = Regex("""[il1I]d\W{0,3}(\d{1,5})""").find(raw)?.groupValues?.get(1)
        ?: Regex("""(\d{1,5})\s*\|\s*mod""").find(raw)?.groupValues?.get(1)
    return Car(id, xyz)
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
