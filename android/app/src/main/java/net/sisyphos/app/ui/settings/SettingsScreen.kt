package net.sisyphos.app.ui.settings

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.sisyphos.app.AppContainer
import net.sisyphos.app.R
import net.sisyphos.app.net.api.EndpointKind
import net.sisyphos.app.service.BatteryOptimization
import net.sisyphos.app.net.tls.CertificateExpiry
import net.sisyphos.app.ui.components.settings.CertificateWarning
import net.sisyphos.app.ui.components.settings.InfoCard
import net.sisyphos.app.ui.components.settings.SectionLabel
import net.sisyphos.app.ui.components.settings.StatusChip
import net.sisyphos.app.ui.components.settings.SwitchRow
import net.sisyphos.app.ui.theme.ErrorRed
import net.sisyphos.app.ui.theme.MetricStyle
import java.security.MessageDigest
import java.text.DateFormat
import java.util.Date
import java.util.Locale

/** Android 17 (API 37) local network permission; compileSdk is 36, so the name is a string. */
internal const val LOCAL_NETWORK_PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK"
internal const val LOCAL_NETWORK_MIN_SDK = 37

internal fun needsLocalNetworkPermission(sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
    sdkInt >= LOCAL_NETWORK_MIN_SDK

internal fun hexPrefix(bytes: ByteArray, chars: Int = 12): String =
    bytes.joinToString("") { "%02x".format(it) }.take(chars)

private class SettingsVmFactory(private val container: AppContainer) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        val s = container.settings
        return SettingsViewModel(
            deviceName = s.deviceName,
            publicEndpoint = s.publicEndpoint,
            lanEndpoint = s.lanEndpoint,
            lastEndpoint = s.lastEndpoint,
            connection = container.connectionState,
            keepConnected = s.keepConnected,
            alertNotifications = s.alertNotifications,
            answerNotifications = s.answerNotifications,
            setKeepConnected = s::setKeepConnected,
            setAlertNotifications = s::setAlertNotifications,
            setAnswerNotifications = s::setAnswerNotifications,
            unpair = container::unpair,
            loadDevice = {
                withContext(Dispatchers.IO) {
                    val ca = container.chainStore.ca()
                    val device = container.chainStore.device()
                    if (ca == null || device == null) {
                        null
                    } else {
                        DeviceInfo(
                            caHashPrefix = hexPrefix(MessageDigest.getInstance("SHA-256").digest(ca.encoded)),
                            pairedAtMillis = device.notBefore.time,
                            validUntilMillis = device.notAfter.time,
                        )
                    }
                }
            },
        ) as T
    }
}

/** The "Ayarlar" tab (mockup 6). */
@Composable
fun SettingsTab(container: AppContainer, onOpenTools: () -> Unit) {
    val vm: SettingsViewModel = viewModel(factory = remember(container) { SettingsVmFactory(container) })
    val ui by vm.state.collectAsState()
    val context = LocalContext.current

    var batteryExempt by remember { mutableStateOf(BatteryOptimization.isExempt(context)) }
    var localNetworkGranted by remember { mutableStateOf(isLocalNetworkGranted(context)) }
    // The system dialogs return to us; re-read the state every time the screen resumes.
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                batteryExempt = BatteryOptimization.isExempt(context)
                localNetworkGranted = isLocalNetworkGranted(context)
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    val localNetworkLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        localNetworkGranted = it
    }
    val version = remember {
        runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull() ?: "0"
    }

    val expiry by container.certificateExpiry.collectAsState()
    SettingsContent(
        ui = ui,
        expiry = expiry,
        batteryExempt = batteryExempt,
        localNetworkApplicable = needsLocalNetworkPermission(),
        localNetworkGranted = localNetworkGranted,
        appVersion = version,
        onKeepConnected = vm::onKeepConnected,
        onAlerts = vm::onAlertNotifications,
        onAnswers = vm::onAnswerNotifications,
        onBatteryExempt = { context.startActivity(BatteryOptimization.requestIntent(context)) },
        onLocalNetwork = { localNetworkLauncher.launch(LOCAL_NETWORK_PERMISSION) },
        onTools = onOpenTools,
        onUnpair = vm::requestUnpair,
        onConfirmUnpair = vm::confirmUnpair,
        onDismissUnpair = vm::dismissUnpair,
    )
}

private fun isLocalNetworkGranted(context: Context): Boolean =
    !needsLocalNetworkPermission() ||
        ContextCompat.checkSelfPermission(context, LOCAL_NETWORK_PERMISSION) == PackageManager.PERMISSION_GRANTED

@Composable
internal fun SettingsContent(
    ui: SettingsUiState,
    expiry: CertificateExpiry,
    batteryExempt: Boolean,
    localNetworkApplicable: Boolean,
    localNetworkGranted: Boolean,
    appVersion: String,
    onKeepConnected: (Boolean) -> Unit,
    onAlerts: (Boolean) -> Unit,
    onAnswers: (Boolean) -> Unit,
    onBatteryExempt: () -> Unit,
    onLocalNetwork: () -> Unit,
    onTools: () -> Unit,
    onUnpair: () -> Unit,
    onConfirmUnpair: () -> Unit,
    onDismissUnpair: () -> Unit,
) {
    Column(
        Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(stringResource(R.string.settings_title), style = MaterialTheme.typography.headlineMedium)
        if (expiry.expiresSoon) CertificateWarning(expiry)

        SectionLabel(stringResource(R.string.settings_device))
        DeviceCard(ui, appVersion)

        SectionLabel(stringResource(R.string.settings_endpoints))
        InfoCard {
            ui.endpoints.forEach { EndpointLine(it) }
        }

        SectionLabel(stringResource(R.string.tools_title))
        InfoCard {
            ActionRow(
                title = stringResource(R.string.tools_title),
                description = stringResource(R.string.tools_settings_summary),
                actionLabel = stringResource(R.string.tools_open),
                onAction = onTools,
            )
        }

        SectionLabel(stringResource(R.string.settings_background))
        InfoCard {
            SwitchRow(
                stringResource(R.string.settings_keep_connected),
                stringResource(R.string.settings_keep_connected_desc),
                ui.keepConnected,
                onKeepConnected,
            )
        }
        InfoCard {
            ActionRow(
                title = stringResource(R.string.settings_battery),
                description = stringResource(
                    if (batteryExempt) R.string.settings_battery_exempt else R.string.settings_battery_not_exempt,
                ),
                actionLabel = if (batteryExempt) null else stringResource(R.string.settings_battery_action),
                onAction = onBatteryExempt,
            )
        }
        if (localNetworkApplicable) {
            InfoCard {
                ActionRow(
                    title = stringResource(R.string.settings_local_network),
                    description = stringResource(
                        if (localNetworkGranted) R.string.settings_local_network_granted
                        else R.string.settings_local_network_desc,
                    ),
                    actionLabel = if (localNetworkGranted) {
                        null
                    } else {
                        stringResource(R.string.settings_local_network_action)
                    },
                    onAction = onLocalNetwork,
                )
            }
        }

        SectionLabel(stringResource(R.string.settings_notifications))
        InfoCard {
            SwitchRow(
                stringResource(R.string.settings_notify_alerts),
                stringResource(R.string.settings_notify_alerts_desc),
                ui.alertNotifications,
                onAlerts,
            )
            SwitchRow(
                stringResource(R.string.settings_notify_answers),
                stringResource(R.string.settings_notify_answers_desc),
                ui.answerNotifications,
                onAnswers,
            )
        }

        SectionLabel(stringResource(R.string.settings_danger))
        InfoCard(borderColor = ErrorRed.copy(alpha = 0.5f)) {
            OutlinedButton(
                onUnpair,
                Modifier.fillMaxWidth(),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = ErrorRed),
            ) { Text(stringResource(R.string.settings_unpair)) }
        }
    }
    if (ui.confirmUnpair) {
        AlertDialog(
            onDismissRequest = onDismissUnpair,
            title = { Text(stringResource(R.string.settings_unpair_title)) },
            text = { Text(stringResource(R.string.settings_unpair_body)) },
            confirmButton = {
                Button(onConfirmUnpair, colors = ButtonDefaults.buttonColors(containerColor = ErrorRed)) {
                    Text(stringResource(R.string.settings_unpair_confirm))
                }
            },
            dismissButton = { TextButton(onDismissUnpair) { Text(stringResource(R.string.models_cancel)) } },
        )
    }
}

@Composable
private fun DeviceCard(ui: SettingsUiState, appVersion: String) {
    val date = DateFormat.getDateInstance(DateFormat.LONG, Locale("tr"))
    InfoCard {
        Text(
            ui.deviceName ?: stringResource(R.string.settings_device_name_unknown),
            style = MaterialTheme.typography.titleLarge,
        )
        ui.device?.let { device ->
            Text(
                stringResource(R.string.settings_device_paired, date.format(Date(device.pairedAtMillis))) +
                    " · " + stringResource(R.string.settings_device_version, appVersion),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            KeyValue(stringResource(R.string.settings_device_ca), device.caHashPrefix)
            KeyValue(stringResource(R.string.settings_device_cert), date.format(Date(device.validUntilMillis)))
        } ?: KeyValue(stringResource(R.string.settings_app_version), appVersion)
    }
}

@Composable
private fun KeyValue(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MetricStyle)
    }
}

@Composable
private fun EndpointLine(row: EndpointRow) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(
                stringResource(
                    if (row.kind == EndpointKind.LAN) {
                        R.string.settings_endpoint_lan
                    } else {
                        R.string.settings_endpoint_public
                    },
                ),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                row.address ?: stringResource(R.string.settings_endpoint_unset),
                style = MetricStyle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        StatusChip(
            stringResource(if (row.active) R.string.settings_endpoint_active else R.string.settings_endpoint_standby),
            if (row.active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            filled = row.active,
        )
    }
}

@Composable
private fun ActionRow(title: String, description: String, actionLabel: String?, onAction: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(
                description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (actionLabel != null) OutlinedButton(onAction) { Text(actionLabel) }
    }
}
