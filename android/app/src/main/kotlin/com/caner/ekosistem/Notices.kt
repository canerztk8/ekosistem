package com.caner.ekosistem

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.caner.ekosistem.ui.MainActivity
import java.util.concurrent.atomic.AtomicInteger

/**
 * Uygulama ekranda değilken dosya ve metin gelişini haber veren sistem bildirimleri.
 *
 * Uygulama açıkken aynı olaylar ekranın altındaki mesaj şeridinde görünür; bu yüzden bildirim
 * yalnızca arka planda gönderilir. "Arka planda al" açıkken telefon dinlediğini sessiz bir
 * bildirimle söyler; dosyanın indiğini ayrı ve yüksek önem düzeyindeki bir kanalda bildirir.
 * Böylece bildirim sesle çıkar ve ekranın üstünde birkaç saniye kalır.
 */
object Notices {
    const val CHANNEL_RECEIVED = "received"
    private const val FIRST_ID = 100

    /** Ard arda gelen dosyalar birbirlerinin bildirimini ezmesin diye her bildirime ayrı numara verilir. */
    private val next = AtomicInteger()

    /** `text` kimin hangi dosyayı ya da kaç dosya gönderdiğini söyler. */
    fun received(context: Context, text: String) = show(context, text)

    /** `text` metnin panoya kopyalandığını söyler. */
    fun clipboard(context: Context, text: String) = show(context, text)

    private fun show(context: Context, text: String) {
        val manager = NotificationManagerCompat.from(context)
        // Kullanıcı bildirimleri ya da izni kapatmışsa sessizce geçilir.
        if (!manager.areNotificationsEnabled()) return
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(
                CHANNEL_RECEIVED,
                context.getString(R.string.channel_received),
                NotificationManager.IMPORTANCE_HIGH,
            ),
        )
        val open = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_RECEIVED)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Ekosistem")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .build()
        manager.notify(FIRST_ID + next.getAndIncrement() % 1000, notification)
    }
}
