package com.caner.ekosistem.core.scan

import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Perspektif düzeltme: görüntüdeki dört köşenin içini dikdörtgene taşıyan çift doğrusal örnekleme. */
object Warp {
    /** İşlenmiş sayfanın uzun kenarı en çok bu kadar piksel olur (A4 için yaklaşık 200 DPI). */
    const val MAX_LONG_SIDE = 2400

    private const val WHITE = 0xFFFFFFFF.toInt()

    class Result(val pixels: IntArray, val width: Int, val height: Int)

    /**
     * Dikdörtgenin boyutu: karşı kenarların uzunluklarından büyüğü (+1: piksel merkezleri arası
     * uzunluk piksel sayısından bir eksiktir); uzun kenar `maxLongSide`'ı aşmaz. Köşeler
     * `imageWidth`×`imageHeight` görüntüsüne göre normalleştirilmiştir; tam çerçeve görüntünün kendi
     * boyutunu verir.
     */
    fun outputSize(quad: Quad, imageWidth: Int, imageHeight: Int, maxLongSide: Int = MAX_LONG_SIDE): Pair<Int, Int> {
        fun px(p: Pt) = Pt(p.x * (imageWidth - 1), p.y * (imageHeight - 1))
        val tl = px(quad.tl)
        val tr = px(quad.tr)
        val br = px(quad.br)
        val bl = px(quad.bl)
        val w = max(hypot(tr.x - tl.x, tr.y - tl.y), hypot(br.x - bl.x, br.y - bl.y)) + 1.0
        val h = max(hypot(bl.x - tl.x, bl.y - tl.y), hypot(br.x - tr.x, br.y - tr.y)) + 1.0
        val scale = min(1.0, maxLongSide.toDouble() / max(w, h).toDouble().coerceAtLeast(1.0))
        return max(8, (w * scale).roundToInt()) to max(8, (h * scale).roundToInt())
    }

    /** Köşelerin dışında kalan yerler beyaz sayılır. */
    fun rectify(
        argb: IntArray,
        imageWidth: Int,
        imageHeight: Int,
        quad: Quad,
        maxLongSide: Int = MAX_LONG_SIDE,
    ): Result {
        val (outW, outH) = outputSize(quad, imageWidth, imageHeight, maxLongSide)
        val src = quad.points.map { Pt(it.x * (imageWidth - 1), it.y * (imageHeight - 1)) }
        val dst = listOf(Pt(0f, 0f), Pt(outW - 1f, 0f), Pt(outW - 1f, outH - 1f), Pt(0f, outH - 1f))
        val m = Homography.fromQuads(dst, src).m
        val out = IntArray(outW * outH)
        var i = 0
        for (y in 0 until outH) {
            for (x in 0 until outW) {
                val w = m[6] * x + m[7] * y + m[8]
                val sx = ((m[0] * x + m[1] * y + m[2]) / w).toFloat()
                val sy = ((m[3] * x + m[4] * y + m[5]) / w).toFloat()
                out[i++] = sample(argb, imageWidth, imageHeight, sx, sy)
            }
        }
        return Result(out, outW, outH)
    }

    private fun sample(px: IntArray, w: Int, h: Int, x: Float, y: Float): Int {
        val x0 = floor(x).toInt()
        val y0 = floor(y).toInt()
        val tx = x - x0
        val ty = y - y0
        val p00 = at(px, w, h, x0, y0)
        val p10 = at(px, w, h, x0 + 1, y0)
        val p01 = at(px, w, h, x0, y0 + 1)
        val p11 = at(px, w, h, x0 + 1, y0 + 1)
        // Dört köşe de görünür alanın dışındaysa doğrudan beyaz.
        if (p00 == WHITE && p10 == WHITE && p01 == WHITE && p11 == WHITE) return WHITE
        val a = (1 - tx) * (1 - ty)
        val b = tx * (1 - ty)
        val c = (1 - tx) * ty
        val d = tx * ty
        val r = (((p00 shr 16) and 0xff) * a + ((p10 shr 16) and 0xff) * b + ((p01 shr 16) and 0xff) * c + ((p11 shr 16) and 0xff) * d + 0.5f).toInt()
        val g = (((p00 shr 8) and 0xff) * a + ((p10 shr 8) and 0xff) * b + ((p01 shr 8) and 0xff) * c + ((p11 shr 8) and 0xff) * d + 0.5f).toInt()
        val bl = ((p00 and 0xff) * a + (p10 and 0xff) * b + (p01 and 0xff) * c + (p11 and 0xff) * d + 0.5f).toInt()
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or bl
    }

    private fun at(px: IntArray, w: Int, h: Int, x: Int, y: Int): Int =
        if (x < 0 || y < 0 || x >= w || y >= h) WHITE else px[y * w + x]
}
