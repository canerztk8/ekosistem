package com.caner.ekosistem.core.scan

import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType0Font
import com.tom_roush.pdfbox.pdmodel.graphics.color.PDDeviceRGB
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import com.tom_roush.pdfbox.pdmodel.graphics.state.RenderingMode
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import kotlin.math.abs

/** Tanınan bir sözcük ve sayfadaki kutusu (0–1; sol üst köşe 0,0). */
data class OcrWord(val text: String, val left: Float, val top: Float, val right: Float, val bottom: Float)

/** PDF'e konacak sayfa: JPEG baytları, boyutu ve o sayfada tanınan sözcükler. */
class PageImage(val jpeg: ByteArray, val width: Int, val height: Int, val words: List<OcrWord> = emptyList())

/**
 * Taranmış sayfalardan PDF üretir. Her sayfa, JPEG olarak gömülen bir görüntüdür; tanınan sözcükler
 * görünmez metin olarak aynı yerlere yazılır, böylece PDF'te arama yapılabilir ve yazı kopyalanabilir.
 * Yalnızca PDFBox kullanır; Android'e bağımlılığı yoktur, bu yüzden bilgisayarda test edilir.
 */
object PdfExporter {
    const val A4_WIDTH = 595.28f
    const val A4_HEIGHT = 841.89f

    /** A4 oranından en çok bu kadar sapan sayfalar A4 sayfasına konur. */
    private const val A4_TOLERANCE = 0.08f

    /**
     * Sayfa boyutu (puan): en/boy oranı A4'e yakınsa A4 (dikey ya da yatay); değilse oranı koruyan,
     * uzun kenarı A4'ün uzun kenarı kadar olan boyut.
     */
    fun pageSize(width: Int, height: Int): Pair<Float, Float> {
        val ratio = width.toFloat() / height
        val a4 = A4_WIDTH / A4_HEIGHT
        return when {
            abs(ratio - a4) <= A4_TOLERANCE * a4 -> A4_WIDTH to A4_HEIGHT
            abs(ratio - 1f / a4) <= A4_TOLERANCE / a4 -> A4_HEIGHT to A4_WIDTH
            width <= height -> A4_HEIGHT * ratio to A4_HEIGHT
            else -> A4_HEIGHT to A4_HEIGHT / ratio
        }
    }

    /**
     * PDF'in baytlarını üretir. `font`, görünmez metin için gömülecek TrueType yazı tipidir
     * (Türkçe karakterleri kapsamalıdır); null verilirse ya da yazı tipi okunamazsa metin katmanı
     * yazılmaz, PDF yine de üretilir.
     */
    fun write(pages: List<PageImage>, font: InputStream?): ByteArray {
        val doc = PDDocument()
        try {
            val typeface = font?.let { loadFont(doc, it) }
            for (page in pages) {
                val (pageWidth, pageHeight) = pageSize(page.width, page.height)
                val pdPage = PDPage(PDRectangle(pageWidth, pageHeight))
                doc.addPage(pdPage)
                val image = PDImageXObject(
                    doc, ByteArrayInputStream(page.jpeg), COSName.DCT_DECODE,
                    page.width, page.height, 8, PDDeviceRGB.INSTANCE,
                )
                val content = PDPageContentStream(doc, pdPage)
                try {
                    content.drawImage(image, 0f, 0f, pageWidth, pageHeight)
                    if (typeface != null && page.words.isNotEmpty()) {
                        writeWords(content, typeface, page.words, pageWidth, pageHeight)
                    }
                } finally {
                    content.close()
                }
            }
            val out = ByteArrayOutputStream()
            doc.save(out)
            return out.toByteArray()
        } finally {
            doc.close()
        }
    }

    /**
     * Yazı tipini PDF'e gömülecek biçimde yükler. PDFBox bazı yazı tiplerinin tablolarını okuyamaz (bazı
     * telefonların sistem yazı tipinde "Unknown substFormat" hatası). Metin katmanı yalnızca arama
     * kolaylığı olduğundan böyle bir durumda null döner: PDF sayfa görüntüleriyle yine de yazılır.
     */
    private fun loadFont(doc: PDDocument, font: InputStream): PDType0Font? = try {
        PDType0Font.load(doc, font, true)
    } catch (e: Exception) {
        null
    }

    /**
     * Her sözcük kendi kutusuna tam oturacak biçimde yazılır: yazı boyutu kutunun yüksekliği, yatay
     * ölçek kutunun genişliği / sözcüğün doğal genişliği. Metin çizilmez (RenderingMode.NEITHER).
     */
    private fun writeWords(
        content: PDPageContentStream,
        font: PDType0Font,
        words: List<OcrWord>,
        pageWidth: Float,
        pageHeight: Float,
    ) {
        content.beginText()
        try {
            content.setRenderingMode(RenderingMode.NEITHER)
            for (word in words) {
                val text = word.text.trim()
                if (text.isEmpty()) continue
                val boxWidth = (word.right - word.left) * pageWidth
                val boxHeight = (word.bottom - word.top) * pageHeight
                if (boxWidth <= 0f || boxHeight <= 0f) continue
                // Yazı tipinde olmayan karakterler atlanır; hiçbiri kalmazsa sözcük yazılmaz.
                val shown = text.filter { runCatching { font.hasGlyph(it.code) }.getOrDefault(false) }
                if (shown.isEmpty()) continue
                val x = word.left * pageWidth
                val y = pageHeight - word.bottom * pageHeight
                content.setFont(font, boxHeight)
                val natural = font.getStringWidth(shown) / 1000f * boxHeight
                val scaleX = if (natural > 0f) boxWidth / natural else 1f
                content.setTextMatrix(
                    scaleX.toDouble(), 0.0, 0.0, 1.0,
                    x.toDouble(), y.toDouble(),
                )
                runCatching { content.showText(shown) }
            }
        } finally {
            content.endText()
        }
    }
}
