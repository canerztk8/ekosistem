package com.caner.ekosistem.core.scan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WarpTest {
    private val white = 0xFFFFFFFF.toInt()
    private val red = 0xFFFF0000.toInt()

    @Test
    fun rectifiesATiltedRectangle() {
        val w = 100
        val h = 80
        val px = IntArray(w * h) { white }
        // Eğik dörtgen: içi kırmızı.
        val quad = Quad(Pt(10f, 10f), Pt(70f, 20f), Pt(75f, 65f), Pt(15f, 60f))
        for (y in 0 until h) for (x in 0 until w) {
            if (inside(x.toFloat(), y.toFloat(), quad)) px[y * w + x] = red
        }
        val normalized = Quad(
            Pt(quad.tl.x / (w - 1), quad.tl.y / (h - 1)),
            Pt(quad.tr.x / (w - 1), quad.tr.y / (h - 1)),
            Pt(quad.br.x / (w - 1), quad.br.y / (h - 1)),
            Pt(quad.bl.x / (w - 1), quad.bl.y / (h - 1)),
        )
        val size = Warp.outputSize(normalized, w, h)
        // Üst kenar ~60.8, alt ~60.2 → 62; sol ~50.2, sağ ~45.3 → 51 (uzunluk + 1 piksel).
        assertEquals(62, size.first)
        assertEquals(51, size.second)

        val result = Warp.rectify(px, w, h, normalized)
        assertEquals(size.first, result.width)
        assertEquals(size.second, result.height)
        val cx = result.width / 2
        val cy = result.height / 2
        assertEquals(red, result.pixels[cy * result.width + cx])
        // Dörtgenin köşelerine yakın iç noktalar da kırmızıdır (perspektif düzeltilmiş).
        for ((x, y) in listOf(result.width / 4 to result.height / 4, 3 * result.width / 4 to 3 * result.height / 4)) {
            val c = result.pixels[y * result.width + x]
            assertEquals(red, c)
        }
    }

    @Test
    fun fullFrameCopiesTheImage() {
        val w = 20
        val h = 12
        val px = IntArray(w * h) { (it * 7 and 0x7f7f7f) or (0xFF shl 24) }
        val result = Warp.rectify(px, w, h, Quad.FULL)
        assertEquals(w, result.width)
        assertEquals(h, result.height)
        assertTrue(px.contentEquals(result.pixels))
    }

    @Test
    fun longSideIsCapped() {
        val quad = Quad(Pt(0f, 0f), Pt(1f, 0f), Pt(1f, 1.414f), Pt(0f, 1.414f))
        val (w, h) = Warp.outputSize(quad, 4000, 4000)
        assertEquals(2400, h)
        assertTrue("w=$w", w == 1697 || w == 1698)
    }

    /** Nokta dörtgenin içinde mi (kenar fonksiyonlarıyla)? */
    private fun inside(x: Float, y: Float, q: Quad): Boolean {
        val pts = q.points
        var sign = 0
        for (i in pts.indices) {
            val a = pts[i]
            val b = pts[(i + 1) % pts.size]
            val cross = (b.x - a.x) * (y - a.y) - (b.y - a.y) * (x - a.x)
            if (cross > 0) {
                if (sign < 0) return false
                sign = 1
            } else if (cross < 0) {
                if (sign > 0) return false
                sign = -1
            }
        }
        return true
    }
}
