package com.caner.ekosistem.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.IntentCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.caner.ekosistem.AppLocale
import com.caner.ekosistem.Container
import com.caner.ekosistem.EkosistemApp
import com.caner.ekosistem.R
import com.caner.ekosistem.UploadState
import com.caner.ekosistem.core.Device
import com.caner.ekosistem.core.Discovery
import com.caner.ekosistem.service.UploadService
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Sistem "Paylaş" menüsünden gelen içerikleri bir cihaza gönderen ekran. */
class ShareActivity : ComponentActivity() {
    private val container get() = (application as EkosistemApp).container
    private var discovery: Discovery? = null
    private val main = Handler(Looper.getMainLooper())

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLocale.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uris = extractUris(intent)
        // Paylaş menüsünden metin (`EXTRA_TEXT`) ya da metin seçme menüsünden seçili metin
        // (`EXTRA_PROCESS_TEXT`); ikisi de karşı cihazın panosuna gider.
        val text = intent.getStringExtra(Intent.EXTRA_TEXT)
            ?: intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()
        val mime = intent.type
        if (uris.isEmpty() && text.isNullOrBlank()) {
            finish()
            return
        }
        enableEdgeToEdge()
        setContent { EkosistemTheme { ShareScreen(container, uris, text, mime) { finish() } } }
    }

    override fun onStart() {
        super.onStart()
        val d = Discovery(
            context = this,
            identity = container.identity,
            httpsPort = container.receivePort,
            peers = container.peers,
            onFound = { device -> main.post { container.upsertDevice(device) } },
            onLost = { device -> main.post { container.removeDevice(device.id) } },
            registerService = !container.backgroundReceiving(),
        )
        discovery = d
        d.start()
    }

    override fun onStop() {
        super.onStop()
        discovery?.stop()
        discovery = null
    }

    private fun extractUris(intent: Intent): List<Uri> = when (intent.action) {
        Intent.ACTION_SEND -> listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
        Intent.ACTION_SEND_MULTIPLE ->
            IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
        else -> emptyList()
    }
}

/** Son ~5 saniyedeki ilerlemeye göre aktarım hızını (bayt/saniye) hesaplar. */
class SpeedMeter {
    private val samples = ArrayDeque<Pair<Long, Long>>()

    fun push(now: Long, bytes: Long): Long {
        samples.addLast(now to bytes)
        while (samples.size > 2 && now - samples.first().first > WINDOW_MS) samples.removeFirst()
        val first = samples.first()
        val seconds = (now - first.first) / 1000.0
        return if (seconds >= 0.5) ((bytes - first.second) / seconds).toLong() else 0L
    }

    private companion object {
        const val WINDOW_MS = 5_000L
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ShareScreen(container: Container, uris: List<Uri>, text: String?, mime: String?, onFinish: () -> Unit) {
    val devices by container.devices.collectAsStateWithLifecycle()
    val reported by container.upload.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    var pairing by remember { mutableStateOf<Device?>(null) }
    var addingAddress by remember { mutableStateOf(false) }
    var names by remember { mutableStateOf<List<String>>(emptyList()) }
    val meter = remember { SpeedMeter() }
    val speed = remember { mutableLongStateOf(0L) }
    val busyMessage = stringResource(R.string.err_busy)
    // Gönderim durumu uygulama geneli: kameradan ya da belge kitaplığından yapılan önceki gönderimin
    // sonucu, bu paylaşımı da gönderilmiş gösterebilirdi. Bu ekran yalnızca kendi başlattığı gönderimi izler.
    var started by rememberSaveable { mutableStateOf(false) }
    val upload = if (started) reported else UploadState.Idle

    /** Gönderimi başlatır; başka bir gönderim sürdüğü için başlamazsa bunu bildirir. */
    fun startUpload(device: Device) {
        if (UploadService.start(context, device, uris, text, mime)) {
            started = true
        } else {
            scope.launch { snackbar.showSnackbar(busyMessage) }
        }
    }

    LaunchedEffect(Unit) {
        names = uris.map { displayName(context, it) }
        probeStaticAddresses(container)
    }
    LaunchedEffect(upload) {
        if (upload is UploadState.Done) {
            delay(1500)
            container.setUpload(UploadState.Idle)
            onFinish()
        }
    }
    LaunchedEffect(upload is UploadState.Running) {
        val window = (context as? ComponentActivity)?.window ?: return@LaunchedEffect
        if (upload is UploadState.Running) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }
    val running = upload as? UploadState.Running
    LaunchedEffect(running?.totalSent) {
        if (running != null) speed.longValue = meter.push(System.currentTimeMillis(), running.totalSent)
    }

    val title = when {
        uris.size == 1 -> stringResource(R.string.send_one, names.firstOrNull() ?: stringResource(R.string.file_fallback))
        uris.size > 1 -> stringResource(R.string.send_many, uris.size)
        else -> stringResource(R.string.send_text)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                actions = {
                    TextButton(onClick = { addingAddress = true }) { Text(stringResource(R.string.add_ip)) }
                    TextButton(onClick = { scope.launch { probeStaticAddresses(container) } }) {
                        Text(stringResource(R.string.refresh))
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).padding(16.dp)) {
            when (val state = upload) {
                is UploadState.Running -> {
                    val percent = if (state.totalSize > 0) (state.totalSent * 100 / state.totalSize).toInt() else 0
                    val known = state.totalSize > 0
                    Column(Modifier.fillMaxWidth()) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (known) {
                                Text(
                                    stringResource(R.string.percent, percent),
                                    style = MaterialTheme.typography.displaySmall,
                                )
                            } else {
                                CircularProgressIndicator(Modifier.size(24.dp))
                            }
                            Spacer(Modifier.width(16.dp))
                            Text(
                                if (state.fileName.isEmpty()) stringResource(R.string.preparing)
                                else stringResource(R.string.sending, state.fileName),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Spacer(Modifier.height(12.dp))
                        if (known) {
                            LinearProgressIndicator(
                                progress = { (state.totalSent.toFloat() / state.totalSize).coerceIn(0f, 1f) },
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                stringResource(
                                    R.string.file_progress,
                                    percent,
                                    formatBytes(state.totalSent),
                                    formatBytes(state.totalSize),
                                ),
                                style = MaterialTheme.typography.bodySmall,
                            )
                            val rate = speed.longValue
                            if (rate > 0) {
                                Text(
                                    stringResource(R.string.transfer_speed, formatBytes(rate)) + " · " +
                                        stringResource(R.string.remaining, formatDuration((state.totalSize - state.totalSent) / rate)),
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                        Spacer(Modifier.height(12.dp))
                        Button(onClick = { UploadService.cancel(context) }) {
                            Text(stringResource(R.string.cancel_transfer))
                        }
                    }
                }

                is UploadState.Failed -> {
                    Text(stringResource(R.string.send_failed, state.message), color = MaterialTheme.colorScheme.error)
                    Spacer(Modifier.height(12.dp))
                    Row {
                        Button(onClick = { container.setUpload(UploadState.Idle) }) { Text(stringResource(R.string.retry)) }
                        Spacer(Modifier.width(8.dp))
                        TextButton(onClick = onFinish) { Text(stringResource(R.string.close)) }
                    }
                }

                is UploadState.Done -> Text(stringResource(R.string.sent), style = MaterialTheme.typography.titleMedium)

                UploadState.Cancelled -> {
                    Text(stringResource(R.string.cancelled), style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(12.dp))
                    TextButton(onClick = { container.setUpload(UploadState.Idle); onFinish() }) {
                        Text(stringResource(R.string.close))
                    }
                }

                UploadState.Idle -> {
                    Text(stringResource(R.string.who), style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(8.dp))
                    if (devices.isEmpty()) {
                        Text(stringResource(R.string.searching), style = MaterialTheme.typography.bodySmall)
                    }
                    LazyColumn(
                        contentPadding = PaddingValues(bottom = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(devices, key = { it.id }) { device ->
                            ShareDeviceRow(
                                device = device,
                                onClick = {
                                    if (device.paired) startUpload(device) else pairing = device
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    pairing?.let { device ->
        PairDialog(
            container = container,
            device = device,
            onPaired = { paired ->
                container.upsertDevice(paired)
                startUpload(paired)
                pairing = null
            },
            onDismiss = { pairing = null },
        )
    }
    if (addingAddress) {
        AddAddressDialog(container) { addingAddress = false }
    }
}

@Composable
private fun ShareDeviceRow(device: Device, onClick: () -> Unit) {
    Button(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth()) {
            Text(device.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                "${platformLabel(device.platform)} · " +
                    stringResource(if (device.paired) R.string.paired_badge else R.string.will_pair),
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

private fun displayName(context: Context, uri: Uri): String {
    try {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (i >= 0) c.getString(i)?.let { return it }
            }
        }
    } catch (e: Exception) {
        // Varsayılan ad kullanılır.
    }
    return uri.lastPathSegment ?: AppLocale.localized(context).getString(R.string.file_fallback)
}
