package com.caner.ekosistem.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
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
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap

/**
 * Keşif: Android'in yerleşik mDNS'i (NsdManager) ile tarama ve UDP yayın duyuruları (43111).
 * Yalnızca uygulamanın bir ekranı açıkken çalışır. Telefonun kendi mDNS kaydını alıcıyla birlikte
 * [com.caner.ekosistem.Container] yönetir ([registerNsd]).
 *
 * Bir örnek bir kez başlatılır ve durdurulur; yeniden taramak için yeni örnek kurulur.
 */
class Discovery(
    private val context: Context,
    private val identity: Identity,
    private val httpsPort: () -> Int,
    private val listener: Listener,
) {
    /** Çağrılar farklı iş parçacıklarından gelir. */
    interface Listener {
        fun onSeen(id: String, name: String, platform: String, at: List<Endpoint>, viaMdns: Boolean)

        /** Cihazın mDNS kaydı geri çekildi. */
        fun onLost(id: String)

        /** Telefon başka bir ağa geçti; bilinen adresler artık geçerli olmayabilir. */
        fun onNetworkChanged()
    }

    private val nsd = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** mDNS hizmet adı -> cihaz kimliği. Bir cihaz ad değiştirince kısa süre iki kayıtla görünebilir. */
    private val resolvedNames = ConcurrentHashMap<String, String>()
    private val resolveQueue = ArrayDeque<NsdServiceInfo>()
    private var resolving = false
    private var browser: NsdManager.DiscoveryListener? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var networkJob: Job? = null
    private var knownAddresses: Set<String> = emptySet()
    private var multicastLock: WifiManager.MulticastLock? = null

    @Volatile
    private var udp: DatagramSocket? = null

    @Volatile
    private var running = false

    fun start() {
        if (running) return
        running = true
        knownAddresses = localAddresses().toSet()
        acquireMulticastLock()
        browseNsd()
        startUdp()
        watchNetwork()
        scope.launch {
            while (isActive) {
                sendHello(null)
                delay(ANNOUNCE_INTERVAL_MS)
            }
        }
    }

    fun stop() {
        if (!running) return
        running = false
        scope.cancel()
        networkCallback?.let { runCatching { connectivity?.unregisterNetworkCallback(it) } }
        networkCallback = null
        stopBrowsing()
        udp?.close()
        udp = null
        multicastLock?.let { if (it.isHeld) runCatching { it.release() } }
        multicastLock = null
    }

    /** Cihaz adı ya da kapı değişince beklemeden yeniden duyurur. */
    fun announceNow() {
        if (running) scope.launch { sendHello(null) }
    }

    // ---- ağ değişimi ----

    private fun watchNetwork() {
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) = networkChanged()

            override fun onLost(network: Network) = networkChanged()
        }
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
            .build()
        runCatching { connectivity?.registerNetworkCallback(request, callback) }
            .onSuccess { networkCallback = callback }
            .onFailure { Log.w(TAG, "ağ değişimi izlenemiyor", it) }
    }

    /** Geri çağrılar art arda gelir; adresler gerçekten değiştiyse tarama bir kez yenilenir. */
    @Synchronized
    private fun networkChanged() {
        networkJob?.cancel()
        networkJob = scope.launch {
            delay(NETWORK_SETTLE_MS)
            val current = localAddresses().toSet()
            if (!running || current == knownAddresses) return@launch
            knownAddresses = current
            Log.i(TAG, "ağ değişti; keşif yenileniyor")
            listener.onNetworkChanged()
            stopBrowsing()
            browseNsd()
            sendHello(null)
        }
    }

    // ---- NSD (mDNS) ----

    private fun acquireMulticastLock() {
        multicastLock = (context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager)
            ?.createMulticastLock("ekosistem")
            ?.apply {
                setReferenceCounted(false)
                runCatching { acquire() }
            }
    }

    @Synchronized
    private fun browseNsd() {
        if (!running) return
        val l = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "mDNS taraması başarısız: $errorCode")
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}

            override fun onDiscoveryStarted(serviceType: String) {}

            override fun onDiscoveryStopped(serviceType: String) {}

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (running) enqueueResolve(serviceInfo)
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                if (!running) return
                val id = resolvedNames.remove(serviceInfo.serviceName) ?: return
                // Aynı cihazın başka adla duran kaydı varsa cihaz gitmemiştir.
                if (id !in resolvedNames.values) listener.onLost(id)
            }
        }
        browser = l
        runCatching { nsd?.discoverServices(Protocol.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, l) }
            .onFailure { Log.w(TAG, "mDNS taraması başlatılamadı", it) }
    }

    @Synchronized
    private fun stopBrowsing() {
        browser?.let { runCatching { nsd?.stopServiceDiscovery(it) } }
        browser = null
        resolvedNames.clear()
        synchronized(resolveQueue) { resolveQueue.clear() }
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
            val n = if (running) resolveQueue.poll() else null
            if (n == null) resolving = false
            n
        } ?: return
        resolve(next, retries = 2)
    }

    @Suppress("DEPRECATION") // Yerine geçen registerServiceInfoCallback yalnız Android 14+ üzerinde var.
    private fun resolve(info: NsdServiceInfo, retries: Int) {
        val l = object : NsdManager.ResolveListener {
            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                if (retries > 0 && running) {
                    scope.launch {
                        delay(RESOLVE_RETRY_MS)
                        resolve(info, retries - 1)
                    }
                } else {
                    resolveNext()
                }
            }

            override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                if (running) resolved(serviceInfo)
                resolveNext()
            }
        }
        try {
            nsd?.resolveService(info, l)
        } catch (e: IllegalArgumentException) {
            resolveNext()
        }
    }

    private fun resolved(info: NsdServiceInfo) {
        fun attribute(key: String) = info.attributes?.get(key)?.toString(Charsets.UTF_8)?.takeIf { it.isNotBlank() }
        val id = attribute("id") ?: return
        if (id == identity.id || id.length > MAX_ID_CHARS) return
        resolvedNames[info.serviceName] = id
        val at = hostsOf(info).filter(::usable).map { Endpoint(it, info.port) }
        if (at.isEmpty()) return
        val name = Protocol.boundedName(attribute("name") ?: info.serviceName)
        listener.onSeen(id, name, attribute("platform").orEmpty().take(16), at, viaMdns = true)
    }

    private fun hostsOf(info: NsdServiceInfo): List<InetAddress> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            info.hostAddresses
        } else {
            @Suppress("DEPRECATION")
            listOfNotNull(info.host)
        }

    // ---- UDP yayın ----

    private fun startUdp() {
        val socket = try {
            DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                soTimeout = 1000
                bind(InetSocketAddress(Protocol.UDP_PORT))
            }
        } catch (e: Exception) {
            Log.w(TAG, "UDP ${Protocol.UDP_PORT} bağlanamadı; yalnızca mDNS kullanılacak", e)
            return
        }
        udp = socket
        Thread({ receiveLoop(socket) }, "ekosistem-udp").apply {
            isDaemon = true
            start()
        }
    }

    private fun receiveLoop(socket: DatagramSocket) {
        val buf = ByteArray(2048)
        while (running && !socket.isClosed) {
            val packet = DatagramPacket(buf, buf.size)
            try {
                socket.receive(packet)
            } catch (e: SocketTimeoutException) {
                continue
            } catch (e: Exception) {
                // Ağ kesilince alma hata verebilir; soket kapanmadıysa dinleme sürer.
                if (!running || socket.isClosed) break
                Log.w(TAG, "UDP alım hatası", e)
                Thread.sleep(1000)
                continue
            }
            val hello = UdpHello.decode(buf, packet.length) ?: continue
            val from = packet.address ?: continue
            if (hello.id == identity.id || !usable(from)) continue
            listener.onSeen(hello.id, hello.name, hello.platform, listOf(Endpoint(from, hello.port)), viaMdns = false)
            if (!hello.reply) sendHello(from)
        }
    }

    /** `target` null ise yayına gönderilir: genel yayın adresi ve her ağın kendi yayın adresi. */
    private fun sendHello(target: InetAddress?) {
        val socket = udp ?: return
        val bytes = UdpHello(identity.id, identity.name, Protocol.PLATFORM, httpsPort(), reply = target != null).encode()
        val targets = if (target != null) listOf(target) else broadcastAddresses()
        for (address in targets) {
            // Ağ yokken ya da bir ağ yayına izin vermezken sessizce geçilir.
            runCatching { socket.send(DatagramPacket(bytes, bytes.size, address, Protocol.UDP_PORT)) }
        }
    }

    companion object {
        private const val TAG = "Ekosistem.Discovery"
        private const val ANNOUNCE_INTERVAL_MS = 2_000L
        private const val NETWORK_SETTLE_MS = 1_500L
        private const val RESOLVE_RETRY_MS = 500L
        private const val MAX_ID_CHARS = 64

        /** Mobil veri arayüzleri: adresleri yerel ağdan erişilemez, gösterilmez ve yayın yapılmaz. */
        private val MOBILE_PREFIXES = listOf("rmnet", "ccmni", "clat", "v4-", "dummy")
        private val BROADCAST: InetAddress = InetAddress.getByName("255.255.255.255")

        /**
         * Telefonu mDNS'e kaydeder. Kaydı sistemin yanıtlayıcısı yürütür: bilgisayarın sorguları
         * uygulama uyanmadan yanıtlanır, bu yüzden arka planda da görünür kalır. Başarısızsa null.
         */
        fun registerNsd(context: Context, identity: Identity, httpsPort: Int): NsdManager.RegistrationListener? {
            val nsd = context.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return null
            val info = NsdServiceInfo().apply {
                serviceName = "Ekosistem ${Protocol.boundedName(identity.name).take(20)} ${identity.id.take(4)}"
                serviceType = Protocol.SERVICE_TYPE
                setPort(httpsPort)
                setAttribute("id", identity.id)
                setAttribute("name", Protocol.boundedName(identity.name))
                setAttribute("platform", Protocol.PLATFORM)
                setAttribute("version", Protocol.VERSION.toString())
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

        private fun usable(address: InetAddress): Boolean =
            !address.isAnyLocalAddress && !address.isLoopbackAddress && !address.isMulticastAddress

        private fun interfaces(): List<NetworkInterface> = try {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().filter { nic -> nic.isUp && !nic.isLoopback && MOBILE_PREFIXES.none { nic.name.startsWith(it) } }
        } catch (e: Exception) {
            emptyList()
        }

        private fun broadcastAddresses(): List<InetAddress> =
            (interfaces().flatMap { it.interfaceAddresses }.mapNotNull { it.broadcast } + BROADCAST).distinct()

        /** Cihazın kendi yerel ağ IPv4 adresleri (arayüzde göstermek için); ev ağı önce. */
        fun localAddresses(): List<String> = interfaces()
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .sortedBy { Endpoint.rank(it) }
            .mapNotNull { it.hostAddress }
    }
}
