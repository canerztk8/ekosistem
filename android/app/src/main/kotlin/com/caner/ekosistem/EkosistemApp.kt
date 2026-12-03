package com.caner.ekosistem

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.caner.ekosistem.core.Device
import com.caner.ekosistem.core.Https
import com.caner.ekosistem.core.Identity
import com.caner.ekosistem.core.MediaStoreSinkFactory
import com.caner.ekosistem.core.Peer
import com.caner.ekosistem.core.PeerStore
import com.caner.ekosistem.core.Protocol
import com.caner.ekosistem.core.ReceiveServer
import com.caner.ekosistem.core.Sender
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

class EkosistemApp : Application() {
    val container: Container by lazy { Container(this) }
}

sealed interface ReceiverState {
    data object Off : ReceiverState
    data class On(val port: Int) : ReceiverState
}

data class Incoming(val peerName: String, val fileName: String, val received: Long, val size: Long)

data class PairRequest(val peerName: String, val pin: String, val at: Long)

data class ReceivedItem(val peerName: String, val file: ReceiveServer.ReceivedFile)

sealed interface UploadState {
    data object Idle : UploadState
    data class Running(val fileName: String, val sent: Long, val size: Long, val totalSent: Long, val totalSize: Long) : UploadState
    data class Done(val files: Int, val bytes: Long, val target: String) : UploadState
    data class Failed(val message: String) : UploadState
}

/** Uygulama geneli durum: kimlik, eşleşmiş cihazlar, alıcı sunucu ve arayüz akışları. */
class Container(private val app: Application) {
    private val prefs = app.getSharedPreferences("ekosistem", Context.MODE_PRIVATE)
    private val main = Handler(Looper.getMainLooper())

    val identity: Identity by lazy { Identity.loadOrCreate(app.filesDir, deviceName()) }
    val peers: PeerStore by lazy { PeerStore.load(app.filesDir) }

    private val _receiver = MutableStateFlow<ReceiverState>(ReceiverState.Off)
    val receiver: StateFlow<ReceiverState> = _receiver

    private val _incoming = MutableStateFlow<Incoming?>(null)
    val incoming: StateFlow<Incoming?> = _incoming

    private val _received = MutableStateFlow<List<ReceivedItem>>(emptyList())
    val received: StateFlow<List<ReceivedItem>> = _received

    private val _pairRequest = MutableStateFlow<PairRequest?>(null)
    val pairRequest: StateFlow<PairRequest?> = _pairRequest

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message

    private val _upload = MutableStateFlow<UploadState>(UploadState.Idle)
    val upload: StateFlow<UploadState> = _upload

    private val _devices = MutableStateFlow<List<Device>>(emptyList())
    val devices: StateFlow<List<Device>> = _devices

    private val _peersVersion = MutableStateFlow(0)
    val peersVersion: StateFlow<Int> = _peersVersion

    private var server: ReceiveServer? = null

    val receivePort: Int
        get() = server?.listeningPort ?: Protocol.DEFAULT_PORT

    fun deviceName(): String =
        prefs.getString(KEY_NAME, null)?.trim()?.takeIf { it.isNotEmpty() }
            ?: (Build.MODEL ?: "Android").take(32)

    fun setDeviceName(name: String) {
        val cleaned = name.trim().take(32)
        prefs.edit().putString(KEY_NAME, cleaned).apply()
        _message.value = "Cihaz adı kaydedildi (yeniden açıldığında kullanılır)"
    }

    // ---- alıcı (yalnızca ekran açıkken) ----

    fun startReceiver() {
        if (server != null) return
        try {
            server = ReceiveServer.start(identity, peers, MediaStoreSinkFactory(app.contentResolver), hooks)
            _receiver.value = ReceiverState.On(receivePort)
        } catch (e: Exception) {
            _message.value = "Alıcı başlatılamadı: ${e.message}"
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

        override fun onPaired(peer: Peer) {
            main.post {
                _peersVersion.value += 1
                _message.value = "${peer.name} ile eşleşildi"
            }
        }

        override fun onReceived(peerName: String, files: List<ReceiveServer.ReceivedFile>) {
            main.post {
                _incoming.value = null
                _received.value = (files.map { ReceivedItem(peerName, it) } + _received.value).take(50)
                _message.value = if (files.size == 1) {
                    "${peerName}: '${files[0].name}' alındı"
                } else {
                    "${peerName}: ${files.size} dosya alındı"
                }
            }
        }

        override fun onClipboard(peerName: String, text: String) {
            main.post {
                val clipboard = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("Ekosistem", text))
                _message.value = "${peerName} panoya metin gönderdi"
            }
        }

        override fun onProgress(peerName: String, fileName: String, received: Long, size: Long) {
            val current = _incoming.value
            _incoming.value = if (current != null && current.fileName == fileName && current.peerName == peerName) {
                current.copy(received = received)
            } else {
                Incoming(peerName, fileName, received, size)
            }
        }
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
        return if (device.paired && secret != null && !fp.isNullOrBlank()) {
            Sender(Https.newClient(fp), device.host, device.port, secret)
        } else {
            Sender(Https.newClient(null), device.host, device.port, null)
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

    fun unpair(peer: Peer) {
        peers.remove(peer.id)
        _peersVersion.value += 1
        _devices.value = _devices.value.map { d ->
            if (d.id == peer.id) d.copy(paired = false, secret = null, fingerprint = null) else d
        }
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

    companion object {
        private const val KEY_NAME = "device_name"
        private const val KEY_STATIC = "static_addresses"
    }
}
