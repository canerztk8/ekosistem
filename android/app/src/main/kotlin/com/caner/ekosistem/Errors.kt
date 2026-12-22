package com.caner.ekosistem

import android.content.Context
import com.caner.ekosistem.core.SendError
import com.caner.ekosistem.core.Sender
import com.caner.ekosistem.core.SenderException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/** Hatayı seçili dilde anlatır; çekirdek İngilizce ve teknik mesajlar üretir. */
fun friendlyError(context: Context, e: Throwable): String {
    val res = when (e) {
        is Sender.Cancelled -> R.string.err_cancelled
        is Sender.Declined -> R.string.err_declined
        is SenderException -> when (e.kind) {
            SendError.PAIRING_LOST -> R.string.err_pairing_lost
            SendError.CERT_CHANGED -> R.string.err_cert
            SendError.UNREACHABLE -> R.string.err_connect
            SendError.UPDATE_REQUIRED -> R.string.err_update
            SendError.NO_SPACE -> R.string.err_no_space
            SendError.TOO_MANY_REQUESTS -> R.string.err_too_many
            SendError.CORRUPTED -> R.string.err_corrupted
            SendError.FILE_UNREADABLE -> R.string.err_file_unreadable
            SendError.FILE_CHANGED -> R.string.err_file_changed
            SendError.NOTHING_TO_SEND -> R.string.err_nothing_to_send
            SendError.OTHER -> null
        }
        is ConnectException, is UnknownHostException, is NoRouteToHostException -> R.string.err_connect
        is InterruptedIOException -> R.string.err_timeout
        is SocketException, is SSLException -> R.string.err_connection_lost
        else -> null
    }
    val strings = AppLocale.localized(context)
    if (res != null) return strings.getString(res)
    // Tanınmayan hata: genel metin tek başına yol göstermez, teknik ayrıntı eklenir.
    val detail = e.message?.trim()?.take(160)?.takeIf { it.isNotEmpty() } ?: return strings.getString(R.string.err_unknown)
    return strings.getString(R.string.err_unknown_detail, detail)
}
