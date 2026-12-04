package com.caner.ekosistem.core.scan

import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Taranmış sayfaya uygulanabilen görüntü efektleri. Kayıtlı addır; yeni öğeler sona eklenmelidir.
 * Diğer belge tarayıcılarındaki adlarla: Orijinal, Canlı renk, Gri tonlama, Siyah-beyaz, Aydınlat,
 * Sepya.
 */
enum class ScanFilter {
    ORIGINAL,
    ENHANCE,
    GRAYSCALE,
    BLACK_WHITE,
    LIGHTEN,
    SEPIA,
    ;

    companion object {
        fun fromName(name: String?): ScanFilter = entries.firstOrNull { it.name == name } ?: ORIGINAL
    }
}

/** Piksel dizisi (ARGB) üzerinde çalışan filtreler; sonuç yeni bir dizidir (ORIGINAL hariç). */
object Filters {
    /** Kontrast germe: parlaklığın bu dilimleri siyaha ve beyaza oturur. */
    private const val STRETCH_LOW = 0.005f
    private const val STRETCH_HIGH = 0.92f

    /** Canlı renkte renk doygunluğu çarpanı. */
    private const val SATURATION = 1.2f

    // Siyah-beyaz eşiğin parametreleri. Boyutlar görüntünün kısa kenarının kesri olduğundan şerit küçük
    // resmi, önizleme ve kaydedilen sayfa aynı görünümü verir.
    /** Kağıt haritasının kapanma elemanının kısa kenara oranı (kalın yazı çizgilerinden büyük, gölgelerden küçük). */
    private const val BW_CLOSE_FRACTION = 0.02f

    /** Yerel mürekkep düzeyi penceresinin kısa kenara oranı (birkaç yazı satırı). */
    private const val BW_INK_FRACTION = 0.0833f

    /**
     * Çevredeki en koyu değer bu düzeyden açıksa (yazı yoksa) mürekkep düzeyi bu değerle sınırlanır; güçlü
     * eşik böylece kâğıt üstündeki açık çizgilerin (kareli defter) altında kalır, gürültü mürekkep olmaz.
     * Küçük resimde yazı kâğıda karışıp açılır; bu yüzden küçük görüntülerde düzey daha açıktır.
     */
    private const val BW_BLANK_LEVEL = 150
    private const val BW_BLANK_LEVEL_SMALL = 209
    private const val BW_BLANK_SHORT_FULL = 480
    private const val BW_BLANK_SHORT_SMALL = 240

    /** Çekirdek eşiği: yerel mürekkep düzeyi ile kağıt arasındaki yolun bu yüzdesi; üç pikselden kalın ve
     *  bu eşik altındaki çizgiler (dolma kalem, tükenmez) koyuluğuna bakılmaksızın adaydır. Bulanık yerlerde
     *  yazı açılır; eşik kağıda yakın olur, yazı kopmaz. */
    private const val BW_CORE_PCT = 80

    /** Tohum eşiği: aynı yolun bu yüzdesi; beş pikselden kalın ve bu eşik altındaki çizgilerin içi tohumdur.
     *  Tohuma bağlı ince çizgiler de mürekkep sayılır; tohumsuz kısa çizgiler kareli kâğıta aittir. */
    private const val BW_SEED_PCT = 70

    /** Koyuluk eşiği: oranı bunun altında olan her piksel (ince çizgi, nokta, leke) mürekkeptir. Kareli kâğıdın
     *  çizgilerinin çoğunun üstünde kalır. */
    private const val BW_DARK_LEVEL = 179

    /** Zayıf eşik: yerel düzey ile kağıt arasındaki yolun bu yüzdesi (en çok [BW_WEAK_CAP]); altındaki
     *  pikseller yalnız kesin mürekkebin komşuluğunda mürekkep sayılır. */
    private const val BW_WEAK_PCT = 80
    private const val BW_WEAK_CAP = 237

    /** Zayıf pikselin kesin mürekkebe en çok bu kadar uzakta olması gerekir (yazının bulanık kenarı). */
    private const val BW_WEAK_REACH = 3

    /** Kağıdın parlaklığının bu yüzdesinden koyu her şey siyahtır (kapanmanın içini dolduramadığı geniş koyu bloklar). */
    private const val BW_SOLID_PCT = 35

    /** Oran (parlaklık / kağıt) bu ölçekle tam sayı olarak tutulur. */
    private const val RATIO_SCALE = 255

    /** Aday işaretleri (büyüyordur): zayıf piksel, çekirdek (üç piksel kalın), tohum (beş piksel kalın ya da koyu). */
    private const val WEAK: Byte = 1
    private const val CORE: Byte = 2
    private const val SEED: Byte = 3
    private const val VISITED: Byte = 4

    /** Neredeyse tekdüze görüntülerde germe yapılmaz (gürültüyü büyütmesin). */
    private const val MIN_STRETCH_RANGE = 24f

    /** Aydınlatmada kağıdın oturduğu parlaklık ve orta tonları kaldırılan gamma. */
    private const val LIGHTEN_PAPER = 250f
    private const val LIGHTEN_GAMMA = 0.8f

    fun apply(filter: ScanFilter, px: IntArray, width: Int, height: Int): IntArray = when (filter) {
        ScanFilter.ORIGINAL -> px
        ScanFilter.GRAYSCALE -> grayscale(px)
        ScanFilter.ENHANCE -> enhance(px)
        ScanFilter.BLACK_WHITE -> blackWhite(px, width, height)
        ScanFilter.LIGHTEN -> lighten(px)
        ScanFilter.SEPIA -> sepia(px)
    }

    fun grayscale(px: IntArray): IntArray {
        val out = IntArray(px.size)
        for (i in px.indices) {
            val c = px[i]
            val y = ((c shr 16 and 0xff) * 299 + (c shr 8 and 0xff) * 587 + (c and 0xff) * 114) / 1000
            out[i] = (0xFF shl 24) or (y shl 16) or (y shl 8) or y
        }
        return out
    }

    private fun luma(c: Int): Int = ((c shr 16 and 0xff) * 299 + (c shr 8 and 0xff) * 587 + (c and 0xff) * 114) / 1000

    private fun histogram(px: IntArray): IntArray {
        val hist = IntArray(256)
        for (c in px) hist[luma(c)]++
        return hist
    }

    private fun percentile(hist: IntArray, fraction: Float): Int {
        val target = max(1, (hist.sum() * fraction).toInt())
        var acc = 0
        for (v in 0..255) {
            acc += hist[v]
            if (acc >= target) return v
        }
        return 255
    }

    /** Siyah ve beyaz nokta; aralık çok dar ise germe yapılmaz (0 ve 255, yani etkinsiz). */
    private class Stretch(val black: Int, val white: Int) {
        val active = white - black >= MIN_STRETCH_RANGE
        val scale = if (active) 255f / (white - black) else 1f

        fun apply(v: Float): Float = if (active) ((v - black) * scale).coerceIn(0f, 255f) else v
    }

    private fun stretchOf(hist: IntArray) = Stretch(percentile(hist, STRETCH_LOW), percentile(hist, STRETCH_HIGH))

    private fun channel(c: Int, shift: Int): Float = ((c shr shift) and 0xff).toFloat()

    private fun pack(r: Float, g: Float, b: Float): Int {
        val ri = r.roundToInt().coerceIn(0, 255)
        val gi = g.roundToInt().coerceIn(0, 255)
        val bi = b.roundToInt().coerceIn(0, 255)
        return (0xFF shl 24) or (ri shl 16) or (gi shl 8) or bi
    }

    /**
     * Canlı renk: kağıdı beyaza oturtur (parlaklığın üst dilimi beyaz nokta), renk dengesini kağıda
     * göre düzeltir (kağıdın üç kanalı eşit parlaklığa gelir), gölgeleri siyaha gerer ve doygunluğu
     * biraz artırır. Tekdüze görüntüde (aralık `MIN_STRETCH_RANGE` altında) yalnız renk dengesi yapılır.
     */
    private fun enhance(px: IntArray): IntArray {
        val hist = histogram(px)
        val stretch = stretchOf(hist)

        // Kağıdın (en parlak %8'in) kanal ortalamaları: kağıt nötr olana kadar kanallar ölçeklenir.
        val paperAt = stretch.white
        var sr = 0.0
        var sg = 0.0
        var sb = 0.0
        var n = 0
        for (c in px) {
            if (luma(c) >= paperAt) {
                sr += channel(c, 16)
                sg += channel(c, 8)
                sb += channel(c, 0)
                n++
            }
        }
        val mean = if (n == 0) 128.0 else (sr + sg + sb) / (3 * n)
        fun gain(sum: Double): Float = if (n == 0 || sum == 0.0) 1f else (mean / (sum / n)).toFloat().coerceIn(0.7f, 1.4f)
        val gr = gain(sr)
        val gg = gain(sg)
        val gb = gain(sb)

        val out = IntArray(px.size)
        for (i in px.indices) {
            val c = px[i]
            val r = stretch.apply(channel(c, 16) * gr)
            val g = stretch.apply(channel(c, 8) * gg)
            val b = stretch.apply(channel(c, 0) * gb)
            val gray = (r * 299 + g * 587 + b * 114) / 1000f
            out[i] = pack(
                gray + (r - gray) * SATURATION,
                gray + (g - gray) * SATURATION,
                gray + (b - gray) * SATURATION,
            )
        }
        return out
    }

    /**
     * Aydınlat: kağıt (parlaklığın %90'ı) beyaza yaklaştırılır, orta tonlar gamma ile kaldırılır;
     * siyahlar siyah kalır. Gölge ve sararmış kağıtta okunaklı, hafif yıkanmış bir görünüm verir.
     */
    private fun lighten(px: IntArray): IntArray {
        val paper = percentile(histogram(px), 0.90f)
        val gain = if (paper <= 0) 1f else (LIGHTEN_PAPER / paper).coerceIn(1f, 2.2f)
        val out = IntArray(px.size)
        for (i in px.indices) {
            val c = px[i]
            val y = luma(c) * gain
            val lifted = if (y <= 0f) 0f else 255f * (min(y, 255f) / 255f).pow(LIGHTEN_GAMMA)
            val scale = if (y <= 0f) 0f else lifted / y
            out[i] = pack(channel(c, 16) * gain * scale, channel(c, 8) * gain * scale, channel(c, 0) * gain * scale)
        }
        return out
    }

    /** Sepya: kontrastı gerilmiş gri tonlara sıcak kahverengi tonlama. */
    private fun sepia(px: IntArray): IntArray {
        val stretch = stretchOf(histogram(px))
        val out = IntArray(px.size)
        for (i in px.indices) {
            val y = stretch.apply(luma(px[i]).toFloat())
            out[i] = pack(min(255f, y * 1.07f + 28f), min(255f, y * 0.93f + 17f), y * 0.74f)
        }
        return out
    }

    /**
     * Siyah-beyaz: yalnızca iki renk. Belge tarayıcılarının "siyah-beyaz" görünümü gibi, gölge ve loş
     * ışıktan bağımsız olarak yazıyı dolgun siyah, kağıdı temiz beyaz yapar.
     *
     * 1. Kağıt haritası: parlaklığın morfolojik kapanması (genişletme, sonra aşındırma; kare eleman, kısa
     *    kenarın %2'si: herhangi bir yazı çizgisinden kalın, gölgelerden ince). Yazı çizgileri haritadan
     *    silinir, gölge haritada kalır.
     * 2. Oran = parlaklık / kağıt haritası. Kağıt gölgede de olsa her yerde 1'e yakın olur; eşik gölgeden
     *    etkilenmez, loş yerdeki yazı da aynı koyulukta görünür.
     * 3. Kalınlık: oranın üç piksellik açılması (`thick`) bir–iki piksellik çizgileri (kareli kâğıt) kâğıt
     *    değerine döndürür, beş piksellik aşınması (`deep`) dört piksele kadar ince çizgileri. Kalan çizgiler
     *    mürekkep koyuluğuna bakılmaksızın adaydır.
     * 4. Yerel mürekkep düzeyi: aşınmış oranın birkaç yazı satırı genişliğindeki penceredeki en küçük değeri.
     *    Çevredeki en koyu değer açıksa (yazı yoksa) düzey [BW_BLANK_LEVEL] ile sınırlanır; eşikler yerel
     *    düzey ile kağıt arasındaki yola oranlanır, böylece açık lekeler mürekkep sayılmaz.
     * 5. Tohum: beş piksel kalın ve yeterince koyu çizgilerin içi, [BW_DARK_LEVEL] altındaki her piksel (ince
     *    çizgi, nokta) ve kağıdın parlaklığının [BW_SOLID_PCT] yüzdesinden koyu her şey (kalın bloklar,
     *    fotoğraf). Tohuma bağlı üç piksel kalın çizgiler kesin mürekkeptir: harflerin ince kısımları kopmaz.
     *    Tohumsuz bileşenler yalnız [loneArea] kadar büyükse kalır (elle çizilmiş uzun ince çizgi); kareli
     *    kâğıdın yerel olarak kalınlaşan çizgileri tohumsuz ve kısa olduğundan kalkar. Zayıf pikseller (yazının
     *    bulanık kenarı) yalnız kesin mürekkebin [BW_WEAK_REACH] piksel komşuluğunda tutulur.
     * 6. Noktalama büyüklüğünün altındaki bağlı bileşenler ayıklanır.
     */
    private fun blackWhite(px: IntArray, width: Int, height: Int): IntArray {
        val out = IntArray(px.size)
        if (px.isEmpty()) return out
        val short = min(width, height)
        val n = px.size
        val lum = ByteArray(n)
        for (i in 0 until n) lum[i] = luma(px[i]).toByte()

        // Kağıt haritası (`paper`) ve oran.
        val paper = ByteArray(n)
        val scratch = ByteArray(n)
        val ratio = ByteArray(n)
        close(lum, paper, scratch, width, height, radius(short, BW_CLOSE_FRACTION))
        for (i in 0 until n) {
            val p = max(paper[i].toInt() and 0xff, 1)
            ratio[i] = (((lum[i].toInt() and 0xff) * RATIO_SCALE + p / 2) / p).toByte()
        }

        // 3×3 aşınma (`eroded`, kağıt haritasının belleği yeniden kullanılır): pikselin penceredeki en büyük
        // oranını alır; bir–iki piksellik çizgilerin pikselleri kâğıt değerine döner. Dizi dışı kağıttır.
        val eroded = paper
        filter(ratio, scratch, eroded, width, height, 1, true, outside = RATIO_SCALE)

        // Yerel mürekkep düzeyi (`level`): oranın birkaç yazı satırı genişliğindeki penceredeki en küçük değeri.
        // Loş ve bulanık yerlerde yazı açıksa düzey de ona göre açılır.
        val level = ByteArray(n)
        filter(ratio, scratch, level, width, height, radius(short, BW_INK_FRACTION), false)

        // Açılma (`thick`): `eroded`ın 3×3 genişletmesi. Üç pikselden kalın çizgiler eski genişliklerine geri
        // gelir. İkinci aşınma (`deep`): beş piksel pencere; dört piksele kadar ince çizgiler kâğıt değerini alır.
        val thick = ByteArray(n)
        filter(eroded, scratch, thick, width, height, 1, false)
        val deep = ByteArray(n)
        filter(eroded, scratch, deep, width, height, 1, true, outside = RATIO_SCALE)

        val hist = IntArray(256)
        for (b in lum) hist[b.toInt() and 0xff]++
        val solidBelow = percentile(hist, 0.90f) * BW_SOLID_PCT / 100
        val blank = blankLevel(short)

        // İşaretler: 0 aday değil, [WEAK] zayıf, [CORE] çekirdek, [SEED] tohum.
        val mark = ByteArray(n)
        for (i in 0 until n) {
            val r = ratio[i].toInt() and 0xff
            val l = min(level[i].toInt() and 0xff, blank)
            val span = RATIO_SCALE - l
            mark[i] = when {
                (deep[i].toInt() and 0xff) < l + span * BW_SEED_PCT / 100 ||
                    r < BW_DARK_LEVEL || (lum[i].toInt() and 0xff) < solidBelow -> SEED
                r < min(l + span * BW_WEAK_PCT / 100, BW_WEAK_CAP) -> WEAK
                else -> 0
            }
            if (mark[i] != SEED && (thick[i].toInt() and 0xff) < l + span * BW_CORE_PCT / 100) mark[i] = CORE
        }

        // Tohuma bağlı çekirdekler kesin mürekkep (`strong`, düzeyin belleği yeniden kullanılır); tohumsuz
        // bileşenler yalnız yeterince büyükse kalır.
        val stack = IntArray(n)
        val strong = level
        java.util.Arrays.fill(strong, 0)
        selectComponents(mark, width, height, stack, CORE, SEED, { area, seeded ->
            seeded || area >= loneArea(short)
        }) { s, size ->
            for (k in 0 until size) strong[s[k]] = 1
        }

        // Zayıf piksel, genişletilmiş kesin mürekkebin (`near`) altındaysa mürekkeptir. Kesin mürekkep ve
        // tutulan zayıf pikseller son seçim için [CORE] işareti alır.
        val near = deep // ikinci aşınma artık gerekmiyor
        filter(strong, scratch, near, width, height, BW_WEAK_REACH, true)
        for (i in 0 until n) {
            val ink = strong[i].toInt() != 0 || (mark[i] == WEAK && near[i].toInt() != 0)
            mark[i] = if (ink) CORE else 0
        }
        keepComponents(mark, out, width, height, minArea(short), stack)
        return out
    }

    /** Küçük resimde yazı kâğıda karışıp açılır; boş alan düzeyi çözünürlükle birlikte koyulaşır. */
    private fun blankLevel(short: Int): Int {
        if (short <= BW_BLANK_SHORT_SMALL) return BW_BLANK_LEVEL_SMALL
        if (short >= BW_BLANK_SHORT_FULL) return BW_BLANK_LEVEL
        val t = (short - BW_BLANK_SHORT_SMALL).toFloat() / (BW_BLANK_SHORT_FULL - BW_BLANK_SHORT_SMALL)
        return (BW_BLANK_LEVEL_SMALL + (BW_BLANK_LEVEL - BW_BLANK_LEVEL_SMALL) * t).roundToInt()
    }

    /** Kısa kenara orantılı pencere yarıçapı; eleman her zaman en az 3 piksel ve tek boyutludur. */
    private fun radius(short: Int, fraction: Float): Int = max(1, (short * fraction).roundToInt() or 1) / 2

    /** Noktalama büyüklüğünün altındaki bileşenler gürültü sayılır; eşik çözünürlükle kare orantılıdır. */
    private fun minArea(short: Int): Int = max(2, short * short / (850 * 850))

    /** Tohumsuz bir bileşenin mürekkep sayılması için gereken alan (uzun ince çizgi); noktalama büyüklüğünün üstünde. */
    private fun loneArea(short: Int): Int = short * short / (150 * 150)

    /**
     * İşareti en az [candidate] olan piksellerin sekiz komşulukla bağlı bileşenlerini bulur; işlediği
     * piksellerin işaretini 0 yapar, daha küçük işaretlere dokunmaz. `keep` bileşenin alanını ve içinde en az
     * [seed] işaretli piksel bulunup bulunmadığını alır; kabul ettiği bileşenin pikselleri `kept`'e verilir.
     * Bileşenin pikselleri yığının (`stack`, `width*height` elemanlı) alt bölümünde durur.
     */
    private fun selectComponents(
        mark: ByteArray,
        width: Int,
        height: Int,
        stack: IntArray,
        candidate: Byte,
        seed: Byte,
        keep: (area: Int, seeded: Boolean) -> Boolean,
        kept: (stack: IntArray, size: Int) -> Unit,
    ) {
        for (start in mark.indices) {
            if (mark[start] < candidate) continue
            var top = 0
            stack[top++] = start
            var seeded = mark[start] >= seed
            mark[start] = VISITED
            var cursor = 0
            while (cursor < top) {
                val i = stack[cursor++]
                val x = i % width
                val y = i / width
                for (yy in max(0, y - 1)..min(height - 1, y + 1)) {
                    val row = yy * width
                    for (xx in max(0, x - 1)..min(width - 1, x + 1)) {
                        val j = row + xx
                        val m = mark[j]
                        if (m < candidate || m == VISITED) continue
                        if (m >= seed) seeded = true
                        mark[j] = VISITED
                        stack[top++] = j
                    }
                }
            }
            if (keep(top, seeded)) kept(stack, top)
            for (k in 0 until top) mark[stack[k]] = 0
        }
    }

    /** Aday piksellerin ([WEAK] ya da kesin mürekkep) bağlı bileşenlerinden `minArea`'dan küçük olmayanları [out]'a siyah yazar. */
    private fun keepComponents(mark: ByteArray, out: IntArray, width: Int, height: Int, minArea: Int, stack: IntArray) {
        java.util.Arrays.fill(out, 0xFFFFFFFF.toInt())
        val black = 0xFF000000.toInt()
        selectComponents(mark, width, height, stack, WEAK, SEED, { area, _ -> area >= minArea }) { s, size ->
            for (k in 0 until size) out[s[k]] = black
        }
    }

    /** [src]'nin kare elemanlı kapanmasını [dst]'ye yazar; [tmp] çalışma alanıdır (üçü de `width*height`). */
    private fun close(src: ByteArray, dst: ByteArray, tmp: ByteArray, width: Int, height: Int, radius: Int) {
        // İkinci geçişte genişletme sonucu (`dst`) okunur, ara değerler `tmp`'ye ve sonuç yine `dst`'ye yazılır.
        filter(src, tmp, dst, width, height, radius, true)
        filter(dst, tmp, dst, width, height, radius, false)
    }

    /**
     * Kare elemanlı genişletme (`isMax`) ya da aşındırma: yatay geçiş [tmp]'ye, dikey geçiş [dst]'ye
     * yazılır (üçü de `width*height`); `src` ile `dst` aynı dizi olabilir. Dizi dışı negatif `outside`
     * için kenar piksel yinelenir (kağıt haritası gölgeyi kenara kadar izler); değilse dizi dışı bu
     * değerdir (mürekkep aşınmasında kağıt: kenara bitişik ince çizgi kalın sayılmaz).
     */
    private fun filter(
        src: ByteArray,
        tmp: ByteArray,
        dst: ByteArray,
        width: Int,
        height: Int,
        radius: Int,
        isMax: Boolean,
        outside: Int = -1,
    ) {
        val queue = IntArray(max(width, height) + radius + 1)
        for (y in 0 until height) extremum(src, y * width, 1, width, radius, isMax, outside, tmp, y * width, queue)
        // Dikey geçişler 64 sütunluk şeritler halinde yapılır; bir şerit böylece işlemci önbelleğinde kalır.
        for (x0 in 0 until width step 64) {
            for (x in x0 until min(width, x0 + 64)) {
                extremum(tmp, x, width, height, radius, isMax, outside, dst, x, queue)
            }
        }
    }

    /**
     * Tek boyutlu maksimum (`isMax`) ya da minimum filtresi: `n` elemanlı, `step` aralıklı dizide yarıçapı
     * `radius` olan pencere (kenarlarda kırpılır). Azalan (ya da artan) sıralı kuyrukla kayan pencere:
     * her eleman kuyruğa bir kez girer ve en çok bir kez çıkar, bu yüzden pencere ne kadar geniş olursa
     * olsun her elemana sabit sayıda işlem düşer. Penceresi dizinin dışına taşan merkez `outside` negatif
     * değilse doğrudan bu değeri alır. `queue` çalışma alanıdır (`n + radius + 1` eleman).
     */
    private fun extremum(
        src: ByteArray,
        srcBase: Int,
        step: Int,
        n: Int,
        radius: Int,
        isMax: Boolean,
        outside: Int,
        dst: ByteArray,
        dstBase: Int,
        queue: IntArray,
    ) {
        var head = 0
        var tail = 0
        // Sağ kenardan `n - 1`'inci eleman `radius` kez daha girer; böylece son `radius` merkezin
        // kırpılan pencereleri de doğru çıkar.
        for (j in 0 until n + radius) {
            val entering = min(j, n - 1)
            val value = src[srcBase + entering * step].toInt() and 0xff
            while (tail > head) {
                val last = src[srcBase + queue[tail - 1] * step].toInt() and 0xff
                if (if (isMax) last > value else last < value) break
                tail--
            }
            queue[tail++] = entering
            val center = j - radius
            if (center >= 0) {
                while (queue[head] < center - radius) head++
                dst[dstBase + center * step] = if (outside >= 0 && (center < radius || center + radius >= n)) {
                    outside.toByte()
                } else {
                    src[srcBase + queue[head] * step]
                }
            }
        }
    }
}
