package com.caner.ekosistem.ui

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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.caner.ekosistem.Container
import com.caner.ekosistem.PairRequest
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
import java.security.cert.CertificateException

fun formatBytes(n: Long): String = when {
    n >= 1L shl 30 -> "%.1f GB".format(n / (1L shl 30).toDouble())
    n >= 1L shl 20 -> "%.1f MB".format(n / (1L shl 20).toDouble())
    n >= 1L shl 10 -> "%.1f KB".format(n / 1024.0)
    else -> "$n B"
}

fun friendlyError(e: Throwable): String = when (e) {
    is SenderException -> e.message ?: "hata"
    is CertificateException, is javax.net.ssl.SSLHandshakeException ->
        "cihaz sertifikası uyuşmuyor; eşleşmeyi yenileyin"
    is java.net.ConnectException, is java.net.UnknownHostException, is java.net.SocketTimeoutException ->
        "cihaza bağlanılamadı (kapalı ya da başka ağda)"
    else -> e.message ?: e.javaClass.simpleName
}

fun parseAddress(address: String): Pair<String, Int>? {
    val s = address.trim()
    if (s.isEmpty()) return null
    val host = s.substringBefore(':').trim()
    val port = s.substringAfter(':', Protocol.DEFAULT_PORT.toString()).trim().toIntOrNull() ?: return null
    if (host.isEmpty() || port !in 1..65535) return null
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
                    name = info.name,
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
        title = { Text("Eşleşme isteği") },
        text = {
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                Text("'${request.peerName}' bu telefonla eşleşmek istiyor.")
                Spacer(Modifier.height(8.dp))
                Text("Karşı cihazdaki kod kutusuna şunu girin:", style = MaterialTheme.typography.bodySmall)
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
        confirmButton = { TextButton(onClick = onDismiss) { Text("Tamam") } },
    )
}

/** Telefon eşleşmeyi başlatır: karşı cihaz kodu gösterir, buradan girilir. */
@Composable
fun PairDialog(container: Container, device: Device, onPaired: (Device) -> Unit, onDismiss: () -> Unit) {
    var pin by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("Karşı cihazdan kod isteniyor…") }
    var busy by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(device.id) {
        try {
            withContext(Dispatchers.IO) { container.senderFor(device).pairStart(container.identity) }
            status = "${device.name} ekranında görünen 6 haneli kodu girin"
        } catch (e: Exception) {
            error = "Eşleşme başlatılamadı: ${friendlyError(e)}"
        }
        busy = false
    }
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("${device.name} ile eşleş") },
        text = {
            Column {
                if (busy) {
                    CircularProgressIndicator(Modifier.size(24.dp))
                }
                Spacer(Modifier.height(8.dp))
                Text(status)
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = pin,
                    onValueChange = { pin = it.filter { c -> c.isDigit() }.take(6) },
                    label = { Text("Kod") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    isError = error != null,
                    enabled = !busy,
                )
                error?.let {
                    Spacer(Modifier.height(8.dp))
                    Text(it, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = pin.length == 6 && !busy,
                onClick = {
                    busy = true
                    error = null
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
                            error = if (e is SenderException && e.status == 401) "Kod yanlış ya da süresi doldu" else friendlyError(e)
                            busy = false
                        }
                    }
                },
            ) { Text("Eşleş") }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !busy) { Text("İptal") } },
    )
}

/** IP ile cihaz ekleme (mDNS/UDP çalışmayan ağlarda). */
@Composable
fun AddAddressDialog(container: Container, onDismiss: () -> Unit) {
    var value by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Cihaz adresi ekle") },
        text = {
            Column {
                Text("Bilgisayarın Ekosistem penceresinde yazan adresi girin.", style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = value,
                    onValueChange = { value = it; error = null },
                    label = { Text("IP:kapı") },
                    singleLine = true,
                    placeholder = { Text("192.168.1.20:43110") },
                    isError = error != null,
                )
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val parsed = parseAddress(value)
                    if (parsed == null) {
                        error = "Örnek: 192.168.1.20:43110"
                    } else {
                        container.addStaticAddress("${parsed.first}:${parsed.second}")
                        onDismiss()
                    }
                },
            ) { Text("Ekle") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("İptal") } },
    )
}

/** Telefonun IPv4 adreslerini "ip:kapı" biçiminde döndürür (arayüzde göstermek için). */
fun localEndpoints(port: Int): List<String> =
    com.caner.ekosistem.core.Discovery.localAddresses().map { "$it:$port" }
