package com.caner.ekosistem

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.net.nsd.NsdManager
import com.caner.ekosistem.core.Device
import com.caner.ekosistem.core.DeviceTable
import com.caner.ekosistem.core.Discovery
import com.caner.ekosistem.core.Endpoint
import com.caner.ekosistem.core.Https
import com.caner.ekosistem.core.Identity
import com.caner.ekosistem.core.Located
import com.caner.ekosistem.core.Locator
import com.caner.ekosistem.core.MediaStoreSink
import com.caner.ekosistem.core.MediaStoreSinkFactory
import com.caner.ekosistem.core.PairResult
import com.caner.ekosistem.core.Pairing
import com.caner.ekosistem.core.Peer
import com.caner.ekosistem.core.PeerStore
import com.caner.ekosistem.core.Protocol
import com.caner.ekosistem.core.ReceiveServer
import com.caner.ekosistem.core.scan.ScanStore
import com.caner.ekosistem.core.SendError
import com.caner.ekosistem.core.Sender
import com.caner.ekosistem.core.SenderException
import com.caner.ekosistem.core.Util
import com.caner.ekosistem.service.ListenService
import com.caner.ekosistem.service.ReceiveService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class EkosistemApp : Application() {
    val container: Container by lazy { Container(this) }

    override fun onCreate() {
        super.onCreate()
        // PDFBox yazı tipi kaynaklarını (CMap, glyph listeleri) assets'ten okur; aranabilir PDF için gerekli.
        runCatching { com.tom_roush.pdfbox.android.PDFBoxResourceLoader.init(this) }
    }
}

sealed interface ReceiverState {
    data object Off : ReceiverState
    data class On(val port: Int) : ReceiverState
}

data class Incoming(val peerName: String, val fileName: String, val received: Long, val size: Long)

data class PairRequest(val peerName: String, val pin: String, val at: Long)

/** Karşı cihaz PIN'i doğru girdi; doğrulama kodu ekranda gösterilir, kullanıcı onaylar ya da reddeder. */
data class PairVerifyRequest(val peerName: String, val code: String, val at: Long)

/** Panoya kopyalanan metin; içinde web bağlantısı varsa `link` ile açılması sunulur. */
data class ClipboardNotice(val peerName: String, val link: String?)

/** Alınan dosya; `receivedAt` dosyanın tamamen indiği andır (milisaniye). */
data class ReceivedItem(
    val peerName: String,
    val file: ReceiveServer.ReceivedFile,
    val receivedAt: Long,
)

sealed interface UploadState {
    data object Idle : UploadState
    data class Running(val fileName: String, val sent: Long, val size: Long, val totalSent: Long, val totalSize: Long) : UploadState
    data class Done(val files: Int, val bytes: Long, val target: String) : UploadState
    data object Cancelled : UploadState
    data class Failed(val message: String) : UploadState
}

/** Uygulama geneli durum: kimlik, eşleşmiş cihazlar, alıcı sunucu ve arayüz akışları. */
class Container(private val app: Application) {
    private val prefs = app.getSharedPreferences("ekosistem", Context.MODE_PRIVATE)
    private val main = Handler(Looper.getMainLooper())

    /** Etkinlikten bağımsız işler (alıcıyı daha sonra kapatma vb.); ekran kapansa da sürer. */
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    val identity: Identity by lazy { Identity.loadOrCreate(app.filesDir, deviceName()) }
    val peers: PeerStore by lazy { PeerStore.load(app.filesDir) }

    /** Taranmış belgeler (uygulamanın özel alanında, `filesDir/scans`). */
    val scans: ScanStore by lazy { ScanStore(File(app.filesDir, "scans")) }

    private val _scansVersion = MutableStateFlow(0)

    /** Belge kitaplığı değiştiğinde artar; listeler buna bakarak yenilenir. */
    val scansVersion: StateFlow<Int> = _scansVersion

    init {
        // Çöken bir önceki oturumun yarım bıraktığı MediaStore satırları ve yarı kalan belge klasörleri temizlenir.
        appScope.launch(Dispatchers.IO) {
            runCatching { MediaStoreSink.deleteOrphans(app.contentResolver) }
            runCatching { scans.cleanupOrphans() }
            // Yarıda kalan gönderimlerin ve çekimlerin önbellekteki kopyaları.
            runCatching { cleanCache() }
        }
        if (identity.regenerated) {
            appScope.launch { _message.value = strings.getString(R.string.identity_regenerated) }
        }
    }

    private val _receiver = MutableStateFlow<ReceiverState>(ReceiverState.Off)
    val receiver: StateFlow<ReceiverState> = _receiver

    private val _incoming = MutableStateFlow<Incoming?>(null)
    val incoming: StateFlow<Incoming?> = _incoming

    private val _received = MutableStateFlow<List<ReceivedItem>>(emptyList())
    val received: StateFlow<List<ReceivedItem>> = _received

    private val _pairRequest = MutableStateFlow<PairRequest?>(null)
    val pairRequest: StateFlow<PairRequest?> = _pairRequest

    private val _pairVerify = MutableStateFlow<PairVerifyRequest?>(null)
    val pairVerify: StateFlow<PairVerifyRequest?> = _pairVerify

    /** Doğrulama sorusunun yanıtı; sunucu iş parçacığı burada (en fazla 25 saniye) bekler. */
    private class PairAnswer {
        val latch = CountDownLatch(1)

        @Volatile
        var confirmed = false
    }

    private val pairAnswer = AtomicReference<PairAnswer?>(null)

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message

    private val _clipboard = MutableStateFlow<ClipboardNotice?>(null)
    val clipboard: StateFlow<ClipboardNotice?> = _clipboard

    private val _upload = MutableStateFlow<UploadState>(UploadState.Idle)
    val upload: StateFlow<UploadState> = _upload

    private val _devices = MutableStateFlow<List<Device>>(emptyList())
    val devices: StateFlow<List<Device>> = _devices

    /** Karşı tarafta artık geçerli olmayan eşleşmeler; bellekte tutulur, her bağlantıda yeniden belirlenir. */
    private val lostPairings: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val table = DeviceTable()
    private val locator by lazy { Locator(identity.id) { LanNetwork.socketsFor(app, it) } }

    private var server: ReceiveServer? = null
    private var registration: NsdManager.RegistrationListener? = null
    private var discovery: Discovery? = null

    /** Seçili dile göre metinler (servis ve kanca mesajları için). */
    private val strings: Context get() = AppLocale.localized(app)

    val receivePort: Int
        get() = server?.listeningPort ?: Protocol.DEFAULT_PORT

    fun deviceName(): String =
        prefs.getString(KEY_NAME, null)?.trim()?.takeIf { it.isNotEmpty() }
            ?: Protocol.boundedName(Build.MODEL ?: "Android")

    /** Yeni ad hemen geçerli olur: duyurular yenilenir, eşleşmiş cihazlar bir sonraki bağlantıda görür. */
    fun setDeviceName(name: String) {
        if (name.isBlank()) return
        val cleaned = Protocol.boundedName(name)
        prefs.edit().putString(KEY_NAME, cleaned).apply()
        identity.name = cleaned
        if (server != null) {
            unregisterService()
            registerService()
        }
        discovery?.announceNow()
        _message.value = strings.getString(R.string.device_name_saved)
    }

    // ---- dil ----

    fun language(): String = AppLocale.get(app)

    /** Dili kaydeder; etkinlik bunun ardından yeniden oluşturulur. */
    fun setLanguage(language: String) = AppLocale.set(app, language)

    // ---- güncelleme kontrolü ----

    /** Açılışta otomatik güncelleme kontrolü (varsayılan açık); kapatılırsa yalnızca elle yapılır. */
    fun autoUpdateCheck(): Boolean = prefs.getBoolean(KEY_AUTO_UPDATE, true)

    fun setAutoUpdateCheck(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_UPDATE, enabled).apply()
    }

    // ---- arka planda alma ----

    /** "Arka planda al" açık mı: ekran kapalıyken de bilgisayar dosya gönderebilir (varsayılan kapalı). */
    fun backgroundReceiving(): Boolean = prefs.getBoolean(KEY_BACKGROUND, false)

    fun setBackgroundReceiving(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_BACKGROUND, enabled).apply()
    }

    /** Son otomatik kontrolün zamanı; günde bir kez yeter. */
    fun lastUpdateCheck(): Long = prefs.getLong(KEY_LAST_UPDATE_CHECK, 0L)

    fun setUpdateCheckedNow() {
        prefs.edit().putLong(KEY_LAST_UPDATE_CHECK, System.currentTimeMillis()).apply()
    }

    // ---- ekranlar: alıcı ve keşif ----

    /** Görünen etkinlik sayısı; alıcı ve keşif bütün ekranlar için ortaktır. */
    private var screens = 0
    private var stopJob: Job? = null
    private var monitorJob: Job? = null
    private val monitorWake = Channel<Unit>(Channel.CONFLATED)

    /** Mesaj şeridi ana ekrandadır; başka bir ekran açıkken olaylar sistem bildirimiyle de haber verilir. */
    var mainScreenVisible = false

    val screenVisible: Boolean get() = screens > 0

    /** Etkinlik görünür oldu (`onStart`). Ekranlar arası geçişte ve dönmede hiçbir şey yeniden kurulmaz. */
    fun screenShown() {
        screens += 1
        stopJob?.cancel()
        stopJob = null
        startReceiver()
        // "Arka planda al" açık ama servis telefon ya da sistem tarafından durdurulmuşsa yeniden başlat.
        if (backgroundReceiving() && !ListenService.running) ListenService.start(app)
        startDiscovery()
        if (monitorJob?.isActive != true) monitorJob = appScope.launch(Dispatchers.IO) { monitorPeers() }
        monitorWake.trySend(Unit)
    }

    /**
     * Etkinlik gizlendi (`onStop`). Son ekransa kısa bir aradan sonra keşif durur; "Arka planda al"
     * kapalıysa alıcı da kapanır. Dosya alınıyorsa aktarımın bitmesi beklenir. İş etkinliğe değil
     * uygulamaya bağlıdır: geri tuşuyla çıkılınca ya da ekran dönünce de doğru işler.
     */
    fun screenHidden() {
        screens -= 1
        if (screens > 0) return
        monitorJob?.cancel()
        monitorJob = null
        stopJob = appScope.launch {
            delay(LINGER_MS)
            stopDiscovery()
            if (!ListenService.running) {
                withTimeoutOrNull(RECEIVE_WAIT_MS) { _incoming.first { it == null } }
                if (!ListenService.running) stopReceiver()
            }
        }
    }

    /** Dinleme servisi durdu: alıcıyı kullanan bir ekran ya da süren bir kapanış yoksa alıcı kapatılır. */
    fun listenServiceStopped() {
        if (screens == 0 && stopJob?.isActive != true) stopReceiver()
    }

    /** Alıcıyı başlatır; zaten çalışıyorsa ya da başarılıysa true, başlatılamazsa false. */
    fun startReceiver(): Boolean {
        if (server?.isAlive == true) return true
        closeServer()
        return try {
            server = ReceiveServer.start(identity, peers, MediaStoreSinkFactory(app.contentResolver), hooks)
            _receiver.value = ReceiverState.On(receivePort)
            unregisterService()
            registerService()
            true
        } catch (e: Exception) {
            _receiver.value = ReceiverState.Off
            _message.value = strings.getString(R.string.receiver_failed, e.message ?: "")
            false
        }
    }

    private fun stopReceiver() {
        unregisterService()
        closeServer()
        _receiver.value = ReceiverState.Off
        _incoming.value = null
    }

    /** Açık TLS bağlantılarını kapatmak ağa yazar; ana iş parçacığında yapılamaz. */
    private fun closeServer() {
        val old = server ?: return
        server = null
        appScope.launch(Dispatchers.IO) { runCatching { old.stop() } }
    }

    /** mDNS kaydı alıcıyla birlikte yaşar; tek sahibi olduğu için ekran ve servis onu birbirinden düşüremez. */
    private fun registerService() {
        registration = Discovery.registerNsd(app, identity, receivePort)
    }

    private fun unregisterService() {
        Discovery.unregisterNsd(app, registration)
        registration = null
    }

    /** Testler gerçek ağa duyuru yapmasın diye kapatır. */
    internal var discoveryEnabled = true

    private fun startDiscovery() {
        if (discovery != null || !discoveryEnabled) return
        restoreEndpoints()
        discovery = Discovery(app, identity, { receivePort }, discoveryListener).also { it.start() }
        refreshDevices()
    }

    private fun stopDiscovery() {
        discovery?.stop()
        discovery = null
        table.allOffline()
        refreshDevices()
    }

    private val discoveryListener = object : Discovery.Listener {
        override fun onSeen(id: String, name: String, platform: String, at: List<Endpoint>, viaMdns: Boolean) {
            if (table.seen(id, name, platform, at, viaMdns)) {
                refreshDevices()
                // Yeni görünen eşleşmiş cihazın eşleşmeyi hâlâ tanıdığı hemen denetlenir.
                if (peers.get(id) != null) monitorWake.trySend(Unit)
            }
        }

        override fun onLost(id: String) {
            if (table.lost(id)) refreshDevices()
        }

        override fun onNetworkChanged() {
            table.allOffline()
            refreshDevices()
            monitorWake.trySend(Unit)
        }
    }

    // ---- cihazlara ulaşma ----

    /**
     * Eşleşmiş cihazları ekran açıkken aralıklarla yoklar: hangileri çevrimiçi ve eşleşmeyi hâlâ
     * tanıyor mu. Böylece "Eşleşmiş" görünen ama gönderimi reddedecek cihaz gönderimden önce anlaşılır.
     */
    private suspend fun monitorPeers() {
        while (true) {
            // Aktarım sürerken ağ doludur; yavaş yanıt "çevrimdışı" sanılmasın.
            if (_upload.value !is UploadState.Running && _incoming.value == null) {
                probeStaticAddresses()
                peers.all().forEach { peer ->
                    if (candidates(peer.id).isNotEmpty()) runCatching { locatePeer(peer) }
                }
            }
            refreshDevices()
            withTimeoutOrNull(MONITOR_PERIOD_MS) { monitorWake.receive() }
            delay(MONITOR_MIN_GAP_MS)
        }
    }

    /** Listedeki "Yenile": cihazlar yeniden duyurulur ve yoklanır. */
    fun refreshNow() {
        discovery?.announceNow()
        monitorWake.trySend(Unit)
    }

    private fun candidates(id: String): List<Endpoint> = (table.candidates(id) + staticEndpoints()).distinct()

    private fun locatePeer(peer: Peer): Located {
        val found = locator.locatePaired(peer, candidates(peer.id))
        // Yoklama sürerken eşleşme kaldırılmış ya da yenilenmiş olabilir; eski kaydın sonucu geçersizdir.
        if (peers.get(peer.id)?.secret != peer.secret) return found
        when (found) {
            is Located.Ready -> {
                table.reached(peer, found.at)
                rememberEndpoint(peer.id, found.at)
                setNeedsPairing(peer.id, false)
            }
            Located.PairingLost -> setNeedsPairing(peer.id, true)
            Located.NotFound -> table.unreachable(peer.id)
        }
        refreshDevices()
        return found
    }

    /**
     * Eşleşmiş cihaza bağlanan gönderici: bilinen adresler yoklanır ve yanıt veren kullanılır.
     * Bloke eder. Ulaşılamazsa ya da eşleşme geçersizse nedeni belli bir [SenderException] fırlatır.
     */
    fun connect(deviceId: String): Sender {
        val peer = peers.get(deviceId)
            ?: throw SenderException("the device is not paired", kind = SendError.PAIRING_LOST)
        return when (val found = locatePeer(peer)) {
            is Located.Ready -> {
                val client = Https.newClient(peer.fingerprint, sockets = LanNetwork.socketsFor(app, found.at.host))
                Sender(client, found.at.host, found.at.port, peer.secret)
            }
            Located.PairingLost -> throw SenderException("the device no longer knows this phone", kind = SendError.PAIRING_LOST)
            Located.NotFound -> throw unreachable()
        }
    }

    /** Eşleşme adımları için gönderici: sertifika henüz bilinmez, eski kayda da güvenilmez. Bloke eder. */
    fun connectForPairing(deviceId: String): Sender {
        val at = locator.locate(deviceId, candidates(deviceId)) ?: throw unreachable()
        return Sender(Https.newPairingClient(sockets = LanNetwork.socketsFor(app, at.host)), at.host, at.port, null)
    }

    private fun unreachable() = SenderException("could not reach the device", kind = SendError.UNREACHABLE)

    /** Gönderim hatası eşleşmenin geçersiz olduğunu gösteriyorsa cihaz listede işaretlenir. */
    fun noteFailure(deviceId: String, e: Throwable) {
        if (e is SenderException && e.needsPairing) setNeedsPairing(deviceId, true)
    }

    private fun setNeedsPairing(id: String, lost: Boolean) {
        val changed = if (lost) peers.get(id) != null && lostPairings.add(id) else lostPairings.remove(id)
        if (changed) refreshDevices()
    }

    private fun rememberEndpoint(id: String, at: Endpoint) {
        val text = at.toString()
        if ('%' !in text && prefs.getString(KEY_ENDPOINT + id, null) != text) {
            prefs.edit().putString(KEY_ENDPOINT + id, text).apply()
        }
    }

    /** Son bilinen adres: yayın duyurularını engelleyen ağlarda da cihaz bulunabilsin. */
    private fun restoreEndpoints() = peers.all().forEach { peer ->
        val (host, port) = prefs.getString(KEY_ENDPOINT + peer.id, null)?.let(Endpoint::parse) ?: return@forEach
        // Kayıt yalnızca sayısal adres içerir; ad çözümlemesi yapılmaz.
        runCatching { table.hint(peer.id, Endpoint(InetAddress.getByName(host), port)) }
    }

    private val hooks = object : ReceiveServer.Hooks {
        override fun onPairRequest(peerName: String, pin: String) {
            main.post {
                _pairRequest.value = PairRequest(peerName, pin, System.currentTimeMillis())
                if (!screenVisible) Notices.pairing(strings, strings.getString(R.string.notif_pair_request, peerName, pin))
            }
        }

        /** Sunucu iş parçacığını kullanıcı yanıtlayana kadar (en fazla 25 saniye) bekletir. */
        override fun onPairVerify(peerName: String, code: String): Boolean {
            val answer = PairAnswer()
            // Aynı anda tek soru sorulabilir; ikincisi öncekinin yanıtını üstüne almasın.
            if (!pairAnswer.compareAndSet(null, answer)) return false
            main.post {
                _pairRequest.value = null
                _pairVerify.value = PairVerifyRequest(peerName, code, System.currentTimeMillis())
                if (!screenVisible) Notices.pairing(strings, strings.getString(R.string.notif_pair_verify, peerName))
            }
            runCatching { answer.latch.await(Pairing.CONFIRM_TIMEOUT_MS, TimeUnit.MILLISECONDS) }
            pairAnswer.set(null)
            main.post {
                _pairVerify.value = null
                Notices.cancelPairing(app)
            }
            return answer.confirmed
        }

        override fun onPaired(peer: Peer) {
            lostPairings.remove(peer.id)
            refreshDevices()
            main.post { showMessage(strings.getString(R.string.paired_with, peer.displayName)) }
        }

        override fun onUnpaired(peer: Peer) {
            forget(peer.id)
            main.post { showMessage(strings.getString(R.string.unpaired_by, peer.displayName)) }
        }

        override fun onAuthenticated(peer: Peer) = setNeedsPairing(peer.id, false)

        override fun onReceived(peerName: String, files: List<ReceiveServer.ReceivedFile>) {
            val at = System.currentTimeMillis()
            main.post {
                _incoming.value = null
                _received.value = (files.map { ReceivedItem(peerName, it, at) } + _received.value).take(50)
                val text = if (files.size == 1) {
                    strings.getString(R.string.received_one, peerName, files[0].name)
                } else {
                    strings.getString(R.string.received_many, peerName, files.size)
                }
                _message.value = text
                // Ekran kapalıyken mesaj şeridini kimse görmez; dosyanın indiği sistem bildirimiyle haber verilir.
                if (!mainScreenVisible) Notices.received(strings, text)
            }
        }

        override fun onFailed(peerName: String, fileName: String) {
            main.post {
                val current = _incoming.value
                if (current != null && current.fileName == fileName && current.peerName == peerName) {
                    _incoming.value = null
                }
            }
        }

        override fun onClipboard(peerName: String, text: String) {
            val notice = ClipboardNotice(peerName, Util.firstLink(text))
            main.post {
                val clipboard = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("Ekosistem", text))
                _clipboard.value = notice
                if (!mainScreenVisible) {
                    Notices.clipboard(strings, strings.getString(R.string.clipboard_received, notice.peerName))
                }
            }
        }

        override fun onProgress(peerName: String, fileName: String, received: Long, size: Long) {
            lastProgress = System.currentTimeMillis()
            val current = _incoming.value
            val isNew = current == null || current.fileName != fileName || current.peerName != peerName
            _incoming.value = if (!isNew) current.copy(received = received) else Incoming(peerName, fileName, received, size)
            // İlk veri geldi: ekran kapansa bile (Doze) aktarım sürsün diye ön plan servisi başlatılır.
            // Arka planda dinleme servisi çalışıyorsa kilitleri zaten o tutar; ikinci bir servise gerek yok.
            if (isNew && !ListenService.running) ReceiveService.start(app)
            if (current == null) watchIncoming()
        }
    }

    @Volatile
    private var lastProgress = 0L
    private var incomingWatch: Job? = null

    /**
     * Gönderen iki dosya arasında kaybolursa hiçbir olay gelmez; gösterge ve uyanıklık kilitleri açık
     * kalmasın diye uzun sessizlikte temizlenir. Süre, sunucunun kopuk bağlantıyı fark ettiği süreden uzundur.
     */
    private fun watchIncoming() = main.post {
        if (incomingWatch?.isActive == true) return@post
        incomingWatch = appScope.launch {
            while (_incoming.value != null) {
                delay(INCOMING_CHECK_MS)
                if (System.currentTimeMillis() - lastProgress > INCOMING_IDLE_MS) _incoming.value = null
            }
        }
    }

    /** Doğrulama kodu sorusunun yanıtı (Evet/Hayır). */
    fun answerPairVerify(confirmed: Boolean) {
        pairAnswer.get()?.let {
            it.confirmed = confirmed
            it.latch.countDown()
        }
        _pairVerify.value = null
    }

    // ---- alınan dosyalar ----

    /** Dosyayı MediaStore'dan siler. Yalnızca bu uygulamanın eklediği dosyalar silinebilir. */
    fun deleteReceived(item: ReceivedItem): Boolean {
        val deleted = try {
            app.contentResolver.delete(Uri.parse(item.file.location), null, null) > 0
        } catch (e: Exception) {
            false
        }
        if (deleted) {
            _received.value = _received.value.filterNot { it.file.location == item.file.location }
        }
        main.post {
            _message.value = if (deleted) {
                strings.getString(R.string.deleted, item.file.name)
            } else {
                strings.getString(R.string.delete_failed)
            }
        }
        return deleted
    }

    // ---- cihaz listesi ----

    /** Listeyi tablodan ve eşleşme kayıtlarından yeniden kurar; her iş parçacığından çağrılabilir. */
    private fun refreshDevices() = _devices.update { table.list(peers.all()) { it in lostPairings } }

    // ---- gönderim durumu ----

    /** Gönderimi başlatma hakkını alır; başka bir gönderim sürüyorsa false. */
    fun beginUpload(): Boolean {
        while (true) {
            val current = _upload.value
            if (current is UploadState.Running) return false
            if (_upload.compareAndSet(current, UploadState.Running("", 0, 0, 0, 0))) return true
        }
    }

    fun setUpload(state: UploadState) {
        _upload.value = state
    }

    /** Biten gönderimin sonucunu ekrandan kaldırır; süren gönderime dokunmaz. */
    fun clearUpload() = _upload.update { if (it is UploadState.Running) it else UploadState.Idle }

    fun showMessage(text: String) {
        _message.value = text
    }

    fun consumeMessage() {
        _message.value = null
    }

    fun consumeClipboard() {
        _clipboard.value = null
    }

    /** Yeni eşleşmeyi kaydeder. Takma ad korunur, "yeniden eşleş" durumu temizlenir. */
    fun savePeer(peer: Peer): Peer {
        val saved = peers.add(peer)
        lostPairings.remove(peer.id)
        refreshDevices()
        monitorWake.trySend(Unit)
        return saved
    }

    /** Bu ekranda onaylanmayan eşleşmeyi karşı cihazdan da siler. Bloke eder. */
    fun revokePairing(deviceId: String, result: PairResult) = removeRemotely(result.peer, candidates(deviceId))

    /** Eşleşmeyi iki tarafta da kaldırır; karşı cihaza ulaşılamazsa oradaki kayıt ilk bağlantıda anlaşılır. */
    fun unpair(deviceId: String) {
        val peer = peers.get(deviceId) ?: return
        peers.remove(deviceId)
        forget(deviceId)
        appScope.launch(Dispatchers.IO) { removeRemotely(peer, candidates(deviceId)) }
    }

    private fun removeRemotely(peer: Peer, candidates: List<Endpoint>) {
        val found = locator.locatePaired(peer, candidates) as? Located.Ready ?: return
        runCatching {
            val client = Https.newClient(peer.fingerprint, readTimeoutSec = 5, sockets = LanNetwork.socketsFor(app, found.at.host))
            Sender(client, found.at.host, found.at.port, peer.secret).apply { unpair() }.close()
        }
    }

    private fun forget(id: String) {
        lostPairings.remove(id)
        prefs.edit().remove(KEY_ENDPOINT + id).apply()
        refreshDevices()
    }

    /** Eşleşmiş cihaza kullanıcı adı verir (boş ad, cihazın kendi adına döner). */
    fun renamePeer(id: String, alias: String?): Peer? {
        val peer = peers.rename(id, alias) ?: return null
        refreshDevices()
        _message.value = strings.getString(R.string.renamed)
        return peer
    }

    fun dismissPairRequest() {
        _pairRequest.value = null
    }

    // ---- elle eklenen adresler ----

    private val _staticAddresses = MutableStateFlow(prefs.getStringSet(KEY_STATIC, emptySet()).orEmpty().sorted())
    val staticAddresses: StateFlow<List<String>> = _staticAddresses

    /** Adresi kaydeder ve yoklar; yanıt gelmezse kullanıcıya söylenir. */
    fun addStaticAddress(address: String) {
        saveStatic(_staticAddresses.value + address)
        appScope.launch {
            val answered = withContext(Dispatchers.IO) { probeStatic(address) }
            if (!answered) showMessage(strings.getString(R.string.address_no_answer, address))
        }
    }

    fun removeStaticAddress(address: String) = saveStatic(_staticAddresses.value - address)

    private fun saveStatic(addresses: List<String>) {
        val clean = addresses.distinct().sorted()
        prefs.edit().putStringSet(KEY_STATIC, clean.toSet()).apply()
        _staticAddresses.value = clean
    }

    private fun resolve(address: String): Endpoint? = runCatching {
        Endpoint.parse(address)?.let { (host, port) -> Endpoint(InetAddress.getByName(host), port) }
    }.getOrNull()

    private fun staticEndpoints(): List<Endpoint> = _staticAddresses.value.mapNotNull(::resolve)

    private fun probeStaticAddresses() = _staticAddresses.value.forEach(::probeStatic)

    private fun probeStatic(address: String): Boolean {
        val at = resolve(address) ?: return false
        val info = locator.identify(at)?.takeIf { it.id != identity.id } ?: return false
        table.seen(info.id, info.name, info.platform, listOf(at), viaMdns = false)
        refreshDevices()
        return true
    }

    // ---- önbellek ----

    /** Uygulama yeni açıldı, süren gönderim olamaz. Çekilen fotoğraflar yeniden denenebilsin diye bir gün tutulur. */
    private fun cleanCache() {
        File(app.cacheDir, "send").listFiles()?.forEach { it.delete() }
        val cutoff = System.currentTimeMillis() - 24 * 60 * 60 * 1000L
        for (dir in listOf("camera", "scans")) {
            File(app.cacheDir, dir).listFiles()?.filter { it.lastModified() < cutoff }?.forEach { it.delete() }
        }
    }

    /** Belge kitaplığına bir değişiklik yapıldığını bildirir. */
    fun bumpScans() {
        _scansVersion.value += 1
    }

    companion object {
        private const val KEY_NAME = "device_name"
        private const val KEY_AUTO_UPDATE = "auto_update_check"
        private const val KEY_LAST_UPDATE_CHECK = "last_update_check"
        private const val KEY_BACKGROUND = "background_receive"
        private const val KEY_STATIC = "static_addresses"
        private const val KEY_ENDPOINT = "endpoint_"

        /** Ekran dönmesi ve ekranlar arası geçiş gibi kısa aralarda alıcı ve keşif açık kalır. */
        private const val LINGER_MS = 15_000L

        /** Dosya alınırken ekran kapalı olsa bile alıcının en fazla bu kadar açık kalması. */
        private const val RECEIVE_WAIT_MS = 6 * 60 * 60 * 1000L
        private const val MONITOR_PERIOD_MS = 25_000L
        private const val MONITOR_MIN_GAP_MS = 1_000L
        private const val INCOMING_CHECK_MS = 10_000L
        private const val INCOMING_IDLE_MS = 90_000L
    }
}
