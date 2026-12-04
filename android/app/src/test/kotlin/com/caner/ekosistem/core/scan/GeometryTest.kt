package com.caner.ekosistem.core.scan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class GeometryTest {
    @Test
    fun homographyMapsTheFourCorners() {
        val quad = Quad(Pt(0.1f, 0.05f), Pt(0.95f, 0.12f), Pt(0.9f, 0.97f), Pt(0.05f, 0.9f))
        val square = Quad.FULL.points
        val h = Homography.fromQuads(quad.points, square)
        quad.points.zip(square).forEach { (from, to) ->
            val (x, y) = h.apply(from.x.toDouble(), from.y.toDouble())
            assertEquals(to.x.toDouble(), x, 1e-5)
            assertEquals(to.y.toDouble(), y, 1e-5)
        }
    }

    @Test
    fun identityHomographyKeepsPoints() {
        val h = Homography.fromQuads(Quad.FULL.points, Quad.FULL.points)
        val (x, y) = h.apply(0.3, 0.7)
        assertEquals(0.3, x, 1e-9)
        assertEquals(0.7, y, 1e-9)
    }

    @Test
    fun convexHullDropsInteriorPoints() {
        val corners = listOf(Pt(0f, 0f), Pt(10f, 0f), Pt(10f, 10f), Pt(0f, 10f))
        val inside = listOf(Pt(5f, 5f), Pt(2f, 7f), Pt(8f, 3f), Pt(5f, 1f))
        val hull = convexHull(corners + inside)
        assertEquals(4, hull.size)
        assertEquals(100f, polygonArea(hull), 1e-4f)
    }

    @Test
    fun simplifyRemovesCollinearPoints() {
        val poly = listOf(Pt(0f, 0f), Pt(5f, 0f), Pt(10f, 0f), Pt(10f, 5f), Pt(10f, 10f), Pt(5f, 10f), Pt(0f, 10f), Pt(0f, 5f))
        val simple = simplifyPolygon(poly, 0.5f)
        assertEquals(4, simple.size)
        assertTrue(isConvex(simple))
    }

    @Test
    fun rotatingTwiceIsHalfTurn() {
        val q = Quad(Pt(0.1f, 0.2f), Pt(0.9f, 0.2f), Pt(0.9f, 0.8f), Pt(0.1f, 0.8f))
        val once = q.rotated90()
        // Saat yönünde 90°: eski sol alt köşe yeni sol üst olur.
        assertEquals(0.2f, once.tl.x, 1e-6f)
        assertEquals(0.1f, once.tl.y, 1e-6f)
        assertEquals(0.8f, once.tr.x, 1e-6f)
        assertEquals(0.1f, once.tr.y, 1e-6f)
        val twice = once.rotated90()
        Quad.fromPoints(q.points.map { Pt(1f - it.x, 1f - it.y) })!!.points.zip(twice.points).forEach { (a, b) ->
            assertEquals(a.x, b.x, 1e-6f)
            assertEquals(a.y, b.y, 1e-6f)
        }
    }

    @Test
    fun cornersAreOrderedTopLeftFirst() {
        val q = Quad.fromPoints(listOf(Pt(0.9f, 0.8f), Pt(0.1f, 0.2f), Pt(0.9f, 0.2f), Pt(0.1f, 0.8f)))!!
        assertEquals(Pt(0.1f, 0.2f), q.tl)
        assertEquals(Pt(0.9f, 0.2f), q.tr)
        assertEquals(Pt(0.9f, 0.8f), q.br)
        assertEquals(Pt(0.1f, 0.8f), q.bl)
        assertFalse(Quad.fromPoints(listOf(Pt(0f, 0f))) != null)
        assertNull(Quad.fromArray(floatArrayOf(1f, 2f)))
    }

    @Test
    fun viewMappingFollowsRotation() {
        val q = Quad(Pt(0f, 0f), Pt(1f, 0f), Pt(1f, 1f), Pt(0f, 1f))
        // Görüntü ve görünüm aynı oranlı, dönüş yok: köşeler görünümün köşelerine gider.
        val straight = mapQuadToView(q, 640, 480, 0, 640f, 480f)
        assertEquals(0f, straight.tl.x, 1e-3f)
        assertEquals(640f, straight.br.x, 1e-3f)
        // 90° döndürülmüş kare: arabelleğin sol üstü dik görüntünün sağ üstüne, sol altı sol üstüne gider.
        val rotated = mapQuadToView(q, 640, 480, 90, 480f, 640f)
        assertEquals(480f, rotated.tl.x, 1e-3f)
        assertEquals(0f, rotated.tl.y, 1e-3f)
        assertEquals(0f, rotated.bl.x, 1e-3f)
        assertEquals(0f, rotated.bl.y, 1e-3f)
        assertEquals(0f, rotated.br.x, 1e-3f)
        assertEquals(640f, rotated.br.y, 1e-3f)
        // FILL_CENTER: görünüm kare olduğunda 4:3'lük görüntü yüksekliğe sığdırılır, yanlardan taşar.
        val wide = mapQuadToView(q, 640, 480, 0, 640f, 640f)
        assertEquals(-106.67f, wide.tl.x, 0.05f)
        assertEquals(0f, wide.tl.y, 1e-3f)
        assertEquals(640f, wide.tl.y + 480 * (640f / 480f), 0.05f)
    }

    @Test
    fun moveCornerRejectsCrossingCorners() {
        val q = Quad(Pt(0.1f, 0.1f), Pt(0.9f, 0.1f), Pt(0.9f, 0.9f), Pt(0.1f, 0.9f))
        // Sol üst köşe sağ üst köşeyi geçerse dörtgen iç bükey olur: taşma reddedilir.
        assertEquals(q, moveCorner(q, 0, 0.95f, 0.5f))
        // Çok yakin köşeler (kısa kenar) da reddedilir.
        assertEquals(q, moveCorner(q, 0, 0.88f, 0.1f))
        assertEquals(Pt(0.2f, 0.2f), moveCorner(q, 0, 0.2f, 0.2f).tl)
        // Görüntü dışına taşan köşe kenara kırpılır.
        assertEquals(1f, moveCorner(q, 2, 1.5f, 0.5f).br.x)
    }
}
