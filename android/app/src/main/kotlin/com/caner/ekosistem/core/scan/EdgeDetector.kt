package com.caner.ekosistem.core.scan

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Kağıt kenarlarının bulunduğu yer. Girdi, küçültülmüş (uzun kenarı yaklaşık 480 piksel) bir ARGB
 * görüntüdür; çıktı, görüntüye göre normalleştirilmiş dört köşedir. Kağıt bulunamazsa null döner; bu
 * durumda çağıran taraf tam çerçeveyi kullanır ve kullanıcı köşeleri elle ayarlar.
 *
 * İki parlaklık haritası çıkarılır: hafifçe bulanıklaştırılmış görüntü ve onun "kapatılmış" hâli
 * (ince koyu çizgiler silinir). Kapatma, yazı ve kare çizgilerinin kenarlarını yok eder; geriye nesne
 * sınırları kalır. Böylece kağıda yakın parlaklıkta bir zeminde kalan zayıf kağıt kenarı, en güçlü
 * kenarlar arasına girebilir. İnce bir gölge çizgisi ise (kapatmada kaybolan) ilk haritada kalır.
 *
 * Adaylar üç yerden gelir:
 * 1. Kenar öbekleri: En güçlü kenarlar → genişletme → bağlantılı bölgeler; büyük bölgelerin dış bükey
 *    örtükleri (harfler gibi küçük öbekler elenir).
 * 2. Parlak bölgeler: Kağıt çevresinden parlak olduğu için, Otsu eşiğinin (ve daha yüksek bir
 *    eşiğin) üstündeki en büyük parlak bölgelerin örtükleri.
 * 3. Düz çizgiler (Hough): İki haritada da en güçlü kenarların oluşturduğu uzun düz çizgiler;
 *    dördünün kesişimleri. Kağıt kenarı başka kenarlarla birleştiğinde örtü bozuk olur ama çizgiler
 *    doğru kalır.
 *
 * En umut verici birkaç adayın kenarları, en güçlü kenara ve parlaklık basamağına (içeri daha parlak)
 * oturacak biçimde dik yönünde kaydırılır (kenar yakalama); bitişik kenarları zayıf kalan köşeler
 * yakınında daha iyi bir yere aranır (köşe kurtarma). Her aday kenarları boyunca gerçek kenar
 * gücü ve parlaklık basamağı ile ölçülür; kenarlarının çoğu çizgi izlemeyen aday (ör. görüntünün
 * kendisi) elenir. Kalanlar arasında kenar desteği, iç parlaklığı ve alanı en iyi olan seçilir.
 */
object EdgeDetector {
    /** Kenar sayılacak piksellerin tümünün en çok bu kesri (en güçlü olanlar). */
    private const val EDGE_FRACTION = 0.12f

    /** Daha zayıf kenarlar gürültü sayılır (düz bir zeminde sahte dörtgen çıkmasın). */
    private const val MIN_EDGE_STRENGTH = 30f

    /** Kenar bölgesi olarak incelenecek en küçük öbek (görüntünün kesri). */
    private const val MIN_REGION_FRACTION = 0.02f

    /** Parlak bölge (kağıt adayı) için en küçük alan (görüntünün kesri). */
    private const val MIN_BRIGHT_FRACTION = 0.05f

    /** Dörtgenin en küçük alanı ve en kısa kenarı (normalleştirilmiş); ince çizgiler elenir. */
    private const val MIN_QUAD_AREA = 0.08f
    private const val MIN_SIDE = 0.10f

    /** Bir adayın kenarları boyunca en az bu kesrimde gerçek kenara, bu kesrimde parlaklık basamağına rastlanmalı. */
    private const val MIN_SUPPORT = 0.5f
    private const val MIN_STEP_SUPPORT = 0.3f

    /** Parlaklık basamağı sayılacak en küçük luma farkı. */
    private const val STEP_LUMA = 8f

    /** Kenar yakalamada bir kenarın en fazla kaydırılması (kısa kenarın kesri). */
    private const val SNAP_RADIUS = 0.05f

    /** Kapatma yarıçapı (piksel): bundan dar koyu çizgiler (yazı, kare) silinir. */
    private const val CLOSING_RADIUS = 3

    private const val MAX_REGIONS = 12

    /** Hough dönüşümünde en çok incelenecek kenar pikseli ve her haritadan tutulan çizgi sayısı. */
    private const val HOUGH_PIXELS = 12000
    private const val HOUGH_LINES = 16

    /** Kenar yakalamaya gönderilecek aday sayısı. */
    private const val MAX_SNAPPED = 8

    fun detect(argb: IntArray, width: Int, height: Int): Quad? = detect(argb, width, height, null)

    /** `trace` verilirse adayların ölçüleri buraya yazılır (test ve hata ayıklama için). */
    fun detect(argb: IntArray, width: Int, height: Int, trace: ((String) -> Unit)?): Quad? {
        if (width < 16 || height < 16) return null
        val n = width * height
        val lum = FloatArray(n) { luma(argb[it]) }
        val blurred = boxBlur(lum, width, height, 2)
        val flat = minFilter(maxFilter(blurred, width, height, CLOSING_RADIUS), width, height, CLOSING_RADIUS)

        val fineMag = sobel(blurred, width, height)
        val flatMag = sobel(flat, width, height)
        val fineThreshold = edgeThreshold(fineMag)
        val flatThreshold = edgeThreshold(flatMag)
        // Göreli kenar gücü: iki haritanın da kendi eşiğine göre en güçlüsü (1 = eşik).
        val rel = FloatArray(n) { max(fineMag[it] / fineThreshold, flatMag[it] / flatThreshold) }
        trace?.invoke("thresholds fine=$fineThreshold flat=$flatThreshold")

        val candidates = ArrayList<Quad>()
        val maps = listOf(fineMag to fineThreshold, flatMag to flatThreshold)
        for ((mag, threshold) in maps) {
            val edges = BooleanArray(n) { mag[it] > threshold }
            dilate(edges, width, height, 1)
            val regions = label(edges, width, height, IntArray(n))
                .filter { it.size >= MIN_REGION_FRACTION * n }
                .sortedByDescending { it.size }
                .take(MAX_REGIONS)
            for (pixels in regions) {
                quadsFromHull(convexHull(samplePoints(pixels, width)), width, height, candidates)
            }
        }
        val fromEdges = candidates.size
        brightQuads(blurred, width, height, candidates, thresholds = 1, close = true)
        brightQuads(flat, width, height, candidates, thresholds = 2, close = false)
        val fromBright = candidates.size
        val lines = ArrayList<Line>()
        for ((mag, threshold) in maps) {
            for (line in houghLines(mag, width, height, threshold)) {
                if (lines.none { it.sameAs(line) }) lines.add(line)
            }
        }
        trace?.invoke(
            "candidates edges=$fromEdges bright=${fromBright - fromEdges} houghLines=${lines.size}: " +
                lines.joinToString(" | ") { it.describe() },
        )
        houghQuads(lines, width, height, candidates)
        trace?.invoke("hough quads=${candidates.size - fromBright}")

        // Aynı dörtgenin küçük varyantları (örtü, farklı eşik, Hough) tek aday sayılır.
        val unique = HashMap<String, Measured>()
        for (candidate in candidates) {
            if (candidate.area() < MIN_QUAD_AREA * 0.6f || minSide(candidate) < MIN_SIDE * 0.7f) continue
            val m = measure(candidate, rel, blurred, flat, width, height)
            val key = candidate.points.joinToString(";") { "${(it.x * 50).toInt()},${(it.y * 50).toInt()}" }
            val existing = unique[key]
            if (existing == null || m.score > existing.score) unique[key] = m
        }
        val ranked = unique.values.sortedByDescending { it.score }
        trace?.invoke("unique=${unique.size} top: " + ranked.take(6).joinToString(" | ") { it.describe() })

        var best: Measured? = null
        for (m in ranked.take(MAX_SNAPPED)) {
            val quad = rescueCorners(snap(m.quad, rel, blurred, width, height), rel, blurred, width, height)
            val r = measure(quad, rel, blurred, flat, width, height)
            trace?.invoke("cand -> ${r.describe()}")
            if (r.area < MIN_QUAD_AREA || minSide(quad) < MIN_SIDE || r.angles == 0f) continue
            if (r.support < MIN_SUPPORT || r.step < MIN_STEP_SUPPORT) continue
            if (best == null || r.score > best!!.score) best = r
        }
        return best?.quad
    }

    /** Bir adayın kenar, parlaklık basamağı ve iç parlaklık ölçümleri; skor kaydırmadan önce ve sonra aynıdır. */
    private class Measured(
        val quad: Quad,
        val area: Float,
        val angles: Float,
        val support: Float,
        val step: Float,
        val interior: Float,
    ) {
        // Alan karekökle tartılır: küçük ama güçlü bir iç çizgi (tablo) büyük sayfayı geçmesin. Kağıt
        // parlaktır: iç bölgesi karanlık ya da desenli olan dörtgen (en çok 4 kat) geri çekilir.
        val score = support * support * sqrt(area) * angles * (0.4f + 0.6f * step) *
            ((interior - 70f) / 120f).coerceIn(0.3f, 1.2f)

        fun describe(): String =
            "${fmt(quad)} area=${"%.3f".format(area)} ang=${"%.2f".format(angles)} support=${"%.2f".format(support)} " +
                "step=${"%.2f".format(step)} interior=${"%.0f".format(interior)} score=${"%.3f".format(score)}"
    }

    /** `rel`: göreli kenar gücü (1 = eşik); `blurred`: basamak ölçümü; `flat`: iç parlaklık (mürekkepsiz). */
    private fun measure(quad: Quad, rel: FloatArray, blurred: FloatArray, flat: FloatArray, width: Int, height: Int) =
        Measured(
            quad,
            quad.area(),
            angleFactor(quad, width, height),
            sideSupport(quad, rel, width, height),
            stepSupport(quad, blurred, width, height),
            interiorMean(quad, flat, width, height),
        )

    private fun luma(c: Int): Float {
        val r = (c shr 16) and 0xff
        val g = (c shr 8) and 0xff
        val b = c and 0xff
        return (r * 299 + g * 587 + b * 114) / 1000f
    }

    /** Ayrık kutu bulanıklığı (yarıçap `radius`), kenarlarda kenarma. */
    private fun boxBlur(src: FloatArray, width: Int, height: Int, radius: Int): FloatArray {
        val tmp = FloatArray(src.size)
        val out = FloatArray(src.size)
        val win = (2 * radius + 1).toFloat()
        for (y in 0 until height) {
            val row = y * width
            var sum = 0f
            for (x in -radius..radius) sum += src[row + x.coerceIn(0, width - 1)]
            for (x in 0 until width) {
                tmp[row + x] = sum / win
                sum += src[row + (x + radius + 1).coerceIn(0, width - 1)] - src[row + (x - radius).coerceIn(0, width - 1)]
            }
        }
        for (x in 0 until width) {
            var sum = 0f
            for (y in -radius..radius) sum += tmp[y.coerceIn(0, height - 1) * width + x]
            for (y in 0 until height) {
                out[y * width + x] = sum / win
                sum += tmp[(y + radius + 1).coerceIn(0, height - 1) * width + x] -
                    tmp[(y - radius).coerceIn(0, height - 1) * width + x]
            }
        }
        return out
    }

    /** Ayrık (satır, sonra sütun) maksimum filtresi, yarıçap `radius`; kenarlarda kenarma. */
    private fun maxFilter(src: FloatArray, width: Int, height: Int, radius: Int): FloatArray =
        extremumFilter(src, width, height, radius, maximum = true)

    /** Ayrık minimum filtresi (yarıçap `radius`). */
    private fun minFilter(src: FloatArray, width: Int, height: Int, radius: Int): FloatArray =
        extremumFilter(src, width, height, radius, maximum = false)

    private fun extremumFilter(src: FloatArray, width: Int, height: Int, radius: Int, maximum: Boolean): FloatArray {
        val tmp = FloatArray(src.size)
        val out = FloatArray(src.size)
        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width) {
                var e = src[row + (x - radius).coerceIn(0, width - 1)]
                for (dx in -radius + 1..radius) {
                    val v = src[row + (x + dx).coerceIn(0, width - 1)]
                    if (if (maximum) v > e else v < e) e = v
                }
                tmp[row + x] = e
            }
        }
        for (x in 0 until width) {
            for (y in 0 until height) {
                var e = tmp[(y - radius).coerceIn(0, height - 1) * width + x]
                for (dy in -radius + 1..radius) {
                    val v = tmp[(y + dy).coerceIn(0, height - 1) * width + x]
                    if (if (maximum) v > e else v < e) e = v
                }
                out[y * width + x] = e
            }
        }
        return out
    }

    /** Sobel gradyan büyüklüğü (|gx| + |gy|); kenar satır ve sütunlar sıfırdır. */
    private fun sobel(lum: FloatArray, width: Int, height: Int): FloatArray {
        val out = FloatArray(lum.size)
        for (y in 1 until height - 1) {
            val row = y * width
            for (x in 1 until width - 1) {
                val i = row + x
                val a = lum[i - width - 1]
                val b = lum[i - width]
                val c = lum[i - width + 1]
                val d = lum[i - 1]
                val f = lum[i + 1]
                val g = lum[i - 1 + width]
                val h = lum[i + width]
                val k = lum[i + width + 1]
                val gx = (c + 2 * f + k) - (a + 2 * d + g)
                val gy = (g + 2 * h + k) - (a + 2 * b + c)
                out[i] = abs(gx) + abs(gy)
            }
        }
        return out
    }

    /** En güçlü %`EDGE_FRACTION` kenarın alt sınırı; en az `MIN_EDGE_STRENGTH`. */
    private fun edgeThreshold(mag: FloatArray): Float {
        val bins = IntArray(512)
        var max = 1f
        for (m in mag) if (m > max) max = m
        val scale = 511f / max
        for (m in mag) bins[(m * scale).toInt()]++
        val wanted = (EDGE_FRACTION * mag.size).toInt()
        var acc = 0
        var bin = 511
        while (bin > 0 && acc < wanted) {
            acc += bins[bin]
            bin--
        }
        return max(MIN_EDGE_STRENGTH, bin / scale)
    }

    /** Kare çekirdekli genişletme (`radius` piksel): komşularından biri dolu olan piksel dolu olur. */
    private fun dilate(mask: BooleanArray, width: Int, height: Int, radius: Int) {
        val copy = mask.copyOf()
        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width) {
                var hit = false
                for (dy in -radius..radius) {
                    val ny = y + dy
                    if (ny < 0 || ny >= height) continue
                    val nrow = ny * width
                    for (dx in -radius..radius) {
                        val nx = x + dx
                        if (nx < 0 || nx >= width) continue
                        if (copy[nrow + nx]) {
                            hit = true
                            break
                        }
                    }
                    if (hit) break
                }
                mask[row + x] = hit
            }
        }
    }

    /** 8 komşulukla bağlantılı bölgeleri etiketler; her bölgenin piksellerini döndürür. */
    private fun label(edges: BooleanArray, width: Int, height: Int, labels: IntArray): List<IntArray> {
        val regions = ArrayList<IntArray>()
        val stack = IntArray(edges.size)
        var next = 1
        for (start in edges.indices) {
            if (!edges[start] || labels[start] != 0) continue
            val label = next++
            var sp = 0
            stack[sp++] = start
            labels[start] = label
            var members = IntArray(256)
            var count = 0
            while (sp > 0) {
                val p = stack[--sp]
                if (count == members.size) members = members.copyOf(count * 2)
                members[count++] = p
                val x = p % width
                val y = p / width
                for (dy in -1..1) {
                    val ny = y + dy
                    if (ny < 0 || ny >= height) continue
                    for (dx in -1..1) {
                        val nx = x + dx
                        if (nx < 0 || nx >= width) continue
                        val q = ny * width + nx
                        if (edges[q] && labels[q] == 0) {
                            labels[q] = label
                            stack[sp++] = q
                        }
                    }
                }
            }
            regions.add(members.copyOf(count))
        }
        return regions
    }

    /** Örtü için her ikinci piksel yeterlidir. */
    private fun samplePoints(pixels: IntArray, width: Int): List<Pt> {
        val points = ArrayList<Pt>(pixels.size / 2 + 1)
        var i = 0
        while (i < pixels.size) {
            val p = pixels[i]
            points.add(Pt((p % width).toFloat(), (p / width).toFloat()))
            i += 2
        }
        return points
    }

    /**
     * Kağıt genelde çevresinden parlaktır: Otsu eşiğinin (ve `thresholds = 2` için onun beyazla
     * ortasının) üstündeki en büyük parlak bölgelerin örtükleri de aday olur. İkinci eşik, kağıttan
     * az parlak zeminde (masa) kağıdı ayırır. `close = true` iken genişletme, yazı çizgilerinin
     * bölgeyi parçalamasını önler (örtü birkaç piksel büyür; kenar yakalama geri getirir).
     */
    private fun brightQuads(values: FloatArray, width: Int, height: Int, out: MutableList<Quad>, thresholds: Int, close: Boolean) {
        val otsu = otsu(values)
        val levels = if (thresholds == 2) floatArrayOf(otsu, (otsu + 255f) / 2f) else floatArrayOf(otsu)
        for (t in levels) {
            val mask = BooleanArray(values.size) { values[it] > t }
            if (close) dilate(mask, width, height, 2)
            val regions = label(mask, width, height, IntArray(mask.size))
                .filter { it.size >= MIN_BRIGHT_FRACTION * mask.size }
                .sortedByDescending { it.size }
                .take(3)
            for (pixels in regions) {
                quadsFromHull(convexHull(samplePoints(pixels, width)), width, height, out)
            }
        }
    }

    /** İki sınıf arasındaki varyansı en büyüten eşik (histogram 256 kutu). */
    private fun otsu(values: FloatArray): Float {
        val hist = IntArray(256)
        for (v in values) hist[v.toInt().coerceIn(0, 255)]++
        val total = values.size.toFloat()
        var sumAll = 0f
        for (i in 0 until 256) sumAll += i * hist[i]
        var sumB = 0f
        var countB = 0f
        var best = 0f
        var bestT = 128f
        for (i in 0 until 256) {
            countB += hist[i]
            if (countB == 0f) continue
            val countF = total - countB
            if (countF == 0f) break
            sumB += i * hist[i]
            val meanB = sumB / countB
            val meanF = (sumAll - sumB) / countF
            val between = countB * countF * (meanB - meanF) * (meanB - meanF)
            if (between > best) {
                best = between
                bestT = i.toFloat()
            }
        }
        return bestT
    }

    /** Örtüyü giderek büyüyen eşikle sadeleştirir; dört köşeli ve dış bükey olana kadar dener. */
    private fun quadsFromHull(hull: List<Pt>, width: Int, height: Int, out: MutableList<Quad>) {
        if (hull.size < 4) return
        val per = perimeter(hull)
        var epsilon = 0.008f * per
        repeat(7) {
            val simple = simplifyPolygon(hull, epsilon)
            if (simple.size <= 4) {
                if (simple.size == 4) {
                    val normalized = simple.map { Pt(it.x / (width - 1), it.y / (height - 1)) }
                    val quad = Quad.fromPoints(normalized)
                    if (quad != null && isConvex(quad.points)) out.add(quad)
                }
                return
            }
            epsilon *= 1.5f
        }
    }

    /** Düz çizgi: x·cosθ + y·sinθ = ρ (piksel); `votes` Hough birikimindeki oyu sayar. */
    private class Line(val thetaDeg: Int, val cos: Float, val sin: Float, val rho: Float, val votes: Int) {
        /** `other` ile kesişim; aralarındaki açı 30°'den küçükse (neredeyse paralel) null. */
        fun intersect(other: Line): Pt? {
            val det = cos * other.sin - sin * other.cos
            if (abs(det) < 0.5f) return null
            return Pt((rho * other.sin - sin * other.rho) / det, (cos * other.rho - rho * other.cos) / det)
        }

        /** Aynı çizginin komşu kutusu mu (açı 3°, uzaklık 6 piksel içinde). */
        fun sameAs(other: Line): Boolean {
            var d = abs(thetaDeg - other.thetaDeg) % 180
            d = min(d, 180 - d)
            return d <= 3 && abs(rho - other.rho) <= 6f
        }

        fun describe(): String = "θ=$thetaDeg ρ=${"%.0f".format(rho)} v=$votes"
    }

    /**
     * En güçlü kenar piksellerinden Hough dönüşümüyle en uzun düz çizgiler (derece başına bir kutu,
     * piksel başına bir ρ kutusu). Yakın tekrarlar (aynı çizginin komşu kutuları) elenir.
     */
    private fun houghLines(mag: FloatArray, width: Int, height: Int, threshold: Float): List<Line> {
        val pixels = IntArray(mag.size)
        var count = 0
        for (i in mag.indices) if (mag[i] > threshold) pixels[count++] = i
        if (count == 0) return emptyList()
        val stride = max(1, count / HOUGH_PIXELS)
        val cosines = FloatArray(180) { cos(PI * it / 180.0).toFloat() }
        val sines = FloatArray(180) { sin(PI * it / 180.0).toFloat() }
        val rMax = hypot(width.toDouble(), height.toDouble()).toInt() + 1
        val rhoCount = 2 * rMax + 1
        val acc = IntArray(180 * rhoCount)
        for (k in 0 until count step stride) {
            val i = pixels[k]
            val x = i % width
            val y = i / width
            for (t in 0 until 180) {
                acc[t * rhoCount + (x * cosines[t] + y * sines[t]).roundToInt() + rMax]++
            }
        }
        var maxVotes = 0
        for (v in acc) if (v > maxVotes) maxVotes = v
        val minVotes = max(8, (maxVotes * 0.3f).toInt())

        // Yerel maksimumlar (θ±2, ρ±2): ilk geçişte eşiğin üstünü topla, ikincide komşularla karşılaştır.
        data class Peak(val votes: Int, val theta: Int, val rho: Int)
        val rough = ArrayList<Peak>()
        for (t in 0 until 180) {
            for (r in 0 until rhoCount) {
                val v = acc[t * rhoCount + r]
                if (v >= minVotes) rough.add(Peak(v, t, r))
            }
        }
        val peaks = rough.filter { p ->
            for (dt in -2..2) {
                val tt = ((p.theta + dt) % 180 + 180) % 180
                for (dr in -2..2) {
                    if (dt == 0 && dr == 0) continue
                    val rr = p.rho + dr
                    if (rr !in 0 until rhoCount) continue
                    val u = acc[tt * rhoCount + rr]
                    // Eşitlikte tek bir kazanan kalsın.
                    if (u > p.votes || (u == p.votes && (tt < p.theta || (tt == p.theta && rr < p.rho)))) return@filter false
                }
            }
            true
        }

        val kept = ArrayList<Line>()
        for (p in peaks.sortedByDescending { it.votes }) {
            val duplicate = kept.any { it.sameAs(Line(p.theta, 0f, 0f, (p.rho - rMax).toFloat(), 0)) }
            if (!duplicate) kept.add(Line(p.theta, cosines[p.theta], sines[p.theta], (p.rho - rMax).toFloat(), p.votes))
            if (kept.size == HOUGH_LINES) break
        }
        return kept
    }

    /** Dört çizginin karşılıklı olmayan (dikine kesişen) dört köşesinden dörtgenler. */
    private fun houghQuads(lines: List<Line>, width: Int, height: Int, out: MutableList<Quad>) {
        if (lines.size < 4) return
        val marginX = width * 0.25f
        val marginY = height * 0.25f
        val n = lines.size
        for (a in 0 until n - 3) for (b in a + 1 until n - 2) for (c in b + 1 until n - 1) for (d in c + 1 until n) {
            val group = arrayOf(lines[a], lines[b], lines[c], lines[d])
            val points = ArrayList<Pt>(4)
            var valid = true
            for (i in 0 until 4) {
                for (j in i + 1 until 4) {
                    // Karşılıklı kenarlar neredeyse paraleldir ve köşe yapmaz; dikine kesişenler yapar.
                    val p = group[i].intersect(group[j]) ?: continue
                    if (p.x < -marginX || p.x > width - 1 + marginX || p.y < -marginY || p.y > height - 1 + marginY) {
                        valid = false
                        break
                    }
                    points.add(p)
                }
                if (!valid) break
            }
            if (!valid || points.size != 4) continue
            val cx = points.map { it.x }.average()
            val cy = points.map { it.y }.average()
            points.sortBy { atan2(it.y - cy, it.x - cx) }
            // Sıra sol üst köşeden başlar (düzenleme ekranı bu sırayı bekler).
            val start = points.indices.minBy { points[it].x + points[it].y }
            val ordered = (0 until 4).map { points[(start + it) % 4] }
            val normalized = ordered.map { Pt((it.x / (width - 1)).coerceIn(0f, 1f), (it.y / (height - 1)).coerceIn(0f, 1f)) }
            val quad = Quad(normalized[0], normalized[1], normalized[2], normalized[3])
            if (isConvex(quad.points)) out.add(quad)
        }
    }

    private fun minSide(quad: Quad): Float {
        val p = quad.points
        var m = Float.MAX_VALUE
        for (i in 0 until 4) {
            val a = p[i]
            val b = p[(i + 1) % 4]
            m = min(m, hypot(b.x - a.x, b.y - a.y))
        }
        return m
    }

    /** Belirli bir kenar (piksel): örnek noktalar ve kenara dik birim vektör. */
    private class Side(val ax: Float, val ay: Float, val bx: Float, val by: Float) {
        val len = max(1f, hypot(bx - ax, by - ay))
        val nx = -(by - ay) / len
        val ny = (bx - ax) / len
        val steps = max(4, (len / 1.5f).toInt())

        fun x(f: Float) = ax + (bx - ax) * f

        fun y(f: Float) = ay + (by - ay) * f
    }

    private fun sides(quad: Quad, width: Int, height: Int): Array<Side> {
        val p = quad.points.map { Pt(it.x * (width - 1), it.y * (height - 1)) }
        return Array(4) { i -> val a = p[i]; val b = p[(i + 1) % 4]; Side(a.x, a.y, b.x, b.y) }
    }

    private fun pixel(values: FloatArray, width: Int, height: Int, x: Float, y: Float): Float {
        val px = x.toInt().coerceIn(0, width - 1)
        val py = y.toInt().coerceIn(0, height - 1)
        return values[py * width + px]
    }

    /** Noktada, dik yönde ±2 piksel içindeki en büyük kenar gücü (görüntünün kenarında 0). */
    private fun edgeAt(rel: FloatArray, width: Int, height: Int, x: Float, y: Float, nx: Float, ny: Float): Float {
        var best = 0f
        for (o in -2..2) {
            val px = (x + nx * o).toInt()
            val py = (y + ny * o).toInt()
            // Sobel'in sıfır olan kenar satır/sütunları zayıf sahte kenar sayılmasın.
            if (px < 1 || py < 1 || px >= width - 1 || py >= height - 1) continue
            val m = rel[py * width + px]
            if (m > best) best = m
        }
        return best
    }

    /** `inx`/`iny` dörtgenin içine bakar: içerideki (4 piksel) ile dışarıdaki (−4 piksel) parlaklık farkı. */
    private fun stepAt(blurred: FloatArray, width: Int, height: Int, x: Float, y: Float, inx: Float, iny: Float): Float =
        pixel(blurred, width, height, x + inx * 4f, y + iny * 4f) -
            pixel(blurred, width, height, x - inx * 4f, y - iny * 4f)

    /** Kenara dik vektörün dörtgenin içine bakan işareti (merkez yoluyla). */
    private fun insideSign(side: Side, cx: Float, cy: Float): Float =
        if ((cx - side.x(0.5f)) * side.nx + (cy - side.y(0.5f)) * side.ny >= 0f) 1f else -1f

    /**
     * Dört kenarı sırayla, dik yönlerinde en iyi oturan yere kaydırır: her örnek noktada kenar
     * gücü ve parlaklık basamağı (içeri daha parlak) aranır; en çok ikisine de uyan konum seçilir.
     * İki tur atılır; komşu kenarların paylaştığı köşeler, iki kaydırmanın ortalamasıyla oynar.
     */
    private fun snap(quad: Quad, rel: FloatArray, blurred: FloatArray, width: Int, height: Int): Quad {
        val need = 0.6f
        val radius = (SNAP_RADIUS * min(width, height)).toInt().coerceAtLeast(3)
        val p = quad.points.map { Pt(it.x * (width - 1), it.y * (height - 1)) }.toTypedArray()
        repeat(2) {
            val cx = (p[0].x + p[1].x + p[2].x + p[3].x) / 4f
            val cy = (p[0].y + p[1].y + p[2].y + p[3].y) / 4f
            val shifts = Array(4) { FloatArray(2) }
            val counts = IntArray(4)
            for (i in 0 until 4) {
                val side = Side(p[i].x, p[i].y, p[(i + 1) % 4].x, p[(i + 1) % 4].y)
                val sign = insideSign(side, cx, cy)
                var bestScore = -1f
                var bestOffset = 0
                for (offset in -radius..radius) {
                    var good = 0f
                    for (s in 0..side.steps) {
                        val f = s / side.steps.toFloat()
                        val x = side.x(f) + side.nx * offset
                        val y = side.y(f) + side.ny * offset
                        if (edgeAt(rel, width, height, x, y, side.nx, side.ny) >= need) good += 0.5f
                        if (stepAt(blurred, width, height, x, y, side.nx * sign, side.ny * sign) > STEP_LUMA) good += 0.5f
                    }
                    val score = good / (side.steps + 1) - abs(offset) * 0.002f
                    if (score > bestScore) {
                        bestScore = score
                        bestOffset = offset
                    }
                }
                if (bestOffset != 0) {
                    for (corner in intArrayOf(i, (i + 1) % 4)) {
                        shifts[corner][0] += side.nx * bestOffset
                        shifts[corner][1] += side.ny * bestOffset
                        counts[corner]++
                    }
                }
            }
            for (i in 0 until 4) {
                if (counts[i] == 0) continue
                p[i] = Pt(p[i].x + shifts[i][0] / counts[i], p[i].y + shifts[i][1] / counts[i])
            }
        }
        val normalized = p.map { Pt((it.x / (width - 1)).coerceIn(0f, 1f), (it.y / (height - 1)).coerceIn(0f, 1f)) }
        return Quad.fromPoints(normalized) ?: quad
    }

    /** Örnek noktada kenar (0.5) ve içe doğru parlaklık basamağı (0.5) puanı; `sign` iç tarafı gösterir. */
    private fun sampleScore(
        rel: FloatArray,
        blurred: FloatArray,
        width: Int,
        height: Int,
        x: Float,
        y: Float,
        nx: Float,
        ny: Float,
        sign: Float,
    ): Float {
        var good = 0f
        if (edgeAt(rel, width, height, x, y, nx, ny) >= 0.6f) good += 0.5f
        if (stepAt(blurred, width, height, x, y, nx * sign, ny * sign) > STEP_LUMA) good += 0.5f
        return good
    }

    /** Köşenin, `a` ve `b` komşu köşelerine giden iki kenarı boyunca kenar/basamak puanının ortalaması. */
    private fun cornerScore(c: Pt, a: Pt, b: Pt, cx: Float, cy: Float, rel: FloatArray, blurred: FloatArray, width: Int, height: Int): Float {
        var sum = 0f
        for (other in listOf(a, b)) {
            val side = Side(c.x, c.y, other.x, other.y)
            val sign = insideSign(side, cx, cy)
            val steps = 40
            var s = 0f
            for (k in 1..steps) {
                val f = k / steps.toFloat()
                s += sampleScore(rel, blurred, width, height, side.x(f), side.y(f), side.nx, side.ny, sign)
            }
            sum += s / steps
        }
        return sum / 2f
    }

    /**
     * Kenar yakalaması yalnız kenarları kaydırır; bir köşesi yanlış yerde olan dörtgeni düzeltemez
     * (ör. kağıdın kenarı yerine görüntünün köşesine taşmış köşe: örtü, kağıda bitişik parlak bir
     * zemini de içine aldığında olur). Bitişik kenarları zayıf kalan her köşe, görüntünün dörtte biri
     * içinde, o iki kenarın en çok kenar ve parlaklık basamağı izlediği yere taşınır; dörtgen bozulursa
     * (iç bükey, çok yamuk) köşe olduğu yerde kalır.
     */
    private fun rescueCorners(quad: Quad, rel: FloatArray, blurred: FloatArray, width: Int, height: Int): Quad {
        val p = quad.points.map { Pt(it.x * (width - 1), it.y * (height - 1)) }.toTypedArray()
        val reach = max(width, height) * 0.25f
        val steps = 12
        val cx = (p[0].x + p[1].x + p[2].x + p[3].x) / 4f
        val cy = (p[0].y + p[1].y + p[2].y + p[3].y) / 4f
        for (i in 0 until 4) {
            val a = p[(i + 3) % 4]
            val b = p[(i + 1) % 4]
            val current = cornerScore(p[i], a, b, cx, cy, rel, blurred, width, height)
            if (current >= 0.5f) continue
            var bestScore = current
            var best = p[i]
            for (gy in -steps..steps) {
                for (gx in -steps..steps) {
                    // Görüntünün kenarı aday olmaz: yanlış köşe çoğunlukla oraya kaçar (örtü, bitişik
                    // parlak zemini içine alır ve köşe görüntünün köşesinde kalır).
                    val c = Pt(p[i].x + gx * reach / steps, p[i].y + gy * reach / steps)
                    if (c.x < 3f || c.y < 3f || c.x > width - 4f || c.y > height - 4f) continue
                    val score = cornerScore(c, a, b, cx, cy, rel, blurred, width, height)
                    if (score > bestScore) {
                        bestScore = score
                        best = c
                    }
                }
            }
            if (bestScore <= current + 0.15f) continue
            val moved = Quad.fromPoints(listOf(best, a, b, p[(i + 2) % 4])) ?: continue
            val candidate = Quad(
                Pt(moved.tl.x / (width - 1), moved.tl.y / (height - 1)),
                Pt(moved.tr.x / (width - 1), moved.tr.y / (height - 1)),
                Pt(moved.br.x / (width - 1), moved.br.y / (height - 1)),
                Pt(moved.bl.x / (width - 1), moved.bl.y / (height - 1)),
            )
            val pixelPoints = candidate.points.map { Pt(it.x * (width - 1), it.y * (height - 1)) }
            if (!isConvex(pixelPoints) || angleFactor(candidate, width, height) < 0.5f) continue
            p[i] = best
        }
        val normalized = p.map { Pt((it.x / (width - 1)).coerceIn(0f, 1f), (it.y / (height - 1)).coerceIn(0f, 1f)) }
        return Quad(normalized[0], normalized[1], normalized[2], normalized[3])
    }

    /**
     * Dört kenar boyunca örnek noktalarda kenara dik yönde ±2 piksel içinde en büyük kenar gücü
     * aranır; eşik üstünde olan örneklerin oranı. Görüntünün kenarına yaslanmış sahte dörtgenler
     * (kenarları çizgi izlemez) düşük skor alır.
     */
    private fun sideSupport(quad: Quad, rel: FloatArray, width: Int, height: Int): Float {
        var supported = 0
        var total = 0
        for (side in sides(quad, width, height)) {
            for (s in 0..side.steps) {
                val f = s / side.steps.toFloat()
                total++
                if (edgeAt(rel, width, height, side.x(f), side.y(f), side.nx, side.ny) >= 0.6f) supported++
            }
        }
        return if (total == 0) 0f else supported.toFloat() / total
    }

    /** Kenar boyunca içerinin dışarıdan daha parlak olduğu örneklerin oranı (kağıt ipucu). */
    private fun stepSupport(quad: Quad, blurred: FloatArray, width: Int, height: Int): Float {
        val p = quad.points.map { Pt(it.x * (width - 1), it.y * (height - 1)) }
        val cx = (p[0].x + p[1].x + p[2].x + p[3].x) / 4f
        val cy = (p[0].y + p[1].y + p[2].y + p[3].y) / 4f
        var bright = 0
        var total = 0
        for (side in sides(quad, width, height)) {
            val sign = insideSign(side, cx, cy)
            for (s in 0..side.steps) {
                val f = s / side.steps.toFloat()
                total++
                if (stepAt(blurred, width, height, side.x(f), side.y(f), side.nx * sign, side.ny * sign) > STEP_LUMA) bright++
            }
        }
        return if (total == 0) 0f else bright.toFloat() / total
    }

    /**
     * Dörtgenin iç bölgesinin ortalama parlaklığı: kenarlardan %12 içerideki 6×6 örnek ızgarası, köşelerden
     * çift doğrusal enterpolasyonla yerleştirilir (her aday için ucuz).
     */
    private fun interiorMean(quad: Quad, flat: FloatArray, width: Int, height: Int): Float {
        val p = quad.points.map { Pt(it.x * (width - 1), it.y * (height - 1)) }
        var sum = 0f
        var count = 0
        for (iy in 0..5) {
            val v = 0.12f + 0.76f * iy / 5f
            for (ix in 0..5) {
                val u = 0.12f + 0.76f * ix / 5f
                val x = (1 - u) * (1 - v) * p[0].x + u * (1 - v) * p[1].x + u * v * p[2].x + (1 - u) * v * p[3].x
                val y = (1 - u) * (1 - v) * p[0].y + u * (1 - v) * p[1].y + u * v * p[2].y + (1 - u) * v * p[3].y
                sum += pixel(flat, width, height, x, y)
                count++
            }
        }
        return if (count == 0) 0f else sum / count
    }

    private fun fmt(quad: Quad): String =
        quad.points.joinToString(";") { "%.3f,%.3f".format(it.x, it.y) }

    /** Köşeleri dik açıya yakın dörtgenler tercih edilir; çok yamuk (eğik < 35°) olanlar elenir (0). */
    private fun angleFactor(quad: Quad, width: Int, height: Int): Float {
        // Açı piksel ölçeğinde ölçülür; normalleştirilmiş koordinatlar dikdörtgen görüntüde bozar.
        val p = quad.points.map { Pt(it.x * (width - 1), it.y * (height - 1)) }
        var sum = 0f
        for (i in 0 until 4) {
            val a = p[(i + 3) % 4]
            val b = p[i]
            val c = p[(i + 1) % 4]
            val v1x = a.x - b.x
            val v1y = a.y - b.y
            val v2x = c.x - b.x
            val v2y = c.y - b.y
            val l1 = max(1e-6f, hypot(v1x, v1y))
            val l2 = max(1e-6f, hypot(v2x, v2y))
            val cosine = ((v1x * v2x + v1y * v2y) / (l1 * l2)).coerceIn(-1f, 1f)
            val deg = Math.toDegrees(Math.acos(cosine.toDouble())).toFloat()
            if (deg < 35f || deg > 145f) return 0f
            sum += abs(deg - 90f)
        }
        return 1f - (sum / 4f) / 90f * 0.5f
    }
}
