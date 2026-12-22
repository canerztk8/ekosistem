package com.caner.ekosistem.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.json.JSONObject
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.util.concurrent.TimeUnit

/**
 * Gerçek TLS üzerinde uçtan uca deneme: alıcı (NanoHTTPD) ve gönderici (OkHttp) aynı
 * protokolü konuşur; PIN eşleşmesi, sertifika sabitleme ve aktarım doğrulanır.
 */
class LoopbackTest {
    private val loopback = InetAddress.getLoopbackAddress()

    @Test
    fun pairSendAndVerify() {
        val dir = tempDir()
        val phone = Identity.loadOrCreate(File(dir, "phone"), "Telefonum")
        val pc = Identity.loadOrCreate(File(dir, "pc"), "Bilgisayar")
        val peers = PeerStore.load(File(dir, "phone"))
        val hooks = Recorder()
        val server = ReceiveServer.start(phone, peers, DirSinkFactory(File(dir, "inbox")), hooks)
        try {
            val port = server.listeningPort
            assertTrue(port > 0)

            // Eşleşme: kod alıcıda gösterilir, başlatan taraf kodu gönderir.
            val unpinned = Sender(Https.newPairingClient(), loopback, port, null)
            val info = unpinned.info(phone.id)
            assertEquals(phone.id, info.id)
            assertEquals("Telefonum", info.name)
            assertEquals("android", info.platform)
            assertFalse(info.paired)
            unpinned.pairStart(pc)
            val (fromName, pin) = hooks.pins.poll(5, TimeUnit.SECONDS)!!
            assertEquals("Bilgisayar", fromName)
            assertEquals(6, pin.length)

            val wrongPin = if (pin == "000000") "111111" else "000000"
            val wrong = assertThrows(SenderException::class.java) { unpinned.pair(pc, wrongPin) }
            assertEquals(401, wrong.status)

            // v2: PIN karşılığında sır değil doğrulama kodu verilir; eşleşme kod onaylanınca tamamlanır.
            val code = unpinned.pair(pc, pin)
            assertEquals(6, code.length)
            assertTrue(peers.get(pc.id) == null)
            val paired = unpinned.confirmPair(pc)
            assertEquals(code, hooks.verifies.poll(5, TimeUnit.SECONDS)!!.second)
            assertEquals(phone.fingerprint, paired.remoteCertFp)
            assertTrue(peers.get(pc.id) != null)
            // `?peer=` ile sorulan kimlik gönderenin kendisidir; alıcı onu eşleşmiş saymalı.
            assertTrue(unpinned.info(pc.id).paired)

            // Aynı kod ikinci kez kullanılamaz.
            val reuse = assertThrows(SenderException::class.java) { unpinned.pair(pc, pin) }
            assertEquals(401, reuse.status)

            // Eşleşmiş, sabitlenmiş istemci ile gönderim.
            val sender = Sender(Https.newClient(paired.remoteCertFp), loopback, port, paired.peer.secret)
            val payload = ByteArray(3 * 1024 * 1024 + 7) { ((it * 31) and 0xff).toByte() }
            val progress = ArrayList<Long>()
            val summary = sender.send(
                listOf(
                    Outgoing("not:lar.txt", payload.size.toLong(), "text/plain") { payload.inputStream() },
                    Outgoing("küçük.bin", 10, "application/octet-stream") { ByteArray(10).inputStream() },
                ),
            ) { p -> progress.add(p.totalSent) }
            assertEquals(listOf("not:lar.txt", "küçük.bin"), summary.files)
            assertEquals(payload.size + 10L, summary.totalBytes)
            val (recvName, files) = hooks.received.poll(5, TimeUnit.SECONDS)!!
            assertEquals("Bilgisayar", recvName)
            assertEquals(2, files.size)
            assertArrayEquals(payload, File(files[0].location).readBytes())
            assertEquals(10L, files[1].size)
            assertTrue(hooks.sawProgress)
            assertEquals(payload.size + 10L, progress.last())
            val inbox = File(dir, "inbox")
            assertTrue(inbox.listFiles().orEmpty().none { it.name.endsWith(".part") })
            assertEquals(2, inbox.listFiles()!!.size)

            // Yanlış parmak izi reddedilir.
            val badPinned = Sender(Https.newClient("ab".repeat(32)), loopback, port, paired.peer.secret)
            assertThrows(Exception::class.java) { badPinned.info(phone.id) }

            // Sır olmadan korumalı uç noktalar kapalıdır.
            val anonymous = Sender(Https.newClient(paired.remoteCertFp), loopback, port, null)
            val denied = assertThrows(SenderException::class.java) {
                anonymous.send(listOf(Outgoing("a.txt", 1, "text/plain") { byteArrayOf(1).inputStream() }))
            }
            assertEquals(401, denied.status)

            // Pano metni.
            sender.sendClipboard("merhaba")
            assertEquals("Bilgisayar:merhaba", hooks.clipboards.poll(5, TimeUnit.SECONDS))
        } finally {
            server.stop()
        }
    }

    @Test
    fun truncatedUploadLeavesNoFile() {
        val dir = tempDir()
        val phone = Identity.loadOrCreate(File(dir, "phone"), "Telefonum")
        val pc = Identity.loadOrCreate(File(dir, "pc"), "Bilgisayar")
        val peers = PeerStore.load(File(dir, "phone-peers"))
        val hooks = Recorder()
        val server = ReceiveServer.start(phone, peers, DirSinkFactory(File(dir, "inbox")), hooks)
        try {
            val port = server.listeningPort
            val unpinned = Sender(Https.newPairingClient(), loopback, port, null)
            unpinned.pairStart(pc)
            val pin = hooks.pins.poll(5, TimeUnit.SECONDS)!!.second
            unpinned.pair(pc, pin)
            val paired = unpinned.confirmPair(pc)
            val sender = Sender(Https.newClient(paired.remoteCertFp), loopback, port, paired.peer.secret)
            // İlan edilen boyut gönderilenden büyük: akış erken biter, alıcı dosyayı bırakmaz.
            val lies = Outgoing("buyuk.bin", 100_000, "application/octet-stream") { ByteArray(10).inputStream() }
            assertThrows(Exception::class.java) { sender.send(listOf(lies)) }
            Thread.sleep(300)
            val inbox = File(dir, "inbox")
            assertTrue(inbox.listFiles().orEmpty().joinToString { it.name }, inbox.listFiles().orEmpty().isEmpty())
            assertTrue(hooks.received.isEmpty())
        } finally {
            server.stop()
        }
    }

    @Test
    fun cancelledUploadLeavesNoFile() {
        val dir = tempDir()
        val phone = Identity.loadOrCreate(File(dir, "phone"), "Telefonum")
        val pc = Identity.loadOrCreate(File(dir, "pc"), "Bilgisayar")
        val peers = PeerStore.load(File(dir, "phone-peers"))
        val hooks = Recorder()
        val server = ReceiveServer.start(phone, peers, DirSinkFactory(File(dir, "inbox")), hooks)
        try {
            val port = server.listeningPort
            val unpinned = Sender(Https.newPairingClient(), loopback, port, null)
            unpinned.pairStart(pc)
            val pin = hooks.pins.poll(5, TimeUnit.SECONDS)!!.second
            unpinned.pair(pc, pin)
            val paired = unpinned.confirmPair(pc)
            val sender = Sender(Https.newClient(paired.remoteCertFp), loopback, port, paired.peer.secret)
            // İlk ilerleme bildirimi geldiğinde kullanıcı gönderimi iptal eder.
            val payload = ByteArray(4 * 1024 * 1024)
            val film = Outgoing("film.mkv", 50L shl 20, "video/x-matroska") { payload.inputStream() }
            assertThrows(Sender.Cancelled::class.java) {
                sender.send(listOf(film)) { sender.cancel() }
            }
            val (fromName, failedName) = hooks.failed.poll(5, TimeUnit.SECONDS)!!
            assertEquals("Bilgisayar", fromName)
            assertEquals("film.mkv", failedName)
            Thread.sleep(300)
            assertTrue(File(dir, "inbox").listFiles().orEmpty().isEmpty())
            assertTrue(hooks.received.isEmpty())
        } finally {
            server.stop()
        }
    }

    @Test
    fun repeatedPairRequestsAreLimited() {
        val dir = tempDir()
        val phone = Identity.loadOrCreate(File(dir, "phone"), "Telefonum")
        val pc = Identity.loadOrCreate(File(dir, "pc"), "Bilgisayar")
        val server = ReceiveServer.start(phone, PeerStore.load(File(dir, "peers")), DirSinkFactory(File(dir, "inbox")), Recorder())
        try {
            val sender = Sender(Https.newPairingClient(), loopback, server.listeningPort, null)
            repeat(ReceiveServer.MAX_PAIR_STARTS_PER_IP) { sender.pairStart(pc) }
            val blocked = assertThrows(SenderException::class.java) { sender.pairStart(pc) }
            assertEquals(429, blocked.status)
            assertEquals(SendError.TOO_MANY_REQUESTS, blocked.kind)
            // Geçersiz ad reddedilir.
            val nameless = Identity(pc.id, "", pc.cert, pc.key)
            val bad = assertThrows(SenderException::class.java) { sender.pairStart(nameless) }
            assertEquals(400, bad.status)
        } finally {
            server.stop()
        }
    }

    /** Eski istemciler taahhüt (commit) göndermez; eşleşme güncelleme hatasıyla reddedilir. */
    @Test
    fun pairingWithoutCommitIsRejectedAsOutdated() {
        val dir = tempDir()
        val phone = Identity.loadOrCreate(File(dir, "phone"), "Telefonum")
        val pc = Identity.loadOrCreate(File(dir, "pc"), "Bilgisayar")
        val hooks = Recorder()
        val server = ReceiveServer.start(phone, PeerStore.load(File(dir, "peers")), DirSinkFactory(File(dir, "inbox")), hooks)
        try {
            val sender = Sender(Https.newPairingClient(), loopback, server.listeningPort, null)
            sender.pairStart(pc)
            val pin = hooks.pins.poll(5, TimeUnit.SECONDS)!!.second
            val body = JSONObject()
                .put("id", pc.id).put("name", "Bilgisayar").put("platform", "windows")
                .put("pin", pin).put("certFp", pc.fingerprint)
                .toString().toRequestBody("application/json".toMediaTypeOrNull())
            val request = Request.Builder().url("https://127.0.0.1:${server.listeningPort}/v1/pair").post(body).build()
            Https.newPairingClient().newCall(request).execute().use { response ->
                assertEquals(400, response.code)
                assertTrue(response.body!!.string().contains("updateRequired"))
            }
            // Geçersiz parmak izi de kabul edilmez.
            val badFp = JSONObject()
                .put("id", pc.id).put("name", "Bilgisayar").put("platform", "windows")
                .put("pin", pin).put("certFp", "not-a-fingerprint")
                .put("commit", "00".repeat(32))
                .toString().toRequestBody("application/json".toMediaTypeOrNull())
            val request2 = Request.Builder().url("https://127.0.0.1:${server.listeningPort}/v1/pair").post(badFp).build()
            Https.newPairingClient().newCall(request2).execute().use { response ->
                assertEquals(400, response.code)
                assertTrue(response.body!!.string().contains("badRequest"))
            }
        } finally {
            server.stop()
        }
    }

    /** Kullanıcı doğrulama kodunu onaylamazsa eşleşme yapılmaz ve kayıt oluşmaz. */
    @Test
    fun pairingNeedsUserConfirmation() {
        val dir = tempDir()
        val phone = Identity.loadOrCreate(File(dir, "phone"), "Telefonum")
        val pc = Identity.loadOrCreate(File(dir, "pc"), "Bilgisayar")
        val peers = PeerStore.load(File(dir, "peers"))
        val hooks = Recorder().apply { confirmCodes = false }
        val server = ReceiveServer.start(phone, peers, DirSinkFactory(File(dir, "inbox")), hooks)
        try {
            val sender = Sender(Https.newPairingClient(), loopback, server.listeningPort, null)
            sender.pairStart(pc)
            val pin = hooks.pins.poll(5, TimeUnit.SECONDS)!!.second
            sender.pair(pc, pin)
            val rejected = assertThrows(Sender.Declined::class.java) { sender.confirmPair(pc) }
            assertTrue(peers.all().isEmpty())
        } finally {
            server.stop()
        }
    }

    /** Beş hatalı PIN'den sonra eşleşme 10 dakika kapatılır. */
    @Test
    fun wrongPinsAreLimited() {
        val dir = tempDir()
        val phone = Identity.loadOrCreate(File(dir, "phone"), "Telefonum")
        val pc = Identity.loadOrCreate(File(dir, "pc"), "Bilgisayar")
        val hooks = Recorder()
        val server = ReceiveServer.start(phone, PeerStore.load(File(dir, "peers")), DirSinkFactory(File(dir, "inbox")), hooks)
        try {
            val sender = Sender(Https.newPairingClient(), loopback, server.listeningPort, null)
            sender.pairStart(pc)
            val pin = hooks.pins.poll(5, TimeUnit.SECONDS)!!.second
            val wrong = if (pin == "000000") "111111" else "000000"
            repeat(ReceiveServer.MAX_FAILED_PINS) {
                assertEquals(401, assertThrows(SenderException::class.java) { sender.pair(pc, wrong) }.status)
            }
            // Altıncı hata sınırı aşar; sonrasında eşleşme başlatma bile reddedilir.
            assertThrows(SenderException::class.java) { sender.pair(pc, wrong) }
            val blocked = assertThrows(SenderException::class.java) { sender.pairStart(pc) }
            assertEquals(429, blocked.status)
        } finally {
            server.stop()
        }
    }
}
