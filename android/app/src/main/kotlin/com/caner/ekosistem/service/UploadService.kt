package com.caner.ekosistem.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.provider.OpenableColumns
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.caner.ekosistem.EkosistemApp
import com.caner.ekosistem.R
import com.caner.ekosistem.UploadState
import com.caner.ekosistem.core.Device
import com.caner.ekosistem.core.Https
import com.caner.ekosistem.core.Outgoing
import com.caner.ekosistem.core.Sender
import com.caner.ekosistem.core.SenderException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.net.InetAddress
import java.util.UUID

/**
 * Seçilen dosyaları/metini bir cihaza gönderir. Ön plan servisi olarak çalışır; böylece
 * kullanıcı ekranı kapatsa bile aktarım sürer. İş bitince kendiliğinden durur.
 */
class UploadService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createChannel()
        startForegroundCompat(notification("Hazırlanıyor", ongoing = true))
        val container = (application as EkosistemApp).container
        val host = intent?.getStringExtra(EXTRA_HOST)
        val port = intent?.getIntExtra(EXTRA_PORT, 0) ?: 0
        if (host == null || port == 0) {
            finishWithError("Hedef cihaz bilgisi eksik")
            return START_NOT_STICKY
        }
        val fingerprint = intent.getStringExtra(EXTRA_FINGERPRINT)
        val secret = intent.getStringExtra(EXTRA_SECRET)
        val target = intent.getStringExtra(EXTRA_NAME) ?: host
        @Suppress("DEPRECATION")
        val uris = intent.getParcelableArrayListExtra<Uri>(EXTRA_URIS) ?: emptyList()
        val text = intent.getStringExtra(EXTRA_TEXT)
        val fallbackMime = intent.type
        scope.launch {
            try {
                val sender = Sender(Https.newClient(fingerprint), InetAddress.getByName(host), port, secret)
                if (uris.isEmpty()) {
                    val body = text ?: throw SenderException("gönderilecek içerik yok")
                    updateNotification(target, "Metin gönderiliyor", 0f)
                    sender.sendClipboard(body)
                    container.setUpload(UploadState.Done(0, body.length.toLong(), target))
                } else {
                    val files = uris.map { describe(it, fallbackMime) }
                    try {
                        val summary = sender.send(files.map { it.outgoing }) { p ->
                            val fraction = if (p.totalSize > 0) p.totalSent.toFloat() / p.totalSize else 0f
                            container.setUpload(
                                UploadState.Running(p.fileName, p.fileSent, p.fileSize, p.totalSent, p.totalSize),
                            )
                            updateNotification(target, p.fileName, fraction)
                        }
                        container.setUpload(UploadState.Done(summary.files.size, summary.totalBytes, target))
                    } finally {
                        files.forEach { it.cleanup?.invoke() }
                    }
                }
                NotificationManagerCompat.from(this@UploadService).notify(
                    NOTIF_ID,
                    notification("Gönderildi: $target", ongoing = false).build(),
                )
            } catch (e: Exception) {
                Log.w(TAG, "gönderim başarısız", e)
                container.setUpload(UploadState.Failed(friendly(e)))
                NotificationManagerCompat.from(this@UploadService).notify(
                    NOTIF_ID,
                    notification("Gönderilemedi: ${friendly(e)}", ongoing = false).build(),
                )
            }
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun finishWithError(message: String) {
        (application as EkosistemApp).container.setUpload(UploadState.Failed(message))
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    /** Uri'yi protokol için hazırlar; boyutu bilinmiyorsa önce önbelleğe kopyalar. */
    private fun describe(uri: Uri, fallbackMime: String?): Prepared {
        var name: String? = null
        var size = -1L
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val si = c.getColumnIndex(OpenableColumns.SIZE)
                    if (ni >= 0) name = c.getString(ni)
                    if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
                }
            }
        } catch (e: Exception) {
            // Bazı sağlayıcılar sorguya izin vermez; varsayılanlarla devam edilir.
        }
        val mime = contentResolver.getType(uri) ?: fallbackMime ?: guessMime(name) ?: "application/octet-stream"
        if (name.isNullOrBlank()) name = "dosya${mime.substringAfter('/').let { if (it.length in 1..5) ".$it" else "" }}"
        if (size >= 0) {
            return Prepared(Outgoing(name, size, mime) { contentResolver.openInputStream(uri) ?: throw java.io.IOException("dosya açılamadı") }, null)
        }
        val dir = File(cacheDir, "send").apply { mkdirs() }
        val copy = File(dir, UUID.randomUUID().toString())
        var copied = 0L
        contentResolver.openInputStream(uri)?.use { input ->
            copy.outputStream().use { out ->
                val buf = ByteArray(256 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    copied += n
                }
            }
        } ?: throw SenderException("dosya açılamadı")
        return Prepared(Outgoing(name, copied, mime) { FileInputStream(copy) }) { copy.delete() }
    }

    private class Prepared(val outgoing: Outgoing, val cleanup: (() -> Unit)?)

    private fun startForegroundCompat(notification: NotificationCompat.Builder) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notification.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notification.build())
        }
    }

    private fun createChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Dosya aktarımı", NotificationManager.IMPORTANCE_LOW),
        )
    }

    private fun notification(text: String, ongoing: Boolean): NotificationCompat.Builder =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Ekosistem")
            .setContentText(text)
            .setOngoing(ongoing)
            .setAutoCancel(!ongoing)
            .setOnlyAlertOnce(true)

    private fun updateNotification(target: String, fileName: String, fraction: Float) {
        if (!NotificationManagerCompat.from(this).areNotificationsEnabled()) return
        NotificationManagerCompat.from(this).notify(
            NOTIF_ID,
            notification("Gönderiliyor: $fileName", ongoing = true)
                .setProgress(100, (fraction * 100).toInt(), fraction <= 0f)
                .build(),
        )
    }

    private fun friendly(e: Exception): String = when (e) {
        is SenderException -> e.message ?: "gönderilemedi"
        is javax.net.ssl.SSLHandshakeException -> "cihaz sertifikası uyuşmuyor; eşleşmeyi yenileyin"
        is java.net.ConnectException, is java.net.UnknownHostException, is java.net.SocketTimeoutException ->
            "cihaza bağlanılamadı (kapalı ya da başka ağda)"
        else -> e.message ?: e.javaClass.simpleName
    }

    private fun guessMime(name: String?): String? {
        val ext = name?.substringAfterLast('.', "")?.lowercase() ?: return null
        return when (ext) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "mp4", "m4v" -> "video/mp4"
            "mov" -> "video/quicktime"
            "mkv" -> "video/x-matroska"
            "mp3" -> "audio/mpeg"
            "m4a" -> "audio/mp4"
            "pdf" -> "application/pdf"
            "txt", "log", "md" -> "text/plain"
            "json" -> "application/json"
            "zip" -> "application/zip"
            else -> null
        }
    }

    companion object {
        private const val TAG = "Ekosistem.Upload"
        const val CHANNEL_ID = "transfer"
        const val NOTIF_ID = 1
        private const val EXTRA_HOST = "host"
        private const val EXTRA_PORT = "port"
        private const val EXTRA_FINGERPRINT = "fp"
        private const val EXTRA_SECRET = "secret"
        private const val EXTRA_NAME = "name"
        private const val EXTRA_URIS = "uris"
        private const val EXTRA_TEXT = "text"

        /** Dosya (ya da yalnızca metin) gönderimini başlatır. Uygulama ön plandayken çağrılmalı. */
        fun start(context: Context, device: Device, uris: List<Uri>, text: String?, fallbackMime: String? = null) {
            containerOf(context).setUpload(UploadState.Running("", 0, 0, 0, 0))
            val intent = Intent(context, UploadService::class.java)
                .putExtra(EXTRA_HOST, device.host.hostAddress)
                .putExtra(EXTRA_PORT, device.port)
                .putExtra(EXTRA_FINGERPRINT, device.fingerprint)
                .putExtra(EXTRA_SECRET, device.secret)
                .putExtra(EXTRA_NAME, device.name)
                .putParcelableArrayListExtra(EXTRA_URIS, ArrayList(uris))
                .putExtra(EXTRA_TEXT, text)
                .setType(fallbackMime)
            ContextCompat.startForegroundService(context, intent)
        }

        private fun containerOf(context: Context) = (context.applicationContext as EkosistemApp).container
    }
}
