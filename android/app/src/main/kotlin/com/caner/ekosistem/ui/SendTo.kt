package com.caner.ekosistem.ui

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.caner.ekosistem.Container
import com.caner.ekosistem.R
import com.caner.ekosistem.UploadState
import com.caner.ekosistem.core.Device
import com.caner.ekosistem.service.UploadService
import kotlinx.coroutines.delay
import java.io.File

/** Kamera ve tarayıcı ekranlarının kullandığı ortak parçalar: cihaz seçme, dosya gönderme, durum. */

/**
 * Uygulamanın kendi dosyasını bir cihaza gönderir. Başka bir gönderim sürüyorsa kullanıcıya söyler ve
 * false döner; süren gönderime dokunulmaz.
 */
fun sendFile(context: Context, device: Device, file: File, name: String, mime: String, deleteAfter: Boolean): Boolean {
    val started = UploadService.startFile(context, device, file, name, mime, deleteAfter)
    if (!started) Toast.makeText(context, context.getString(R.string.err_busy), Toast.LENGTH_LONG).show()
    return started
}

/**
 * Gönderilecek cihazı sorar. Eşleşmiş cihazlara dokununca seçilir; eşleşmemiş cihaz için eşleşme
 * penceresi açılır. Cihaz yoksa arama mesajı, Yenile ve IP ekle gösterilir. Uzun liste kaydırılır.
 */
@Composable
fun PickDeviceDialog(container: Container, onPicked: (Device) -> Unit, onDismiss: () -> Unit) {
    val devices by container.devices.collectAsStateWithLifecycle()
    var pairing by remember { mutableStateOf<Device?>(null) }
    var addingAddress by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.who)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (devices.isEmpty()) {
                    Text(stringResource(R.string.searching), style = MaterialTheme.typography.bodySmall)
                }
                devices.forEach { device ->
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        TextButton(
                            onClick = { if (device.ready) onPicked(device) else pairing = device },
                            modifier = Modifier.weight(1f),
                        ) {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                Text(device.name, maxLines = 1)
                                Text(
                                    deviceStatus(device),
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                }
                Row {
                    TextButton(onClick = container::refreshNow) {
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
                pairing = null
                onPicked(paired)
            },
            onDismiss = { pairing = null },
        )
    }
    if (addingAddress) AddAddressDialog(container) { addingAddress = false }
}

/** Tek eşleşmiş (ya da çevrimiçi tek) cihaz varsa onu, yoksa null döner (cihaz seçme penceresi açılmalı). */
fun singlePairedDevice(devices: List<Device>): Device? {
    val ready = devices.filter { it.ready }
    return ready.singleOrNull() ?: ready.singleOrNull { it.online }
}

/** Gönderimin durumunu gösterir: ilerleme + İptal, "Gönderildi", hata ya da iptal mesajı. */
@Composable
fun UploadStatus(container: Container, modifier: Modifier = Modifier, onDone: () -> Unit, onClose: () -> Unit) {
    val upload by container.upload.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val close = {
        container.clearUpload()
        onClose()
    }
    when (val state = upload) {
        UploadState.Idle -> {}
        is UploadState.Running -> Column(modifier) {
            if (state.totalSize > 0) {
                Text(
                    stringResource(R.string.sending, state.fileName),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
                LinearProgressIndicator(
                    progress = { (state.totalSent.toFloat() / state.totalSize).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    stringResource(
                        R.string.file_progress,
                        percentOf(state.totalSent, state.totalSize),
                        formatBytes(state.totalSent),
                        formatBytes(state.totalSize),
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(top = 8.dp),
                )
            } else {
                Text(stringResource(R.string.preparing), modifier = Modifier.padding(bottom = 8.dp))
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            TextButton(onClick = { UploadService.cancel(context) }) { Text(stringResource(R.string.cancel_transfer)) }
        }
        is UploadState.Done -> {
            Text(stringResource(R.string.sent), modifier = modifier, color = MaterialTheme.colorScheme.primary)
            LaunchedEffect(state) {
                delay(1500)
                container.clearUpload()
                onDone()
            }
        }
        is UploadState.Failed -> Column(modifier) {
            Text(stringResource(R.string.send_failed, state.message), color = MaterialTheme.colorScheme.error)
            TextButton(onClick = close) { Text(stringResource(R.string.close)) }
        }
        UploadState.Cancelled -> Column(modifier) {
            Text(stringResource(R.string.cancelled))
            TextButton(onClick = close) { Text(stringResource(R.string.close)) }
        }
    }
}
