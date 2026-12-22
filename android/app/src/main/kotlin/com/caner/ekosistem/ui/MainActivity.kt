package com.caner.ekosistem.ui

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.caner.ekosistem.AppLocale
import com.caner.ekosistem.Container
import com.caner.ekosistem.EkosistemApp
import com.caner.ekosistem.Incoming
import com.caner.ekosistem.R
import com.caner.ekosistem.ReceiverState
import com.caner.ekosistem.ReceivedItem
import com.caner.ekosistem.UploadState
import com.caner.ekosistem.core.Device
import com.caner.ekosistem.core.MediaStoreSink
import com.caner.ekosistem.core.Util
import com.caner.ekosistem.service.ListenService
import com.caner.ekosistem.service.UploadService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Ana ekran. "Arka planda al" kapalıysa alıcı yalnızca uygulamanın bir ekranı görünürken çalışır;
 * ekran kapanınca kısa süre içinde durur (bkz. [Container.screenHidden]). Dosya alınırken ekran açık
 * tutulur ve alıcı aktarım bitene dek kapatılmaz.
 */
class MainActivity : BaseActivity() {
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { EkosistemTheme { MainScreen(container) { recreate() } } }
        if (savedInstanceState == null) askNotificationPermission()
    }

    override fun onStart() {
        super.onStart()
        container.mainScreenVisible = true
    }

    override fun onStop() {
        super.onStop()
        container.mainScreenVisible = false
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
fun MainScreen(container: Container, onLanguageChanged: () -> Unit) {
    val receiver by container.receiver.collectAsStateWithLifecycle()
    val incoming by container.incoming.collectAsStateWithLifecycle()
    val message by container.message.collectAsStateWithLifecycle()
    val clipboardNotice by container.clipboard.collectAsStateWithLifecycle()
    val devices by container.devices.collectAsStateWithLifecycle()
    val received by container.received.collectAsStateWithLifecycle()
    val staticAddresses by container.staticAddresses.collectAsStateWithLifecycle()
    val upload by container.upload.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    var editingName by remember { mutableStateOf(false) }
    var choosingLanguage by remember { mutableStateOf(false) }
    var menuOpen by remember { mutableStateOf(false) }
    var pairing by remember { mutableStateOf<Device?>(null) }
    var renaming by remember { mutableStateOf<Device?>(null) }
    var unpairing by remember { mutableStateOf<Device?>(null) }
    // Dosya seçici ayrı bir uygulamadır; açıkken bu etkinlik yeniden oluşturulabilir.
    var sendingTo by rememberSaveable { mutableStateOf<String?>(null) }
    val pickFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val target = container.devices.value.firstOrNull { it.id == sendingTo }
        sendingTo = null
        if (target != null && uris.isNotEmpty() && !UploadService.start(context, target, uris, null)) {
            container.showMessage(context.getString(R.string.err_busy))
        }
    }
    var deleting by remember { mutableStateOf<ReceivedItem?>(null) }
    var addingAddress by remember { mutableStateOf(false) }
    var sendingText by remember { mutableStateOf(false) }
    var update by remember { mutableStateOf<UpdateState>(UpdateState.Idle) }
    var autoUpdate by remember { mutableStateOf(container.autoUpdateCheck()) }
    var showBackgroundSetup by remember { mutableStateOf(false) }

    /** En son sürümü GitHub'dan sorar; elle istendiyse sonuç her durumda gösterilir. */
    fun checkForUpdate(manual: Boolean) {
        scope.launch {
            if (manual) update = UpdateState.Checking
            try {
                val release = fetchNewerRelease(context)
                if (release != null) {
                    update = UpdateState.Available(release)
                } else if (manual) {
                    update = UpdateState.Idle
                    snackbar.showSnackbar(context.getString(R.string.update_none))
                }
            } catch (e: Exception) {
                // Otomatik kontrol sessiz kalır (internet olmayabilir); elle kontrol hatayı gösterir.
                if (manual) {
                    update = UpdateState.Failed(AppLocale.localized(context).getString(R.string.update_failed_network))
                }
            }
        }
    }

    // Açılışta günde bir kez güncelleme kontrolü; yeni sürüm varsa kullanıcıya sorulur.
    LaunchedEffect(Unit) {
        val due = System.currentTimeMillis() - container.lastUpdateCheck() > 24 * 60 * 60 * 1000L
        if (autoUpdate && due) {
            container.setUpdateCheckedNow()
            try {
                val release = fetchNewerRelease(context) ?: return@LaunchedEffect
                val result = snackbar.showSnackbar(
                    context.getString(R.string.update_available, release.version),
                    actionLabel = context.getString(R.string.update_install),
                    duration = androidx.compose.material3.SnackbarDuration.Long,
                )
                if (result == androidx.compose.material3.SnackbarResult.ActionPerformed) {
                    update = UpdateState.Available(release)
                }
            } catch (e: Exception) {
                // İnternet yoksa hiçbir şey gösterilmez.
            }
        }
    }

    LaunchedEffect(message) {
        message?.let {
            snackbar.showSnackbar(it)
            container.consumeMessage()
        }
    }
    // Panoya kopyalanan metin; içinde bağlantı varsa tek dokunuşla açılması sunulur.
    LaunchedEffect(clipboardNotice) {
        val notice = clipboardNotice ?: return@LaunchedEffect
        val link = notice.link
        if (link == null) {
            snackbar.showSnackbar(context.getString(R.string.clipboard_received, notice.peerName))
        } else {
            val result = snackbar.showSnackbar(
                context.getString(R.string.link_received, notice.peerName),
                actionLabel = context.getString(R.string.open_link),
                duration = androidx.compose.material3.SnackbarDuration.Long,
            )
            // Yalnızca kullanıcı "Bağlantıyı aç"a dokunduysa açılır; açan uygulama yoksa haber verilir.
            if (result == androidx.compose.material3.SnackbarResult.ActionPerformed && !openLink(context, link)) {
                snackbar.showSnackbar(context.getString(R.string.no_app_to_open_link))
            }
        }
        container.consumeClipboard()
    }
    // Dosya alınırken ekranın kapanması (ve 15 saniye sonra alıcının durması) engellenir.
    LaunchedEffect(incoming != null) {
        val window = (context as? Activity)?.window ?: return@LaunchedEffect
        if (incoming != null) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.app_name)) },
                actions = {
                    TextButton(onClick = { sendingText = true }) { Text(stringResource(R.string.send_text)) }
                    TextButton(onClick = { addingAddress = true }) { Text(stringResource(R.string.add_ip)) }
                    IconButton(onClick = { menuOpen = true }) {
                        Icon(Icons.Default.MoreVert, contentDescription = stringResource(R.string.more))
                    }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.language)) },
                            onClick = { menuOpen = false; choosingLanguage = true },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.device_name_title)) },
                            onClick = { menuOpen = false; editingName = true },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.update_check)) },
                            onClick = { menuOpen = false; checkForUpdate(manual = true) },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.update_auto)) },
                            trailingIcon = { Checkbox(checked = autoUpdate, onCheckedChange = null) },
                            onClick = {
                                autoUpdate = !autoUpdate
                                container.setAutoUpdateCheck(autoUpdate)
                            },
                        )
                        // Ekran kapalıyken de bilgisayar dosya gönderebilsin; ilk açılışta kurulum rehberi gösterilir.
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.background_receive)) },
                            trailingIcon = { Checkbox(checked = container.backgroundReceiving(), onCheckedChange = null) },
                            onClick = {
                                menuOpen = false
                                val enabled = !container.backgroundReceiving()
                                ListenService.setEnabled(context, enabled)
                                if (enabled && needsBackgroundSetup(context)) showBackgroundSetup = true
                            },
                        )
                    }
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
            if (upload != UploadState.Idle) {
                item {
                    Card(Modifier.fillMaxWidth()) {
                        UploadStatus(container, Modifier.padding(16.dp), onDone = {}, onClose = {})
                    }
                }
            }
            item { QuickActions() }
            item { SectionTitle(stringResource(R.string.section_devices)) }
            if (devices.isEmpty()) {
                item {
                    Text(
                        stringResource(R.string.searching_devices),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            items(devices, key = { it.id }) { device ->
                DeviceRow(
                    device = device,
                    onSend = {
                        sendingTo = device.id
                        try {
                            pickFiles.launch(arrayOf("*/*"))
                        } catch (e: ActivityNotFoundException) {
                            container.showMessage(context.getString(R.string.no_file_picker))
                        }
                    },
                    onPair = { pairing = device },
                    onRename = { renaming = device },
                    onUnpair = { unpairing = device },
                )
            }
            item { SectionTitle(stringResource(R.string.section_received)) }
            if (received.isEmpty()) {
                item { Text(stringResource(R.string.no_received), style = MaterialTheme.typography.bodySmall) }
            }
            items(received, key = { it.file.location + it.file.name }) { item ->
                ReceivedRow(
                    item = item,
                    onOpen = { openUri(context, item.file.location) },
                    onShare = { shareUri(context, item) },
                    onDelete = { deleting = item },
                )
            }
            item {
                HorizontalDivider()
                Text(
                    stringResource(R.string.share_hint),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (staticAddresses.isNotEmpty()) {
                item { StaticAddressesRow(staticAddresses, container::removeStaticAddress) }
            }
        }
    }

    if (editingName) {
        NameDialog(container) { editingName = false }
    }
    if (choosingLanguage) {
        LanguageDialog(container, onDismiss = { choosingLanguage = false }, onPicked = {
            choosingLanguage = false
            onLanguageChanged()
        })
    }
    if (addingAddress) {
        AddAddressDialog(container) { addingAddress = false }
    }
    if (sendingText) {
        SendTextDialog(
            container = container,
            onDismiss = { sendingText = false },
            onSent = { name ->
                sendingText = false
                scope.launch { snackbar.showSnackbar(context.getString(R.string.text_sent, name)) }
            },
        )
    }
    renaming?.let { device -> RenameDialog(container, device) { renaming = null } }
    unpairing?.let { device ->
        AlertDialog(
            onDismissRequest = { unpairing = null },
            title = { Text(stringResource(R.string.unpair)) },
            text = { Text(stringResource(R.string.unpair_confirm, device.name)) },
            confirmButton = {
                TextButton(onClick = {
                    unpairing = null
                    container.unpair(device.id)
                }) { Text(stringResource(R.string.unpair)) }
            },
            dismissButton = { TextButton(onClick = { unpairing = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    deleting?.let { item ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text(stringResource(R.string.delete)) },
            text = { Text(stringResource(R.string.delete_confirm, item.file.name)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        val target = item
                        deleting = null
                        scope.launch(Dispatchers.IO) { container.deleteReceived(target) }
                    },
                ) { Text(stringResource(R.string.delete)) }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    pairing?.let { device ->
        PairDialog(
            container = container,
            device = device,
            onPaired = { paired ->
                pairing = null
                container.showMessage(context.getString(R.string.paired_with, paired.name))
            },
            onDismiss = { pairing = null },
        )
    }
    PairingDialogs(container)
    if (update != UpdateState.Idle) {
        UpdateDialog(update) { update = UpdateState.Idle }
    }
    if (showBackgroundSetup) {
        BackgroundSetupDialog { showBackgroundSetup = false }
    }
}

/** Kamera, belge tarayıcı ve tarama kitaplığına giden üç düğme. */
@Composable
private fun QuickActions() {
    val context = LocalContext.current
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = { CameraActivity.start(context, CameraActivity.MODE_PHOTO) }, modifier = Modifier.weight(1f)) {
            Text(stringResource(R.string.camera_button))
        }
        Button(onClick = { CameraActivity.start(context, CameraActivity.MODE_SCAN) }, modifier = Modifier.weight(1f)) {
            Text(stringResource(R.string.scan_button))
        }
        TextButton(
            onClick = { context.startActivity(Intent(context, ScanLibraryActivity::class.java)) },
            modifier = Modifier.weight(1f),
        ) {
            Text(stringResource(R.string.scans_button))
        }
    }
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
                Text(
                    stringResource(if (on) R.string.receiver_on else R.string.receiver_off),
                    style = MaterialTheme.typography.titleMedium,
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    if (on) "●" else "○",
                    color = if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                )
            }
            Spacer(Modifier.height(4.dp))
            if (on) {
                Text(
                    stringResource(R.string.receiver_on_hint),
                    style = MaterialTheme.typography.bodySmall,
                )
                localEndpoints((receiver as ReceiverState.On).port).forEach {
                    Text(it, style = MaterialTheme.typography.labelLarge)
                }
            } else {
                Text(stringResource(R.string.receiver_off_hint), style = MaterialTheme.typography.bodySmall)
            }
            incoming?.let {
                Spacer(Modifier.height(8.dp))
                Text("${it.peerName}: ${it.fileName}", maxLines = 1, overflow = TextOverflow.Ellipsis)
                val fraction = if (it.size > 0) (it.received.toFloat() / it.size).coerceIn(0f, 1f) else 0f
                LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
                Text(
                    stringResource(
                        R.string.file_progress,
                        (fraction * 100).toInt(),
                        formatBytes(it.received),
                        formatBytes(it.size),
                    ),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@Composable
private fun DeviceRow(
    device: Device,
    onSend: () -> Unit,
    onPair: () -> Unit,
    onRename: () -> Unit,
    onUnpair: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    Card(Modifier.fillMaxWidth()) {
        Row(
            Modifier.padding(start = 16.dp, top = 8.dp, end = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(device.name, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(
                    deviceStatus(device),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (device.needsPairing) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                device.address?.host?.hostAddress?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.outline)
                }
            }
            Spacer(Modifier.width(8.dp))
            when {
                device.ready -> Button(onClick = onSend) { Text(stringResource(R.string.send_files)) }
                device.paired -> Button(onClick = onPair) { Text(stringResource(R.string.pair_again)) }
                else -> Button(onClick = onPair) { Text(stringResource(R.string.pair)) }
            }
            if (device.paired) {
                Box {
                    IconButton(onClick = { menuOpen = true }) {
                        Icon(Icons.Default.MoreVert, contentDescription = stringResource(R.string.more))
                    }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.rename)) },
                            onClick = { menuOpen = false; onRename() },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.unpair)) },
                            onClick = { menuOpen = false; onUnpair() },
                        )
                    }
                }
            }
        }
    }
}

/** Alınan dosya: ad, kimden/ne zaman, kaydedildiği klasör ve Aç / Paylaş / Sil düğmeleri. */
@Composable
private fun ReceivedRow(item: ReceivedItem, onOpen: () -> Unit, onShare: () -> Unit, onDelete: () -> Unit) {
    val context = LocalContext.current
    Column(Modifier.fillMaxWidth()) {
        Text(item.file.name, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
        Text(
            "${item.peerName} · ${formatBytes(item.file.size)} · " +
                stringResource(R.string.received_at, formatReceivedAt(context, item.receivedAt)),
            style = MaterialTheme.typography.bodySmall,
        )
        Text(
            stringResource(R.string.saved_to, MediaStoreSink.relativePath(item.file.mime)),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.outline,
        )
        Row {
            TextButton(onClick = onOpen) { Text(stringResource(R.string.open)) }
            TextButton(onClick = onShare) { Text(stringResource(R.string.share)) }
            TextButton(onClick = onDelete) { Text(stringResource(R.string.delete)) }
        }
    }
}

/** Alınma saatini telefonun diline ve 12/24 saat tercihine göre biçimler; bugün değilse tarihi de ekler. */
fun formatReceivedAt(context: Context, at: Long): String {
    val now = java.util.Calendar.getInstance()
    val then = java.util.Calendar.getInstance().apply { timeInMillis = at }
    val sameDay = now.get(java.util.Calendar.YEAR) == then.get(java.util.Calendar.YEAR) &&
        now.get(java.util.Calendar.DAY_OF_YEAR) == then.get(java.util.Calendar.DAY_OF_YEAR)
    val flags = android.text.format.DateUtils.FORMAT_SHOW_TIME or
        android.text.format.DateUtils.FORMAT_ABBREV_ALL or
        if (sameDay) 0 else android.text.format.DateUtils.FORMAT_SHOW_DATE
    return android.text.format.DateUtils.formatDateTime(context, at, flags)
}

@Composable
private fun StaticAddressesRow(addresses: List<String>, onRemove: (String) -> Unit) {
    Column {
        Text(stringResource(R.string.manually_added), style = MaterialTheme.typography.titleSmall)
        addresses.forEach { address ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(address, Modifier.weight(1f))
                TextButton(onClick = { onRemove(address) }) { Text(stringResource(R.string.remove)) }
            }
        }
    }
}

@Composable
private fun NameDialog(container: Container, onDismiss: () -> Unit) {
    var value by remember { mutableStateOf(container.deviceName()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.device_name_title)) },
        text = {
            OutlinedTextField(
                value = value,
                onValueChange = { value = it.take(32) },
                singleLine = true,
                label = { Text(stringResource(R.string.name)) },
            )
        },
        confirmButton = {
            TextButton(onClick = { container.setDeviceName(value); onDismiss() }, enabled = value.isNotBlank()) {
                Text(stringResource(R.string.save))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

/** Eşleşmiş cihaza kullanıcı adı verir; boş bırakılırsa cihazın kendi adı kullanılır. */
@Composable
private fun RenameDialog(container: Container, device: Device, onDismiss: () -> Unit) {
    val peer = container.peers.get(device.id)
    var value by remember { mutableStateOf(peer?.displayName ?: device.name) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.rename_title)) },
        text = {
            Column {
                OutlinedTextField(
                    value = value,
                    onValueChange = { value = it.take(32) },
                    singleLine = true,
                    label = { Text(stringResource(R.string.name)) },
                )
                Spacer(Modifier.height(8.dp))
                Text(stringResource(R.string.rename_hint), style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            TextButton(onClick = { container.renamePeer(device.id, value.trim().ifBlank { null }); onDismiss() }) {
                Text(stringResource(R.string.save))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun LanguageDialog(container: Container, onDismiss: () -> Unit, onPicked: () -> Unit) {
    val current = container.language()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.language)) },
        text = {
            Column {
                AppLocale.options.forEach { option ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable {
                                container.setLanguage(option)
                                onPicked()
                            }
                            .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = option == current, onClick = null)
                        Spacer(Modifier.width(8.dp))
                        Text(AppLocale.label(option) ?: stringResource(R.string.language_system))
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

/** Yalnızca uygulamanın tanıdığı biçimdeki web bağlantısını açar; açan uygulama yoksa false döner. */
private fun openLink(context: Context, url: String): Boolean {
    if (Util.firstLink(url) != url) return false
    return try {
        context.startActivity(
            Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        true
    } catch (e: ActivityNotFoundException) {
        false
    }
}

private fun openUri(context: Context, location: String) {
    try {
        val uri = Uri.parse(location)
        val mime = context.contentResolver.getType(uri)
        context.startActivity(
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, mime)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    } catch (e: Exception) {
        // Açan uygulama yok ya da dosya bu arada silinmiş.
        (context.applicationContext as EkosistemApp).container.showMessage(
            AppLocale.localized(context).getString(R.string.no_app_to_open),
        )
    }
}

/** Alınan dosyayı sistem paylaşım menüsüyle başka bir uygulamaya/kişiye yollar. */
private fun shareUri(context: Context, item: ReceivedItem) {
    val send = Intent(Intent.ACTION_SEND)
        .setType(item.file.mime)
        .putExtra(Intent.EXTRA_STREAM, Uri.parse(item.file.location))
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    try {
        context.startActivity(Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (e: ActivityNotFoundException) {
        (context.applicationContext as EkosistemApp).container.showMessage(
            AppLocale.localized(context).getString(R.string.no_app_to_open),
        )
    }
}
