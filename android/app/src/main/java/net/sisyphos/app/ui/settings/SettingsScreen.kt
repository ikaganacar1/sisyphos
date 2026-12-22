package net.sisyphos.app.ui.settings

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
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
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import java.security.MessageDigest
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.sisyphos.app.AppContainer
import net.sisyphos.app.R
import net.sisyphos.app.net.api.EndpointKind
import net.sisyphos.app.net.tls.CertificateExpiry
import net.sisyphos.app.service.BatteryOptimization
import net.sisyphos.app.ui.components.ActionRow
import net.sisyphos.app.ui.components.ButtonKind
import net.sisyphos.app.ui.components.Choices
import net.sisyphos.app.ui.components.Group
import net.sisyphos.app.ui.components.GroupTitle
import net.sisyphos.app.ui.components.LabelRow
import net.sisyphos.app.ui.components.PageBar
import net.sisyphos.app.ui.components.PageTitle
import net.sisyphos.app.ui.components.StoneButton
import net.sisyphos.app.ui.components.pastTitle
import net.sisyphos.app.ui.components.settings.CertificateWarning
import net.sisyphos.app.ui.components.settings.SwitchRow
import net.sisyphos.app.ui.theme.MetricStyle
import net.sisyphos.app.ui.theme.Mono
import net.sisyphos.app.ui.theme.ThemeChoice
import net.sisyphos.app.ui.theme.stone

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
    val theme by container.settings.theme.collectAsState(null)
    val speech by container.voice.available.collectAsState()
    val voice by container.settings.voice.collectAsState(null)
    val readSpoken by container.settings.readSpokenAnswers.collectAsState(true)
    val scope = rememberCoroutineScope()
    SettingsContent(
        ui = ui,
        expiry = expiry,
        batteryExempt = batteryExempt,
        localNetworkApplicable = needsLocalNetworkPermission(),
        localNetworkGranted = localNetworkGranted,
        appVersion = version,
        theme = ThemeChoice.parse(theme),
        onTheme = { scope.launch { container.settings.setTheme(it.key) } },
        voice = voice.takeIf { speech },
        onVoice = { scope.launch { container.settings.setVoice(it) } },
        readSpoken = readSpoken,
        onReadSpoken = { scope.launch { container.settings.setReadSpokenAnswers(it) } },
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
    theme: ThemeChoice,
    onTheme: (ThemeChoice) -> Unit,
    /** Null while the server has no voice. */
    voice: String?,
    onVoice: (String) -> Unit,
    readSpoken: Boolean,
    onReadSpoken: (Boolean) -> Unit,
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
    val scroll = rememberScrollState()
    val date = remember { DateFormat.getDateInstance(DateFormat.LONG, Locale("tr")) }
    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        Column(
            Modifier.fillMaxSize().verticalScroll(scroll).statusBarsPadding().padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            PageTitle(stringResource(R.string.settings_title), Modifier.offset(x = (-16).dp))
            if (expiry.expiresSoon) CertificateWarning(expiry)

            Column {
                GroupTitle(stringResource(R.string.settings_theme))
                Choices(
                    listOf(
                        ThemeChoice.SYSTEM to stringResource(R.string.settings_theme_system),
                        ThemeChoice.LIGHT to stringResource(R.string.settings_theme_light),
                        ThemeChoice.DARK to stringResource(R.string.settings_theme_dark),
                    ),
                    theme, onTheme,
                )
            }

            if (voice != null) Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Column {
                    GroupTitle(stringResource(R.string.settings_voice))
                    Choices(
                        listOf(
                            "ahenk" to stringResource(R.string.settings_voice_ahenk),
                            "antalia" to stringResource(R.string.settings_voice_antalia),
                        ),
                        voice, onVoice,
                    )
                }
                Group {
                    row {
                        SwitchRow(
                            stringResource(R.string.settings_read_spoken), stringResource(R.string.settings_read_spoken_desc),
                            readSpoken, onReadSpoken,
                        )
                    }
                }
            }

            Group(title = stringResource(R.string.settings_link)) {
                row {
                    SwitchRow(
                        stringResource(R.string.settings_keep_connected), stringResource(R.string.settings_keep_connected_desc),
                        ui.keepConnected, onKeepConnected,
                    )
                }
                row {
                    ActionRow(
                        stringResource(R.string.settings_battery),
                        stringResource(if (batteryExempt) R.string.settings_battery_exempt else R.string.settings_battery_not_exempt),
                        if (batteryExempt) null else stringResource(R.string.settings_battery_action), onBatteryExempt,
                    )
                }
                if (localNetworkApplicable) row {
                    ActionRow(
                        stringResource(R.string.settings_local_network),
                        stringResource(if (localNetworkGranted) R.string.settings_local_network_granted else R.string.settings_local_network_desc),
                        if (localNetworkGranted) null else stringResource(R.string.settings_local_network_action), onLocalNetwork,
                    )
                }
                ui.endpoints.forEach { endpoint -> row { EndpointLine(endpoint) } }
            }

            Group(title = stringResource(R.string.settings_notifications)) {
                row {
                    SwitchRow(
                        stringResource(R.string.settings_notify_answers), stringResource(R.string.settings_notify_answers_desc),
                        ui.answerNotifications, onAnswers,
                    )
                }
                row {
                    SwitchRow(
                        stringResource(R.string.settings_notify_alerts), stringResource(R.string.settings_notify_alerts_desc),
                        ui.alertNotifications, onAlerts,
                    )
                }
            }

            Group(title = stringResource(R.string.settings_device)) {
                row {
                    LabelRow(stringResource(R.string.tools_title), Modifier.clickable(onClick = onTools), stringResource(R.string.tools_settings_summary)) {
                        Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, tint = MaterialTheme.stone.muted)
                    }
                }
                row {
                    LabelRow(
                        ui.deviceName ?: stringResource(R.string.settings_device_name_unknown),
                        detail = ui.device?.let { stringResource(R.string.settings_device_paired, date.format(Date(it.pairedAtMillis))) },
                    )
                }
                ui.device?.let { device ->
                    row { Value(stringResource(R.string.settings_device_cert), date.format(Date(device.validUntilMillis))) }
                    row { Value(stringResource(R.string.settings_device_ca), device.caHashPrefix, mono = true) }
                }
                row { Value(stringResource(R.string.settings_app_version), appVersion) }
            }

            StoneButton(stringResource(R.string.settings_unpair), onUnpair, Modifier.fillMaxWidth(), ButtonKind.DANGER)
        }
        PageBar(scroll.pastTitle(), stringResource(R.string.settings_title))
    }
    if (ui.confirmUnpair) {
        AlertDialog(
            onDismissRequest = onDismissUnpair,
            title = { Text(stringResource(R.string.settings_unpair_title)) },
            text = { Text(stringResource(R.string.settings_unpair_body)) },
            confirmButton = {
                TextButton(onConfirmUnpair) { Text(stringResource(R.string.settings_unpair_confirm), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onDismissUnpair) { Text(stringResource(R.string.models_cancel)) } },
        )
    }
}

@Composable
private fun Value(label: String, value: String, mono: Boolean = false) {
    LabelRow(label) {
        Text(value, style = if (mono) MetricStyle.copy(fontFamily = Mono) else MetricStyle, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun EndpointLine(row: EndpointRow) {
    LabelRow(
        stringResource(if (row.kind == EndpointKind.LAN) R.string.settings_endpoint_lan else R.string.settings_endpoint_public),
        detail = row.address ?: stringResource(R.string.settings_endpoint_unset),
    ) {
        Text(
            stringResource(if (row.active) R.string.settings_endpoint_active else R.string.settings_endpoint_standby),
            style = MaterialTheme.typography.labelMedium,
            color = if (row.active) MaterialTheme.colorScheme.primary else MaterialTheme.stone.muted,
        )
    }
}

@Composable
private fun ActionRow(title: String, description: String, actionLabel: String?, onAction: () -> Unit) {
    if (actionLabel == null) LabelRow(title, detail = description)
    else ActionRow(title, detail = description) { StoneButton(actionLabel, onAction, kind = ButtonKind.QUIET) }
}
