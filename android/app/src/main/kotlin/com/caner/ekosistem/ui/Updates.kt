package com.caner.ekosistem.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.caner.ekosistem.AppLocale
import com.caner.ekosistem.EkosistemApp
import com.caner.ekosistem.R
import com.caner.ekosistem.core.Updates
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Güncelleme akışının durumu; [UpdateDialog] bunu ekrana basar. */
sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data class Available(val release: Updates.Release) : UpdateState
    data class Downloading(val done: Long, val total: Long?) : UpdateState
    data class Failed(val message: String) : UpdateState
}

/** GitHub'a giden istekler için sistem sertifikalarına güvenen normal istemci (LAN istemcisi değil). */
object GitHubHttp {
    val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()
    }
}

/** Uygulamanın kendi sürüm numarası (`versionName`). */
fun currentVersion(context: Context): String = try {
    context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: ""
} catch (e: Exception) {
    ""
}

/** En son sürümü sorar; kullanılandan yeniyse onu, değilse null döner. Ağ hatasında exception fırlatır. */
suspend fun fetchNewerRelease(context: Context): Updates.Release? = withContext(Dispatchers.IO) {
    val latest = Updates.latest(GitHubHttp.client) ?: return@withContext null
    latest.takeIf { Updates.isNewer(it.version, currentVersion(context)) }
}

private fun apkFile(context: Context, release: Updates.Release): File =
    File(File(context.cacheDir, "updates"), "ekosistem-${release.version}.apk")

private fun canInstall(context: Context): Boolean = context.packageManager.canRequestPackageInstalls()

/** Sistem yükleyicisini APK ile açar. Kurulum onayı Android tarafından sorulur. */
private fun installApk(context: Context, file: File) {
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", file)
    context.startActivity(
        Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK),
    )
}

/** Android 8+: "bilinmeyen kaynaklardan kurma" izninin açıldığı ayar sayfasını açar. */
private fun askInstallPermission(context: Context) {
    try {
        context.startActivity(
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    } catch (e: ActivityNotFoundException) {
        // Bu cihazda ayar sayfası yok; kullanıcı elle kurmak için sürüm sayfasını kullanabilir.
    }
}

/**
 * Yeni sürümü indirip kurmayı yöneten pencere: sürüm notları, indirme ilerlemesi ve
 * gerektiğinde "bilinmeyen kaynaklar" izni.
 */
@Composable
fun UpdateDialog(state: UpdateState, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var downloading by remember { mutableStateOf<UpdateState.Downloading?>(null) }
    var askedPermission by remember { mutableStateOf(false) }

    val active = downloading ?: state
    when (active) {
        is UpdateState.Downloading -> {
            val total = active.total
            val done = active.done
            AlertDialog(
                onDismissRequest = {},
                title = { Text(stringResource(R.string.update_downloading)) },
                text = {
                    Column {
                        if (total != null && total > 0) {
                            LinearProgressIndicator(
                                progress = { (done.toFloat() / total).coerceIn(0f, 1f) },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                        Spacer(Modifier.height(8.dp))
                        Text(
                            stringResource(
                                R.string.file_progress,
                                if (total != null && total > 0) (done * 100 / total).toInt() else 0,
                                formatBytes(done),
                                total?.let { formatBytes(it) } ?: "…",
                            ),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                },
                confirmButton = {},
            )
        }

        is UpdateState.Checking -> AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(stringResource(R.string.update_check)) },
            text = { Text(stringResource(R.string.update_checking)) },
            confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
        )

        is UpdateState.Available -> {
            val release = active.release
            AlertDialog(
                onDismissRequest = onDismiss,
                title = { Text(stringResource(R.string.update_available, release.version)) },
                text = {
                    Column {
                        if (release.notes.isNotBlank()) {
                            Text(stringResource(R.string.update_notes_title), style = MaterialTheme.typography.titleSmall)
                            Spacer(Modifier.height(4.dp))
                            Text(release.notes, style = MaterialTheme.typography.bodySmall)
                            Spacer(Modifier.height(8.dp))
                        }
                        if (askedPermission) {
                            Text(stringResource(R.string.update_allow_unknown), color = MaterialTheme.colorScheme.error)
                        }
                    }
                },
                confirmButton = {
                    TextButton(
                        enabled = release.apkUrl != null,
                        onClick = {
                            val url = release.apkUrl ?: return@TextButton
                            scope.launch {
                                val file = apkFile(context, release)
                                try {
                                    // İndirme sırasında pencere kapatılamaz; ilerleme IO iş parçacığından güncellenir.
                                    if (!file.exists()) {
                                        downloading = UpdateState.Downloading(0, null)
                                        withContext(Dispatchers.IO) {
                                            Updates.download(GitHubHttp.client, url, file, release.apkSha256) { d, t ->
                                                downloading = UpdateState.Downloading(d, t)
                                            }
                                        }
                                    }
                                    downloading = null
                                    if (canInstall(context)) {
                                        onDismiss()
                                        installApk(context, file)
                                    } else {
                                        askedPermission = true
                                        askInstallPermission(context)
                                    }
                                } catch (e: Exception) {
                                    file.delete()
                                    downloading = null
                                    onDismiss()
                                    (context.applicationContext as EkosistemApp).container.showMessage(
                                        AppLocale.localized(context).getString(
                                            if (e.message == "checksum mismatch") {
                                                R.string.update_failed_checksum
                                            } else {
                                                R.string.update_failed_network
                                            },
                                        ),
                                    )
                                }
                            }
                        },
                    ) { Text(stringResource(R.string.update_install)) }
                },
                dismissButton = {
                    TextButton(onClick = onDismiss) { Text(stringResource(R.string.update_later)) }
                },
            )
        }

        is UpdateState.Failed -> AlertDialog(
            onDismissRequest = onDismiss,
            text = { Text(active.message) },
            confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.ok)) } },
        )

        UpdateState.Idle -> Unit
    }
}
