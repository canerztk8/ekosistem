package com.caner.ekosistem.ui

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import com.caner.ekosistem.Container
import com.caner.ekosistem.PairRequest
import com.caner.ekosistem.PairVerifyRequest
import com.caner.ekosistem.R
import com.caner.ekosistem.core.Device
import com.caner.ekosistem.core.Endpoint
import com.caner.ekosistem.core.PairResult
import com.caner.ekosistem.core.Pairing
import com.caner.ekosistem.core.Sender
import com.caner.ekosistem.core.SenderException
import com.caner.ekosistem.friendlyError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.InterruptedIOException
import java.util.concurrent.atomic.AtomicBoolean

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

fun percentOf(sent: Long, total: Long): Int =
    if (total > 0) (sent.toDouble() / total * 100).toInt().coerceIn(0, 100) else 0

/** Karşı cihazın başlattığı eşleşmenin soruları; hangi ekran açıksa orada görünür. */
@Composable
fun PairingDialogs(container: Container) {
    val pairRequest by container.pairRequest.collectAsStateWithLifecycle()
    val pairVerify by container.pairVerify.collectAsStateWithLifecycle()
    pairRequest?.let { PairCodeDialog(it) { container.dismissPairRequest() } }
    pairVerify?.let { PairVerifyDialog(it) { confirmed -> container.answerPairVerify(confirmed) } }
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
                CodeText(request.pin)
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
        // Dışarı dokunmak "hayır" sayılmasın; yanıt düğmelerle verilir.
        onDismissRequest = {},
        title = { Text(stringResource(R.string.pair_verify_title, request.peerName)) },
        text = {
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.pair_verify_hint), textAlign = TextAlign.Center)
                Spacer(Modifier.height(12.dp))
                CodeText(request.code)
            }
        },
        confirmButton = { TextButton(onClick = { onAnswer(true) }) { Text(stringResource(R.string.pair_verify_yes)) } },
        dismissButton = { TextButton(onClick = { onAnswer(false) }) { Text(stringResource(R.string.pair_verify_no)) } },
    )
}

/** Telefonun başlattığı eşleşmenin adımı. */
private sealed interface PairStep {
    /** Cihaz aranıyor ve ondan kod isteniyor. */
    data object Requesting : PairStep
    data class StartFailed(val message: String) : PairStep
    data class EnterPin(val error: String? = null, val checking: Boolean = false) : PairStep

    /** PIN doğru: kod iki ekranda da görünür, karşı cihazdaki onay bekleniyor. */
    data class Waiting(val code: String) : PairStep

    /** Karşı cihaz onayladı; son soru bu ekrandadır. */
    data class Confirm(val code: String, val result: PairResult) : PairStep
}

/**
 * Telefon eşleşmeyi başlatır: karşı cihaz PIN gösterir, buradan girilir; ardından iki ekranda aynı kod
 * görünür. Kod önce karşı cihazda, sonra burada onaylanır: karşı cihaz kodu ancak onay istenince
 * gösterdiği için kullanıcıya daha erken "aynı mı" diye sorulamaz.
 */
@Composable
fun PairDialog(container: Container, device: Device, onPaired: (Device) -> Unit, onDismiss: () -> Unit) {
    var pin by remember { mutableStateOf("") }
    var step by remember { mutableStateOf<PairStep>(PairStep.Requesting) }
    var attempt by remember { mutableIntStateOf(0) }
    // Eşleşme durumu (anlık anahtar) göndericinin içinde; bütün adımlarda aynı örnek kullanılmalıdır.
    var sender by remember { mutableStateOf<Sender?>(null) }
    val open = remember { AtomicBoolean(true) }
    DisposableEffect(Unit) { onDispose { open.set(false) } }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    LaunchedEffect(device.id, attempt) {
        step = PairStep.Requesting
        pin = ""
        step = try {
            sender = withContext(Dispatchers.IO) {
                container.connectForPairing(device.id).also { it.pairStart(container.identity) }
            }
            PairStep.EnterPin()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            PairStep.StartFailed(friendlyError(context, e))
        }
    }

    /** "Hayır" ya da kapatma: karşı cihaz eşleşmeyi kaydetti, oradaki kayıt da geri alınır. */
    fun revoke(result: PairResult) {
        container.appScope.launch(Dispatchers.IO) { container.revokePairing(device.id, result) }
    }

    fun confirmRemotely(s: Sender, code: String) {
        // Pencere kapansa da yanıt beklenir: karşı cihaz sonradan onaylarsa kaydı orada tek başına kalmasın.
        container.appScope.launch {
            val answer = withContext(Dispatchers.IO) { runCatching { s.confirmPair(container.identity) } }
            answer.fold(
                onSuccess = { if (open.get()) step = PairStep.Confirm(code, it) else revoke(it) },
                onFailure = { e ->
                    val unanswered = e is Sender.Declined || e is InterruptedIOException
                    step = PairStep.StartFailed(
                        if (unanswered) context.getString(R.string.pair_verify_rejected) else friendlyError(context, e),
                    )
                },
            )
        }
    }

    fun submitPin() {
        val s = sender ?: return
        step = PairStep.EnterPin(checking = true)
        scope.launch {
            try {
                val code = withContext(Dispatchers.IO) { s.pair(container.identity, pin) }
                step = PairStep.Waiting(code)
                confirmRemotely(s, code)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val wrong = e is SenderException && e.status == 401
                step = PairStep.EnterPin(if (wrong) context.getString(R.string.wrong_code) else friendlyError(context, e))
            }
        }
    }

    fun close() {
        (step as? PairStep.Confirm)?.let { revoke(it.result) }
        onDismiss()
    }

    val current = step
    AlertDialog(
        // Yanlışlıkla dışarı dokunmak eşleşmeyi yarıda bırakmasın; kapatmak için düğme vardır.
        onDismissRequest = { if (current is PairStep.StartFailed) close() },
        title = { Text(stringResource(R.string.pair_title, device.name)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                when (current) {
                    PairStep.Requesting -> Busy(stringResource(R.string.pair_requesting))
                    is PairStep.StartFailed -> Text(current.message, color = MaterialTheme.colorScheme.error)
                    is PairStep.EnterPin -> {
                        Text(stringResource(R.string.pair_enter_code, device.name))
                        Spacer(Modifier.height(8.dp))
                        OutlinedTextField(
                            value = pin,
                            onValueChange = { pin = it.filter { c -> c in '0'..'9' }.take(6) },
                            label = { Text(stringResource(R.string.code)) },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                            isError = current.error != null,
                            enabled = !current.checking,
                        )
                        current.error?.let {
                            Spacer(Modifier.height(8.dp))
                            Text(it, color = MaterialTheme.colorScheme.error)
                        }
                    }
                    is PairStep.Waiting -> {
                        CodeText(current.code)
                        Spacer(Modifier.height(12.dp))
                        Busy(stringResource(R.string.pair_waiting, device.name))
                    }
                    is PairStep.Confirm -> {
                        Text(stringResource(R.string.pair_check_text, device.name))
                        Spacer(Modifier.height(12.dp))
                        CodeText(current.code)
                    }
                }
            }
        },
        confirmButton = {
            when (current) {
                is PairStep.EnterPin -> TextButton(enabled = pin.length == 6 && !current.checking, onClick = ::submitPin) {
                    Text(stringResource(R.string.pair))
                }
                is PairStep.StartFailed -> TextButton(onClick = { attempt += 1 }) { Text(stringResource(R.string.retry)) }
                is PairStep.Confirm -> TextButton(onClick = {
                    val saved = container.savePeer(current.result.peer)
                    onPaired(device.copy(paired = true, needsPairing = false, name = saved.displayName))
                }) { Text(stringResource(R.string.pair_check_yes)) }
                else -> {}
            }
        },
        dismissButton = {
            TextButton(onClick = ::close) {
                Text(stringResource(if (current is PairStep.Confirm) R.string.pair_verify_no else R.string.cancel))
            }
        },
    )
}

@Composable
private fun Busy(text: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        CircularProgressIndicator(Modifier.size(24.dp))
        Spacer(Modifier.width(12.dp))
        Text(text)
    }
}

/** İki ekranda karşılaştırılan ya da karşı cihaza girilen kod. */
@Composable
private fun CodeText(code: String) {
    Text(
        formatCode(code),
        fontSize = 40.sp,
        letterSpacing = 4.sp,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth(),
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
                    val parsed = Endpoint.parse(value)
                    if (parsed == null) {
                        error = true
                    } else {
                        container.addStaticAddress(Endpoint.format(parsed.first, parsed.second))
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
    val paired = devices.filter { it.ready }

    fun send(device: Device) {
        sendingTo = device
        error = null
        scope.launch {
            val text = value.trim()
            val result = withContext(Dispatchers.IO) { runCatching { container.connect(device.id).sendClipboard(text) } }
            sendingTo = null
            result.fold(
                onSuccess = { onSent(device.name) },
                onFailure = {
                    container.noteFailure(device.id, it)
                    error = friendlyError(context, it)
                },
            )
        }
    }

    AlertDialog(
        onDismissRequest = { if (sendingTo == null) onDismiss() },
        title = { Text(stringResource(R.string.send_text_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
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

/** Cihaz satırının altındaki durum: tür, eşleşme ve çevrimiçi olup olmadığı. */
@Composable
fun deviceStatus(device: Device): String = platformLabel(device.platform) + " · " + stringResource(
    when {
        device.needsPairing -> R.string.needs_pairing
        !device.paired -> R.string.will_pair
        device.online -> R.string.paired_badge
        else -> R.string.offline_badge
    },
)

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
