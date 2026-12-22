package com.caner.ekosistem

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.net.InetAddress
import javax.net.SocketFactory

/**
 * İnterneti olmayan bir Wi-Fi ağında Android bağlantıları mobil veriden çıkarır ve yanı başındaki
 * bilgisayara ulaşılamaz. Adres, varsayılan olmayan bir ağın kendi alt ağındaysa bağlantı o ağdan kurulur.
 */
object LanNetwork {
    /** `host` için kullanılacak soketler; varsayılan ağ uygunsa null. */
    fun socketsFor(context: Context, host: InetAddress): SocketFactory? = runCatching {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val active = manager.activeNetwork
        // VPN açıkken bağlantıyı VPN'in dışına çıkarmak sistemce engellenebilir; seçim sisteme bırakılır.
        if (active != null && manager.getNetworkCapabilities(active)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) return null
        if (active != null && onLink(manager, active, host)) return null
        @Suppress("DEPRECATION") // Tek seferlik soru için geri çağrı kaydetmek gereksiz.
        manager.allNetworks.firstOrNull { it != active && onLink(manager, it, host) }?.socketFactory
    }.getOrNull()

    private fun onLink(manager: ConnectivityManager, network: Network, host: InetAddress): Boolean =
        manager.getLinkProperties(network)?.routes.orEmpty().any { !it.isDefaultRoute && it.matches(host) }
}
