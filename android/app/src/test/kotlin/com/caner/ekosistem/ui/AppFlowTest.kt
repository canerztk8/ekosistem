package com.caner.ekosistem.ui

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Looper
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnySibling
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.caner.ekosistem.EkosistemApp
import com.caner.ekosistem.R
import com.caner.ekosistem.ReceiverState
import com.caner.ekosistem.UploadState
import com.caner.ekosistem.core.DirSinkFactory
import com.caner.ekosistem.core.Endpoint
import com.caner.ekosistem.core.Https
import com.caner.ekosistem.core.Identity
import com.caner.ekosistem.core.Outgoing
import com.caner.ekosistem.core.PeerStore
import com.caner.ekosistem.core.ReceiveServer
import com.caner.ekosistem.core.Recorder
import com.caner.ekosistem.core.Sender
import com.caner.ekosistem.core.tempDir
import com.caner.ekosistem.service.UploadService
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Uygulamanın gerçek ekranları, gerçek ağ kodu ve gerçek TLS ile: karşı "bilgisayar", aynı süreçte
 * çalışan ikinci bir alıcıdır.
 */
@RunWith(RobolectricTestRunner::class)
class AppFlowTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val app = ApplicationProvider.getApplicationContext<EkosistemApp>()
    private val container by lazy { app.container.apply { discoveryEnabled = false } }
    private val loopback = InetAddress.getLoopbackAddress()
    private val dir = tempDir()
    private val pcId = Identity.loadOrCreate(File(dir, "pc"), "Bilgisayar")
    private val pcPeers = PeerStore.load(File(dir, "pc"))
    private val pcHooks = Recorder()
    private val pcInbox = File(dir, "inbox")
    private val pc = ReceiveServer.start(pcId, pcPeers, DirSinkFactory(pcInbox), pcHooks, 45110)

    private fun s(id: Int, vararg args: Any) = app.getString(id, *args)

    @Before
    fun setUp() {
        app.container
        container.addStaticAddress(Endpoint(loopback, pc.listeningPort).toString())
    }

    @After
    fun tearDown() = pc.stop()

    private fun until(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 8_000
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) throw AssertionError("beklenen olmadı: $what")
            shadowOf(Looper.getMainLooper()).idleFor(50, TimeUnit.MILLISECONDS)
            compose.mainClock.advanceTimeBy(50)
            Thread.sleep(10)
        }
        compose.waitForIdle()
    }

    private fun shown(text: String) = compose.onAllNodes(hasText(text)).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()

    private fun click(text: String) = compose.onNodeWithText(text).performClick()

    private fun pairFromTheScreen() {
        until("bilgisayar listede") { shown("Bilgisayar") }
        click(s(R.string.pair))
        until("PIN") { pcHooks.pins.isNotEmpty() && shown(s(R.string.pair_enter_code, "Bilgisayar")) }
        compose.onNode(hasSetTextAction()).performTextInput(pcHooks.pins.poll()!!.second)
        compose.onAllNodes(hasText(s(R.string.pair)))[1].performClick()
        until("son soru") { shown(s(R.string.pair_check_yes)) }
    }

    /** Bildirilen hata: cihaz "eşleşmiş" görünüyor ama gönderim çalışmıyor. */
    @Test
    fun lostPairingIsShownAndCanBeRepaired() {
        ActivityScenario.launch(MainActivity::class.java).use {
            until("alıcı") { container.receiver.value is ReceiverState.On }
            pairFromTheScreen()
            assertTrue("onaydan önce kaydedilmez", container.peers.all().isEmpty())
            click(s(R.string.pair_check_yes))
            until("eşleşti") { shown(s(R.string.send_files)) }
            assertEquals(container.identity.id, pcPeers.all().single().id)

            // Bilgisayar kaydı siliyor; telefon bunu gönderimden önce kendisi fark ediyor.
            pcPeers.remove(container.identity.id)
            container.refreshNow()
            until("yeniden eşleş") { shown(s(R.string.pair_again)) && shown(s(R.string.phone_label) + " · " + s(R.string.needs_pairing)) }
            assertFalse(shown(s(R.string.send_files)))

            click(s(R.string.pair_again))
            until("PIN") { pcHooks.pins.isNotEmpty() && compose.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(hasSetTextAction()).performTextInput(pcHooks.pins.poll()!!.second)
            click(s(R.string.pair))
            until("son soru") { shown(s(R.string.pair_check_yes)) }
            click(s(R.string.pair_check_yes))
            until("onarıldı") { shown(s(R.string.send_files)) }
            container.connectInBackground().sendClipboard("tamam")
            assertTrue(pcHooks.clipboards.poll(5, TimeUnit.SECONDS)!!.endsWith(":tamam"))
        }
    }

    @Test
    fun decliningTheCodeRemovesTheRecordOnBothSides() {
        ActivityScenario.launch(MainActivity::class.java).use {
            pairFromTheScreen()
            assertEquals(1, pcPeers.all().size)
            click(s(R.string.pair_verify_no))
            until("karşı kayıt silindi") { pcPeers.all().isEmpty() }
            assertTrue(container.peers.all().isEmpty())
        }
    }

    /** Üst çubukta da "More" düğmesi var; cihaz satırındaki, adın yanındaki düğmedir. */
    private fun openDeviceMenu() =
        compose.onNode(hasContentDescription(s(R.string.more)) and hasAnySibling(hasText("Bilgisayar"))).performClick()

    @Test
    fun unpairingAsksAndTellsTheComputer() {
        ActivityScenario.launch(MainActivity::class.java).use {
            pairFromTheScreen()
            click(s(R.string.pair_check_yes))
            until("eşleşti") { shown(s(R.string.send_files)) }
            openDeviceMenu()
            click(s(R.string.unpair))
            compose.onNodeWithText(s(R.string.unpair_confirm, "Bilgisayar")).assertIsDisplayed()
            click(s(R.string.cancel))
            assertEquals(1, container.peers.all().size)
            openDeviceMenu()
            click(s(R.string.unpair))
            compose.onAllNodes(hasText(s(R.string.unpair)))[1].performClick()
            until("iki tarafta da silindi") { container.peers.all().isEmpty() && pcPeers.all().isEmpty() }
        }
    }

    /** Bilgisayar telefona bağlanıyor: kod ekranda görünür, dosya alınır. */
    @Test
    fun computerPairsAndSendsAFile() {
        ActivityScenario.launch(MainActivity::class.java).use {
            until("alıcı") { container.receiver.value is ReceiverState.On }
            val toPhone = Sender(Https.newPairingClient(), loopback, container.receivePort, null)
            inBackground { toPhone.pairStart(pcId) }
            until("kod") { shown(s(R.string.pair_request_title)) }
            val pin = container.pairRequest.value!!.pin
            val answer = java.util.concurrent.CompletableFuture<com.caner.ekosistem.core.PairResult>()
            thread {
                toPhone.pair(pcId, pin)
                answer.complete(toPhone.confirmPair(pcId))
            }
            until("soru") { shown(s(R.string.pair_verify_yes)) }
            assertFalse("eski kod ekranda kalmamalı", shown(s(R.string.pair_request_title)))
            click(s(R.string.pair_verify_yes))
            until("eşleşti") { answer.isDone && container.devices.value.any { it.paired } }

            val peer = answer.get().peer
            val sender = Sender(Https.newClient(peer.fingerprint), loopback, container.receivePort, peer.secret)
            inBackground { sender.sendClipboard("https://example.com/x") }
            until("bağlantı") { shown(s(R.string.open_link)) }
            // Karşı taraf eşleşmeyi kaldırınca telefon da unutur.
            inBackground { sender.unpair() }
            until("unutuldu") { container.peers.all().isEmpty() }
        }
    }

    @Test
    fun uploadServiceSendsSharedFiles() {
        val phone = container.identity
        val toPc = Sender(Https.newPairingClient(), loopback, pc.listeningPort, null)
        inBackground {
            toPc.pairStart(phone)
            toPc.pair(phone, pcHooks.pins.poll(5, TimeUnit.SECONDS)!!.second)
            container.savePeer(toPc.confirmPair(phone).peer)
        }
        val device = container.devices.value.single()
        val file = File(dir, "not.txt").apply { writeText("merhaba") }
        assertTrue(UploadService.start(app, device, listOf(Uri.parse(file.toURI().toString())), null))
        assertFalse("aynı anda ikinci gönderim başlamaz", UploadService.start(app, device, emptyList(), "x"))
        runUploadService()
        assertTrue(container.upload.value.toString(), container.upload.value is UploadState.Done)
        assertEquals(listOf("not.txt"), pcHooks.received.poll(5, TimeUnit.SECONDS)!!.second.map { it.name })

        // Silinen eşleşme: anlaşılır hata ve listede işaret.
        pcPeers.remove(phone.id)
        assertTrue(UploadService.start(app, device, emptyList(), "metin"))
        runUploadService()
        assertEquals(UploadState.Failed(s(R.string.err_pairing_lost)), container.upload.value)
        assertTrue(container.devices.value.single().needsPairing)
    }

    @Test
    fun otherScreensOpen() {
        for (screen in listOf(ScanLibraryActivity::class.java, CameraActivity::class.java)) {
            ActivityScenario.launch(screen).use { compose.waitForIdle() }
        }
        val share = Intent(app, ShareActivity::class.java).setAction(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "merhaba")
        ActivityScenario.launch<ShareActivity>(share).use {
            until("cihaz") { shown("Bilgisayar") }
        }
    }

    /** Ekran dönmesi ya da ekranlar arası geçiş alıcıyı durdurmaz; uygulamadan çıkmak durdurur. */
    @Test
    fun receiverFollowsTheScreens() {
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        until("alıcı") { container.receiver.value is ReceiverState.On }
        val port = container.receivePort
        scenario.recreate()
        shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.SECONDS)
        assertEquals(ReceiverState.On(port), container.receiver.value)
        scenario.close()
        shadowOf(Looper.getMainLooper()).idleFor(5, TimeUnit.SECONDS)
        assertEquals(ReceiverState.On(port), container.receiver.value)
        until("alıcı kapandı") { container.receiver.value == ReceiverState.Off }
    }

    /** Desteklenen en eski Android'de açılış. */
    @Test
    @Config(sdk = [29])
    fun opensOnTheOldestSupportedAndroid() {
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.onNodeWithText(s(R.string.camera_button)).assertIsDisplayed()
            until("bilgisayar listede") { shown("Bilgisayar") }
        }
    }

    private fun runUploadService() {
        val intent = shadowOf(app as Application).nextStartedService
        val service = Robolectric.buildService(UploadService::class.java, intent).create().startCommand(0, 1)
        until("gönderim bitti") { container.upload.value !is UploadState.Running }
        service.destroy()
    }

    private fun com.caner.ekosistem.Container.connectInBackground(): Sender {
        var sender: Sender? = null
        inBackground { sender = connect(pcId.id) }
        return sender!!
    }

    /** Ağ çağrıları ana iş parçacığında yapılmaz; kancaların çalışması için ana döngü ilerletilir. */
    private fun inBackground(block: () -> Unit) {
        var failure: Throwable? = null
        val t = thread { runCatching(block).onFailure { failure = it } }
        until("arka plan işi") { !t.isAlive }
        failure?.let { throw it }
    }
}
