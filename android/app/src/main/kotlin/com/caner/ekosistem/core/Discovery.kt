package com.caner.ekosistem.core

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap

/** Ağda görülen cihaz. `paired`/`secret` eşleşmiş cihazlar için doludur. */
data class Device(
    val id: String,
    val name: String,
    val platform: String,
    val host: InetAddress,
    val port: Int,
    val paired: Boolean,
    val fingerprint: String? = null,
    val secret: String? = null,
)

/**
 * Keşif: Android'in yerleşik mDNS'ini (NsdManager) hem kayıt hem tarama için kullanır,
 * ayrıca UDP yayın duyuruları (43111) ile yedeklendi. Yalnızca ekran açıkken çalışır.
 *
 * `registerService` false ise telefon mDNS'e buradan kaydedilmez; kaydı "Arka planda al" servisi
 * tutar (ikisi aynı anda kaydolursa ekran kapanınca bilgisayar telefonu bir süre listeden düşürür).
 */
class Discovery(
    private val context: Context,
    private val identity: Identity,
    private val httpsPort: Int,
    private val peers: PeerStore,
    private val onFound: (Device) -> Unit,
    private val onLost: (Device) -> Unit,
    private val registerService: Boolean = true,
) {
    private val nsd: NsdManager by lazy { context.getSystemService(Context.NSD_SERVICE) as NsdManager }
    private val known = ConcurrentHashMap<String, Device>()
    /** UDP ile görülen cihazların son görülme zamanı; mDNS ile çözülenler zaman aşımına uğramaz. */
    private val lastSeen = ConcurrentHashMap<String, Long>()
    private val resolvedNames = ConcurrentHashMap<String, String>() // serviceName -> id
    private val resolveQueue = ArrayDeque<NsdServiceInfo>()
    private var resolving = false
    private var registration: NsdManager.RegistrationListener? = null
    private var browser: NsdManager.DiscoveryListener? = null
    private var udp: DatagramSocket? = null
    private var udpThread: Thread? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var announceJob: Job? = null
    private var expiryJob: Job? = null

    @Volatile
    private var running = false

    fun start() {
        if (running) return
        running = true
        if (registerService) registration = registerNsd(context, identity, httpsPort)
        browseNsd()
        startUdp()
        expiryJob = scope.launch {
            while (isActive) {
                delay(EXPIRY_CHECK_MS)
                expireUdpDevices()
            }
        }
    }

    fun stop() {
        if (!running) return
        running = false
        setAnnouncing(false)
        expiryJob?.cancel()
        expiryJob = null
        registration?.let { runCatching { nsd.unregisterService(it) } }
        registration = null
        browser?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        browser = null
        udp?.close()
        udp = null
        multicastLock?.let { if (it.isHeld) runCatching { it.release() } }
        multicastLock = null
        known.clear()
        lastSeen.clear()
        resolvedNames.clear()
        synchronized(resolveQueue) {
            resolveQueue.clear()
            resolving = false
        }
    }

    /** Açıkken her 2 saniyede bir yayın duyurusu yapar (karşı tarafın listesinde görünsün diye). */
    fun setAnnouncing(on: Boolean) {
        announceJob?.cancel()
        announceJob = null
        if (!on || !running) return
        announceJob = scope.launch {
            while (isActive) {
                sendHello(null)
                delay(ANNOUNCE_INTERVAL_MS)
            }
        }
    }

    /** Kayıtlı cihazları yeniden duyurmak için tek seferlik yayın. */
    fun announceNow() {
        if (running) sendHello(null)
    }

    // ---- NSD (mDNS) ----

    private fun browseNsd() {
        val listener = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "mDNS taraması başarısız: $errorCode")
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}

            override fun onDiscoveryStarted(serviceType: String) {}

            override fun onDiscoveryStopped(serviceType: String) {}

            override fun onServiceFound(serviceInfo: NsdServiceInfo) = enqueueResolve(serviceInfo)

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                val id = resolvedNames.remove(serviceInfo.serviceName) ?: return
                lastSeen.remove(id)
                known.remove(id)?.let { onLost(it) }
            }
        }
        browser = listener
        runCatching { nsd.discoverServices(Protocol.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener) }
            .onFailure { Log.w(TAG, "mDNS taraması başlatılamadı", it) }
    }

    // Aynı anda tek bir çözümleme yapılabilir (FAILURE_ALREADY_ACTIVE), sırayla ilerlenir.
    private fun enqueueResolve(info: NsdServiceInfo) {
        synchronized(resolveQueue) {
            resolveQueue.add(info)
            if (resolving) return
            resolving = true
        }
        resolveNext()
    }

    private fun resolveNext() {
        val next = synchronized(resolveQueue) {
            val n = resolveQueue.poll()
            if (n == null) resolving = false
            n
        }
        if (next == null) return
        val listener = object : NsdManager.ResolveListener {
            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = resolveNext()

            override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                val id = serviceInfo.attributes?.get("id")?.toString(Charsets.UTF_8)
                if (!id.isNullOrBlank() && id != identity.id) {
                    resolvedNames[serviceInfo.serviceName] = id
                    val host = serviceInfo.hostAddresses.firstOrNull { it is Inet4Address }
                        ?: serviceInfo.hostAddresses.firstOrNull()
                    if (host != null) {
                        val name = serviceInfo.attributes?.get("name")?.toString(Charsets.UTF_8)?.takeIf { it.isNotBlank() }
                            ?: serviceInfo.serviceName
                        val platform = serviceInfo.attributes?.get("platform")?.toString(Charsets.UTF_8) ?: ""
                        report(id, name, platform, host, serviceInfo.port, viaMdns = true)
                    }
                }
                resolveNext()
            }
        }
        try {
            nsd.resolveService(next, listener)
        } catch (e: IllegalArgumentException) {
            resolveNext()
        }
    }

    // ---- UDP yayın ----

    private fun startUdp() {
        multicastLock = (context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager)
            ?.createMulticastLock("ekosistem")
            ?.apply {
                setReferenceCounted(false)
                acquire()
            }
        val socket = try {
            DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                bind(InetSocketAddress(Protocol.UDP_PORT))
            }
        } catch (e: Exception) {
            Log.w(TAG, "UDP ${Protocol.UDP_PORT} bağlanamadı; yalnızca mDNS kullanılacak", e)
            return
        }
        udp = socket
        udpThread = Thread({
            val buf = ByteArray(2048)
            while (running) {
                val packet = DatagramPacket(buf, buf.size)
                try {
                    socket.receive(packet)
                } catch (e: SocketTimeoutException) {
                    continue
                } catch (e: Exception) {
                    if (running) Log.w(TAG, "UDP alım hatası", e)
                    break
                }
                val hello = UdpHello.decode(buf, packet.length) ?: continue
                if (hello.id == identity.id) continue
                val host = pickHost(packet.address) ?: continue
                report(hello.id, hello.name, hello.platform, host, hello.port, viaMdns = false)
                if (!hello.reply) sendHello(InetSocketAddress(packet.address, Protocol.UDP_PORT))
            }
        }, "ekosistem-udp").apply {
            isDaemon = true
            start()
        }
        socket.soTimeout = 1000
    }

    /** `target` null ise yayına gönderilir. */
    private fun sendHello(target: InetSocketAddress?) {
        val socket = udp ?: return
        val bytes = UdpHello(identity.id, identity.name, Protocol.PLATFORM, httpsPort, reply = target != null).encode()
        try {
            if (target != null) {
                socket.send(DatagramPacket(bytes, bytes.size, target))
            } else {
                socket.send(DatagramPacket(bytes, bytes.size, BROADCAST, Protocol.UDP_PORT))
            }
        } catch (e: Exception) {
            // Ağ yokken sessizce geç.
        }
    }

    private fun report(id: String, name: String, platform: String, host: InetAddress, port: Int, viaMdns: Boolean) {
        val peer = peers.get(id)
        val device = Device(
            id = id,
            name = peer?.displayName ?: Protocol.boundedName(name),
            platform = peer?.platform ?: platform.take(16),
            host = host,
            port = port,
            paired = peer != null,
            fingerprint = peer?.fingerprint,
            secret = peer?.secret,
        )
        known[id] = device
        // mDNS cihazını kaybı `onServiceLost` bildirir; UDP cihazı duyuru kesilince zaman aşımıyla düşer.
        lastSeen[id] = if (viaMdns) Long.MAX_VALUE else System.currentTimeMillis()
        onFound(device)
    }

    /** Son `UDP_EXPIRY_MS` içinde duyuru yapmayan UDP cihazlarını listeden düşürür. */
    private fun expireUdpDevices() {
        val now = System.currentTimeMillis()
        for ((id, seen) in lastSeen) {
            if (seen != Long.MAX_VALUE && now - seen > UDP_EXPIRY_MS) {
                lastSeen.remove(id)
                known.remove(id)?.let { onLost(it) }
            }
        }
    }

    companion object {
        private const val TAG = "Ekosistem.Discovery"
        private const val ANNOUNCE_INTERVAL_MS = 2_000L
        /** Duyurular 2 saniyede bir yapılır; 90 saniye sessizlik cihazın gittiği anlamına gelir. */
        private const val UDP_EXPIRY_MS = 90_000L
        private const val EXPIRY_CHECK_MS = 15_000L
        private val BROADCAST: InetAddress = InetAddress.getByName("255.255.255.255")

        /**
         * Telefonu mDNS'e kaydeder. Kaydı sistemin yanıtlayıcısı yürütür: bilgisayarın sorguları
         * uygulama uyanmadan yanıtlanır, bu yüzden arka planda da görünür kalır. Başarısızsa null.
         */
        fun registerNsd(context: Context, identity: Identity, httpsPort: Int): NsdManager.RegistrationListener? {
            val nsd = context.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return null
            val info = NsdServiceInfo().apply {
                serviceName = "Ekosistem ${identity.name.take(20)} ${identity.id.take(4)}"
                serviceType = Protocol.SERVICE_TYPE
                setPort(httpsPort)
                setAttribute("id", identity.id)
                setAttribute("name", Protocol.boundedName(identity.name))
                setAttribute("platform", Protocol.PLATFORM)
                setAttribute("v", Protocol.VERSION.toString())
            }
            val listener = object : NsdManager.RegistrationListener {
                override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    Log.w(TAG, "mDNS kaydı başarısız: $errorCode")
                }

                override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}

                override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {}

                override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {}
            }
            return try {
                nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
                listener
            } catch (e: Exception) {
                Log.w(TAG, "mDNS kaydı başlatılamadı", e)
                null
            }
        }

        fun unregisterNsd(context: Context, listener: NsdManager.RegistrationListener?) {
            val nsd = context.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
            listener?.let { runCatching { nsd.unregisterService(it) } }
        }

        /** Bağlantı için adres seçimi: IPv4 yeğlenir; başarısızsa null. */
        fun pickHost(address: InetAddress): InetAddress? =
            if (address.isAnyLocalAddress || address.isLoopbackAddress) null else address

        /** Cihazın kendi Wi-Fi/Ethernet IPv4 adresleri (arayüzde göstermek için). */
        fun localAddresses(): List<String> {
            return try {
                java.net.NetworkInterface.getNetworkInterfaces().asSequence()
                    .filter { it.isUp && !it.isLoopback }
                    .flatMap { it.inetAddresses.asSequence() }
                    .filterIsInstance<Inet4Address>()
                    .map { it.hostAddress ?: "" }
                    .filter { it.isNotEmpty() }
                    .toList()
            } catch (e: Exception) {
                emptyList()
            }
        }
    }
}
