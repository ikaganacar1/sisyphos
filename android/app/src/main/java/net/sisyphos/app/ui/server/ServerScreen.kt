package net.sisyphos.app.ui.server

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.launch
import net.sisyphos.app.AppContainer
import net.sisyphos.app.R
import net.sisyphos.app.SharedContent
import net.sisyphos.app.data.ActiveAlert
import net.sisyphos.app.debug.DebugSeed
import net.sisyphos.app.net.api.AlertLevel
import net.sisyphos.app.net.api.FindingDto
import net.sisyphos.app.net.api.FindingLevel
import net.sisyphos.app.net.api.GpuDto
import net.sisyphos.app.net.api.MonitorSnapshot
import net.sisyphos.app.net.events.ConnectionState
import net.sisyphos.app.net.tls.CertificateExpiry
import net.sisyphos.app.ui.components.ButtonKind
import net.sisyphos.app.ui.components.ConnectionLine
import net.sisyphos.app.ui.components.Group
import net.sisyphos.app.ui.components.LabelRow
import net.sisyphos.app.ui.components.PageBar
import net.sisyphos.app.ui.components.PageTitle
import net.sisyphos.app.ui.components.RollingNumber
import net.sisyphos.app.ui.components.StatusDot
import net.sisyphos.app.ui.components.StoneButton
import net.sisyphos.app.ui.components.pastTitle
import net.sisyphos.app.ui.components.rememberNow
import net.sisyphos.app.ui.components.settings.CertificateWarning
import net.sisyphos.app.ui.conversations.TimeLabels
import net.sisyphos.app.ui.stone.ClimbingStone
import net.sisyphos.app.ui.stone.LoadRidge
import net.sisyphos.app.ui.stone.RIDGE_SAMPLES
import net.sisyphos.app.ui.theme.MetricStyle
import net.sisyphos.app.ui.theme.Motion
import net.sisyphos.app.ui.theme.stone

private class ServerVmFactory(private val container: AppContainer) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T = ServerViewModel(
        fetch = { DebugSeed.monitor() ?: container.monitor.refresh() },
        alerts = container.alertsState.alerts,
        connection = container.connectionState,
        fetchHealth = { DebugSeed.health() ?: container.monitor.health() },
        sendRepair = { DebugSeed.repair(it) ?: container.monitor.repair(it) },
    ) as T
}

/** The "Sunucu" tab (mockup 5). Polls `GET /monitor/snapshot` every 5 s while the screen is visible. */
@Composable
fun ServerTab(container: AppContainer) {
    val vm: ServerViewModel = viewModel(factory = remember(container) { ServerVmFactory(container) })
    val ui by vm.state.collectAsState()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(vm, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { vm.poll() }
    }
    val now by rememberNow(everyMs = 1_000)
    val expiry by container.certificateExpiry.collectAsState()
    // Measured when the screen is opened (or as soon as there is a connection) and with the button, never in between.
    var opened by remember { mutableStateOf(false) }
    val connected = ui.connection is ConnectionState.Connected
    LaunchedEffect(vm, connected) {
        if (connected && !opened) {
            opened = true
            vm.measure()
        }
    }
    val scope = rememberCoroutineScope()
    ServerContent(ui, now, expiry, onMeasure = { scope.launch { vm.measure() } }, onAsk = { container.shares.offer(SharedContent.ServerQuestion(it)) }, onRepair = vm::repair)
}

@Composable
internal fun ServerContent(
    ui: ServerUiState,
    nowMs: Long,
    expiry: CertificateExpiry,
    onMeasure: () -> Unit = {},
    onAsk: (String) -> Unit = {},
    onRepair: (FindingDto) -> Unit = {},
) {
    // Without the router no model can answer; the report itself does not need one.
    val ask = onAsk.takeIf { ui.snapshot?.routerOnline != false }
    val list = rememberLazyListState()
    val age = sampleAgeSeconds(ui.snapshot?.sampledAt, nowMs)
    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        LazyColumn(
            Modifier.fillMaxSize(), list, contentPadding = PaddingValues(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            item(key = "title") {
                PageTitle(stringResource(R.string.server_title), Modifier.statusBarsPadding().padding(top = 20.dp), line = {
                    // While all is well the line says how fresh the numbers are; otherwise what is wrong with the connection.
                    if (ui.connection is ConnectionState.Connected) {
                        Text(
                            if (age != null) stringResource(R.string.server_measured, age) else stringResource(R.string.server_measured_never),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.stone.muted,
                        )
                    } else {
                        ConnectionLine(ui.connection)
                    }
                })
            }
            val inset = Modifier.padding(horizontal = 16.dp)
            if (expiry.expiresSoon) item(key = "certificate") { Column(inset) { CertificateWarning(expiry) } }
            if (ui.unreachable) {
                item(key = "unreachable") {
                    Notice(MaterialTheme.colorScheme.errorContainer, inset.animateItem()) {
                        Text(stringResource(R.string.server_unreachable), color = MaterialTheme.colorScheme.onErrorContainer)
                    }
                }
            }
            items(ui.alerts, key = { "alert-" + it.id }) { AlertNotice(it, ask, inset.animateItem()) }
            ui.snapshot?.let { snapshot ->
                if (snapshot.gpus.isNotEmpty()) item(key = "load") { Load(snapshot.gpus, ui) }
            }
            if (ui.health.offered) item(key = "health") { Health(ui.health, onMeasure, ask, onRepair.takeIf { ui.connection is ConnectionState.Connected }, inset) }
            ui.snapshot?.let { snapshot ->
                val memory = snapshot.gpus.filter { it.memUsedMib != null && (it.memTotalMib ?: 0.0) > 0 }
                if (memory.isNotEmpty()) {
                    item(key = "memory") {
                        Group(inset, stringResource(R.string.server_memory)) { memory.forEach { gpu -> row { MemoryRow(gpu) } } }
                    }
                }
                item(key = "facts") { Facts(snapshot, ui.alerts.isEmpty(), inset) }
            }
        }
        PageBar(list.pastTitle(), stringResource(R.string.server_title))
    }
}

/** What the page is about: how hard the cards work now, and the last minutes as a mountain. */
@Composable
private fun Load(gpus: List<GpuDto>, ui: ServerUiState) {
    Column {
        Row(Modifier.padding(horizontal = 20.dp), Arrangement.spacedBy(24.dp)) {
            gpus.take(2).forEachIndexed { index, gpu ->
                val hot = (gpu.tempC ?: 0.0) >= HOT
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        // The same colour as this card's mountain.
                        Spacer(Modifier.size(14.dp, 3.dp).background(if (index == 0) MaterialTheme.colorScheme.primary else MaterialTheme.stone.stone, MaterialTheme.shapes.small))
                        Text(stringResource(R.string.server_card, gpu.index), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.stone.muted)
                    }
                    gpu.utilPct?.let {
                        RollingNumber(it.roundToInt(), MaterialTheme.typography.displaySmall.copy(fontFeatureSettings = "tnum"), MaterialTheme.colorScheme.onBackground, prefix = "%")
                    }
                    val power = gpu.powerW?.roundToInt()
                    gpu.tempC?.let { temp ->
                        val degrees = stringResource(R.string.server_temp, temp.roundToInt())
                        Text(
                            if (power != null) stringResource(R.string.server_card_line, degrees, power) else degrees, style = MetricStyle,
                            color = if (hot) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        val texts = LocalResources.current
        val parts = gpus.take(2).mapNotNull { gpu -> gpu.utilPct?.let { stringResource(R.string.server_load_part, gpu.index, it.roundToInt()) } }
        LoadRidge(
            front = ui.load[gpus[0].index].orEmpty(), back = gpus.getOrNull(1)?.let { ui.load[it.index] }.orEmpty(), serial = ui.samples,
            description = stringResource(R.string.server_load_desc, parts.joinToString(" ")),
            modifier = Modifier.fillMaxWidth().height(176.dp),
            reading = { ago, front, back ->
                val seconds = (ago * ui.sampleSeconds).roundToInt()
                val time = when {
                    ago == 0 -> texts.getString(R.string.server_now)
                    seconds < 60 -> texts.getString(R.string.server_ago_s, seconds)
                    else -> texts.getString(R.string.server_ago_m, seconds / 60, seconds % 60)
                }
                listOfNotNull(front, back).joinToString("  ", "$time  ") { "%" + (it * 100).roundToInt() }
            },
        )
        // The left edge is a fixed time ago, also while only the last part of it has been measured.
        if (ui.load.values.any { it.size > 1 }) Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 6.dp)) {
            Text(stringResource(R.string.server_span, ridgeMinutes(ui.sampleSeconds)), Modifier.weight(1f), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.stone.muted)
            Text(stringResource(R.string.server_now), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.stone.muted)
        }
    }
}

/** What the server's own doctor finds, without any model: it is also there when no model can be loaded. */
@Composable
private fun Health(
    health: HealthUi, onMeasure: () -> Unit, onAsk: ((String) -> Unit)?, onRepair: ((FindingDto) -> Unit)?, modifier: Modifier,
) {
    var asked by remember { mutableStateOf<FindingDto?>(null) }
    asked?.let { finding -> RepairDialog(finding, onDismiss = { asked = null }) { onRepair?.invoke(finding) } }
    Column(modifier.animateContentSize(Motion.settle())) {
        Row(Modifier.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
            val title = stringResource(R.string.health_section)
            Text(
                health.report?.clock()?.let { "$title, $it" } ?: title, Modifier.weight(1f).padding(start = 4.dp).semantics { heading() },
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.stone.muted,
            )
            if (health.measuring) {
                val measuring = stringResource(R.string.health_measuring)
                Box(Modifier.size(48.dp).semantics { contentDescription = measuring }, Alignment.Center) { ClimbingStone(height = 18.dp) }
            } else {
                IconButton(onMeasure) {
                    Icon(Icons.Outlined.Refresh, stringResource(R.string.health_measure), Modifier.size(20.dp), MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        health.problem?.let {
            Text(
                it.ifEmpty { stringResource(R.string.health_unreachable) }, Modifier.padding(start = 4.dp, bottom = 12.dp),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.stone.working,
            )
        }
        health.outcome?.let {
            Text(
                it.text(), Modifier.padding(start = 4.dp, bottom = 12.dp).semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodyMedium,
                color = if (it.kind == RepairOutcome.Kind.FIXED) MaterialTheme.colorScheme.primary else MaterialTheme.stone.working,
            )
        }
        val report = health.report
        when {
            report != null -> Group {
                report.sorted().forEach { finding ->
                    row {
                        val question = stringResource(R.string.health_question, finding.title)
                        FindingRow(
                            finding, onAsk?.takeIf { finding.level != FindingLevel.INFO }?.let { { it(question) } },
                            onRepair = { asked = finding }.takeIf { finding.repair != null && onRepair != null && health.repairing == null && !health.measuring },
                            repairing = health.repairing == finding.id,
                        )
                    }
                }
                if (report.findings.isEmpty()) row { QuietRow() }
                if (report.unknown.isNotEmpty()) row { UnseenRow(report.unknown) }
            }
            health.measuring -> Text(
                stringResource(R.string.health_measuring), Modifier.padding(start = 4.dp), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.stone.muted,
            )
        }
    }
}

@Composable
private fun RepairOutcome.text(): String = when (kind) {
    RepairOutcome.Kind.FIXED -> stringResource(R.string.repair_fixed, title)
    RepairOutcome.Kind.STILL -> stringResource(R.string.repair_still, title)
    RepairOutcome.Kind.FAILED -> stringResource(R.string.repair_failed, title)
    RepairOutcome.Kind.RUNNING -> stringResource(R.string.repair_slow)
    RepairOutcome.Kind.REFUSED -> reason ?: stringResource(R.string.repair_unknown)
    RepairOutcome.Kind.UNKNOWN -> stringResource(R.string.repair_unknown)
}

/** What will be done and what it costs, in the server's own words. Nothing happens before "Onar" here. */
@Composable
private fun RepairDialog(finding: FindingDto, onDismiss: () -> Unit, onYes: () -> Unit) {
    val repair = finding.repair ?: return
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(repair.title) },
        text = { Text(repair.effect) },
        confirmButton = {
            TextButton(onClick = {
                onDismiss()
                onYes()
            }) { Text(stringResource(R.string.repair_do)) }
        },
        dismissButton = { TextButton(onDismiss) { Text(stringResource(R.string.models_cancel)) } },
    )
}

@Composable
private fun MemoryRow(gpu: GpuDto) {
    val used = gpu.memUsedMib ?: return
    val total = gpu.memTotalMib ?: return
    val part = (used / total).coerceIn(0.0, 1.0).toFloat()
    val shown = animateFloatAsState(part, Motion.settle(), label = "memory")
    val track = MaterialTheme.colorScheme.surfaceContainerHighest
    val fill = MaterialTheme.stone.stone
    Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp), Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
            Text(
                gpu.name?.removePrefix("NVIDIA ")?.removePrefix("GeForce ")?.let { "$it (${gpu.index})" } ?: stringResource(R.string.server_card, gpu.index),
                Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge,
            )
            Text(stringResource(R.string.server_memory_of, gb(used), gb(total)), style = MetricStyle, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(
            Modifier.fillMaxWidth().height(6.dp).drawBehind {
                val round = CornerRadius(size.height / 2)
                drawRoundRect(track, cornerRadius = round)
                drawRoundRect(fill, size = Size(size.width * shown.value.coerceIn(0f, 1f), size.height), cornerRadius = round)
            },
        )
    }
}

@Composable
private fun Facts(snapshot: MonitorSnapshot, quiet: Boolean, modifier: Modifier) {
    val value = MetricStyle.copy(color = MaterialTheme.colorScheme.onSurfaceVariant)
    Group(modifier) {
        if (quiet) row { LabelRow(stringResource(R.string.server_all_quiet)) { StatusDot(MaterialTheme.colorScheme.primary) } }
        row {
            if (snapshot.running.isEmpty()) {
                LabelRow(stringResource(R.string.server_running_title)) { Text(stringResource(R.string.server_running_none), style = value) }
            } else {
                Column {
                    snapshot.running.forEach {
                        LabelRow(it.model, detail = stringResource(R.string.server_running_title)) { Text(runningStateLabel(it.state), style = value) }
                    }
                }
            }
        }
        row {
            LabelRow(
                stringResource(R.string.server_requests),
                detail = if (snapshot.routerOnline) null else stringResource(R.string.server_router_offline),
            ) { Text(snapshot.gatewayInflight.toString(), style = value) }
        }
        snapshot.diskFreeBytes?.let { bytes ->
            row { LabelRow(stringResource(R.string.server_disk)) { Text(stringResource(R.string.server_disk_free, gib(bytes)), style = value) } }
        }
    }
}

private const val HOT = 80

/** How long ago the left edge of the load drawing is. */
internal fun ridgeMinutes(sampleSeconds: Double): Int = ((RIDGE_SAMPLES - 1) * sampleSeconds / 60).roundToInt()

internal fun gib(bytes: Long): String = String.format(Locale("tr"), "%,.0f", bytes / (1024.0 * 1024.0 * 1024.0))

private fun gb(mib: Double): String = String.format(Locale("tr"), "%.1f", mib / 1024.0)

@Composable
private fun Notice(color: Color, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Surface(modifier.fillMaxWidth(), MaterialTheme.shapes.large, color) {
        Column(Modifier.padding(16.dp), Arrangement.spacedBy(4.dp)) { content() }
    }
}

@Composable
private fun AlertNotice(alert: ActiveAlert, onAsk: ((String) -> Unit)?, modifier: Modifier) {
    val critical = alert.level == AlertLevel.CRITICAL
    val scheme = MaterialTheme.colorScheme
    val text = if (critical) scheme.onErrorContainer else scheme.onTertiaryContainer
    Notice(if (critical) scheme.errorContainer else scheme.tertiaryContainer, modifier) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                stringResource(if (critical) R.string.server_alert_critical else R.string.server_alert_warning), Modifier.weight(1f),
                style = MaterialTheme.typography.labelMedium, color = if (critical) scheme.error else scheme.tertiary,
            )
            alert.openedAt?.let { TimeLabels.clock(it) }?.let {
                Text(stringResource(R.string.server_alert_since, it), style = MaterialTheme.typography.labelMedium, color = text)
            }
        }
        Text(alert.title, style = MaterialTheme.typography.titleMedium, color = text)
        if (alert.body.isNotBlank()) Text(alert.body, style = MaterialTheme.typography.bodyMedium, color = text)
        if (onAsk != null) {
            val question = stringResource(R.string.health_question, alert.title)
            StoneButton(stringResource(R.string.health_why), { onAsk(question) }, Modifier.padding(top = 8.dp), ButtonKind.QUIET)
        }
    }
}

/** The monitor passes the router's state word through; show it in Turkish (an unknown word is shown as is). */
@Composable
private fun runningStateLabel(raw: String): String = when (raw) {
    "ready", "running" -> stringResource(R.string.server_state_ready)
    "loading", "starting" -> stringResource(R.string.server_state_loading)
    "unloading", "stopping" -> stringResource(R.string.server_state_unloading)
    "queued" -> stringResource(R.string.server_state_queued)
    "failed" -> stringResource(R.string.server_state_failed)
    else -> raw
}
