package com.caner.ekosistem.core.scan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class FiltersTest {
    private fun rgb(r: Int, g: Int, b: Int) = (0xFF shl 24) or (r shl 16) or (g shl 8) or b

    private fun luma(c: Int) = ((c shr 16 and 0xff) * 299 + (c shr 8 and 0xff) * 587 + (c and 0xff) * 114) / 1000

    @Test
    fun originalReturnsTheSamePixels() {
        val px = intArrayOf(rgb(1, 2, 3), rgb(200, 100, 50))
        assertSame(px, Filters.apply(ScanFilter.ORIGINAL, px, 2, 1))
    }

    @Test
    fun grayscaleHasEqualChannels() {
        val px = intArrayOf(rgb(200, 30, 90), rgb(10, 250, 120), rgb(0, 0, 0))
        val out = Filters.grayscale(px)
        for (c in out) {
            assertEquals(c shr 16 and 0xff, c shr 8 and 0xff)
            assertEquals(c shr 16 and 0xff, c and 0xff)
        }
        assertEquals(luma(px[0]), luma(out[0]))
    }

    @Test
    fun blackAndWhiteKeepsOnlyTwoColors() {
        val w = 120
        val h = 90
        val px = IntArray(w * h) { rgb(235, 235, 235) }
        // Beyaz zeminde koyu bir "harf" bloğu.
        for (y in 20 until 70) for (x in 10 until 30) px[y * w + x] = rgb(20, 20, 20)
        val out = Filters.apply(ScanFilter.BLACK_WHITE, px, w, h)
        val allowed = setOf(0xFFFFFFFF.toInt(), 0xFF000000.toInt())
        assertTrue(out.all { it in allowed })
        assertEquals(0xFF000000.toInt(), out[45 * w + 20])
        assertEquals(0xFFFFFFFF.toInt(), out[45 * w + 80])
    }

    private val black = 0xFF000000.toInt()
    private val white = 0xFFFFFFFF.toInt()

    /** Basit doğrusal eşleşikli üreteç: gürültü testten teste aynı olsun. */
    private class Noise(seed: Int) {
        private var state = seed
        fun next(): Int {
            state = state * 1103515245 + 12345
            return (state ushr 16) % 7 - 3
        }
    }

    @Test
    fun blackAndWhiteKeepsThinStrokesUnderUnevenLight() {
        val w = 300
        val h = 200
        val px = IntArray(w * h)
        val noise = Noise(7)
        // Aydınlatma soldan sağa 0,5'ten 1,0'a çıkar; mürekkep de aynı ışığı alır (ışık bir çarpandır).
        // İnce (2 piksel) dikey çizgiler: kapanma bunları kağıt haritasından siler, oran eşiği yakalar.
        for (y in 0 until h) {
            for (x in 0 until w) {
                val stroke = y in 40 until 160 && x % 12 in 0..1
                val base = if (stroke) 30 else 235
                val v = (base * (0.5 + 0.5 * x.toDouble() / w) + noise.next()).toInt().coerceIn(0, 255)
                px[y * w + x] = rgb(v, v, v)
            }
        }
        val out = Filters.apply(ScanFilter.BLACK_WHITE, px, w, h)
        var strokeHits = 0
        var strokeCount = 0
        var paperDirty = 0
        var paperCount = 0
        for (y in 40 until 160) {
            for (x in 0 until w) {
                val isBlack = out[y * w + x] == black
                if (x % 12 in 0..1) {
                    strokeCount++
                    if (isBlack) strokeHits++
                } else if (x % 12 in 4..9) {
                    paperCount++
                    if (isBlack) paperDirty++
                }
            }
        }
        assertTrue("çizgiler $strokeHits / $strokeCount", strokeHits >= strokeCount * 19 / 20)
        assertTrue("kağıtta siyah $paperDirty / $paperCount", paperDirty <= paperCount / 100)
        assertTrue(out[10 * w + 150] == white)
        assertTrue(out[190 * w + 150] == white)
    }

    @Test
    fun blackAndWhiteKeepsSolidBlockAndWhitensPaperInShadow() {
        val w = 240
        val h = 160
        val px = IntArray(w * h)
        // Sağ yarı keskin bir gölgede (%55); sağ yarıda kapanmanın dolduramayacağı geniş koyu blok.
        for (y in 0 until h) for (x in 0 until w) px[y * w + x] = if (x < w / 2) 230 else 127
        for (y in 50 until 90) for (x in 150 until 190) px[y * w + x] = 25
        // Gölgedeki kağıda tek koyu nokta: ayıklanmalı.
        px[30 * w + 200] = 12
        val out = Filters.apply(ScanFilter.BLACK_WHITE, px, w, h)
        for (y in 0 until h step 10) {
            assertTrue("parlak kağıt ($y)", out[y * w + 60] == white)
            assertTrue("gölgedeki kağıt ($y)", out[y * w + 210] == white)
        }
        for (y in 55 until 85) for (x in 155 until 185) assertTrue("blok ($x,$y)", out[y * w + x] == black)
        assertTrue("tek nokta", out[30 * w + 200] == white)
    }

    @Test
    fun blackAndWhiteKeepsTwoPixelMark() {
        val w = 60
        val h = 60
        val px = IntArray(w * h) { rgb(230, 230, 230) }
        for (y in 30 until 32) for (x in 30 until 32) px[y * w + x] = rgb(20, 20, 20)
        val out = Filters.apply(ScanFilter.BLACK_WHITE, px, w, h)
        for (y in 30 until 32) for (x in 30 until 32) assertEquals("($x,$y)", black, out[y * w + x])
        assertEquals(white, out[10 * w + 10])
    }

    @Test
    fun blackAndWhiteKeepsLightBlurredStrokes() {
        val w = 700
        val h = 500
        val px = IntArray(w * h)
        val noise = Noise(11)
        // Loş ve bulanık yerdeki yazı: altı piksellik dikey çizgiler; ortası kağıdın %83'ü, kenarları %97'si.
        // Ne beş piksel kalındır ne koyudur; kalın ve kağıttan ayırt edilen iç kısmı mürekkep olmalı.
        val profile = intArrayOf(228, 200, 196, 196, 200, 228)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val column = x % 20
                val base = if (y in 40 until 460 && column < profile.size) profile[column] else 235
                val v = (base + noise.next()).coerceIn(0, 255)
                px[y * w + x] = rgb(v, v, v)
            }
        }
        val out = Filters.apply(ScanFilter.BLACK_WHITE, px, w, h)
        var strokeHits = 0
        var strokeCount = 0
        var paperDirty = 0
        var paperCount = 0
        for (y in 40 until 460) {
            for (x in 0 until w) {
                val isBlack = out[y * w + x] == black
                if (x % 20 in 1..4) {
                    strokeCount++
                    if (isBlack) strokeHits++
                } else if (x % 20 in 9..15) {
                    paperCount++
                    if (isBlack) paperDirty++
                }
            }
        }
        assertTrue("çizgiler $strokeHits / $strokeCount", strokeHits >= strokeCount * 19 / 20)
        assertTrue("kağıtta siyah $paperDirty / $paperCount", paperDirty <= paperCount / 100)
    }

    @Test
    fun blackAndWhiteDropsLightThinGridLines() {
        val w = 700
        val h = 500
        val px = IntArray(w * h) { rgb(235, 235, 235) }
        // Kareli kâğıt: 25 piksel arayla iki piksellik, kağıdın %85'i koyuluğunda çizgiler.
        for (y in 0 until h) for (x in 0 until w) {
            if (x % 25 < 2 || y % 25 < 2) px[y * w + x] = rgb(200, 200, 200)
        }
        // Koyu bir dolma kalem çizgisi; kareli çizgiler onun kısa bir süsü olarak kalabilir.
        for (y in 100 until 400) for (x in 300 until 306) px[y * w + x] = rgb(60, 60, 60)
        val out = Filters.apply(ScanFilter.BLACK_WHITE, px, w, h)
        var strokeHits = 0
        var gridDirty = 0
        var gridCount = 0
        for (y in 0 until h) {
            for (x in 0 until w) {
                val isBlack = out[y * w + x] == black
                if (y in 100 until 400 && x in 300 until 306 && isBlack) strokeHits++
                if (x !in 285..320 && (x % 25 < 2 || y % 25 < 2)) {
                    gridCount++
                    if (isBlack) gridDirty++
                }
            }
        }
        assertEquals("kalem çizgisi", 300 * 6, strokeHits)
        assertTrue("kareli çizgide siyah $gridDirty / $gridCount", gridDirty <= gridCount / 50)
    }

    @Test
    fun enhanceStretchesContrast() {
        val px = IntArray(256) { rgb(it / 4 + 100, it / 4 + 100, it / 4 + 100) }
        val out = Filters.apply(ScanFilter.ENHANCE, px, 256, 1)
        val before = (px.maxOf { luma(it) } - px.minOf { luma(it) })
        val after = (out.maxOf { luma(it) } - out.minOf { luma(it) })
        assertTrue("önce $before, sonra $after", after > before * 3)
    }

    @Test
    fun enhanceLeavesFlatImagesAlone() {
        val px = IntArray(64) { rgb(130, 130, 130) }
        val out = Filters.apply(ScanFilter.ENHANCE, px, 8, 8)
        assertTrue(px.contentEquals(out))
    }

    @Test
    fun filterNamesRoundTrip() {
        for (f in ScanFilter.entries) assertEquals(f, ScanFilter.fromName(f.name))
        assertEquals(ScanFilter.ORIGINAL, ScanFilter.fromName("nope"))
        assertEquals(ScanFilter.ORIGINAL, ScanFilter.fromName(null))
    }

    private fun paperWithInk(w: Int, h: Int, paper: IntArray, ink: Int): IntArray {
        val px = IntArray(w * h) { rgb(paper[0], paper[1], paper[2]) }
        for (y in h / 4 until h * 3 / 4) for (x in w / 8 until w / 4) px[y * w + x] = ink
        return px
    }

    private fun channels(c: Int) = intArrayOf(c shr 16 and 0xff, c shr 8 and 0xff, c and 0xff)

    @Test
    fun enhanceWhitensYellowedPaper() {
        val px = paperWithInk(40, 40, intArrayOf(225, 210, 180), rgb(25, 20, 15))
        val out = Filters.apply(ScanFilter.ENHANCE, px, 40, 40)
        val paper = channels(out[0])
        assertTrue("kağıt ${paper.contentToString()}", paper.all { it >= 238 })
        assertTrue("renk dengesi ${paper.contentToString()}", paper.max() - paper.min() <= 12)
        assertTrue("mürekkep ${channels(out[20 * 40 + 7]).contentToString()}", luma(out[20 * 40 + 7]) < 40)
    }

    @Test
    fun lightenWhitensPaperAndKeepsInkReadable() {
        val px = paperWithInk(40, 40, intArrayOf(170, 170, 170), rgb(60, 60, 60))
        val out = Filters.apply(ScanFilter.LIGHTEN, px, 40, 40)
        assertTrue("kağıt ${luma(out[0])}", luma(out[0]) >= 240)
        val ink = luma(out[20 * 40 + 7])
        assertTrue("mürekkep $ink", ink in 20..140)
    }

    @Test
    fun sepiaIsWarmGray() {
        val out = Filters.apply(ScanFilter.SEPIA, IntArray(100) { rgb(128, 128, 128) }, 10, 10)
        val c = channels(out[0])
        assertTrue(c.contentToString(), c[0] > c[1] && c[1] > c[2])
    }
}
