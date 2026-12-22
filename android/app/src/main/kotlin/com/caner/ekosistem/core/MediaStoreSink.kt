package com.caner.ekosistem.core

import android.content.ContentResolver
import android.content.ContentValues
import android.net.Uri
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import java.io.File
import java.io.IOException
import java.io.OutputStream

/**
 * Alınan dosyaları MediaStore'a yazar: resimler Galeri'de, diğerleri İndirilenler/Ekosistem altında.
 * `storageDir` boş alan denetimi için kullanılır (dosyalar paylaşılan depolamaya gider).
 */
class MediaStoreSinkFactory(
    private val resolver: ContentResolver,
    private val storageDir: File = Environment.getExternalStorageDirectory(),
) : ReceiveServer.SinkFactory {
    override fun create(name: String, mime: String, size: Long): ReceiveServer.Sink =
        try {
            MediaStoreSink(resolver, name, storageMime(name, mime))
        } catch (e: Exception) {
            // Bazı türler (ör. çalma listesi) Müzik/Resimler'e kabul edilmez; dosya İndirilenler'e yazılır.
            MediaStoreSink(resolver, name, BINARY)
        }

    override fun freeBytes(): Long? = runCatching { StatFs(storageDir.path).availableBytes }.getOrNull()

    /**
     * MediaStore, dosya adının uzantısı türle uyuşmazsa ada kendi uzantısını ekler ("not.log" →
     * "not.log.txt"). Bu yüzden tür uzantıdan bulunur; uzantı yoksa bildirilen tür kullanılır.
     */
    private fun storageMime(name: String, mime: String): String {
        val extension = name.substringAfterLast('.', "").lowercase()
        if (extension.isEmpty()) return mime.substringBefore(';').trim().ifEmpty { BINARY }
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: BINARY
    }

    private companion object {
        const val BINARY = "application/octet-stream"
    }
}

class MediaStoreSink(
    private val resolver: ContentResolver,
    name: String,
    mime: String,
) : ReceiveServer.Sink {
    override val storedMime: String = mime
    private val uri: Uri
    private val out: OutputStream
    private var closed = false
    override var written: Long = 0
    override val stream: OutputStream get() = out

    init {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath(mime))
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        uri = resolver.insert(collection(mime), values) ?: throw IOException("could not create the file")
        out = resolver.openOutputStream(uri) ?: run {
            runCatching { resolver.delete(uri, null, null) }
            throw IOException("could not open the file")
        }
    }

    override fun commit() {
        out.flush()
        closeQuietly()
        resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
    }

    override fun delete() {
        closeQuietly()
        runCatching { resolver.delete(uri, null, null) }
    }

    override fun close() = closeQuietly()

    private fun closeQuietly() {
        if (!closed) {
            closed = true
            runCatching { out.close() }
        }
    }

    override fun location(): String = uri.toString()

    companion object {
        /**
         * Uygulama çökmesi ya da işlemi öldürülmesi nedeniyle `IS_PENDING=1` kalan satırları siler.
         * Yalnızca bu uygulamanın klasörlerindeki (…/Ekosistem) satırlara dokunur; diğer uygulamaların
         * bekleyen kayıtları kendi işlemleri tamamlanana kadar kalır.
         */
        fun deleteOrphans(resolver: ContentResolver) {
            for ((collection, path) in COLLECTIONS) {
                runCatching {
                    resolver.delete(
                        collection,
                        "${MediaStore.MediaColumns.IS_PENDING}=1 AND ${MediaStore.MediaColumns.RELATIVE_PATH}=?",
                        arrayOf(path),
                    )
                }
            }
        }

        fun collection(mime: String): Uri = when {
            mime.startsWith("image/") -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            mime.startsWith("video/") -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            mime.startsWith("audio/") -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            else -> MediaStore.Downloads.EXTERNAL_CONTENT_URI
        }

        fun relativePath(mime: String): String = when {
            mime.startsWith("image/") -> "Pictures/Ekosistem"
            mime.startsWith("video/") -> "Movies/Ekosistem"
            mime.startsWith("audio/") -> "Music/Ekosistem"
            else -> "Download/Ekosistem"
        }

        /** MediaStore, RELATIVE_PATH değerini sonunda `/` olacak biçimde saklar. */
        private val COLLECTIONS = listOf(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI to "Pictures/Ekosistem/",
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI to "Movies/Ekosistem/",
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI to "Music/Ekosistem/",
            MediaStore.Downloads.EXTERNAL_CONTENT_URI to "Download/Ekosistem/",
        )
    }
}
