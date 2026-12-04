package com.caner.ekosistem.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.nsd.NsdManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.caner.ekosistem.AppLocale
import com.caner.ekosistem.EkosistemApp
import com.caner.ekosistem.R
import com.caner.ekosistem.core.Discovery
import com.caner.ekosistem.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * "Arka planda al" açıkken telefonu hep erişilebilir tutan ön plan servisi: alıcıyı çalışır tutar,
 * mDNS kaydıyla bilgisayarın telefonu bulmasını sağlar ve dosya gelirken cihazın uyumasını engeller.
 *
 * Boştayken hiçbir zamanlayıcı ya da uyanıklık kiliti tutulmaz; yalnızca dinleyen bir soket ve sistemin
 * mDNS yanıtlayıcısı vardır. Kalıcı bildirim "Ekosistem dinliyor" der. Ekran açıkken de çalışabilir;
 * o zaman alıcıyı ana ekran, kilitleri dosya başına [ReceiveService] yönetir.
 */
class ListenService : Service() {
    private val container get() = (application as EkosistemApp).container
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val watching = AtomicBoolean(false)
    private var registration: NsdManager.RegistrationListener? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLocale.wrap(newBase))
    }

    /** Yeniden başlatmada (START_STICKY) intent null gelir; kurulum aynı şekilde yapılır. */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createChannel()
        // Servis zaten çalışırken yeniden başlatma isteği gelirse (ana ekran açılışı) aktarım sürüyorsa
        // bildirim "Dosya alınıyor" olarak kalır.
        val text = if (running && container.incoming.value != null) R.string.notif_receiving else R.string.notif_listening
        try {
            startForegroundCompat(getString(text))
        } catch (e: Exception) {
            // Telefon ön plan servisine izin vermedi: ayar kapatılır, nedeni ana ekran açılınca gösterilir.
            Log.w(TAG, "arka planda dinleme başlatılamadı", e)
            container.setBackgroundReceiving(false)
            container.showMessage(getString(R.string.bg_service_failed))
            stopSelf()
            return START_NOT_STICKY
        }
        running = true
        if (!container.startReceiver()) {
            // Nedeni alıcı bildirdi; dinlenecek bir şey yokken servis açık kalmaz.
            stopSelf()
            return START_NOT_STICKY
        }
        acquireMulticastLock()
        if (registration == null) registration = Discovery.registerNsd(this, container.identity, container.receivePort)
        watchTransfers()
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        scope.cancel()
        releaseLocks()
        multicastLock?.let { if (it.isHeld) runCatching { it.release() } }
        multicastLock = null
        Discovery.unregisterNsd(this, registration)
        registration = null
        // Ekran açıkken alıcıyı ana ekran yönetir; kapalıyken onu burada tutan bu servisti.
        if (!container.screenVisible) container.stopReceiver()
        super.onDestroy()
    }

    /**
     * Dosya alınırken uyanıklık kilitlerini tutar, bildirimi "Dosya alınıyor" yapar; aktarım bitip
     * 10 saniye sessizlik olunca kilitleri bırakır. Ekran kapalıyken Doze aktarımı yarıda kesemez.
     */
    private fun watchTransfers() {
        if (!watching.compareAndSet(false, true)) return
        scope.launch {
            while (true) {
                container.incoming.first { it != null }
                acquireLocks()
                updateNotification(R.string.notif_receiving)
                container.incoming.first { it == null }
                delay(IDLE_MS)
                if (container.incoming.value == null) {
                    releaseLocks()
                    updateNotification(R.string.notif_listening)
                }
            }
        }
    }

    /**
     * mDNS sorguları çoklu yayındır; Android pil tasarrufu için bunları Wi-Fi çipinde süzgeçten geçirir.
     * Kayıt görünür kalsın diye kilit tutulur; aksi hâlde bazı telefonlarda sistemin yanıtlayıcısı
     * sorguları görmez.
     */
    private fun acquireMulticastLock() {
        if (multicastLock != null) return
        multicastLock = (applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager)
            ?.createMulticastLock("ekosistem-listen")
            ?.apply {
                setReferenceCounted(false)
                acquire()
            }
    }

    private fun acquireLocks() {
        if (wakeLock == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Ekosistem:listen").apply {
                setReferenceCounted(false)
                acquire(WAKELOCK_MAX_MS)
            }
        }
        if (wifiLock == null) {
            wifiLock = (applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager)
                ?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "Ekosistem:listen")
                ?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
        }
    }

    private fun releaseLocks() {
        wakeLock?.let { if (it.isHeld) runCatching { it.release() } }
        wifiLock?.let { if (it.isHeld) runCatching { it.release() } }
        wakeLock = null
        wifiLock = null
    }

    private fun startForegroundCompat(text: String) {
        val notification = notification(text).build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun createChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.channel_listen), NotificationManager.IMPORTANCE_LOW),
        )
    }

    private fun notification(text: String): NotificationCompat.Builder = NotificationCompat.Builder(this, CHANNEL_ID)
        .setSmallIcon(R.mipmap.ic_launcher)
        .setContentTitle("Ekosistem")
        .setContentText(text)
        .setContentIntent(
            PendingIntent.getActivity(
                this,
                0,
                Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            ),
        )
        .setOngoing(true)
        .setAutoCancel(false)
        .setOnlyAlertOnce(true)

    private fun updateNotification(text: Int) {
        if (!NotificationManagerCompat.from(this).areNotificationsEnabled()) return
        NotificationManagerCompat.from(this).notify(NOTIF_ID, notification(getString(text)).build())
    }

    companion object {
        private const val TAG = "Ekosistem.Listen"
        const val CHANNEL_ID = "listen"
        const val NOTIF_ID = 3
        private const val IDLE_MS = 10_000L
        /** Doze'u yalnızca aktarım süresince engelle; unutulmuş kilide karşı 2 saat üst sınır. */
        private const val WAKELOCK_MAX_MS = 2 * 60 * 60 * 1000L

        /** Servis çalışıyor mu; dosya gelince uyanıklık kilitlerini kim tutacak buna göre seçilir. */
        @Volatile
        var running = false
            private set

        /** Ayarı kaydeder ve servisi açar ya da kapatır. Uygulama ön plandayken çağrılmalıdır. */
        fun setEnabled(context: Context, enabled: Boolean) {
            (context.applicationContext as EkosistemApp).container.setBackgroundReceiving(enabled)
            if (enabled) start(context) else context.stopService(Intent(context, ListenService::class.java))
        }

        /** Zaten çalışıyorsa hiçbir şey değişmez; çalışmıyorsa kurulumu yapar. */
        fun start(context: Context) {
            runCatching { ContextCompat.startForegroundService(context, Intent(context, ListenService::class.java)) }
                .onFailure { Log.w(TAG, "arka planda dinleme başlatılamadı", it) }
        }
    }
}
