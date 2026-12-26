package su.diafilm.app.data

import android.graphics.Bitmap
import coil.size.Size
import coil.transform.Transformation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * «Улучшить изображение» без AI — по запросу, для выбранного диафильма (как enhance.js в webOS-версии).
 * По уменьшенной копии кадра подбирается мягкая поправка:
 *  1) баланс белого по самым светлым 5% точек (бумага, небо, титры) — снимает рыжий налёт выцветшей плёнки;
 *  2) общий контраст по яркости (0,5% / 99,5%), смягчённый;
 *  3) гамма по средней яркости;
 *  4) чуть больше насыщенности и лёгкая резкость.
 * Файлы кадров не меняются: это преобразование при показе, результат кэширует Coil.
 */
object EnhanceTransformation : Transformation {
    override val cacheKey: String = "dia-enhance-v1"

    private class Params(val lut: Array<IntArray>, val sat: Float, val sharp: Float)

    override suspend fun transform(input: Bitmap, size: Size): Bitmap = withContext(Dispatchers.Default) {
        val src = if (input.config == Bitmap.Config.ARGB_8888) input else input.copy(Bitmap.Config.ARGB_8888, false)
        val p = analyze(src)
        apply(src, p)
    }

    private fun analyze(bmp: Bitmap): Params {
        val w = 160
        val h = maxOf(1, (160f * bmp.height / maxOf(1, bmp.width)).roundToInt())
        val small = Bitmap.createScaledBitmap(bmp, w, h, true)
        val px = IntArray(w * h)
        small.getPixels(px, 0, w, 0, 0, w, h)
        if (small !== bmp) small.recycle()
        val n = px.size
        val lum = FloatArray(n)
        val hist = IntArray(256)
        var lumSum = 0.0
        for (i in 0 until n) {
            val c = px[i]
            val l = 0.2126f * (c shr 16 and 255) + 0.7152f * (c shr 8 and 255) + 0.0722f * (c and 255)
            lum[i] = l
            hist[minOf(255, l.roundToInt())]++
            lumSum += l
        }
        fun pct(q: Double): Int {
            val target = n * q
            var acc = 0
            for (v in 0..255) { acc += hist[v]; if (acc >= target) return v }
            return 255
        }
        // 1) баланс белого по светлым 5%
        val hiCut = pct(0.95)
        var sr = 0.0; var sg = 0.0; var sb = 0.0; var cnt = 0
        for (i in 0 until n) {
            if (lum[i].roundToInt() >= hiCut) {
                val c = px[i]; sr += (c shr 16 and 255); sg += (c shr 8 and 255); sb += (c and 255); cnt++
            }
        }
        var gain = floatArrayOf(1f, 1f, 1f)
        if (cnt > 0) {
            val hr = sr / cnt; val hg = sg / cnt; val hb = sb / cnt; val avg = (hr + hg + hb) / 3
            val g = doubleArrayOf(hr, hg, hb).map { v -> (1 + (avg / maxOf(1.0, v) - 1) * 0.65).coerceIn(0.8, 1.3) }
            // светлые места не «пережигаем»: самый сильный канал не растёт
            val m = maxOf(g[0] * hr, g[1] * hg, g[2] * hb) / maxOf(hr, hg, hb)
            gain = floatArrayOf((g[0] / m).toFloat(), (g[1] / m).toFloat(), (g[2] / m).toFloat())
        }
        // 2) контраст по яркости
        var lo = pct(0.005) / 255f
        var hi = pct(0.995) / 255f
        lo = minOf(lo, 0.3f) * 0.8f
        hi = 1 - minOf(1 - hi, 0.3f) * 0.8f
        if (hi - lo < 0.4f) { val mid = (hi + lo) / 2; lo = maxOf(0f, mid - 0.2f); hi = minOf(1f, mid + 0.2f) }
        val span = hi - lo
        // 3) гамма: средняя яркость после поправок стремится к ~0,5
        val mean = (lumSum / n / 255).toFloat()
        val after = ((mean - lo) / span).coerceIn(0.03f, 0.97f)
        val g0 = ln(0.5) / ln(after.toDouble())
        val gamma = (1 + (g0 - 1) * 0.5).coerceIn(0.8, 1.25)
        // Готовая таблица на канал: уровни + гамма
        val lut = Array(3) { ch ->
            IntArray(256) { v ->
                val x = ((v / 255f * gain[ch] - lo) / span).coerceIn(0f, 1f)
                (255 * x.toDouble().pow(gamma)).roundToInt().coerceIn(0, 255)
            }
        }
        return Params(lut, 1.06f, 0.18f)
    }

    private fun apply(bmp: Bitmap, p: Params): Bitmap {
        val w = bmp.width; val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        val r = IntArray(w * h); val g = IntArray(w * h); val b = IntArray(w * h)
        val lr = p.lut[0]; val lg = p.lut[1]; val lb = p.lut[2]
        val s = p.sat
        for (i in px.indices) {
            val c = px[i]
            var rr = lr[c shr 16 and 255].toFloat(); var gg = lg[c shr 8 and 255].toFloat(); var bb = lb[c and 255].toFloat()
            val l = 0.2126f * rr + 0.7152f * gg + 0.0722f * bb
            rr = l + (rr - l) * s; gg = l + (gg - l) * s; bb = l + (bb - l) * s
            r[i] = rr.roundToInt().coerceIn(0, 255); g[i] = gg.roundToInt().coerceIn(0, 255); b[i] = bb.roundToInt().coerceIn(0, 255)
        }
        // лёгкая резкость: крестовое ядро 3×3
        val k = p.sharp
        val out = IntArray(w * h)
        for (y in 0 until h) {
            val up = if (y > 0) -w else 0
            val dn = if (y < h - 1) w else 0
            for (x in 0 until w) {
                val i = y * w + x
                val lf = if (x > 0) -1 else 0
                val rt = if (x < w - 1) 1 else 0
                val vr = (r[i] + k * (4 * r[i] - r[i + up] - r[i + dn] - r[i + lf] - r[i + rt])).roundToInt().coerceIn(0, 255)
                val vg = (g[i] + k * (4 * g[i] - g[i + up] - g[i + dn] - g[i + lf] - g[i + rt])).roundToInt().coerceIn(0, 255)
                val vb = (b[i] + k * (4 * b[i] - b[i + up] - b[i + dn] - b[i + lf] - b[i + rt])).roundToInt().coerceIn(0, 255)
                out[i] = (0xFF shl 24) or (vr shl 16) or (vg shl 8) or vb
            }
        }
        val res = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        res.setPixels(out, 0, w, 0, 0, w, h)
        return res
    }
}
