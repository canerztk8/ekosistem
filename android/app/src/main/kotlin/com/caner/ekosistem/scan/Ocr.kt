package com.caner.ekosistem.scan

import android.graphics.Bitmap
import android.graphics.Rect
import com.caner.ekosistem.core.scan.OcrWord
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/** Metin tanıma (ML Kit, Latin alfabeleri). Model uygulamanın içinde; internet gerekmez. */
object Ocr {
    private val recognizer by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }

    /**
     * Sayfadaki sözcükleri ve kutularını (görüntüye göre 0–1) döndürür. Tanıma başarısız olursa boş
     * sonuç döner: belge yine kaydedilir, yalnız aranamaz olur.
     */
    suspend fun recognize(bitmap: Bitmap): OcrResult = suspendCancellableCoroutine { cont ->
        val width = bitmap.width
        val height = bitmap.height
        recognizer.process(InputImage.fromBitmap(bitmap, 0))
            .addOnSuccessListener { text ->
                val words = ArrayList<OcrWord>()
                val lines = ArrayList<String>()
                for (block in text.textBlocks) {
                    for (line in block.lines) {
                        if (line.text.isNotBlank()) lines.add(line.text.trim())
                        for (element in line.elements) {
                            val box: Rect? = element.boundingBox
                            if (box == null || element.text.isBlank()) continue
                            words.add(
                                OcrWord(
                                    text = element.text,
                                    left = box.left / width.toFloat(),
                                    top = box.top / height.toFloat(),
                                    right = box.right / width.toFloat(),
                                    bottom = box.bottom / height.toFloat(),
                                ),
                            )
                        }
                    }
                }
                if (cont.isActive) cont.resume(OcrResult(words, lines.joinToString("\n")))
            }
            .addOnFailureListener {
                if (cont.isActive) cont.resume(OcrResult(emptyList(), ""))
            }
    }

    fun close() {
        runCatching { recognizer.close() }
    }
}
