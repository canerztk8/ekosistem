package com.caner.ekosistem.core

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

/** Bir cihazın bağlanılabilen adresi. */
data class Endpoint(val host: InetAddress, val port: Int) {
    override fun toString(): String {
        val address = host.hostAddress ?: ""
        return if (host is Inet6Address) "[$address]:$port" else "$address:$port"
    }

    companion object {
        /**
         * Bağlantı için adreslerin tercih sırası (masaüstündeki `addr_rank` ile aynı): ev ağı, diğer
         * IPv4, sanal ağ (100.64/10, Tailscale gibi), genel IPv6; kendine atanmış 169.254 ve bölge
         * kimliği isteyen `fe80::` en son.
         */
        fun rank(a: InetAddress): Int = when {
            a.isLoopbackAddress -> 6
            a is Inet4Address -> when {
                a.isLinkLocalAddress -> 4
                a.isSiteLocalAddress -> 0
                isSharedRange(a) -> 2
                else -> 1
            }
            a.isLinkLocalAddress -> 5
            else -> 3
        }

        private fun isSharedRange(a: Inet4Address): Boolean {
            val b = a.address
            return b[0].toInt() == 100 && (b[1].toInt() and 0xC0) == 64
        }

        /** "ip", "ip:kapı", "[ipv6]:kapı" ya da çıplak IPv6; geçersizse null. Kapı yoksa varsayılan kullanılır. */
        fun parse(address: String): Pair<String, Int>? {
            val s = address.trim()
            val host: String
            val portText: String
            when {
                s.startsWith("[") -> {
                    val end = s.indexOf(']')
                    if (end < 0) return null
                    host = s.substring(1, end)
                    val rest = s.substring(end + 1)
                    if (rest.isNotEmpty() && !rest.startsWith(":")) return null
                    portText = rest.removePrefix(":")
                }
                s.count { it == ':' } > 1 -> {
                    host = s
                    portText = ""
                }
                else -> {
                    host = s.substringBefore(':')
                    portText = s.substringAfter(':', "")
                }
            }
            val port = portText.trim().let { if (it.isEmpty()) Protocol.DEFAULT_PORT else it.toIntOrNull() ?: return null }
            if (host.isBlank() || host.any { it.isWhitespace() } || port !in 1..65535) return null
            return host.trim() to port
        }

        /** [parse] sonucunun saklanan ve gösterilen biçimi. */
        fun format(host: String, port: Int): String = if (':' in host) "[$host]:$port" else "$host:$port"
    }
}

/** Arayüzde gösterilen cihaz: ağda görülen ya da eşleşmiş (çevrimdışı olabilir). */
data class Device(
    val id: String,
    val name: String,
    val platform: String,
    /** Gösterilecek adres; hiç görülmemiş eşleşmiş cihazda null. */
    val address: Endpoint?,
    val paired: Boolean,
    val online: Boolean,
    /** Kayıt bu telefonda duruyor ama karşı cihaz artık tanımıyor: yeniden eşleşmek gerekir. */
    val needsPairing: Boolean = false,
) {
    /** Dosya gönderilebilir mi (çevrimdışı görünen cihaz da denenir; keşif gecikmiş olabilir). */
    val ready: Boolean get() = paired && !needsPairing
}

/**
 * Bulunan cihazlar. Keşif iki kaynaktan gelir: UDP duyurusu (iki saniyede bir tekrarlanır) ve mDNS
 * (kayıt değişmedikçe tekrar bildirilmez). Bu yüzden "çevrimiçi" yalnızca son görülme zamanına
 * bakılarak belirlenemez: mDNS kaydı duran cihaz da çevrimiçidir.
 */
class DeviceTable(private val now: () -> Long = { System.nanoTime() / 1_000_000 }) {
    class Entry internal constructor(val id: String) {
        var name = ""
            internal set
        var platform = ""
            internal set
        internal var endpoints: List<Endpoint> = emptyList()
        internal var viaMdns = false
        internal var lastSeen: Long? = null

        val preferred: Endpoint? get() = endpoints.minByOrNull { Endpoint.rank(it.host) }
    }

    private val entries = HashMap<String, Entry>()

    private fun online(e: Entry): Boolean = e.viaMdns || e.lastSeen?.let { now() - it < ONLINE_WINDOW_MS } == true

    /** Cihaz görüldü; arayüzde bir şey değiştiyse true döner. */
    @Synchronized
    fun seen(id: String, name: String, platform: String, at: List<Endpoint>, viaMdns: Boolean): Boolean {
        val e = entries.getOrPut(id) { Entry(id) }
        val before = listOf(online(e), e.name, e.platform, e.preferred)
        e.name = name
        e.platform = platform
        e.viaMdns = e.viaMdns || viaMdns
        e.lastSeen = now()
        remember(e, at)
        return before != listOf(true, e.name, e.platform, e.preferred)
    }

    /** Cihaz bu adresten yanıt verdi. */
    @Synchronized
    fun reached(peer: Peer, at: Endpoint): Boolean =
        seen(peer.id, entries[peer.id]?.name?.ifEmpty { null } ?: peer.name, peer.platform, listOf(at), viaMdns = false)

    /** Daha önce ulaşılan adresi, cihazı çevrimiçi saymadan aday olarak ekler. */
    @Synchronized
    fun hint(id: String, at: Endpoint) {
        val e = entries.getOrPut(id) { Entry(id) }
        e.endpoints = (e.endpoints + at).distinct().take(MAX_ENDPOINTS)
    }

    /** Hiçbir adresten yanıt gelmedi: adresler hatırlanır, cihaz çevrimdışı görünür. */
    @Synchronized
    fun unreachable(id: String): Boolean {
        val e = entries[id] ?: return false
        val was = online(e)
        e.viaMdns = false
        e.lastSeen = null
        return was
    }

    /** mDNS kaydı geri çekildi; UDP duyurusu sürüyorsa cihaz yine çevrimiçidir. */
    @Synchronized
    fun lost(id: String): Boolean {
        val e = entries[id] ?: return false
        val was = online(e)
        e.viaMdns = false
        return was != online(e)
    }

    /** Keşif durdu ya da ağ değişti: adresler kalır ama hiçbir cihaz çevrimiçi sayılmaz. */
    @Synchronized
    fun allOffline() = entries.values.forEach {
        it.viaMdns = false
        it.lastSeen = null
    }

    @Synchronized
    fun isOnline(id: String): Boolean = entries[id]?.let(::online) == true

    /** Cihazın bağlanma adayları, tercih sırasıyla. */
    @Synchronized
    fun candidates(id: String): List<Endpoint> = entries[id]?.endpoints.orEmpty().sortedBy { Endpoint.rank(it.host) }

    /** Arayüz listesi: eşleşmiş cihazların hepsi (çevrimdışı olsalar da) ve çevrimiçi diğer cihazlar. */
    @Synchronized
    fun list(peers: List<Peer>, needsPairing: (String) -> Boolean): List<Device> {
        val paired = peers.map { p ->
            val e = entries[p.id]
            Device(p.id, p.displayName, p.platform, e?.preferred, paired = true, online = e != null && online(e), needsPairing = needsPairing(p.id))
        }
        val ids = peers.mapTo(HashSet()) { it.id }
        val others = entries.values.filter { it.id !in ids && online(it) }
            .map { Device(it.id, it.name, it.platform, it.preferred, paired = false, online = true) }
        return (paired + others).sortedWith(
            compareByDescending<Device> { it.paired }.thenByDescending { it.online }.thenBy { it.name.lowercase() },
        )
    }

    private fun remember(e: Entry, at: List<Endpoint>) {
        e.endpoints = (at + e.endpoints).distinct().take(MAX_ENDPOINTS)
    }

    companion object {
        /** Duyuru yapan cihaz bu süre boyunca çevrimiçi sayılır. */
        const val ONLINE_WINDOW_MS = 90_000L
        private const val MAX_ENDPOINTS = 8
    }
}
