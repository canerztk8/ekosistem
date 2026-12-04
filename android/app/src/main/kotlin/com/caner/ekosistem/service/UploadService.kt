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
import com.caner.ekosistem.AppLocale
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
 * Gönderim, [cancel] ile iptal edilebilir; bu durumda karşı taraftaki yarım dosya da silinir.
 */
class UploadService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var sender: Sender? = null

    /** Henüz gönderici kurulmadan (önbelleğe kopyalama sırasında) istenen iptal. */
    @Volatile
    private var cancelRequested = false

    private val busy = java.util.concurrent.atomic.AtomicBoolean(false)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLocale.wrap(newBase))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            cancelRequested = true
            sender?.cancel()
            // Boştayken gelen iptal servisi uyandırmış olabilir; hemen kapat.
            if (!busy.get()) stopSelf()
            return START_NOT_STICKY
        }
        // Aynı anda tek gönderim: ikinci başlatma ilkinin üzerine yazmaz, durumu bozmaz.
        if (!busy.compareAndSet(false, true)) {
            Log.w(TAG, "bir gönderim sürerken yenisi başlatılmak istendi; yoksayıldı")
            return START_NOT_STICKY
        }
        cancelRequested = false
        createChannel()
        startForegroundCompat(notification(getString(R.string.notif_preparing), ongoing = true, 0f))
        val container = (application as EkosistemApp).container
        val host = intent?.getStringExtra(EXTRA_HOST)
        val port = intent?.getIntExtra(EXTRA_PORT, 0) ?: 0
        if (host == null || port == 0) {
            finishWithError(getString(R.string.err_unknown))
            return START_NOT_STICKY
        }
        val fingerprint = intent.getStringExtra(EXTRA_FINGERPRINT)
        val secret = intent.getStringExtra(EXTRA_SECRET)
        val target = intent.getStringExtra(EXTRA_NAME) ?: host
        @Suppress("DEPRECATION")
        val uris = intent.getParcelableArrayListExtra<Uri>(EXTRA_URIS) ?: emptyList()
        val text = intent.getStringExtra(EXTRA_TEXT)
        val fallbackMime = intent.type
        // Uygulamanın kendi dosyası (çekilen fotoğraf, taranmış PDF): adı ve türü açıkça verilir.
        val filePath = intent.getStringExtra(EXTRA_FILE_PATH)
        val deleteAfter = intent.getBooleanExtra(EXTRA_FILE_DELETE, false)
        scope.launch {
            try {
                val s = Sender(Https.newClient(fingerprint ?: ""), InetAddress.getByName(host), port, secret)
                sender = s
                // Uygulamaya ait dosya yalnızca gönderim başarılı olursa silinir; hata durumunda yeniden denenebilir.
                var sentFile: File? = null
                val prepared: List<Prepared> = if (filePath != null) {
                    val file = File(filePath)
                    if (deleteAfter) sentFile = file
                    val outgoing = Outgoing(
                        intent.getStringExtra(EXTRA_FILE_NAME) ?: file.name,
                        file.length(),
                        intent.getStringExtra(EXTRA_FILE_MIME) ?: "application/octet-stream",
                    ) { FileInputStream(file) }
                    listOf(Prepared(outgoing, null))
                } else {
                    uris.map { describe(it, fallbackMime) }
                }
                if (prepared.isEmpty()) {
                    val body = text ?: throw SenderException("nothing to send")
                    updateNotification(target, getString(R.string.notif_sending_text), 0f)
                    s.sendClipboard(body)
                    container.setUpload(UploadState.Done(0, body.length.toLong(), target))
                } else {
                    try {
                        val summary = s.send(prepared.map { it.outgoing }) { p ->
                            val fraction = if (p.totalSize > 0) p.totalSent.toFloat() / p.totalSize else 0f
                            container.setUpload(
                                UploadState.Running(p.fileName, p.fileSent, p.fileSize, p.totalSent, p.totalSize),
                            )
                            updateNotification(target, p.fileName, fraction)
                        }
                        sentFile?.delete()
                        container.setUpload(UploadState.Done(summary.files.size, summary.totalBytes, target))
                    } finally {
                        prepared.forEach { it.cleanup?.invoke() }
                    }
                }
                notifyDone(getString(R.string.notif_sent, target))
            } catch (e: Exception) {
                if (e is Sender.Cancelled || cancelRequested) {
                    Log.i(TAG, "gönderim iptal edildi")
                    container.setUpload(UploadState.Cancelled)
                    notifyDone(getString(R.string.notif_cancelled))
                } else {
                    Log.w(TAG, "gönderim başarısız", e)
                    val reason = friendly(e)
                    container.setUpload(UploadState.Failed(reason))
                    notifyDone(getString(R.string.notif_failed, reason))
                }
            }
            sender = null
            busy.set(false)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun finishWithError(message: String) {
        busy.set(false)
        (application as EkosistemApp).container.setUpload(UploadState.Failed(message))
        stopSelf()
    }

    /** Android 15: dataSync ön plan servisi 6 saatte zorla durdurulur; gönderim iptal edilmiş sayılır. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        cancelRequested = true
        sender?.cancel()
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
        if (name.isNullOrBlank()) {
            name = getString(R.string.file_fallback) + mime.substringAfter('/').let { if (it.length in 1..5) ".$it" else "" }
        }
        if (size >= 0) {
            return Prepared(Outgoing(name, size, mime) { contentResolver.openInputStream(uri) ?: throw java.io.IOException("could not open the file") }, null)
        }
        // Boyut bilinmiyor: protokol Content-Length istediği için önce önbelleğe kopyalanır.
        val dir = File(cacheDir, "send").apply { mkdirs() }
        val copy = File(dir, UUID.randomUUID().toString())
        var copied = 0L
        contentResolver.openInputStream(uri)?.use { input ->
            copy.outputStream().use { out ->
                val buf = ByteArray(256 * 1024)
                while (true) {
                    if (cancelRequested || sender?.isCancelled == true) throw Sender.Cancelled()
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    copied += n
                }
            }
        } ?: throw SenderException("could not open the file")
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
            NotificationChannel(CHANNEL_ID, getString(R.string.channel_name), NotificationManager.IMPORTANCE_LOW),
        )
    }

    private fun notification(text: String, ongoing: Boolean, fraction: Float): NotificationCompat.Builder =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Ekosistem")
            .setContentText(text)
            .setOngoing(ongoing)
            .setAutoCancel(!ongoing)
            .setOnlyAlertOnce(true)
            .apply {
                if (ongoing) setProgress(100, (fraction * 100).toInt(), fraction <= 0f)
            }

    private fun updateNotification(target: String, fileName: String, fraction: Float) {
        if (!NotificationManagerCompat.from(this).areNotificationsEnabled()) return
        NotificationManagerCompat.from(this).notify(
            NOTIF_ID,
            notification(getString(R.string.notif_sending, fileName, (fraction * 100).toInt()), ongoing = true, fraction)
                .build(),
        )
    }

    private fun notifyDone(text: String) {
        NotificationManagerCompat.from(this).notify(
            NOTIF_ID,
            notification(text, ongoing = false, 0f).build(),
        )
    }

    /** Hata mesajını kullanıcı diline çevirir; çekirdek mesajları İngilizce üretir. */
    private fun friendly(e: Exception): String = when {
        e is Sender.Cancelled -> getString(R.string.err_cancelled)
        e is Sender.Declined -> getString(R.string.err_declined)
        e is SenderException && e.status == 409 -> getString(R.string.err_declined)
        e is SenderException && e.status == 401 -> getString(R.string.err_cert)
        e is IllegalArgumentException -> getString(R.string.err_cert)
        e is java.security.cert.CertificateException || e is javax.net.ssl.SSLHandshakeException -> getString(R.string.err_cert)
        e is java.net.ConnectException || e is java.net.UnknownHostException || e is java.net.SocketTimeoutException ->
            getString(R.string.err_connect)
        e is SenderException -> e.message?.let { localizeCore(it) } ?: getString(R.string.err_unknown)
        else -> e.message?.let { localizeCore(it) } ?: getString(R.string.err_unknown)
    }

    /** Çekirdekten gelen bilinen İngilizce mesajları seçili dile çevirir. */
    private fun localizeCore(message: String): String {
        val m = message.trim()
        val pairs = listOf(
            "the other device declined the transfer" to R.string.err_declined,
            "the other device runs an older Ekosistem; update it to pair" to R.string.err_update,
            "not enough free space on the other device" to R.string.err_no_space,
            "no files to send" to R.string.err_unknown,
        )
        for ((en, res) in pairs) if (m == en || (en != "no files to send" && m.startsWith(en))) return getString(res)
        if (m.startsWith("could not connect")) return getString(R.string.err_connect)
        // "the other device returned 500: {..." gibi yanıtlar kullanıcı için gürültüdür.
        if (m.startsWith("the other device returned") || m.startsWith("invalid response")) return m
        return m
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
        private const val ACTION_CANCEL = "com.caner.ekosistem.CANCEL"
        private const val EXTRA_HOST = "host"
        private const val EXTRA_PORT = "port"
        private const val EXTRA_FINGERPRINT = "fp"
        private const val EXTRA_SECRET = "secret"
        private const val EXTRA_NAME = "name"
        private const val EXTRA_URIS = "uris"
        private const val EXTRA_TEXT = "text"
        private const val EXTRA_FILE_PATH = "filePath"
        private const val EXTRA_FILE_NAME = "fileName"
        private const val EXTRA_FILE_MIME = "fileMime"
        private const val EXTRA_FILE_DELETE = "fileDelete"

        /**
         * Dosya (ya da yalnızca metin) gönderimini başlatır. Uygulama ön plandayken çağrılmalı.
         * Başka bir gönderim sürdüğü için başlatılmazsa false döner; bunu kullanıcıya gösteren çağrandır.
         */
        fun start(context: Context, device: Device, uris: List<Uri>, text: String?, fallbackMime: String? = null): Boolean {
            val container = containerOf(context)
            // Sürmekte olan gönderim varken yenisi başlatılmaz.
            if (container.upload.value is UploadState.Running) return false
            container.setUpload(UploadState.Running("", 0, 0, 0, 0))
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
            return true
        }

        /** Sürmekte olan gönderimi iptal eder. */
        fun cancel(context: Context) {
            context.startService(Intent(context, UploadService::class.java).setAction(ACTION_CANCEL))
        }

        /**
         * Uygulamanın kendi dosyasını (çekilen fotoğraf, taranmış PDF) adı ve türü ile gönderir.
         * `deleteAfter` true ise dosya gönderim bitince (başarılı ya da değil) silinir.
         */
        fun startFile(context: Context, device: Device, file: File, name: String, mime: String, deleteAfter: Boolean) {
            if (containerOf(context).upload.value is UploadState.Running) {
                containerOf(context).showMessage(context.getString(R.string.err_busy))
                return
            }
            containerOf(context).setUpload(UploadState.Running("", 0, 0, 0, 0))
            val intent = Intent(context, UploadService::class.java)
                .putExtra(EXTRA_HOST, device.host.hostAddress)
                .putExtra(EXTRA_PORT, device.port)
                .putExtra(EXTRA_FINGERPRINT, device.fingerprint)
                .putExtra(EXTRA_SECRET, device.secret)
                .putExtra(EXTRA_NAME, device.name)
                .putExtra(EXTRA_FILE_PATH, file.absolutePath)
                .putExtra(EXTRA_FILE_NAME, name)
                .putExtra(EXTRA_FILE_MIME, mime)
                .putExtra(EXTRA_FILE_DELETE, deleteAfter)
            ContextCompat.startForegroundService(context, intent)
        }

        private fun containerOf(context: Context) = (context.applicationContext as EkosistemApp).container
    }
}
