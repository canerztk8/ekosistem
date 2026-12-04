package com.caner.ekosistem.core.scan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EdgeDetectorTest {
    private val width = 240
    private val height = 320

    /** Koyu zemin, parlak "kağıt" ve içinde koyu "yazı" çizgileri. */
    private fun paper(left: Int, top: Int, right: Int, bottom: Int, withText: Boolean = true): IntArray {
        val px = IntArray(width * height) { gray(40) }
        for (y in top..bottom) for (x in left..right) px[y * width + x] = gray(225)
        if (withText) {
            // Kağıdın içinde, kenarlardan uzakta birkaç yazı satırı.
            for (line in 0 until 6) {
                val y = top + (bottom - top) * (line + 1) / 8
                for (x in left + 15 until right - 15) for (dy in 0..2) px[(y + dy) * width + x] = gray(30)
            }
        }
        return px
    }

    private fun gray(v: Int) = (0xFF shl 24) or (v shl 16) or (v shl 8) or v

    private fun assertCorner(expected: Float, actual: Float) {
        assertTrue("beklenen $expected, bulunan $actual", Math.abs(expected - actual) < 0.03f)
    }

    @Test
    fun findsThePaperCorners() {
        val quad = EdgeDetector.detect(paper(50, 40, 190, 270), width, height)
        assertNotNull(quad)
        quad!!
        assertCorner(50f / (width - 1), quad.tl.x)
        assertCorner(40f / (height - 1), quad.tl.y)
        assertCorner(190f / (width - 1), quad.tr.x)
        assertCorner(40f / (height - 1), quad.tr.y)
        assertCorner(190f / (width - 1), quad.br.x)
        assertCorner(270f / (height - 1), quad.br.y)
        assertCorner(50f / (width - 1), quad.bl.x)
        assertCorner(270f / (height - 1), quad.bl.y)
    }

    @Test
    fun findsPlainPaperWithoutText() {
        val quad = EdgeDetector.detect(paper(30, 60, 200, 250, withText = false), width, height)
        assertNotNull(quad)
        assertCorner(30f / (width - 1), quad!!.tl.x)
        assertCorner(250f / (height - 1), quad.br.y)
    }

    @Test
    fun findsPaperBesideABrighterBackground() {
        // Kağıdın sağında kağıda yakın parlaklıkta ve ona bitişik bir "masa" şeridi: parlak bölge
        // ikisini birleştirir, örtünün sağ üst köşesi görüntünün kenarına kaçar. Geçiş yumuşak
        // olduğundan (gölge yok) sağ kenarın kendisi zayıf bir kenardır.
        val px = IntArray(width * height) { gray(70) }
        for (y in 60..250) for (x in 50..170) px[y * width + x] = gray(170)
        for (line in 0 until 6) for (x in 65 until 155) for (dy in 0..2) px[(90 + line * 25 + dy) * width + x] = gray(40)
        for (y in 0 until 200) for (x in 171 until width) px[y * width + x] = gray(145)
        for (y in 0 until 200) for (x in 0 until 6) px[y * width + 171 + x] = gray(170 - 4 * (x + 1))
        val quad = EdgeDetector.detect(px, width, height)
        assertNotNull(quad)
        quad!!
        assertCorner(50f / (width - 1), quad.tl.x)
        assertCorner(60f / (height - 1), quad.tl.y)
        assertCorner(170f / (width - 1), quad.tr.x)
        assertCorner(60f / (height - 1), quad.tr.y)
        assertCorner(170f / (width - 1), quad.br.x)
        assertCorner(250f / (height - 1), quad.br.y)
    }

    @Test
    fun flatImageHasNoPaper() {
        val flat = IntArray(width * height) { gray(128) }
        assertNull(EdgeDetector.detect(flat, width, height))
    }

    @Test
    fun tinyImageIsRejected() {
        assertNull(EdgeDetector.detect(IntArray(16), 4, 4))
    }

    @Test
    fun areaIsPositiveForOrderedCorners() {
        val quad = Quad(Pt(0.1f, 0.1f), Pt(0.9f, 0.1f), Pt(0.9f, 0.9f), Pt(0.1f, 0.9f))
        assertEquals(0.64f, quad.area(), 1e-5f)
    }
}
