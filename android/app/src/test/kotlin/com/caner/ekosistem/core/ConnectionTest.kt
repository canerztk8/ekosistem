package com.caner.ekosistem.core

import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.util.concurrent.TimeUnit

/** Eşleşmenin iki tarafta tutarlı kalması ve bağlantının dayanıklılığı (gerçek TLS üzerinde). */
class ConnectionTest {
    private val loopback = InetAddress.getLoopbackAddress()
    private val dir = tempDir()
    private val phone = Identity.loadOrCreate(File(dir, "phone"), "Telefonum")
    private val pc = Identity.loadOrCreate(File(dir, "pc"), "Bilgisayar")
    private val peers = PeerStore.load(File(dir, "phone"))
    private val hooks = Recorder()
    private val inbox = File(dir, "inbox")
    private var server = ReceiveServer.start(phone, peers, DirSinkFactory(inbox), hooks)
    private val locator = Locator(pc.id)
    private val at get() = Endpoint(loopback, server.listeningPort)

    @After
    fun stop() = server.stop()

    private fun pair(me: Identity = pc): Peer {
        val sender = Sender(Https.newPairingClient(), loopback, server.listeningPort, null)
        sender.pairStart(me)
        sender.pair(me, hooks.pins.poll(5, TimeUnit.SECONDS)!!.second)
        return sender.confirmPair(me).peer
    }

    private fun connect(peer: Peer) = Sender(Https.newClient(peer.fingerprint), loopback, server.listeningPort, peer.secret)

    private fun text(name: String, body: String) = Outgoing(name, body.toByteArray().size.toLong(), "text/plain") { body.byteInputStream() }

    @Test
    fun unpairingIsNoticedByTheOtherSide() {
        val peer = pair()
        assertEquals(Located.Ready(at), locator.locatePaired(peer, listOf(at)))
        connect(peer).unpair()
        assertEquals(pc.id, hooks.unpaired.poll(5, TimeUnit.SECONDS))
        assertNull(peers.get(pc.id))
        // "Eşleşmiş" görünüp gönderimi reddedilen cihaz artık gönderimden önce anlaşılır.
        assertEquals(Located.PairingLost, locator.locatePaired(peer, listOf(at)))
        val refused = assertThrows(SenderException::class.java) { connect(peer).send(listOf(text("a.txt", "a"))) }
        assertEquals(SendError.PAIRING_LOST, refused.kind)
        assertTrue(refused.needsPairing)
    }

    @Test
    fun renewedCertificateIsReportedAsLostPairing() {
        val peer = pair().copy(fingerprint = "ab".repeat(32))
        val changed = assertThrows(SenderException::class.java) { connect(peer).health() }
        assertEquals(SendError.CERT_CHANGED, changed.kind)
        assertEquals(Located.PairingLost, locator.locatePaired(peer, listOf(at)))
        // Adres başka bir cihaza geçmişse eşleşme kaybolmuş sayılmaz.
        assertEquals(Located.NotFound, locator.locatePaired(peer.copy(id = "baska"), listOf(at)))
    }

    @Test
    fun reachableAddressIsChosenAmongDeadOnes() {
        val peer = pair()
        val dead = Endpoint(loopback, 1)
        assertEquals(Located.Ready(at), locator.locatePaired(peer, listOf(dead, at)))
        assertEquals(at, locator.locate(phone.id, listOf(dead, at)))
        assertNull(locator.locate("baska", listOf(dead, at)))
        assertEquals(Located.NotFound, locator.locatePaired(peer, listOf(dead)))
        assertEquals(Located.NotFound, locator.locatePaired(peer, emptyList()))
    }

    @Test
    fun newPairRequestReplacesTheOldCode() {
        val sender = Sender(Https.newPairingClient(), loopback, server.listeningPort, null)
        sender.pairStart(pc)
        val old = hooks.pins.poll(5, TimeUnit.SECONDS)!!.second
        sender.pairStart(pc)
        val fresh = hooks.pins.poll(5, TimeUnit.SECONDS)!!.second
        if (old != fresh) assertEquals(401, assertThrows(SenderException::class.java) { sender.pair(pc, old) }.status)
        assertEquals(6, sender.pair(pc, fresh).length)
    }

    @Test
    fun anotherPairedDeviceCannotTouchATransfer() {
        val owner = pair()
        val other = pair(Identity.loadOrCreate(File(dir, "other"), "Tablet"))
        val client = Https.newClient(owner.fingerprint)
        fun post(path: String, secret: String, body: String = "") = client.newCall(
            Request.Builder().url("https://127.0.0.1:${server.listeningPort}$path").header("Authorization", "Bearer $secret")
                .post(body.toRequestBody("application/json".toMediaTypeOrNull())).build(),
        ).execute().use { it.code to it.body!!.string() }

        val prepared = post("/v1/transfer/prepare", owner.secret, """{"files":[{"id":"f0","name":"a","size":1,"mime":"x/y"}]}""")
        val tid = org.json.JSONObject(prepared.second).getString("transferId")
        assertEquals(404, post("/v1/transfer/$tid/cancel", other.secret).first)
        assertEquals(404, post("/v1/transfer/$tid/done", other.secret).first)
        assertEquals(200, post("/v1/transfer/$tid/cancel", owner.secret).first)
        // Bozuk listeler: yinelenen kimlik ve negatif boyut.
        val twice = """{"files":[{"id":"f0","name":"a","size":1,"mime":"x/y"},{"id":"f0","name":"b","size":1,"mime":"x/y"}]}"""
        assertEquals(400, post("/v1/transfer/prepare", owner.secret, twice).first)
        assertEquals(400, post("/v1/transfer/prepare", owner.secret, """{"files":[{"id":"f0","name":"a","size":-1,"mime":"x/y"}]}""").first)
    }

    /** Gövdesi okunmadan reddedilen istek, aynı bağlantıdaki sonraki isteği bozmamalı. */
    @Test
    fun rejectedBodyDoesNotCorruptTheNextRequest() {
        val client = Https.newClient(phone.fingerprint)
        repeat(3) {
            val body = """{"text":"${"x".repeat(50_000)}"}""".toRequestBody("application/json".toMediaTypeOrNull())
            val rejected = Request.Builder().url("https://127.0.0.1:${server.listeningPort}/v1/clipboard")
                .header("Authorization", "Bearer yanlis").post(body).build()
            client.newCall(rejected).execute().use { assertEquals(401, it.code) }
            val info = Request.Builder().url("https://127.0.0.1:${server.listeningPort}/v1/info").build()
            client.newCall(info).execute().use { assertEquals(200, it.code) }
        }
    }

    @Test
    fun fullStorageIsExplained() {
        val peer = pair()
        server.stop()
        server = ReceiveServer.start(phone, peers, DirSinkFactory(inbox, free = 1000), hooks)
        val full = assertThrows(SenderException::class.java) { connect(peer).send(listOf(text("a.txt", "a"))) }
        assertEquals(507, full.status)
        assertEquals(SendError.NO_SPACE, full.kind)
    }

    @Test
    fun fileThatGrowsWhileSendingIsReported() {
        val peer = pair()
        val growing = Outgoing("a.log", 3, "text/plain") { "uzadı".byteInputStream() }
        assertEquals(SendError.FILE_CHANGED, assertThrows(SenderException::class.java) { connect(peer).send(listOf(growing)) }.kind)
        val gone = Outgoing("b.log", 3, "text/plain") { throw SecurityException("izin yok") }
        assertEquals(SendError.FILE_UNREADABLE, assertThrows(SenderException::class.java) { connect(peer).send(listOf(gone)) }.kind)
        assertTrue(inbox.listFiles().orEmpty().isEmpty())
    }

    /** Gönderen kaybolunca tamamlanan dosyalar yine bildirilir. */
    @Test
    fun finishedFilesOfABrokenTransferAreReported() {
        val peer = pair()
        val broken = Outgoing("b.txt", 5, "text/plain") { throw java.io.IOException("koptu") }
        assertThrows(Exception::class.java) { connect(peer).send(listOf(text("a.txt", "tamam"), broken)) }
        assertEquals(listOf("a.txt"), hooks.received.poll(5, TimeUnit.SECONDS)!!.second.map { it.name })
        assertEquals("tamam", File(inbox, "a.txt").readText())
    }

    @Test
    fun noticesUseTheNameGivenByTheUser() {
        val peer = pair()
        peers.rename(pc.id, "Ofis")
        connect(peer).sendClipboard("merhaba")
        assertEquals("Ofis:merhaba", hooks.clipboards.poll(5, TimeUnit.SECONDS))
    }

    @Test
    fun acceptorTimesOutBeforeTheInitiator() {
        assertTrue(Pairing.CONFIRM_TIMEOUT_MS < Https.PAIR_READ_TIMEOUT_SEC * 1000)
        assertNotEquals(phone.id, pc.id)
        assertFalse(phone.fingerprint == pc.fingerprint)
    }
}
