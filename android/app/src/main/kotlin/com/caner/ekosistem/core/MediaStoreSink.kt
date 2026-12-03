package com.caner.ekosistem.core

import android.content.ContentResolver
import android.content.ContentValues
import android.net.Uri
import android.provider.MediaStore
import java.io.IOException
import java.io.OutputStream

/** Alınan dosyaları MediaStore'a yazar: resimler Galeri'de, diğerleri İndirilenler/Ekosistem altında. */
class MediaStoreSinkFactory(private val resolver: ContentResolver) : ReceiveServer.SinkFactory {
    override fun create(name: String, mime: String, size: Long): ReceiveServer.Sink =
        MediaStoreSink(resolver, name, mime)
}

class MediaStoreSink(
    private val resolver: ContentResolver,
    name: String,
    mime: String,
) : ReceiveServer.Sink {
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
    }
}
