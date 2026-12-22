package com.caner.ekosistem.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.caner.ekosistem.AppLocale
import com.caner.ekosistem.EkosistemApp
import com.caner.ekosistem.Notices
import com.caner.ekosistem.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Dosya alırken ön plan servisi: ekran kapalıyken Doze modu CPU'yu ve radyoyu uyutamaz, aktarım
 * yarıda kesilmez. İlk veri geldiğinde başlar, aktarım bitip 10 saniye sessizlik olunca kendiliğinden
 * durur. Uygulama arayüzü kapalıyken de çalışır; bildirim "Dosya alınıyor" der.
 */
class ReceiveService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val main = Handler(Looper.getMainLooper())
    private val locks by lazy { TransferLocks(this, "receive") }
    private var watching = false
    private var lastStartId = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLocale.wrap(newBase))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        createChannel()
        try {
            startForegroundCompat(notification().build())
        } catch (e: Exception) {
            // Sistem izin vermezse aktarım yine sürer, yalnızca Doze koruması olmaz.
            Log.w(TAG, "ön plan servisi başlatılamadı", e)
            stopSelf()
            return START_NOT_STICKY
        }
        locks.acquire()
        if (!watching) {
            watching = true
            val container = (application as EkosistemApp).container
            scope.launch {
                while (true) {
                    // Aktarım bitmesini bekle; ardından 10 saniye sessizlik olursa servis kapanır.
                    container.incoming.first { it == null }
                    delay(IDLE_MS)
                    if (container.incoming.value == null) break
                }
                main.post {
                    watching = false
                    // Bu sırada yeni bir başlatma isteği geldiyse servis durmaz ve onu işler.
                    stopSelf(lastStartId)
                }
            }
        }
        return START_NOT_STICKY
    }

    /** Android 15: dataSync ön plan servisi 6 saatte zorla durdurulur; aktarım bitmemişse de kapanır. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        locks.release()
        super.onDestroy()
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun createChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.channel_receive), NotificationManager.IMPORTANCE_LOW),
        )
    }

    private fun notification(): NotificationCompat.Builder = NotificationCompat.Builder(this, CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_notification)
        .setContentTitle("Ekosistem")
        .setContentText(getString(R.string.notif_receiving))
        .setContentIntent(Notices.openApp(this))
        .setOngoing(true)
        .setAutoCancel(false)
        .setOnlyAlertOnce(true)

    companion object {
        const val CHANNEL_ID = "receive"
        const val NOTIF_ID = 2
        private const val IDLE_MS = 10_000L
        private const val TAG = "Ekosistem.Receive"

        /** Bir aktarım başladığında çağrılır; servis zaten çalışıyorsa hiçbir şey yapmaz. Arka plandan
         *  başlatma sisteme takılırsa aktarım yine de sürer, yalnızca Doze koruması olmaz. */
        fun start(context: Context) {
            runCatching { ContextCompat.startForegroundService(context, Intent(context, ReceiveService::class.java)) }
        }
    }
}
