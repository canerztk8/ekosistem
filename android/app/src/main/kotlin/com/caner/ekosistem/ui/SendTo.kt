package com.caner.ekosistem.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.caner.ekosistem.Container
import com.caner.ekosistem.EkosistemApp
import com.caner.ekosistem.R
import com.caner.ekosistem.UploadState
import com.caner.ekosistem.core.Device
import com.caner.ekosistem.service.UploadService
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

/** Kamera ve tarayıcı ekranlarının kullandığı ortak parçalar: cihaz seçme, dosya gönderme, durum. */

/** Uygulamanın kendi dosyasını bir cihaza gönderir; önceki gönderim durumunu sıfırlar. */
fun sendFile(context: android.content.Context, device: Device, file: File, name: String, mime: String, deleteAfter: Boolean) {
    (context.applicationContext as EkosistemApp).container.setUpload(UploadState.Idle)
    UploadService.startFile(context, device, file, name, mime, deleteAfter)
}

/**
 * Gönderilecek cihazı sorar. Eşleşmiş cihazlara dokununca seçilir; eşleşmemiş cihaz için eşleşme
 * penceresi açılır. Cihaz yoksa arama mesajı, Yenile ve IP ekle gösterilir.
 */
@Composable
fun PickDeviceDialog(container: Container, onPicked: (Device) -> Unit, onDismiss: () -> Unit) {
    val devices by container.devices.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var pairing by remember { mutableStateOf<Device?>(null) }
    var addingAddress by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.who)) },
        text = {
            Column {
                if (devices.isEmpty()) {
                    Text(stringResource(R.string.searching), style = MaterialTheme.typography.bodySmall)
                }
                devices.forEach { device ->
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        TextButton(
                            onClick = { if (device.paired) onPicked(device) else pairing = device },
                            modifier = Modifier.weight(1f),
                        ) {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                Text(device.name, maxLines = 1)
                                Text(
                                    platformLabel(device.platform) + " · " +
                                        stringResource(if (device.paired) R.string.paired_badge else R.string.will_pair),
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                }
                Row {
                    TextButton(onClick = { scope.launch { probeStaticAddresses(container) } }) {
                        Text(stringResource(R.string.refresh))
                    }
                    TextButton(onClick = { addingAddress = true }) { Text(stringResource(R.string.add_ip)) }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
    pairing?.let { device ->
        PairDialog(
            container,
            device,
            onPaired = { paired ->
                container.upsertDevice(paired)
                pairing = null
                onPicked(paired)
            },
            onDismiss = { pairing = null },
        )
    }
    if (addingAddress) AddAddressDialog(container) { addingAddress = false }
}

/** Tek eşleşmiş cihaz varsa onu, yoksa null döner (cihaz seçme penceresi açılmalı). */
fun singlePairedDevice(devices: List<Device>): Device? =
    devices.filter { it.paired }.singleOrNull()

/** Gönderimin durumunu gösterir: ilerleme + İptal, "Gönderildi", hata ya da iptal mesajı. */
@Composable
fun UploadStatus(container: Container, modifier: Modifier = Modifier, onDone: () -> Unit, onClose: () -> Unit) {
    val upload by container.upload.collectAsStateWithLifecycle()
    val context = LocalContext.current
    when (val state = upload) {
        UploadState.Idle -> {}
        is UploadState.Running -> Column(modifier) {
            val percent = if (state.totalSize > 0) (state.totalSent * 100 / state.totalSize).toInt() else 0
            LinearProgressIndicator(
                progress = { if (state.totalSize > 0) state.totalSent.toFloat() / state.totalSize else 0f },
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                stringResource(R.string.file_progress, percent, formatBytes(state.totalSent), formatBytes(state.totalSize)),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(top = 8.dp),
            )
            TextButton(onClick = { UploadService.cancel(context) }) { Text(stringResource(R.string.cancel_transfer)) }
        }
        is UploadState.Done -> {
            Text(stringResource(R.string.sent), modifier = modifier, color = MaterialTheme.colorScheme.primary)
            LaunchedEffect(state) {
                delay(1500)
                onDone()
            }
        }
        is UploadState.Failed -> Column(modifier) {
            Text(stringResource(R.string.send_failed, state.message), color = MaterialTheme.colorScheme.error)
            TextButton(onClick = onClose) { Text(stringResource(R.string.close)) }
        }
        UploadState.Cancelled -> Column(modifier) {
            Text(stringResource(R.string.cancelled), modifier = modifier)
            TextButton(onClick = onClose) { Text(stringResource(R.string.close)) }
        }
    }
}
