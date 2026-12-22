package com.caner.ekosistem

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.caner.ekosistem.ui.MainActivity
import java.util.concurrent.atomic.AtomicInteger

/**
 * Ana ekran görünmezken dosya, metin ve eşleşme isteği gelişini haber veren sistem bildirimleri.
 *
 * Ana ekran açıkken aynı olaylar ekranın altındaki mesaj şeridinde görünür; bu yüzden bildirim
 * yalnızca o sırada gönderilmez. "Arka planda al" açıkken telefon dinlediğini sessiz bir
 * bildirimle söyler; dosyanın indiğini ayrı ve yüksek önem düzeyindeki bir kanalda bildirir.
 * Böylece bildirim sesle çıkar ve ekranın üstünde birkaç saniye kalır.
 */
object Notices {
    const val CHANNEL_RECEIVED = "received"
    private const val FIRST_ID = 100
    private const val PAIRING_ID = 50

    /** Ard arda gelen dosyalar birbirlerinin bildirimini ezmesin diye her bildirime ayrı numara verilir. */
    private val next = AtomicInteger()

    /** `text` kimin hangi dosyayı ya da kaç dosya gönderdiğini söyler. */
    fun received(context: Context, text: String) = alert(context, FIRST_ID + next.getAndIncrement() % 1000, text)

    /** `text` metnin panoya kopyalandığını söyler. */
    fun clipboard(context: Context, text: String) = received(context, text)

    /** Eşleşme adımı: kod bildirimde görünür, dokununca uygulamadaki soru açılır. */
    fun pairing(context: Context, text: String) = alert(context, PAIRING_ID, text)

    fun cancelPairing(context: Context) = NotificationManagerCompat.from(context).cancel(PAIRING_ID)

    /** Bildirimi gösterir; kullanıcı bildirimleri ya da izni kapatmışsa sessizce geçilir. */
    fun post(context: Context, id: Int, notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        NotificationManagerCompat.from(context).notify(id, notification)
    }

    /** Bildirime dokununca ana ekranı açar. */
    fun openApp(context: Context): PendingIntent = PendingIntent.getActivity(
        context,
        0,
        Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun alert(context: Context, id: Int, text: String) {
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(
                CHANNEL_RECEIVED,
                context.getString(R.string.channel_received),
                NotificationManager.IMPORTANCE_HIGH,
            ),
        )
        post(
            context,
            id,
            NotificationCompat.Builder(context, CHANNEL_RECEIVED)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("Ekosistem")
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(openApp(context))
                .setAutoCancel(true)
                .setCategory(NotificationCompat.CATEGORY_STATUS)
                .build(),
        )
    }
}
