package com.caner.ekosistem.service

import android.content.Context
import android.net.wifi.WifiManager
import android.os.PowerManager

/**
 * Aktarım sürerken telefonun uyumasını ve Wi-Fi'ın yavaşlamasını engelleyen kilitler. Süre sınırı,
 * unutulmuş bir kilidin pili bitirmesini önler; her yeni dosyada [acquire] ile yenilenir.
 */
class TransferLocks(context: Context, tag: String) {
    private val wake = (context.getSystemService(Context.POWER_SERVICE) as PowerManager)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Ekosistem:$tag")
        .apply { setReferenceCounted(false) }

    @Suppress("DEPRECATION") // Yerine önerilen düşük gecikme kipi yalnızca ekran açıkken etkilidir.
    private val wifi = (context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager)
        ?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "Ekosistem:$tag")
        ?.apply { setReferenceCounted(false) }

    @Synchronized
    fun acquire() {
        runCatching { wake.acquire(MAX_MS) }
        runCatching { wifi?.acquire() }
    }

    @Synchronized
    fun release() {
        if (wake.isHeld) runCatching { wake.release() }
        wifi?.let { if (it.isHeld) runCatching { it.release() } }
    }

    private companion object {
        const val MAX_MS = 2 * 60 * 60 * 1000L
    }
}
