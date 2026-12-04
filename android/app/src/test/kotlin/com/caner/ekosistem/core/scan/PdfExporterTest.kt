package com.caner.ekosistem.core.scan

import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.font.PDType0Font
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.text.TextPosition
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Base64

class PdfExporterTest {
    /** Uygulamanın metin katmanı için gömdüğü yazı tipi (birim testi çalışma dizini android/app'tür). */
    private val fontFile = File("src/main/assets/fonts/Roboto-Regular.ttf")

    /** Android birim testlerinde java.awt yok; küçük JPEG'ler önceden üretilip gömülüdür. */
    private fun jpeg(w: Int, h: Int): ByteArray {
        val key = "${w}x$h"
        val b64 = JPEG[key] ?: error("no sample jpeg for $key")
        return Base64.getDecoder().decode(b64)
    }

    @Test
    fun pageSizeFollowsA4() {
        assertEquals(PdfExporter.A4_WIDTH to PdfExporter.A4_HEIGHT, PdfExporter.pageSize(2480, 3508))
        assertEquals(PdfExporter.A4_HEIGHT to PdfExporter.A4_WIDTH, PdfExporter.pageSize(3508, 2480))
        assertEquals(PdfExporter.A4_HEIGHT to PdfExporter.A4_HEIGHT, PdfExporter.pageSize(1000, 1000))
    }

    @Test
    fun bundledFontCoversTurkishCharacters() {
        assertTrue("yazı tipi dosyası yok: ${fontFile.path}", fontFile.isFile)
        PDDocument().use { doc ->
            val font = PDType0Font.load(doc, fontFile.inputStream(), true)
            // PDFBox'ın glif araması tırnak ve uzun tire gibi bazı noktalama işaretlerini görmüyor; onlar
            // metin katmanında atlanır. Türkçe harfler ve rakamlar bulunmalı.
            val missing = "şğİıöüçŞĞÇÖÜâîû0123456789.,:;!?()%-".filter { !font.hasGlyph(it.code) }
            assertTrue("karakter yok: $missing", missing.isEmpty())
        }
    }

    @Test
    fun writesPagesWithImagesAndInvisibleText() {
        val words = listOf(
            OcrWord("Merhaba", 0.10f, 0.10f, 0.50f, 0.20f),
            OcrWord("dünya", 0.10f, 0.30f, 0.45f, 0.40f),
            OcrWord("ışığı", 0.60f, 0.30f, 0.80f, 0.40f),
            OcrWord("ÇİÇEK", 0.10f, 0.50f, 0.40f, 0.60f),
        )
        val bytes = PdfExporter.write(
            listOf(PageImage(jpeg(40, 30), 40, 30, words), PageImage(jpeg(30, 40), 30, 40)),
            fontFile.inputStream(),
        )
        assertTrue(String(bytes, 0, 5, Charsets.US_ASCII).startsWith("%PDF-"))

        PDDocument.load(bytes).use { doc ->
            assertEquals(2, doc.numberOfPages)
            val first = doc.getPage(0)
            // 40×30 (4:3) A4 yatay oranına yakındır.
            assertEquals(PdfExporter.A4_HEIGHT, first.mediaBox.width, 0.01f)
            assertEquals(PdfExporter.A4_WIDTH, first.mediaBox.height, 0.01f)
            val second = doc.getPage(1)
            assertEquals(PdfExporter.A4_WIDTH, second.mediaBox.width, 0.01f)

            // Her sayfada doğru boyutta, DCTDecode ile sıkıştırılmış bir görüntü var.
            val names = first.resources.xObjectNames.toList()
            assertEquals(1, names.size)
            val image = first.resources.getXObject(names.single()) as PDImageXObject
            assertEquals(40, image.width)
            assertEquals(30, image.height)
            assertTrue(image.stream.filters.contains(COSName.DCT_DECODE))

            // Metin geri okunur; Türkçe karakterler korunur.
            val stripper = object : PDFTextStripper() {
                val positions = ArrayList<Pair<String, TextPosition>>()
                override fun writeString(text: String, textPositions: MutableList<TextPosition>) {
                    super.writeString(text, textPositions)
                    textPositions.filter { it.unicode.isNotBlank() }
                        .forEach { positions.add(text to it) }
                }
            }
            val text = stripper.getText(doc)
            assertTrue(text, text.contains("Merhaba"))
            assertTrue(text, text.contains("dünya"))
            assertTrue(text, text.contains("ışığı"))
            assertTrue(text, text.contains("ÇİÇEK"))

            // Sözcükler kendi kutularına yazılmıştır: ilki sol üstte, ikincisi onun altında.
            // Konumlar, art arda gelen gliflerin sözcüğü oluşturduğu yerin ilk glifinden okunur.
            fun firstGlyph(word: String): TextPosition {
                val p = stripper.positions.map { it.second }
                for (i in 0..p.size - word.length) {
                    if ((word.indices).all { p[i + it].unicode == word[it].toString() }) return p[i]
                }
                error("not found: $word in ${p.map { it.unicode }}")
            }
            assertEquals(0.10f * PdfExporter.A4_HEIGHT, firstGlyph("Merhaba").xDirAdj, 3f)
            assertEquals(0.10f * PdfExporter.A4_HEIGHT, firstGlyph("dünya").xDirAdj, 3f)
            assertEquals(0.20f * PdfExporter.A4_WIDTH, firstGlyph("Merhaba").yDirAdj, 3f)
            assertTrue(firstGlyph("dünya").yDirAdj > firstGlyph("Merhaba").yDirAdj)
            assertTrue(firstGlyph("ışığı").xDirAdj > firstGlyph("dünya").xDirAdj)
        }
    }

    @Test
    fun writesWithoutFontOrText() {
        val bytes = PdfExporter.write(listOf(PageImage(jpeg(20, 20), 20, 20)), null)
        PDDocument.load(bytes).use { doc ->
            assertEquals(1, doc.numberOfPages)
            assertEquals("", PDFTextStripper().getText(doc).trim())
        }
    }

    @Test
    fun unreadableFontStillWritesThePages() {
        // PDFBox'ın okuyamadığı yazı tipi (telefon sistem yazı tiplerinde görülen durum) kaydetmeyi
        // durdurmaz: sayfa görüntüsü yazılır, aranabilir metin katmanı atlanır.
        val garbage = ByteArray(4096) { (it * 31 % 251).toByte() }
        val words = listOf(OcrWord("Merhaba", 0.1f, 0.1f, 0.5f, 0.2f))
        val bytes = PdfExporter.write(
            listOf(PageImage(jpeg(40, 30), 40, 30, words), PageImage(jpeg(20, 20), 20, 20, words)),
            garbage.inputStream(),
        )
        PDDocument.load(bytes).use { doc ->
            assertEquals(2, doc.numberOfPages)
            for (page in 0 until doc.numberOfPages) {
                val names = doc.getPage(page).resources.xObjectNames.toList()
                assertEquals(1, names.size)
                assertEquals(if (page == 0) 40 else 20, (doc.getPage(page).resources.getXObject(names.single()) as PDImageXObject).width)
            }
            assertEquals("", PDFTextStripper().getText(doc).trim())
        }
    }

    @Test
    fun wordsOutsideTheFontAreSkipped() {
        val words = listOf(OcrWord("🙂ok", 0.1f, 0.1f, 0.3f, 0.2f), OcrWord("", 0f, 0f, 0.1f, 0.1f))
        val bytes = PdfExporter.write(listOf(PageImage(jpeg(20, 20), 20, 20, words)), fontFile.inputStream())
        PDDocument.load(bytes).use { doc ->
            val text = PDFTextStripper().getText(doc)
            assertTrue(text, text.contains("ok"))
            assertTrue(text, !text.contains("🙂"))
        }
    }

    companion object {
        private val JPEG = mapOf(
            "40x30" to "/9j/4AAQSkZJRgABAgAAAQABAAD/2wBDAAgGBgcGBQgHBwcJCQgKDBQNDAsLDBkSEw8UHRofHh0aHBwgJC4nICIsIxwcKDcpLDAxNDQ0Hyc5PTgyPC4zNDL/2wBDAQkJCQwLDBgNDRgyIRwhMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjL/wAARCAAeACgDASIAAhEBAxEB/8QAHwAAAQUBAQEBAQEAAAAAAAAAAAECAwQFBgcICQoL/8QAtRAAAgEDAwIEAwUFBAQAAAF9AQIDAAQRBRIhMUEGE1FhByJxFDKBkaEII0KxwRVS0fAkM2JyggkKFhcYGRolJicoKSo0NTY3ODk6Q0RFRkdISUpTVFVWV1hZWmNkZWZnaGlqc3R1dnd4eXqDhIWGh4iJipKTlJWWl5iZmqKjpKWmp6ipqrKztLW2t7i5usLDxMXGx8jJytLT1NXW19jZ2uHi4+Tl5ufo6erx8vP09fb3+Pn6/8QAHwEAAwEBAQEBAQEBAQAAAAAAAAECAwQFBgcICQoL/8QAtREAAgECBAQDBAcFBAQAAQJ3AAECAxEEBSExBhJBUQdhcRMiMoEIFEKRobHBCSMzUvAVYnLRChYkNOEl8RcYGRomJygpKjU2Nzg5OkNERUZHSElKU1RVVldYWVpjZGVmZ2hpanN0dXZ3eHl6goOEhYaHiImKkpOUlZaXmJmaoqOkpaanqKmqsrO0tba3uLm6wsPExcbHyMnK0tPU1dbX2Nna4uPk5ebn6Onq8vP09fb3+Pn6/9oADAMBAAIRAxEAPwD2/pwOtHTgdaOnA60dOB1oAOnA60dOB1o6cDrR04HWgA6cDrRR04HWigA6cDrR04HWjpwKOnAoAOnA60dOB1o6cCjpwKADpwOtFHTgUUAf/9k=",
            "30x40" to "/9j/4AAQSkZJRgABAgAAAQABAAD/2wBDAAgGBgcGBQgHBwcJCQgKDBQNDAsLDBkSEw8UHRofHh0aHBwgJC4nICIsIxwcKDcpLDAxNDQ0Hyc5PTgyPC4zNDL/2wBDAQkJCQwLDBgNDRgyIRwhMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjL/wAARCAAoAB4DASIAAhEBAxEB/8QAHwAAAQUBAQEBAQEAAAAAAAAAAAECAwQFBgcICQoL/8QAtRAAAgEDAwIEAwUFBAQAAAF9AQIDAAQRBRIhMUEGE1FhByJxFDKBkaEII0KxwRVS0fAkM2JyggkKFhcYGRolJicoKSo0NTY3ODk6Q0RFRkdISUpTVFVWV1hZWmNkZWZnaGlqc3R1dnd4eXqDhIWGh4iJipKTlJWWl5iZmqKjpKWmp6ipqrKztLW2t7i5usLDxMXGx8jJytLT1NXW19jZ2uHi4+Tl5ufo6erx8vP09fb3+Pn6/8QAHwEAAwEBAQEBAQEBAQAAAAAAAAECAwQFBgcICQoL/8QAtREAAgECBAQDBAcFBAQAAQJ3AAECAxEEBSExBhJBUQdhcRMiMoEIFEKRobHBCSMzUvAVYnLRChYkNOEl8RcYGRomJygpKjU2Nzg5OkNERUZHSElKU1RVVldYWVpjZGVmZ2hpanN0dXZ3eHl6goOEhYaHiImKkpOUlZaXmJmaoqOkpaanqKmqsrO0tba3uLm6wsPExcbHyMnK0tPU1dbX2Nna4uPk5ebn6Onq8vP09fb3+Pn6/9oADAMBAAIRAxEAPwD0zpwOtHTgdaOnA60dOB1oAOnA60dOBR04HWjpwKADpwOtHTgdaOnA60dOB1oAOnA60dOBR04HWjpwKADpwOtHTgdaKKADpwOtHTgUUUAf/9k=",
            "20x20" to "/9j/4AAQSkZJRgABAgAAAQABAAD/2wBDAAgGBgcGBQgHBwcJCQgKDBQNDAsLDBkSEw8UHRofHh0aHBwgJC4nICIsIxwcKDcpLDAxNDQ0Hyc5PTgyPC4zNDL/2wBDAQkJCQwLDBgNDRgyIRwhMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjL/wAARCAAUABQDASIAAhEBAxEB/8QAHwAAAQUBAQEBAQEAAAAAAAAAAAECAwQFBgcICQoL/8QAtRAAAgEDAwIEAwUFBAQAAAF9AQIDAAQRBRIhMUEGE1FhByJxFDKBkaEII0KxwRVS0fAkM2JyggkKFhcYGRolJicoKSo0NTY3ODk6Q0RFRkdISUpTVFVWV1hZWmNkZWZnaGlqc3R1dnd4eXqDhIWGh4iJipKTlJWWl5iZmqKjpKWmp6ipqrKztLW2t7i5usLDxMXGx8jJytLT1NXW19jZ2uHi4+Tl5ufo6erx8vP09fb3+Pn6/8QAHwEAAwEBAQEBAQEBAQAAAAAAAAECAwQFBgcICQoL/8QAtREAAgECBAQDBAcFBAQAAQJ3AAECAxEEBSExBhJBUQdhcRMiMoEIFEKRobHBCSMzUvAVYnLRChYkNOEl8RcYGRomJygpKjU2Nzg5OkNERUZHSElKU1RVVldYWVpjZGVmZ2hpanN0dXZ3eHl6goOEhYaHiImKkpOUlZaXmJmaoqOkpaanqKmqsrO0tba3uLm6wsPExcbHyMnK0tPU1dbX2Nna4uPk5ebn6Onq8vP09fb3+Pn6/9oADAMBAAIRAxEAPwDz7pwOtHTgdaOnA60dOB1oAOBxRRwOKKADovFHReKKKAFAGKKKKAP/2Q==",
        )
    }
}
