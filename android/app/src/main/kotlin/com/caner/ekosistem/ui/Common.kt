package com.caner.ekosistem.ui

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.caner.ekosistem.AppLocale
import com.caner.ekosistem.Container
import com.caner.ekosistem.PairRequest
import com.caner.ekosistem.R
import com.caner.ekosistem.core.Device
import com.caner.ekosistem.core.Https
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
            val info = Sender(Https.newClient(null), addr, port, null).info(container.identity.id)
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

/** Telefon eşleşmeyi başlatır: karşı cihaz kodu gösterir, buradan girilir. */
@Composable
fun PairDialog(container: Container, device: Device, onPaired: (Device) -> Unit, onDismiss: () -> Unit) {
    var pin by remember { mutableStateOf("") }
    var requesting by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(true) }
    var startError by remember { mutableStateOf<String?>(null) }
    var codeError by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val context = androidx.compose.ui.platform.LocalContext.current
    LaunchedEffect(device.id) {
        try {
            withContext(Dispatchers.IO) { container.senderFor(device).pairStart(container.identity) }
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
                    else -> Text(stringResource(R.string.pair_enter_code, device.name))
                }
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = pin,
                    onValueChange = { pin = it.filter { c -> c.isDigit() }.take(6) },
                    label = { Text(stringResource(R.string.code)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    isError = codeError != null,
                    enabled = !busy && startError == null,
                )
                codeError?.let {
                    Spacer(Modifier.height(8.dp))
                    Text(it, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = pin.length == 6 && !busy && startError == null,
                onClick = {
                    busy = true
                    codeError = null
                    scope.launch {
                        try {
                            val result = withContext(Dispatchers.IO) {
                                container.senderFor(device).pair(container.identity, pin)
                            }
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
                            codeError = if (e is SenderException && e.status == 401) {
                                context.getString(R.string.wrong_code)
                            } else {
                                friendlyError(context, e)
                            }
                            busy = false
                        }
                    }
                },
            ) { Text(stringResource(R.string.pair)) }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !busy) { Text(stringResource(R.string.cancel)) } },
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
