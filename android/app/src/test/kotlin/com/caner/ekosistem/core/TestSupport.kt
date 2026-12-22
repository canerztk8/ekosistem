package com.caner.ekosistem.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.LinkedBlockingQueue

/** Geçici klasöre yazan alıcı (test); `.part` üzerinden taşınır, tıpkı masaüstü uygulaması gibi. */
internal class DirSink(private val part: File, private val target: File) : ReceiveServer.Sink {
    override val stream: OutputStream = FileOutputStream(part)
    override var written: Long = 0

    override fun commit() {
        stream.close()
        target.delete()
        part.renameTo(target)
    }

    override fun delete() {
        runCatching { stream.close() }
        part.delete()
        target.delete()
    }

    override fun close() {
        runCatching { stream.close() }
    }

    override fun location(): String = target.absolutePath
}

internal class DirSinkFactory(private val dir: File, private val free: Long? = null) : ReceiveServer.SinkFactory {
    override fun freeBytes(): Long? = free

    override fun create(name: String, mime: String, size: Long): ReceiveServer.Sink {
        dir.mkdirs()
        return DirSink(File(dir, "$name.part"), File(dir, name))
    }
}

/** Olayları kuyruğa yazan kanca; testler kuyruktan bekler. */
internal class Recorder : ReceiveServer.Hooks {
    val pins = LinkedBlockingQueue<Pair<String, String>>()
    val verifies = LinkedBlockingQueue<Pair<String, String>>()
    val received = LinkedBlockingQueue<Pair<String, List<ReceiveServer.ReceivedFile>>>()
    val clipboards = LinkedBlockingQueue<String>()
    val failed = LinkedBlockingQueue<Pair<String, String>>()
    val unpaired = LinkedBlockingQueue<String>()

    /** Test, kullanıcının kodu onaylamadığı durumu simüle etmek için kapatabilir. */
    @Volatile
    var confirmCodes = true

    @Volatile
    var sawProgress = false

    override fun onPairRequest(peerName: String, pin: String) {
        pins.add(peerName to pin)
    }

    override fun onPairVerify(peerName: String, code: String): Boolean {
        verifies.add(peerName to code)
        return confirmCodes
    }

    override fun onUnpaired(peer: Peer) {
        unpaired.add(peer.id)
    }

    override fun onReceived(peerName: String, files: List<ReceiveServer.ReceivedFile>) {
        received.add(peerName to files)
    }

    override fun onClipboard(peerName: String, text: String) {
        clipboards.add("$peerName:$text")
    }

    override fun onFailed(peerName: String, fileName: String) {
        failed.add(peerName to fileName)
    }

    override fun onProgress(peerName: String, fileName: String, received: Long, size: Long) {
        sawProgress = sawProgress || received > 0
    }
}

internal fun tempDir(): File = java.nio.file.Files.createTempDirectory("eks-test").toFile()

/** Dosya oluşana ya da süresi dolana dek bekler; içeriğini döndürür. */
internal fun waitFile(file: File, timeoutMs: Long): String {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
        val text = file.takeIf { it.exists() && it.length() > 0 }?.readText()?.trim()
        if (!text.isNullOrEmpty()) return text
        Thread.sleep(100)
    }
    throw IOException("${file.name} zamanında oluşmadı")
}

/** Komutu çalıştırır; başarısız olsa çıktısıyla birlikte hataya düşer. */
internal fun runTool(vararg args: String): String {
    val proc = ProcessBuilder(*args).redirectErrorStream(true).start()
    val out = proc.inputStream.bufferedReader().readText()
    val code = proc.waitFor()
    assertEquals("araç çıktısı:\n$out", 0, code)
    return out
}
