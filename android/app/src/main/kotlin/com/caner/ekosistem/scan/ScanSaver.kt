package com.caner.ekosistem.scan

import android.content.Context
import android.graphics.Bitmap
import com.caner.ekosistem.core.scan.OcrWord
import com.caner.ekosistem.core.scan.PageImage
import com.caner.ekosistem.core.scan.PdfExporter
import com.caner.ekosistem.core.scan.Quad
import com.caner.ekosistem.core.scan.ScanDocument
import com.caner.ekosistem.core.scan.ScanFilter
import com.caner.ekosistem.core.scan.ScanPage
import com.caner.ekosistem.core.scan.ScanStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** Tarama oturumundaki bir sayfa: orijinal çekim önbellekte, düzenleme parametreleri değişebilir. */
class SessionPage(
    val original: File,
    var rotation: Int = 0,
    var corners: Quad? = null,
    var filter: ScanFilter = ScanFilter.ORIGINAL,
)

/** Bir belgeyi oturumdan kitaplığa kaydeder: sayfalar, küçük resimler, tanınan metin ve PDF. */
object ScanSaver {
    /** Metin tanımanın yapıldığı görüntünün uzun kenarı (hız ve doğruluk dengesi). */
    private const val OCR_LONG_SIDE = 1600

    /**
     * Görünmez metin katmanı için gömülen yazı tipi (APK içinde, Apache 2.0; lisansı aynı klasördedir).
     * Telefonun sistem yazı tipi kullanılmaz: PDFBox her telefon yazı tipini okuyamıyor ve bazılarında
     * kaydetme hatasına yol açıyordu. Gömülü yazı tipi her telefonda aynıdır ve Türkçe karakterleri kapsar.
     */
    private const val FONT_ASSET = "fonts/Roboto-Regular.ttf"

    /**
     * Kaydetme adımları her sayfa için: orijinal kopyalanır, küçük resim ve tam sayfa üretilir, metin
     * tanınır; sonra PDF yazılır ve belge kaydı oluşturulur. Hata olursa belge klasörü silinir ve
     * özel durum yeniden fırlatılır; önbellekteki orijinaller kaydedilene kadar dokunulmaz.
     */
    suspend fun save(
        store: ScanStore,
        pages: List<SessionPage>,
        title: String,
        context: Context,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): ScanDocument = withContext(Dispatchers.IO) {
        require(pages.isNotEmpty()) { "no pages" }
        val docId = ScanStore.newId()
        try {
            store.dir(docId).mkdirs()
            val models = ArrayList<ScanPage>(pages.size)
            val images = ArrayList<PageImage>(pages.size)
            val texts = ArrayList<String>(pages.size)
            for ((index, page) in pages.withIndex()) {
                val pageId = ScanStore.newPageId()
                val original = store.pageFile(docId, pageId)
                page.original.copyTo(original, overwrite = true)
                val model = ScanPage(pageId, page.corners?.toArray(), page.rotation, page.filter)
                models.add(model)

                val thumb = PageRenderer.render(model, original, PageRenderer.THUMB_LONG_SIDE)
                try {
                    store.thumbFile(docId, pageId).writeBytes(PageRenderer.jpeg(thumb, PageRenderer.JPEG_THUMB_QUALITY))
                } finally {
                    thumb.recycle()
                }

                val full = PageRenderer.render(model, original, PageRenderer.ORIGINAL_LONG_SIDE)
                try {
                    val jpeg = PageRenderer.jpeg(full, PageRenderer.JPEG_PAGE_QUALITY)
                    val forOcr = if (maxOf(full.width, full.height) > OCR_LONG_SIDE) {
                        val scale = OCR_LONG_SIDE.toFloat() / maxOf(full.width, full.height)
                        Bitmap.createScaledBitmap(
                            full,
                            (full.width * scale).toInt().coerceAtLeast(8),
                            (full.height * scale).toInt().coerceAtLeast(8),
                            true,
                        )
                    } else {
                        full
                    }
                    val ocr = try {
                        Ocr.recognize(forOcr)
                    } finally {
                        if (forOcr !== full) forOcr.recycle()
                    }
                    images.add(PageImage(jpeg, full.width, full.height, ocr.words))
                    texts.add(ocr.text)
                } finally {
                    full.recycle()
                }
                store.textFile(docId, pageId).writeText(texts.last())
                onProgress(index + 1, pages.size)
            }
            val font = runCatching { context.assets.open(FONT_ASSET) }.getOrNull()
            val pdf = try {
                PdfExporter.write(images, font)
            } finally {
                font?.close()
            }
            store.pdfFile(docId).writeBytes(pdf)
            val now = System.currentTimeMillis()
            val doc = ScanDocument(docId, title.ifBlank { "Scan" }, now, now, models)
            store.save(doc)
            pages.forEach { runCatching { it.original.delete() } }
            doc
        } catch (e: Exception) {
            store.delete(docId)
            throw e
        }
    }
}

/** Metin tanıma sonucu: sözcük kutuları ve satırlara bölünmüş düz metin. */
data class OcrResult(val words: List<OcrWord>, val text: String)
