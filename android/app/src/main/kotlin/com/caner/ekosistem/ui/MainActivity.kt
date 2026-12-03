package com.caner.ekosistem.ui

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.caner.ekosistem.Container
import com.caner.ekosistem.EkosistemApp
import com.caner.ekosistem.Incoming
import com.caner.ekosistem.ReceiverState
import com.caner.ekosistem.ReceivedItem
import com.caner.ekosistem.core.Device
import com.caner.ekosistem.core.Discovery
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Ana ekran. Alıcı sunucusu yalnızca bu ekran görünürken çalışır (kullanıcı tercihi:
 * telefon arka planda sürekli dinlemez); ekran kapanınca 15 saniye içinde tamamen durur.
 */
class MainActivity : ComponentActivity() {
    private val container get() = (application as EkosistemApp).container
    private var discovery: Discovery? = null
    private var stopJob: Job? = null
    private val main = Handler(Looper.getMainLooper())
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { EkosistemTheme { MainScreen(container) } }
    }

    override fun onStart() {
        super.onStart()
        stopJob?.cancel()
        container.startReceiver()
        startDiscovery()
        askNotificationPermission()
    }

    override fun onStop() {
        super.onStop()
        discovery?.stop()
        discovery = null
        // Ekran dönme gibi kısa aralar için alıcıyı 15 saniye açık tut; sonra tamamen kapat.
        stopJob = lifecycleScope.launch {
            delay(15_000)
            container.stopReceiver()
            container.clearDevices()
        }
    }

    private fun startDiscovery() {
        val d = Discovery(
            context = this,
            identity = container.identity,
            httpsPort = container.receivePort,
            peers = container.peers,
            onFound = { device -> main.post { container.upsertDevice(device) } },
            onLost = { device -> main.post { container.removeDevice(device.id) } },
        )
        discovery = d
        d.start()
        d.setAnnouncing(true)
    }

    private fun askNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(container: Container) {
    val receiver by container.receiver.collectAsStateWithLifecycle()
    val incoming by container.incoming.collectAsStateWithLifecycle()
    val pairRequest by container.pairRequest.collectAsStateWithLifecycle()
    val message by container.message.collectAsStateWithLifecycle()
    val devices by container.devices.collectAsStateWithLifecycle()
    val received by container.received.collectAsStateWithLifecycle()
    val peersVersion by container.peersVersion.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val snackbar = remember { SnackbarHostState() }
    var editingName by remember { mutableStateOf(false) }
    var pairing by remember { mutableStateOf<Device?>(null) }
    var addingAddress by remember { mutableStateOf(false) }

    LaunchedEffect(message) {
        message?.let {
            snackbar.showSnackbar(it)
            container.consumeMessage()
        }
    }
    LaunchedEffect(peersVersion) { probeStaticAddresses(container) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Ekosistem") },
                actions = {
                    TextButton(onClick = { addingAddress = true }) { Text("IP ekle") }
                    TextButton(onClick = { editingName = true }) { Text(container.deviceName()) }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item { ReceiverCard(receiver, incoming) }
            item { SectionTitle("Cihazlar") }
            if (devices.isEmpty()) {
                item {
                    Text(
                        "Ağda cihaz aranıyor… Bilgisayarda Ekosistem penceresini açık tutun.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            items(devices, key = { it.id }) { device ->
                DeviceRow(
                    device = device,
                    onPair = { pairing = device },
                    onUnpair = { container.peers.get(device.id)?.let { container.unpair(it) } },
                )
            }
            item { SectionTitle("Bu oturumda alınanlar") }
            if (received.isEmpty()) {
                item { Text("Henüz dosya alınmadı.", style = MaterialTheme.typography.bodySmall) }
            }
            items(received, key = { it.file.location + it.file.name }) { item ->
                ReceivedRow(item) { openUri(context, item.file.location) }
            }
            item {
                HorizontalDivider()
                Text(
                    "Göndermek için: herhangi bir uygulamada Paylaş → Ekosistem'ı seçin.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (container.staticAddresses().isNotEmpty()) {
                item { StaticAddressesRow(container) }
            }
        }
    }

    if (editingName) {
        NameDialog(container) { editingName = false }
    }
    if (addingAddress) {
        AddAddressDialog(container) { addingAddress = false }
    }
    pairing?.let { device ->
        PairDialog(
            container = container,
            device = device,
            onPaired = { paired ->
                container.upsertDevice(paired)
                pairing = null
            },
            onDismiss = { pairing = null },
        )
    }
    pairRequest?.let { PairCodeDialog(it) { container.dismissPairRequest() } }
}

@Composable
private fun SectionTitle(text: String) {
    Text(text, style = MaterialTheme.typography.titleMedium)
}

@Composable
private fun ReceiverCard(receiver: ReceiverState, incoming: Incoming?) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            val on = receiver is ReceiverState.On
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (on) "Alıcı açık" else "Alıcı kapalı", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.width(8.dp))
                Text(if (on) "●" else "○", color = if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline)
            }
            Spacer(Modifier.height(4.dp))
            if (on) {
                Text(
                    "Bu ekran açıkken bilgisayardan dosya alabilirsiniz. Bilgisayarda Ekosistem penceresini açıp bu telefonu seçin.",
                    style = MaterialTheme.typography.bodySmall,
                )
                localEndpoints((receiver as ReceiverState.On).port).forEach {
                    Text(it, style = MaterialTheme.typography.labelLarge)
                }
            } else {
                Text("Ekran kapandığında telefon dinlemez; pil tüketimi sıfıra iner.", style = MaterialTheme.typography.bodySmall)
            }
            incoming?.let {
                Spacer(Modifier.height(8.dp))
                Text("${it.peerName}: ${it.fileName}", maxLines = 1, overflow = TextOverflow.Ellipsis)
                LinearProgressIndicator(
                    progress = { if (it.size > 0) (it.received.toFloat() / it.size).coerceIn(0f, 1f) else 0f },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text("${formatBytes(it.received)} / ${formatBytes(it.size)}", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

fun platformLabel(platform: String): String = when (platform.lowercase()) {
    "windows", "linux", "macos", "darwin" -> "Bilgisayar"
    "android", "ios" -> "Telefon"
    "" -> "Cihaz"
    else -> platform
}

@Composable
private fun DeviceRow(device: Device, onPair: () -> Unit, onUnpair: () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(device.name, style = MaterialTheme.typography.titleSmall)
                Text(
                    "${platformLabel(device.platform)} · ${device.host.hostAddress}",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (device.paired) {
                TextButton(onClick = onUnpair) { Text("Eşleşmeyi kaldır") }
            } else {
                Button(onClick = onPair) { Text("Eşleştir") }
            }
        }
    }
}

@Composable
private fun ReceivedRow(item: ReceivedItem, onOpen: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(item.file.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("${item.peerName} · ${formatBytes(item.file.size)}", style = MaterialTheme.typography.bodySmall)
        }
        TextButton(onClick = onOpen) { Text("Aç") }
    }
}

@Composable
private fun StaticAddressesRow(container: Container) {
    val addresses = container.staticAddresses()
    Column {
        Text("Elle eklenen adresler", style = MaterialTheme.typography.titleSmall)
        addresses.forEach { address ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(address, Modifier.weight(1f))
                TextButton(onClick = { container.removeStaticAddress(address) }) { Text("Kaldır") }
            }
        }
    }
}

@Composable
private fun NameDialog(container: Container, onDismiss: () -> Unit) {
    var value by remember { mutableStateOf(container.deviceName()) }
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Cihaz adı") },
        text = {
            OutlinedTextField(value = value, onValueChange = { value = it.take(32) }, singleLine = true, label = { Text("Ad") })
        },
        confirmButton = {
            TextButton(onClick = { container.setDeviceName(value); onDismiss() }, enabled = value.isNotBlank()) { Text("Kaydet") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("İptal") } },
    )
}

private fun openUri(context: android.content.Context, location: String) {
    try {
        val uri = Uri.parse(location)
        context.startActivity(
            Intent(Intent.ACTION_VIEW, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    } catch (e: ActivityNotFoundException) {
        (context.applicationContext as EkosistemApp).container.showMessage("Bu dosyayı açan uygulama yok")
    }
}
