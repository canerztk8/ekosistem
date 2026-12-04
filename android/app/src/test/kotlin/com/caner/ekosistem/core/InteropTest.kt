package com.caner.ekosistem.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress

/**
 * İki uygulamanın birbirine karşı sınanması: Rust çekirdeği (masaüstünün kullandığı kod)
 * ile Android'in Kotlin katmanı gerçek TLS üzerinden konuşturulur.
 *
 * Varsayılan olarak atlanır. Çalıştırmak için:
 *   cargo build -p ekosistem-core --example interop
 *   gradle testDebugUnitTest -Deks.interop=1 -Deks.rustExe=<interop.exe yolu>
 */
class InteropTest {
    private val enabled = System.getProperty("eks.interop") == "1"
    private val exe: String? = System.getProperty("eks.rustExe")?.takeIf { it.isNotBlank() }
    private val work = File(System.getProperty("eks.dir") ?: System.getProperty("java.io.tmpdir"), "eks-interop")
        .apply { mkdirs() }
    private val loopback = InetAddress.getLoopbackAddress()

    private fun requireTool(): String {
        assumeTrue("interop devre dışı (-Deks.interop=1 gerekir)", enabled)
        assumeTrue("interop.exe yolu gerekir (-Deks.rustExe=...)", exe != null)
        return exe!!
    }

    /** Rust gönderici -> Kotlin alıcı: eşleşme, PIN ve akış aktarımı. */
    @Test
    fun rustClientSendsToKotlinReceiver() {
        val tool = requireTool()
        val pinFile = File(work, "kotlin-pin.txt").apply { delete() }
        val inbox = File(work, "kotlin-inbox").apply {
            deleteRecursively()
            mkdirs()
        }
        val hooks = object : ReceiveServer.Hooks {
            override fun onPairRequest(peerName: String, pin: String) {
                assertEquals("Rust-Bilgisayar", peerName)
                pinFile.writeText(pin)
            }

            // Birlikte çalışabilirlik testi: doğrulama kodu otomatik onaylanır.
            override fun onPairVerify(peerName: String, code: String): Boolean {
                File(inbox.parentFile, "verify-code.txt").writeText(code)
                return true
            }
        }
        val phone = Identity.loadOrCreate(File(work, "kotlin-phone"), "Kotlin-Telefon")
        val peers = PeerStore.load(File(work, "kotlin-phone"))
        val server = ReceiveServer.start(phone, peers, DirSinkFactory(inbox), hooks, 43125)
        try {
            val port = server.listeningPort.toString()
            val rustDir = File(work, "rust-client").apply { mkdirs() }.absolutePath
            runTool(tool, "send-start", rustDir, "127.0.0.1", port)
            val pin = waitFile(pinFile, 10_000)
            val payload = ByteArray(2_000_003) { ((it * 7) and 0xff).toByte() }
            val src = File(work, "rust-payload.bin").apply { writeBytes(payload) }
            val out = runTool(tool, "send", rustDir, "127.0.0.1", port, pin, src.absolutePath)
            assertTrue(out, out.contains("sent 1 files"))
            val files = inbox.listFiles().orEmpty()
            assertEquals(1, files.size)
            assertArrayEquals(payload, File(inbox, "rust-payload.bin").readBytes())
            assertTrue(peers.all().single().name == "Rust-Bilgisayar")
        } finally {
            server.stop()
        }
    }

    /** Kotlin gönderici -> Rust alıcı (masaüstü uygulamasının sunucu kodu). */
    @Test
    fun kotlinSenderSendsToRustServer() {
        val tool = requireTool()
        val rustDir = File(work, "rust-pc").apply {
            deleteRecursively()
            mkdirs()
        }
        val inbox = File(work, "rust-inbox").apply {
            deleteRecursively()
            mkdirs()
        }
        val recv = ProcessBuilder(tool, "recv", rustDir.absolutePath, "43126", inbox.absolutePath, "90")
            .redirectErrorStream(true)
            .start()
        try {
            val port = waitFile(File(rustDir, "port.txt"), 15_000).trim().toInt()
            val me = Identity.loadOrCreate(File(work, "kotlin-phone-2"), "Kotlin-Telefon")
            val unpinned = Sender(Https.newPairingClient(), loopback, port, null)
            unpinned.pairStart(me)
            val pin = waitFile(File(rustDir, "pin.txt"), 10_000)
            unpinned.pair(me, pin)
            val paired = unpinned.confirmPair(me)
            val payload = ByteArray(1_500_007) { ((it * 13) and 0xff).toByte() }
            val sender = Sender(Https.newClient(paired.remoteCertFp), loopback, port, paired.peer.secret)
            val summary = sender.send(
                listOf(Outgoing("telefon-not.txt", payload.size.toLong(), "text/plain") { payload.inputStream() }),
            )
            assertEquals(payload.size.toLong(), summary.totalBytes)
            val text = waitFile(File(rustDir, "received.txt"), 10_000)
            assertTrue(text, text.startsWith("Kotlin-Telefon"))
            assertArrayEquals(payload, File(inbox, "telefon-not.txt").readBytes())
        } finally {
            recv.destroy()
        }
    }
}
