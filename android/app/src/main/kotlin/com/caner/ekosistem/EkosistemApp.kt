package com.caner.ekosistem

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.caner.ekosistem.core.Device
import com.caner.ekosistem.core.Https
import com.caner.ekosistem.core.Identity
import com.caner.ekosistem.core.MediaStoreSink
import com.caner.ekosistem.core.MediaStoreSinkFactory
import com.caner.ekosistem.core.Pairing
import com.caner.ekosistem.core.Peer
import com.caner.ekosistem.core.PeerStore
import com.caner.ekosistem.core.Protocol
import com.caner.ekosistem.core.ReceiveServer
import com.caner.ekosistem.core.scan.ScanStore
import com.caner.ekosistem.core.Sender
import com.caner.ekosistem.core.Util
import com.caner.ekosistem.service.ListenService
import com.caner.ekosistem.service.ReceiveService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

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

    /** Doğrulama sorusunun yanıtı; sunucu iş parçacığı burada (en fazla 20 saniye) bekler. */
    private var pairVerifyAnswer: CountDownLatch? = null

    @Volatile
    private var pairVerifyResult = false

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message

    private val _clipboard = MutableStateFlow<ClipboardNotice?>(null)
    val clipboard: StateFlow<ClipboardNotice?> = _clipboard

    private val _upload = MutableStateFlow<UploadState>(UploadState.Idle)
    val upload: StateFlow<UploadState> = _upload

    private val _devices = MutableStateFlow<List<Device>>(emptyList())
    val devices: StateFlow<List<Device>> = _devices

    private val _peersVersion = MutableStateFlow(0)
    val peersVersion: StateFlow<Int> = _peersVersion

    private var server: ReceiveServer? = null

    /** Seçili dile göre metinler (servis ve kanca mesajları için). */
    private val strings: Context get() = AppLocale.localized(app)

    val receivePort: Int
        get() = server?.listeningPort ?: Protocol.DEFAULT_PORT

    fun deviceName(): String =
        prefs.getString(KEY_NAME, null)?.trim()?.takeIf { it.isNotEmpty() }
            ?: (Build.MODEL ?: "Android").take(32)

    fun setDeviceName(name: String) {
        val cleaned = name.trim().take(32)
        prefs.edit().putString(KEY_NAME, cleaned).apply()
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

    // ---- alıcı (yalnızca ekran açıkken; "Arka planda al" açıkken her zaman) ----

    /** Ana ekran görünür mü: servis kapanırken alıcıyı kim kapatacak buna göre seçilir. */
    private var screens = 0

    fun screenShown() {
        screens += 1
    }

    fun screenHidden() {
        screens -= 1
    }

    val screenVisible: Boolean get() = screens > 0

    /** Alıcıyı başlatır; zaten çalışıyorsa ya da başarılıysa true, başlatılamazsa false. */
    fun startReceiver(): Boolean {
        if (server != null) return true
        return try {
            server = ReceiveServer.start(identity, peers, MediaStoreSinkFactory(app.contentResolver), hooks)
            _receiver.value = ReceiverState.On(receivePort)
            true
        } catch (e: Exception) {
            _message.value = strings.getString(R.string.receiver_failed, e.message ?: "")
            false
        }
    }

    fun stopReceiver() {
        server?.stop()
        server = null
        _receiver.value = ReceiverState.Off
        _incoming.value = null
    }

    private val hooks = object : ReceiveServer.Hooks {
        override fun onPairRequest(peerName: String, pin: String) {
            main.post { _pairRequest.value = PairRequest(peerName, pin, System.currentTimeMillis()) }
        }

        /** Sunucu iş parçacığını kullanıcı yanıtlayana kadar (en fazla 20 saniye) bekletir. */
        override fun onPairVerify(peerName: String, code: String): Boolean {
            val latch = CountDownLatch(1)
            pairVerifyResult = false
            pairVerifyAnswer = latch
            main.post { _pairVerify.value = PairVerifyRequest(peerName, code, System.currentTimeMillis()) }
            val answered = runCatching { latch.await(Pairing.CONFIRM_TIMEOUT_MS, TimeUnit.MILLISECONDS) }.getOrDefault(false)
            main.post { _pairVerify.value = null }
            pairVerifyAnswer = null
            return answered && pairVerifyResult
        }

        override fun onPaired(peer: Peer) {
            main.post {
                _peersVersion.value += 1
                _message.value = strings.getString(R.string.paired_with, peer.displayName)
            }
        }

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
                if (!screenVisible) Notices.received(strings, text)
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
                if (!screenVisible) {
                    Notices.clipboard(strings, strings.getString(R.string.clipboard_received, notice.peerName))
                }
            }
        }

        override fun onProgress(peerName: String, fileName: String, received: Long, size: Long) {
            val current = _incoming.value
            val isNew = current == null || current.fileName != fileName || current.peerName != peerName
            _incoming.value = if (!isNew) current.copy(received = received) else Incoming(peerName, fileName, received, size)
            // İlk veri geldi: ekran kapansa bile (Doze) aktarım sürsün diye ön plan servisi başlatılır.
            // Arka planda dinleme servisi çalışıyorsa kilitleri zaten o tutar; ikinci bir servise gerek yok.
            if (isNew && !ListenService.running) ReceiveService.start(app)
        }
    }

    /** Doğrulama kodu sorusunun yanıtı (Evet/Hayır). */
    fun answerPairVerify(confirmed: Boolean) {
        pairVerifyResult = confirmed
        pairVerifyAnswer?.countDown()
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

    // ---- keşif listesi ----

    fun upsertDevice(device: Device) {
        _devices.value = (_devices.value.filterNot { it.id == device.id } + device)
            .sortedWith(compareByDescending<Device> { it.paired }.thenBy { it.name.lowercase() })
    }

    fun removeDevice(id: String) {
        _devices.value = _devices.value.filterNot { it.id == id }
    }

    fun clearDevices() {
        _devices.value = emptyList()
    }

    /** Eşleşmiş cihaz için sertifikaya sabitlenmiş istemci; değilse eşleşme adımı için serbest istemci. */
    fun senderFor(device: Device): Sender {
        val fp = device.fingerprint
        val secret = device.secret
        return if (device.paired && secret != null && Protocol.isFingerprint(fp ?: "")) {
            Sender(Https.newClient(fp!!), device.host, device.port, secret)
        } else {
            Sender(Https.newPairingClient(), device.host, device.port, null)
        }
    }

    // ---- gönderim durumu ----

    fun setUpload(state: UploadState) {
        _upload.value = state
    }

    fun showMessage(text: String) {
        _message.value = text
    }

    fun consumeMessage() {
        _message.value = null
    }

    fun consumeClipboard() {
        _clipboard.value = null
    }

    fun unpair(peer: Peer) {
        peers.remove(peer.id)
        _peersVersion.value += 1
        _devices.value = _devices.value.map { d ->
            if (d.id == peer.id) d.copy(paired = false, secret = null, fingerprint = null) else d
        }
    }

    /** Eşleşmiş cihaza kullanıcı adı verir (boş ad, cihazın kendi adına döner). */
    fun renamePeer(id: String, alias: String?): Peer? {
        val peer = peers.rename(id, alias) ?: return null
        _peersVersion.value += 1
        // Keşif listesindeki ad da hemen değişsin.
        _devices.value = _devices.value.map { d -> if (d.id == id) d.copy(name = peer.displayName) else d }
        _message.value = strings.getString(R.string.renamed)
        return peer
    }

    fun pairedPeers(): List<Peer> = peers.all()

    fun dismissPairRequest() {
        _pairRequest.value = null
    }

    // ---- elle eklenen adresler ----

    fun staticAddresses(): List<String> = prefs.getStringSet(KEY_STATIC, emptySet()).orEmpty().sorted()

    fun addStaticAddress(address: String) {
        val set = prefs.getStringSet(KEY_STATIC, emptySet()).orEmpty().toMutableSet()
        set.add(address.trim())
        prefs.edit().putStringSet(KEY_STATIC, set).apply()
    }

    fun removeStaticAddress(address: String) {
        val set = prefs.getStringSet(KEY_STATIC, emptySet()).orEmpty().toMutableSet()
        set.remove(address)
        prefs.edit().putStringSet(KEY_STATIC, set).apply()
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
    }
}
