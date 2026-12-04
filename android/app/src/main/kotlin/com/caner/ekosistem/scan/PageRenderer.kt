package com.caner.ekosistem.scan

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import androidx.exifinterface.media.ExifInterface
import com.caner.ekosistem.core.scan.Filters
import com.caner.ekosistem.core.scan.Quad
import com.caner.ekosistem.core.scan.ScanFilter
import com.caner.ekosistem.core.scan.ScanPage
import com.caner.ekosistem.core.scan.Warp
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Sayfaları Android Bitmap olarak işleyen araç: JPEG okuma/yazma, EXIF, kırpma ve filtre uygulama. */
object PageRenderer {
    /** Liste ve şerit için küçük resmin uzun kenarı. */
    const val THUMB_LONG_SIDE = 360

    /** Yakalanan görüntünün saklanan uzun kenarı (tarama modu). */
    const val ORIGINAL_LONG_SIDE = 2400

    /** Yakalanan fotoğrafın saklanan uzun kenarı (fotoğraf modu). */
    const val PHOTO_LONG_SIDE = 4096

    /**
     * Yakalanan JPEG'i saat yönünde `rotation` derece (0, 90, 180, 270) döndürüp dikey (yukarı bakar) yapar
     * ve uzun kenarı `maxLongSide`'ı geçmeyecek biçimde küçültür. Dönüş ya da küçültme gerekmiyorsa baytlar
     * olduğu gibi döner. Dönüş piksellere uygulanır, EXIF'e bırakılmaz: alan tarafındaki uygulama EXIF'e
     * bakmaz, bazı telefonlar (ör. Xiaomi 22101316G) ise kameranın yazdığı yön etiketini geçersiz bırakır.
     */
    @Throws(IOException::class)
    fun normalizeCapture(jpeg: ByteArray, maxLongSide: Int, rotation: Int): ByteArray {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
        val rotation = ((rotation % 360) + 360) % 360
        val longSide = maxOf(bounds.outWidth, bounds.outHeight)
        if (rotation == 0 && longSide <= maxLongSide) return jpeg
        var sample = 1
        while (longSide / (sample * 2) >= maxLongSide) sample *= 2
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, options)
            ?: throw IOException("could not decode the capture")
        // Döndürülen ve küçültülen kopyalar hemen bırakılır: 12 megapikseli aşan fotoğrafta iki kopya
        // aynı anda kalmaz.
        var current = decoded
        try {
            if (rotation != 0) {
                val matrix = Matrix().apply { postRotate(rotation.toFloat()) }
                val upright = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
                if (upright !== decoded) decoded.recycle()
                current = upright
            }
            val fit = scaled(current, maxLongSide)
            if (fit !== current) current.recycle()
            current = fit
            return jpeg(current, JPEG_ORIGINAL_QUALITY)
        } finally {
            current.recycle()
        }
    }

    /** Uzun kenarı `maxLongSide`'ı aşan bit haritayı küçültür; aşmıyorsa aynısını döner. */
    private fun scaled(bitmap: Bitmap, maxLongSide: Int): Bitmap {
        if (maxOf(bitmap.width, bitmap.height) <= maxLongSide) return bitmap
        val scale = maxLongSide.toFloat() / maxOf(bitmap.width, bitmap.height)
        return Bitmap.createScaledBitmap(
            bitmap,
            (bitmap.width * scale).toInt().coerceAtLeast(8),
            (bitmap.height * scale).toInt().coerceAtLeast(8),
            true,
        )
    }

    /** Galeriden seçilen JPEG'in EXIF'inin istediği saat yönü dönüşü; etiket yoksa ya da geçersizse 0. */
    fun exifRotation(jpeg: ByteArray): Int = runCatching {
        rotationOfExif(
            ExifInterface(ByteArrayInputStream(jpeg)).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL),
        )
    }.getOrDefault(0)

    /** EXIF yön etiketinin (1–8) saat yönü dönüşü; yalnız dönüş olan etiketler (3, 6, 8) sayılır. */
    fun rotationOfExif(orientation: Int): Int = when (orientation) {
        ExifInterface.ORIENTATION_ROTATE_90 -> 90
        ExifInterface.ORIENTATION_ROTATE_180 -> 180
        ExifInterface.ORIENTATION_ROTATE_270 -> 270
        else -> 0
    }

    /** Orijinal JPEG'i, uzun kenarı `maxLongSide`'ı aşmayan örneklemelerle okur. */
    @Throws(IOException::class)
    fun decodeSampled(file: File, maxLongSide: Int): Bitmap {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        if (bounds.outWidth <= 0) throw IOException("could not read the page")
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxLongSide) sample *= 2
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return BitmapFactory.decodeFile(file.path, options) ?: throw IOException("could not read the page")
    }

    /**
     * Sayfanın son hâlini üretir: dönüş → kırpma ve perspektif düzeltme (`crop`) → filtre.
     * `crop = false` yalnız döndürülmüş orijinali verir (köşe tutamaçlarının gösterimi için).
     */
    @Throws(IOException::class)
    fun render(
        page: ScanPage,
        original: File,
        maxLongSide: Int,
        crop: Boolean = true,
        applyFilter: Boolean = true,
    ): Bitmap {
        var source = decodeSampled(original, maxLongSide)
        try {
            if (page.rotation != 0) {
                val matrix = Matrix().apply { postRotate(page.rotation.toFloat()) }
                val rotated = Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
                if (rotated !== source) source.recycle()
                source = rotated
            }
            val width = source.width
            val height = source.height
            val pixels = IntArray(width * height)
            source.getPixels(pixels, 0, width, 0, 0, width, height)
            var outWidth = width
            var outHeight = height
            var out = pixels
            val corners = if (crop) page.corners?.let { Quad.fromArray(it) } else null
            if (corners != null) {
                val rectified = Warp.rectify(pixels, width, height, corners, maxLongSide)
                out = rectified.pixels
                outWidth = rectified.width
                outHeight = rectified.height
            }
            if (applyFilter && page.filter != ScanFilter.ORIGINAL) {
                out = Filters.apply(page.filter, out, outWidth, outHeight)
            }
            return Bitmap.createBitmap(out, outWidth, outHeight, Bitmap.Config.ARGB_8888)
        } finally {
            source.recycle()
        }
    }

    fun jpeg(bitmap: Bitmap, quality: Int): ByteArray {
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
        return out.toByteArray()
    }

    /** Yakalanan fotoğraf için dosya adı: IMG_2026-12-03_19-30-12.jpg */
    fun photoFileName(at: Long): String =
        "IMG_" + SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date(at)) + ".jpg"

    /** Varsayılan belge adı: Scan 2026-12-03 19.30 (tarih biçimi telefondan). */
    fun defaultTitle(at: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH.mm", Locale.getDefault()).format(Date(at))

    const val JPEG_ORIGINAL_QUALITY = 92
    const val JPEG_PAGE_QUALITY = 85
    const val JPEG_THUMB_QUALITY = 80
}
