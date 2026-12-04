package com.caner.ekosistem.core.scan

import kotlin.math.abs
import kotlin.math.hypot

/** Bir nokta; koordinatlar 0–1 arası (görüntünün sol üst köşesi 0,0, y aşağı doğru). */
data class Pt(val x: Float, val y: Float)

/**
 * Kağıdın dört köşesi: sol üst, sağ üst, sağ alt, sol alt sırasıyla. Koordinatlar görüntüye göre
 * normalleştirilmiştir (0–1). Saklama için [toArray] / [fromArray] kullanılır.
 */
data class Quad(val tl: Pt, val tr: Pt, val br: Pt, val bl: Pt) {
    val points: List<Pt> get() = listOf(tl, tr, br, bl)

    fun toArray(): FloatArray = floatArrayOf(tl.x, tl.y, tr.x, tr.y, br.x, br.y, bl.x, bl.y)

    /** Saat yönünde 90° döndürülmüş görüntüde aynı köşeler. */
    fun rotated90(): Quad {
        fun r(p: Pt) = Pt(1f - p.y, p.x)
        return Quad(r(bl), r(tl), r(tr), r(br))
    }

    /** Alan (normalleştirilmiş birim karenin kesri). */
    fun area(): Float = polygonArea(points)

    companion object {
        val FULL: Quad = Quad(Pt(0f, 0f), Pt(1f, 0f), Pt(1f, 1f), Pt(0f, 1f))

        fun fromArray(a: FloatArray): Quad? {
            if (a.size != 8) return null
            return Quad(Pt(a[0], a[1]), Pt(a[2], a[3]), Pt(a[4], a[5]), Pt(a[6], a[7]))
        }

        /** Dört köşeyi konumlarına göre sıralar: sol üst, sağ üst, sağ alt, sol alt. */
        fun fromPoints(points: List<Pt>): Quad? {
            if (points.size != 4) return null
            val tl = points.minBy { it.x + it.y }
            val br = points.maxBy { it.x + it.y }
            val tr = points.maxBy { it.x - it.y }
            val bl = points.minBy { it.x - it.y }
            return Quad(tl, tr, br, bl)
        }
    }
}

/** Köşe taşınırken kabul edilen en kısa kenar (normalleştirilmiş); daha kısası dörtgeni kullanılmaz yapar. */
private const val MIN_CORNER_SIDE = 0.04f

/**
 * Dörtgenin `index` köşesini (0 sol üst, 1 sağ üst, 2 sağ alt, 3 sol alt) görüntü içinde verilen
 * noktaya taşır. Taşıma dörtgeni iç bükey ya da çok daraltıyorsa (köşe karşıya geçer) dörtgen değişmez;
 * kırpma böylece her zaman düzgün bir sayfa üretir.
 */
fun moveCorner(quad: Quad, index: Int, x: Float, y: Float): Quad {
    val p = Pt(x.coerceIn(0f, 1f), y.coerceIn(0f, 1f))
    val moved = when (index) {
        0 -> quad.copy(tl = p)
        1 -> quad.copy(tr = p)
        2 -> quad.copy(br = p)
        else -> quad.copy(bl = p)
    }
    val points = moved.points
    if (!isConvex(points)) return quad
    for (i in 0 until 4) {
        val a = points[i]
        val b = points[(i + 1) % 4]
        if (hypot(b.x - a.x, b.y - a.y) < MIN_CORNER_SIDE) return quad
    }
    return moved
}

/** Shoelace formülüyle çokgenin alanı (işaretsiz). */
fun polygonArea(points: List<Pt>): Float {
    var s = 0f
    for (i in points.indices) {
        val a = points[i]
        val b = points[(i + 1) % points.size]
        s += a.x * b.y - b.x * a.y
    }
    return abs(s) / 2f
}

fun perimeter(points: List<Pt>): Float {
    var s = 0f
    for (i in points.indices) {
        val a = points[i]
        val b = points[(i + 1) % points.size]
        s += hypot(b.x - a.x, b.y - a.y)
    }
    return s
}

/** Çokgen dış bükey mi? (Köşeler sıralı verilir.) */
fun isConvex(points: List<Pt>): Boolean {
    var sign = 0
    for (i in points.indices) {
        val a = points[i]
        val b = points[(i + 1) % points.size]
        val c = points[(i + 2) % points.size]
        val cross = (b.x - a.x) * (c.y - b.y) - (b.y - a.y) * (c.x - b.x)
        if (abs(cross) > 1e-6f) {
            val s = if (cross > 0) 1 else -1
            if (sign == 0) sign = s else if (sign != s) return false
        }
    }
    return true
}

/** Andrew'in monoton zinciri ile dış bükey örtü; köşeler saat yönünün tersine, son nokta yinelenmez. */
fun convexHull(points: List<Pt>): List<Pt> {
    if (points.size <= 3) return points.distinct()
    val sorted = points.sortedWith(compareBy<Pt> { it.x }.thenBy { it.y })
    val lower = ArrayList<Pt>()
    for (p in sorted) {
        while (lower.size >= 2 && cross(lower[lower.size - 2], lower[lower.size - 1], p) <= 0) lower.removeAt(lower.size - 1)
        lower.add(p)
    }
    val upper = ArrayList<Pt>()
    for (p in sorted.asReversed()) {
        while (upper.size >= 2 && cross(upper[upper.size - 2], upper[upper.size - 1], p) <= 0) upper.removeAt(upper.size - 1)
        upper.add(p)
    }
    lower.removeAt(lower.size - 1)
    upper.removeAt(upper.size - 1)
    return lower + upper
}

private fun cross(o: Pt, a: Pt, b: Pt): Float = (a.x - o.x) * (b.y - o.y) - (a.y - o.y) * (b.x - o.x)

/**
 * Douglas–Peucker ile kapalı çokgeni sadeleştirir. İlk ve son nokta aynı olmalı; sonuçta son nokta
 * yinelenmez.
 */
fun simplifyPolygon(points: List<Pt>, epsilon: Float): List<Pt> {
    if (points.size <= 4) return points
    val closed = points + points.first()
    val keep = BooleanArray(closed.size)
    keep[0] = true
    keep[closed.size - 1] = true
    val stack = ArrayDeque<Pair<Int, Int>>()
    stack.addLast(0 to closed.size - 1)
    while (stack.isNotEmpty()) {
        val (s, e) = stack.removeLast()
        if (e <= s + 1) continue
        var maxD = 0f
        var idx = -1
        for (i in s + 1 until e) {
            val d = distanceToSegment(closed[i], closed[s], closed[e])
            if (d > maxD) {
                maxD = d
                idx = i
            }
        }
        if (idx >= 0 && maxD > epsilon) {
            keep[idx] = true
            stack.addLast(s to idx)
            stack.addLast(idx to e)
        }
    }
    val out = closed.filterIndexed { i, _ -> keep[i] }
    return out.dropLast(1)
}

private fun distanceToSegment(p: Pt, a: Pt, b: Pt): Float {
    val dx = b.x - a.x
    val dy = b.y - a.y
    val len2 = dx * dx + dy * dy
    val t = if (len2 == 0f) 0f else (((p.x - a.x) * dx + (p.y - a.y) * dy) / len2).coerceIn(0f, 1f)
    return hypot(p.x - (a.x + t * dx), p.y - (a.y + t * dy))
}

/** 3×3 homografi (satır öncelikli, h22 = 1). */
class Homography(internal val m: DoubleArray) {
    fun apply(x: Double, y: Double): Pair<Double, Double> {
        val w = m[6] * x + m[7] * y + m[8]
        return (m[0] * x + m[1] * y + m[2]) / w to (m[3] * x + m[4] * y + m[5]) / w
    }

    companion object {
        /** `from` içindeki dört noktayı `to` içindeki noktalara götüren homografi. */
        fun fromQuads(from: List<Pt>, to: List<Pt>): Homography {
            require(from.size == 4 && to.size == 4) { "four point pairs required" }
            val a = Array(8) { DoubleArray(9) }
            for (i in 0 until 4) {
                val (x, y) = from[i].x.toDouble() to from[i].y.toDouble()
                val (u, v) = to[i].x.toDouble() to to[i].y.toDouble()
                a[i * 2] = doubleArrayOf(x, y, 1.0, 0.0, 0.0, 0.0, -u * x, -u * y, u)
                a[i * 2 + 1] = doubleArrayOf(0.0, 0.0, 0.0, x, y, 1.0, -v * x, -v * y, v)
            }
            return Homography(solveLinear(a))
        }

        /** Gauss eliminasyonu (kısmi pivotlu); 8×8 artırılmış katsayı matrisini çözer. */
        private fun solveLinear(a: Array<DoubleArray>): DoubleArray {
            val n = a.size
            for (col in 0 until n) {
                var pivot = col
                for (r in col + 1 until n) if (abs(a[r][col]) > abs(a[pivot][col])) pivot = r
                if (abs(a[pivot][col]) < 1e-12) throw IllegalArgumentException("degenerate homography")
                val tmp = a[col]
                a[col] = a[pivot]
                a[pivot] = tmp
                for (r in 0 until n) {
                    if (r == col) continue
                    val f = a[r][col] / a[col][col]
                    if (f == 0.0) continue
                    for (c in col..n) a[r][c] -= f * a[col][c]
                }
            }
            return DoubleArray(n + 1) { i -> if (i == n) 1.0 else a[i][n] / a[i][i] }
        }
    }
}

/**
 * Analiz karesindeki (döndürülmemiş arabellek) normalleştirilmiş köşeleri, aynı karenin saat yönünde
 * `rotationDegrees` döndürülmüş hâlinin FILL_CENTER ile çizildiği görünime çevirir (piksel).
 */
fun mapQuadToView(
    quad: Quad,
    imageWidth: Int,
    imageHeight: Int,
    rotationDegrees: Int,
    viewWidth: Float,
    viewHeight: Float,
): Quad {
    fun rotate(p: Pt): Pt = when (((rotationDegrees % 360) + 360) % 360) {
        90 -> Pt(1f - p.y, p.x)
        180 -> Pt(1f - p.x, 1f - p.y)
        270 -> Pt(p.y, 1f - p.x)
        else -> p
    }
    val uprightW = if (rotationDegrees % 180 == 0) imageWidth else imageHeight
    val uprightH = if (rotationDegrees % 180 == 0) imageHeight else imageWidth
    val scale = maxOf(viewWidth / uprightW, viewHeight / uprightH)
    val ox = (viewWidth - uprightW * scale) / 2f
    val oy = (viewHeight - uprightH * scale) / 2f
    fun toView(p: Pt): Pt {
        val r = rotate(p)
        return Pt(ox + r.x * uprightW * scale, oy + r.y * uprightH * scale)
    }
    val r = Quad(toView(quad.tl), toView(quad.tr), toView(quad.br), toView(quad.bl))
    return r
}
