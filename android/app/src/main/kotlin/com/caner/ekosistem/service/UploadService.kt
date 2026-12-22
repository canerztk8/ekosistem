package com.caner.ekosistem.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.OpenableColumns
import android.util.Log
import android.webkit.MimeTypeMap
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.caner.ekosistem.AppLocale
import com.caner.ekosistem.Container
import com.caner.ekosistem.EkosistemApp
import com.caner.ekosistem.Notices
import com.caner.ekosistem.R
import com.caner.ekosistem.UploadState
import com.caner.ekosistem.core.Device
import com.caner.ekosistem.core.Outgoing
import com.caner.ekosistem.core.Protocol
import com.caner.ekosistem.core.SendError
import com.caner.ekosistem.core.SendProgress
import com.caner.ekosistem.core.Sender
import com.caner.ekosistem.core.SenderException
import com.caner.ekosistem.friendlyError
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/**
 * Seçilen dosyaları/metini bir cihaza gönderir. Ön plan servisi olarak çalışır; böylece
 * kullanıcı ekranı kapatsa bile aktarım sürer. İş bitince kendiliğinden durur.
 * Gönderim, [cancel] ile iptal edilebilir; bu durumda karşı taraftaki yarım dosya da silinir.
 *
 * Servisin durumu (`job`, `lastStartId`) yalnızca ana iş parçacığında değişir.
 */
class UploadService : Service() {
    /** Uygulamanın kendi dosyası (çekilen fotoğraf, taranmış PDF): adı ve türü bellidir. */
    class OwnFile(val file: File, val name: String, val mime: String, val deleteAfter: Boolean)

    /** Gönderim isteği. Süreç içinde taşınır; dosya sayısı Intent sınırına takılmaz, sır Intent'e yazılmaz. */
    private class Request(
        val deviceId: String,
        val deviceName: String,
        val uris: List<Uri> = emptyList(),
        val text: String? = null,
        val fallbackMime: String? = null,
        val file: OwnFile? = null,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val main = Handler(Looper.getMainLooper())
    private val locks by lazy { TransferLocks(this, "send") }
    private val container get() = (application as EkosistemApp).container
    private var job: Job? = null
    private var lastStartId = 0

    @Volatile
    private var sender: Sender? = null

    /** Henüz gönderici kurulmadan (cihaz aranırken, önbelleğe kopyalarken) istenen iptal. */
    @Volatile
    private var cancelRequested = false

    /** Android 15 süre sınırı doldu; kullanıcının iptaliyle karıştırılmaz. */
    @Volatile
    private var timedOut = false
    private var lastReport = 0L
    private var lastReportedFile = ""

    override fun onBind(intent: Intent?): IBinder? = null

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLocale.wrap(newBase))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        if (intent?.action == ACTION_CANCEL) {
            requestCancel()
            // Boştayken gelen iptal servisi uyandırmış olabilir; hemen kapat.
            if (job == null) stopSelf(startId)
            return START_NOT_STICKY
        }
        val request = pending.getAndSet(null)
        createChannel()
        try {
            startForegroundCompat(notification(getString(R.string.notif_preparing), 0f))
        } catch (e: Exception) {
            Log.w(TAG, "ön plan servisi başlatılamadı", e)
            if (request != null && job == null) {
                container.setUpload(UploadState.Failed(friendlyError(this, e)))
                stopSelf(startId)
                return START_NOT_STICKY
            }
        }
        if (request == null || job != null) {
            // İstek zaten alınmış; süren gönderim varsa o devam eder.
            if (job == null) stopSelf(startId)
            return START_NOT_STICKY
        }
        cancelRequested = false
        timedOut = false
        locks.acquire()
        job = scope.launch {
            val outcome = run(request)
            main.post { finish(outcome) }
        }
        return START_NOT_STICKY
    }

    /** Sonucu yayımlar. Durum servis yeni işe hazır olduktan sonra değişir: hemen başlatılan gönderim kaybolmaz. */
    private fun finish(outcome: UploadState) {
        // Servis bu arada kapatıldıysa sonucu onDestroy yayımladı.
        if (job == null) return
        job = null
        sender = null
        locks.release()
        stopForeground(STOP_FOREGROUND_REMOVE)
        container.setUpload(outcome)
        val text = when (outcome) {
            is UploadState.Done -> getString(R.string.notif_sent, outcome.target)
            is UploadState.Failed -> getString(R.string.notif_failed, outcome.message)
            else -> null
        }
        // Ekran açıkken sonuç zaten görünür; ilerleme bildiriminden ayrı numara, onunla birlikte silinmesin diye.
        if (text != null && !container.screenVisible) Notices.post(this, RESULT_ID, resultNotification(text))
        // Bu sırada yeni bir gönderim istendiyse servis durmaz ve onu işler.
        stopSelf(lastStartId)
    }

    private fun run(request: Request): UploadState {
        val prepared = ArrayList<Prepared>()
        try {
            val s = container.connect(request.deviceId)
            sender = s
            checkCancelled()
            val text = request.text?.takeIf { it.isNotBlank() }
            when {
                request.file != null -> prepared += own(request.file)
                request.uris.isNotEmpty() -> request.uris.forEach { prepared += describe(it, request.fallbackMime) }
                text == null -> throw SenderException("nothing to send", kind = SendError.NOTHING_TO_SEND)
                // Pano sınırından uzun metin, metin dosyası olarak gider.
                text.codePointCount(0, text.length) > Protocol.MAX_TEXT_CHARS -> prepared += textFile(text)
            }
            if (prepared.isEmpty()) {
                updateNotification(getString(R.string.notif_sending_text), 0f)
                s.sendClipboard(text.orEmpty())
                return UploadState.Done(0, text.orEmpty().length.toLong(), request.deviceName)
            }
            val summary = s.send(prepared.map { it.outgoing }, ::report)
            // Uygulamaya ait dosya yalnızca gönderim başarılı olursa silinir; hata durumunda yeniden denenebilir.
            request.file?.takeIf { it.deleteAfter }?.file?.delete()
            return UploadState.Done(summary.files.size, summary.totalBytes, request.deviceName)
        } catch (e: Exception) {
            if (e is Sender.Cancelled || cancelRequested) return UploadState.Cancelled
            Log.w(TAG, "gönderim başarısız", e)
            container.noteFailure(request.deviceId, e)
            return UploadState.Failed(friendlyError(this, e))
        } finally {
            prepared.forEach { it.cleanup?.invoke() }
            sender?.close()
        }
    }

    /** İlerleme her 256 KB'de bir gelir; arayüz ve bildirim saniyede birkaç kez yenilenir. */
    private fun report(p: SendProgress) {
        val now = System.currentTimeMillis()
        if (now - lastReport < REPORT_MS && p.fileName == lastReportedFile && p.totalSent < p.totalSize) return
        val fraction = if (p.totalSize > 0) p.totalSent.toFloat() / p.totalSize else 0f
        // Android saniyede birkaçtan fazla bildirim güncellemesini atar.
        if (now / NOTIFY_MS != lastReport / NOTIFY_MS) {
            updateNotification(getString(R.string.notif_sending, p.fileName, (fraction * 100).toInt()), fraction)
        }
        lastReport = now
        lastReportedFile = p.fileName
        container.setUpload(UploadState.Running(p.fileName, p.fileSent, p.fileSize, p.totalSent, p.totalSize))
    }

    private fun requestCancel() {
        cancelRequested = true
        sender?.let { s -> scope.launch { s.cancel() } }
    }

    private fun checkCancelled() {
        if (cancelRequested) throw Sender.Cancelled()
    }

    /** Android 15: dataSync ön plan servisi 6 saatte zorla durdurulur; gönderim yarıda kalır. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        timedOut = true
        stopSelf()
    }

    override fun onDestroy() {
        // Sistem servisi iş bitmeden kapattı: arayüz sonsuza dek "gönderiliyor" göstermesin.
        if (job != null) {
            job = null
            container.setUpload(UploadState.Failed(getString(if (timedOut) R.string.err_time_limit else R.string.err_unknown)))
        }
        locks.release()
        sender?.let { s -> Thread { s.cancel() }.start() }
        scope.cancel()
        super.onDestroy()
    }

    private fun own(f: OwnFile): Prepared {
        if (!f.file.isFile) throw SenderException("the file is gone", kind = SendError.FILE_UNREADABLE)
        return Prepared(Outgoing(f.name, f.file.length(), f.mime) { FileInputStream(f.file) }, null)
    }

    private fun textFile(text: String): Prepared {
        val bytes = text.toByteArray()
        return Prepared(Outgoing(getString(R.string.text_file_name), bytes.size.toLong(), "text/plain") { bytes.inputStream() }, null)
    }

    /** Uri'yi protokol için hazırlar; boyutu bilinmiyorsa önce önbelleğe kopyalar. */
    private fun describe(uri: Uri, fallbackMime: String?): Prepared {
        checkCancelled()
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
        // Sağlayıcının bildirdiği boyut yanlış olabilir; açılan dosyanınki biliniyorsa o kullanılır.
        runCatching { contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } }.getOrNull()
            ?.takeIf { it >= 0 }?.let { size = it }
        val type = runCatching { contentResolver.getType(uri) }.getOrNull()
        val mime = type ?: fallbackMime?.takeIf { '*' !in it } ?: guessMime(name) ?: "application/octet-stream"
        val label = name?.takeIf { it.isNotBlank() } ?: fallbackName(uri, mime)
        // Sıfır da "bilinmiyor" sayılır: bazı sağlayıcılar boyutu bilmediğinde 0 bildirir.
        if (size > 0) {
            return Prepared(Outgoing(label, size, mime) { contentResolver.openInputStream(uri) ?: throw IOException("could not open the file") }, null)
        }
        // Protokol Content-Length istediği için önce önbelleğe kopyalanır.
        val dir = File(cacheDir, "send").apply { mkdirs() }
        val copy = File(dir, UUID.randomUUID().toString())
        try {
            val input = try {
                contentResolver.openInputStream(uri)
            } catch (e: Exception) {
                throw SenderException("could not open the file", 0, e, SendError.FILE_UNREADABLE)
            } ?: throw SenderException("could not open the file", kind = SendError.FILE_UNREADABLE)
            input.use { source ->
                copy.outputStream().use { out ->
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        checkCancelled()
                        val n = source.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                    }
                }
            }
        } catch (e: Exception) {
            copy.delete()
            throw e
        }
        return Prepared(Outgoing(label, copy.length(), mime) { FileInputStream(copy) }) { copy.delete() }
    }

    private fun fallbackName(uri: Uri, mime: String): String {
        uri.takeIf { it.scheme == "file" }?.lastPathSegment?.let { return it }
        val extension = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)
        return getString(R.string.file_fallback) + if (extension != null) ".$extension" else ""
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

    private fun builder(text: String): NotificationCompat.Builder = NotificationCompat.Builder(this, CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_notification)
        .setContentTitle("Ekosistem")
        .setContentText(text)
        .setContentIntent(Notices.openApp(this))
        .setOnlyAlertOnce(true)

    private fun notification(text: String, fraction: Float): NotificationCompat.Builder = builder(text)
        .setOngoing(true)
        .setProgress(100, (fraction * 100).toInt(), fraction <= 0f)
        .addAction(
            0,
            getString(R.string.cancel),
            PendingIntent.getService(
                this,
                0,
                Intent(this, UploadService::class.java).setAction(ACTION_CANCEL),
                PendingIntent.FLAG_IMMUTABLE,
            ),
        )

    private fun resultNotification(text: String): Notification = builder(text)
        .setStyle(NotificationCompat.BigTextStyle().bigText(text))
        .setAutoCancel(true)
        .build()

    private fun updateNotification(text: String, fraction: Float) =
        Notices.post(this, NOTIF_ID, notification(text, fraction).build())

    private fun guessMime(name: String?): String? =
        name?.substringAfterLast('.', "")?.lowercase()?.let { MimeTypeMap.getSingleton().getMimeTypeFromExtension(it) }

    companion object {
        private const val TAG = "Ekosistem.Upload"
        const val CHANNEL_ID = "transfer"
        const val NOTIF_ID = 1
        private const val RESULT_ID = 4
        private const val ACTION_CANCEL = "com.caner.ekosistem.CANCEL"
        private const val REPORT_MS = 150L
        private const val NOTIFY_MS = 1_000L

        /** İzin aktarımı için Intent'e konan en çok adres; fazlası Intent boyut sınırını aşabilir. */
        private const val MAX_GRANTS = 500

        private val pending = AtomicReference<Request?>(null)

        /**
         * Dosya (ya da yalnızca metin) gönderimini başlatır. Uygulama ön plandayken çağrılmalı.
         * Başka bir gönderim sürdüğü için başlatılmazsa false döner; bunu kullanıcıya gösteren çağrandır.
         */
        fun start(context: Context, device: Device, uris: List<Uri>, text: String?, fallbackMime: String? = null): Boolean =
            launch(context, Request(device.id, device.name, uris, text, fallbackMime), uris)

        /**
         * Uygulamanın kendi dosyasını (çekilen fotoğraf, taranmış PDF) adı ve türü ile gönderir.
         * `deleteAfter` true ise dosya başarılı gönderimden sonra silinir. Dönüş değeri [start] ile aynıdır.
         */
        fun startFile(context: Context, device: Device, file: File, name: String, mime: String, deleteAfter: Boolean): Boolean =
            launch(context, Request(device.id, device.name, file = OwnFile(file, name, mime, deleteAfter)), emptyList())

        private fun launch(context: Context, request: Request, uris: List<Uri>): Boolean {
            val container = (context.applicationContext as EkosistemApp).container
            if (!container.beginUpload()) return false
            pending.set(request)
            val intent = Intent(context, UploadService::class.java)
            try {
                ContextCompat.startForegroundService(context, withGrants(Intent(intent), uris))
            } catch (e: SecurityException) {
                // Paylaşan uygulama izni devretmeye kapalı: ekran açık kaldıkça dosya yine okunabilir.
                start(context, container, intent)
            } catch (e: Exception) {
                fail(context, container, e)
            }
            return true
        }

        private fun start(context: Context, container: Container, intent: Intent) {
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (e: Exception) {
                fail(context, container, e)
            }
        }

        private fun fail(context: Context, container: Container, e: Exception) {
            Log.w(TAG, "gönderim başlatılamadı", e)
            pending.set(null)
            container.setUpload(UploadState.Failed(friendlyError(context, e)))
        }

        /**
         * Paylaşılan dosyaları okuma izni, paylaşım ekranı kapanınca geri alınır. İzin servise de
         * verilir; böylece kullanıcı ekrandan çıksa da gönderim sürer.
         */
        private fun withGrants(intent: Intent, uris: List<Uri>): Intent {
            val content = uris.filter { it.scheme == "content" }
            if (content.isEmpty() || content.size > MAX_GRANTS) return intent
            val clip = ClipData.newRawUri(null, content.first())
            content.drop(1).forEach { clip.addItem(ClipData.Item(it)) }
            intent.clipData = clip
            return intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

        /** Sürmekte olan gönderimi iptal eder. */
        fun cancel(context: Context) {
            runCatching { context.startService(Intent(context, UploadService::class.java).setAction(ACTION_CANCEL)) }
        }
    }
}
