package com.caner.ekosistem.ui

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.caner.ekosistem.AppLocale
import com.caner.ekosistem.Container
import com.caner.ekosistem.PairRequest
import com.caner.ekosistem.PairVerifyRequest
import com.caner.ekosistem.R
import com.caner.ekosistem.core.Device
import com.caner.ekosistem.core.Https
import com.caner.ekosistem.core.Pairing
import com.caner.ekosistem.core.Protocol
import com.caner.ekosistem.core.Sender
import com.caner.ekosistem.core.SenderException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertificateException
import javax.net.ssl.SSLHandshakeException

fun formatBytes(n: Long): String = when {
    n >= 1L shl 30 -> "%.1f GB".format(n / (1L shl 30).toDouble())
    n >= 1L shl 20 -> "%.1f MB".format(n / (1L shl 20).toDouble())
    n >= 1L shl 10 -> "%.1f KB".format(n / 1024.0)
    else -> "$n B"
}

/** Saniye cinsinden süreyi kısa biçimde gösterir (45 s, 3 min, 1 h 12 min). */
@Composable
fun formatDuration(seconds: Long): String = when {
    seconds < 60 -> stringResource(R.string.duration_seconds, seconds)
    seconds < 3600 -> stringResource(R.string.duration_minutes, seconds / 60)
    else -> stringResource(R.string.duration_hours_minutes, seconds / 3600, (seconds % 3600) / 60)
}

/** Hata mesajını kullanıcı diline çevirir; çekirdek mesajları İngilizce üretir. */
fun friendlyError(context: Context, e: Throwable): String {
    val strings = AppLocale.localized(context)
    return when (e) {
        is Sender.Cancelled -> strings.getString(R.string.err_cancelled)
        is Sender.Declined -> strings.getString(R.string.err_declined)
        is SenderException -> when {
            e.status == 401 -> strings.getString(R.string.err_cert)
            e.status == 409 -> strings.getString(R.string.err_declined)
            else -> e.message ?: strings.getString(R.string.err_unknown)
        }
        is CertificateException, is SSLHandshakeException -> strings.getString(R.string.err_cert)
        is IllegalArgumentException -> strings.getString(R.string.err_cert)
        is java.net.ConnectException, is UnknownHostException, is SocketTimeoutException ->
            strings.getString(R.string.err_connect)
        else -> e.message ?: strings.getString(R.string.err_unknown)
    }
}

fun parseAddress(address: String): Pair<String, Int>? {
    val s = address.trim()
    if (s.isEmpty()) return null
    val host: String
    val portText: String
    if (s.startsWith("[")) {
        // [IPv6]:port
        val end = s.indexOf(']')
        if (end < 0) return null
        host = s.substring(1, end)
        portText = s.substring(end + 1).removePrefix(":")
    } else {
        // Kapı numarası yoksa varsayılan kapı kullanılır.
        val idx = s.lastIndexOf(':')
        if (idx < 0) {
            host = s
            portText = Protocol.DEFAULT_PORT.toString()
        } else {
            host = s.substring(0, idx)
            portText = s.substring(idx + 1)
        }
    }
    val port = portText.trim().let { if (it.isEmpty()) Protocol.DEFAULT_PORT else it.toIntOrNull() ?: return null }
    if (host.isBlank() || port !in 1..65535) return null
    return host to port
}

/** Elle eklenen adresleri yoklar; ulaşabilenleri cihaz listesine ekler. */
suspend fun probeStaticAddresses(container: Container) = withContext(Dispatchers.IO) {
    container.staticAddresses().forEach { address ->
        val (host, port) = parseAddress(address) ?: return@forEach
        try {
            val addr = InetAddress.getByName(host)
            val info = Sender(Https.newPairingClient(), addr, port, null).info(container.identity.id)
            val peer = container.peers.get(info.id)
            container.upsertDevice(
                Device(
                    id = info.id,
                    name = peer?.displayName ?: info.name,
                    platform = info.platform,
                    host = addr,
                    port = port,
                    paired = peer != null,
                    fingerprint = peer?.fingerprint,
                    secret = peer?.secret,
                ),
            )
        } catch (e: Exception) {
            // Ulaşılamıyor: listede görünmez.
        }
    }
}

/** Bilgisayardan gelen eşleşme isteği: kod karşı cihaza girilir. */
@Composable
fun PairCodeDialog(request: PairRequest, onDismiss: () -> Unit) {
    LaunchedEffect(request.at) {
        delay(120_000)
        onDismiss()
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.pair_request_title)) },
        text = {
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.pair_request_text, request.peerName))
                Spacer(Modifier.height(8.dp))
                Text(stringResource(R.string.pair_request_hint), style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(12.dp))
                Text(
                    request.pin,
                    fontSize = 40.sp,
                    letterSpacing = 4.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.ok)) } },
    )
}

/** Altı basamaklı kodu iki grup olarak (`123 456`) gösterir; iki ekran karşılaştırılırken okunur. */
private fun formatCode(code: String): String = code.replace(Regex("^(\\d{3})(\\d{3})$"), "$1 $2")

/** Karşı cihaz PIN'i doğru girdi: doğrulama kodu ekranda, kullanıcı iki ekranı karşılaştırır. */
@Composable
fun PairVerifyDialog(request: PairVerifyRequest, onAnswer: (Boolean) -> Unit) {
    LaunchedEffect(request.at) {
        delay(Pairing.CONFIRM_TIMEOUT_MS)
        onAnswer(false)
    }
    AlertDialog(
        onDismissRequest = { onAnswer(false) },
        title = { Text(stringResource(R.string.pair_verify_title, request.peerName)) },
        text = {
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.pair_verify_hint), textAlign = TextAlign.Center)
                Spacer(Modifier.height(12.dp))
                Text(
                    formatCode(request.code),
                    fontSize = 40.sp,
                    letterSpacing = 4.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = { TextButton(onClick = { onAnswer(true) }) { Text(stringResource(R.string.pair_verify_yes)) } },
        dismissButton = { TextButton(onClick = { onAnswer(false) }) { Text(stringResource(R.string.pair_verify_no)) } },
    )
}

/** Telefon eşleşmeyi başlatır: karşı cihaz kodu gösterir, buradan girilir; ardından doğrulama kodu karşılaştırılır. */
@Composable
fun PairDialog(container: Container, device: Device, onPaired: (Device) -> Unit, onDismiss: () -> Unit) {
    var pin by remember { mutableStateOf("") }
    var requesting by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(true) }
    var startError by remember { mutableStateOf<String?>(null) }
    var codeError by remember { mutableStateOf<String?>(null) }
    // PIN kabul edildi: karşı tarafın ve bizim ekranımızda aynı olması gereken kod.
    var code by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val context = androidx.compose.ui.platform.LocalContext.current
    // Eşleşme durumu (anlık anahtar) göndericinin içinde; iki adımda aynı örnek kullanılmalıdır.
    val sender = remember(device.id) { container.senderFor(device) }
    LaunchedEffect(device.id) {
        try {
            withContext(Dispatchers.IO) { sender.pairStart(container.identity) }
        } catch (e: Exception) {
            startError = friendlyError(context, e)
        }
        busy = false
        requesting = false
    }
    val title = stringResource(R.string.pair_title, device.name)
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(title) },
        text = {
            Column {
                if (busy) {
                    CircularProgressIndicator(Modifier.size(24.dp))
                }
                Spacer(Modifier.height(8.dp))
                when {
                    startError != null -> Text(stringResource(R.string.pair_start_failed, startError!!))
                    requesting -> Text(stringResource(R.string.pair_requesting))
                    code != null -> {
                        Text(stringResource(R.string.pair_check_text, device.name))
                        Spacer(Modifier.height(12.dp))
                        Text(
                            formatCode(code!!),
                            fontSize = 40.sp,
                            letterSpacing = 4.sp,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    else -> Text(stringResource(R.string.pair_enter_code, device.name))
                }
                Spacer(Modifier.height(8.dp))
                if (code == null) {
                    OutlinedTextField(
                        value = pin,
                        onValueChange = { pin = it.filter { c -> c.isDigit() }.take(6) },
                        label = { Text(stringResource(R.string.code)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                        isError = codeError != null,
                        enabled = !busy && startError == null,
                    )
                }
                codeError?.let {
                    Spacer(Modifier.height(8.dp))
                    Text(it, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            if (code == null) {
                TextButton(
                    enabled = pin.length == 6 && !busy && startError == null,
                    onClick = {
                        busy = true
                        codeError = null
                        scope.launch {
                            try {
                                code = withContext(Dispatchers.IO) { sender.pair(container.identity, pin) }
                            } catch (e: Exception) {
                                codeError = if (e is SenderException && e.status == 401) {
                                    context.getString(R.string.wrong_code)
                                } else {
                                    friendlyError(context, e)
                                }
                            }
                            busy = false
                        }
                    },
                ) { Text(stringResource(R.string.pair)) }
            } else {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        busy = true
                        codeError = null
                        scope.launch {
                            try {
                                val result = withContext(Dispatchers.IO) { sender.confirmPair(container.identity) }
                                container.peers.add(result.peer)
                                onPaired(
                                    device.copy(
                                        paired = true,
                                        secret = result.peer.secret,
                                        fingerprint = result.peer.fingerprint,
                                        name = result.peer.name,
                                    ),
                                )
                            } catch (e: Exception) {
                                codeError = if (e is Sender.Declined || (e is SenderException && e.status == 409)) {
                                    context.getString(R.string.pair_verify_rejected)
                                } else {
                                    friendlyError(context, e)
                                }
                                busy = false
                            }
                        }
                    },
                ) { Text(stringResource(R.string.pair_check_yes)) }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) {
                Text(stringResource(if (code == null) R.string.cancel else R.string.pair_check_no))
            }
        },
    )
}

/** IP ile cihaz ekleme (mDNS/UDP çalışmayan ağlarda). */
@Composable
fun AddAddressDialog(container: Container, onDismiss: () -> Unit) {
    var value by remember { mutableStateOf("") }
    var error by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.add_address_title)) },
        text = {
            Column {
                Text(stringResource(R.string.add_address_hint), style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = value,
                    onValueChange = { value = it; error = false },
                    label = { Text(stringResource(R.string.address)) },
                    singleLine = true,
                    placeholder = { Text(stringResource(R.string.address_example)) },
                    isError = error,
                )
                if (error) Text(stringResource(R.string.address_example), color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val parsed = parseAddress(value)
                    if (parsed == null) {
                        error = true
                    } else {
                        container.addStaticAddress("${parsed.first}:${parsed.second}")
                        onDismiss()
                    }
                },
            ) { Text(stringResource(R.string.add)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

/** Arayüzden gönderilebilecek en uzun metin (karakter sayısı). */
private const val MAX_TEXT_INPUT = 20_000

private fun String.takeCodePoints(n: Int): String = substring(0, offsetByCodePoints(0, minOf(n, codePointCount(0, length))))

/**
 * Uygulama içinden metin ya da bağlantı gönderme: kullanıcı yazar ya da panodan yapıştırır, sonra
 * eşleşmiş bir cihaza dokunur. Metin karşı cihazın panosuna gider; istek kısadır, bu yüzden dosyalardaki
 * gibi ön plan servisi kullanılmaz.
 */
@Composable
fun SendTextDialog(container: Container, onDismiss: () -> Unit, onSent: (String) -> Unit) {
    val devices by container.devices.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var value by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var sendingTo by remember { mutableStateOf<Device?>(null) }
    val paired = devices.filter { it.paired }

    fun send(device: Device) {
        sendingTo = device
        error = null
        scope.launch {
            val text = value.trim()
            val result = withContext(Dispatchers.IO) { runCatching { container.senderFor(device).sendClipboard(text) } }
            sendingTo = null
            result.fold(
                onSuccess = { onSent(device.name) },
                onFailure = { error = friendlyError(context, it) },
            )
        }
    }

    AlertDialog(
        onDismissRequest = { if (sendingTo == null) onDismiss() },
        title = { Text(stringResource(R.string.send_text_title)) },
        text = {
            Column {
                OutlinedTextField(
                    value = value,
                    onValueChange = { value = it.takeCodePoints(MAX_TEXT_INPUT); error = null },
                    label = { Text(stringResource(R.string.send_text_hint)) },
                    minLines = 3,
                    maxLines = 6,
                    isError = error != null,
                )
                // Android pano okumasına yalnızca uygulama ön plandayken izin verir; bu pencere o sırada açıktır.
                TextButton(onClick = {
                    val clip = (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).primaryClip
                    val pasted = clip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                    error = if (pasted.isBlank()) context.getString(R.string.clipboard_empty) else null
                    if (pasted.isNotBlank()) value = (value + pasted).takeCodePoints(MAX_TEXT_INPUT)
                }) { Text(stringResource(R.string.paste)) }
                Spacer(Modifier.height(8.dp))
                if (paired.isEmpty()) {
                    Text(stringResource(R.string.no_paired_devices), style = MaterialTheme.typography.bodySmall)
                }
                paired.forEach { device ->
                    Button(
                        onClick = { send(device) },
                        enabled = value.isNotBlank() && sendingTo == null,
                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    ) { Text(stringResource(R.string.send_to_name, device.name)) }
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss, enabled = sendingTo == null) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
fun platformLabel(platform: String): String = when (platform.lowercase()) {
    "windows", "linux", "macos", "darwin" -> stringResource(R.string.computer_label)
    "android", "ios" -> stringResource(R.string.phone_label)
    "" -> stringResource(R.string.device_label)
    else -> platform
}

/** Telefonun IPv4 adreslerini "ip:port" biçiminde döndürür (arayüzde göstermek için). */
fun localEndpoints(port: Int): List<String> =
    com.caner.ekosistem.core.Discovery.localAddresses().map { "$it:$port" }
