package com.caner.ekosistem.ui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.caner.ekosistem.R

/** Xiaomi (MIUI/HyperOS) arka plan servislerini varsayılan olarak durdurur; kurulum adımları bu yüzden gerekir. */
fun isXiaomi(): Boolean =
    Build.MANUFACTURER.equals("xiaomi", ignoreCase = true) ||
        Build.BRAND.equals("redmi", ignoreCase = true) ||
        Build.BRAND.equals("poco", ignoreCase = true)

/** Android pil optimizasyonu uygulamayı boşta kısıtlıyor mu? Muaf değilse Doze'da ağ erişimi kesilebilir. */
fun isIgnoringBatteryOptimizations(context: Context): Boolean =
    (context.getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(context.packageName)

/** Kurulum rehberi gerekli mi: Xiaomi'de üç telefon ayarı, her cihazda pil muafiyeti. */
fun needsBackgroundSetup(context: Context): Boolean = isXiaomi() || !isIgnoringBatteryOptimizations(context)

/** Xiaomi'nin özel ekranları açılamazsa uygulamanın ayarlar sayfası açılır; aynı ayarlara oradan da ulaşılır. */
private fun openAppDetails(context: Context) {
    runCatching {
        context.startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)),
        )
    }
}

/** Güvenlik uygulamasının otomatik başlatma listesi. */
fun openXiaomiAutostart(context: Context) {
    try {
        context.startActivity(
            Intent().setComponent(
                ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
            ),
        )
    } catch (e: Exception) {
        openAppDetails(context)
    }
}

/** Pil koruyucunun uygulamaya özel ayarı ("Kısıtlama yok" seçeneği burada seçilir). */
fun openXiaomiBattery(context: Context) {
    try {
        val label = context.applicationInfo.loadLabel(context.packageManager).toString()
        context.startActivity(
            Intent()
                .setComponent(ComponentName("com.miui.powerkeeper", "com.miui.powerkeeper.ui.HiddenAppsConfigActivity"))
                .putExtra("package_name", context.packageName)
                .putExtra("package_label", label),
        )
    } catch (e: Exception) {
        openAppDetails(context)
    }
}

/** Android'in pil optimizasyonundan muafiyet isteyen sistem penceresi (tek dokunuş). */
fun requestIgnoreBatteryOptimizations(context: Context) {
    try {
        context.startActivity(
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}")),
        )
    } catch (e: Exception) {
        runCatching { context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
    }
}

/** "Arka planda al" açılırken gösterilen tek seferlik kurulum rehberi. */
@Composable
fun BackgroundSetupDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    var batteryIgnored by remember { mutableStateOf(isIgnoringBatteryOptimizations(context)) }
    // Sistem penceresinden dönülünce pil muafiyetinin durumu yeniden okunur.
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) batteryIgnored = isIgnoringBatteryOptimizations(context)
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.bg_setup_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(stringResource(R.string.bg_setup_intro), style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(12.dp))
                if (isXiaomi()) {
                    SetupStep(R.string.bg_step_autostart, R.string.bg_step_autostart_why) {
                        TextButton(onClick = { openXiaomiAutostart(context) }) { Text(stringResource(R.string.open_settings)) }
                    }
                    SetupStep(R.string.bg_step_battery, R.string.bg_step_battery_why) {
                        TextButton(onClick = { openXiaomiBattery(context) }) { Text(stringResource(R.string.open_settings)) }
                    }
                    // Kilit yalnızca son uygulamalar listesinde elle yapılır; açılacak bir ayar ekranı yoktur.
                    SetupStep(R.string.bg_step_lock, R.string.bg_step_lock_why, null)
                }
                SetupStep(R.string.bg_step_ignore_opt, R.string.bg_step_ignore_opt_why) {
                    if (batteryIgnored) {
                        Text(stringResource(R.string.bg_step_done), color = MaterialTheme.colorScheme.primary)
                    } else {
                        TextButton(onClick = { requestIgnoreBatteryOptimizations(context) }) {
                            Text(stringResource(R.string.bg_step_allow))
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.ok)) } },
    )
}

@Composable
private fun SetupStep(title: Int, why: Int, action: (@Composable () -> Unit)?) {
    Column(Modifier.fillMaxWidth()) {
        Text(stringResource(title), style = MaterialTheme.typography.titleSmall)
        Text(stringResource(why), style = MaterialTheme.typography.bodySmall)
        action?.invoke()
    }
    Spacer(Modifier.height(12.dp))
}
