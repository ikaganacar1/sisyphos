package net.sisyphos.app.pairing

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.FlashlightOn
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import net.sisyphos.app.R
import net.sisyphos.app.ui.components.ButtonKind
import net.sisyphos.app.ui.components.Group
import net.sisyphos.app.ui.components.LabelRow
import net.sisyphos.app.ui.components.StoneButton
import net.sisyphos.app.ui.stone.ClimbingStone
import net.sisyphos.app.ui.stone.Hillside
import net.sisyphos.app.ui.stone.SkyUnderStatusBar
import net.sisyphos.app.ui.stone.skyOf
import net.sisyphos.app.ui.theme.LocalStill
import net.sisyphos.app.ui.theme.MetricStyle
import net.sisyphos.app.ui.theme.Mono
import net.sisyphos.app.ui.theme.Motion
import net.sisyphos.app.ui.theme.stone

/**
 * The pairing flow screen. [debugQr] is the debug-only intent payload (A15): when present it replaces scanning.
 * [onFinished] runs when the owner leaves the success screen ("Sohbetlere geç").
 *
 * One hill stands above all steps. The stone on it is as far up as the pairing is; it reaches the top when the phone is
 * paired and is back at the foot when it failed.
 */
@Composable
fun PairingScreen(viewModel: PairingViewModel, debugQr: String?, onFinished: () -> Unit) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    LaunchedEffect(debugQr) { if (debugQr != null) viewModel.onScanned(debugQr) }
    BackHandler(enabled = state !is PairingState.Scanning && state !is PairingState.Done) { viewModel.cancel() }

    val haptics = LocalHapticFeedback.current
    val outcome = when (state) {
        is PairingState.Done -> HapticFeedbackType.Confirm
        is PairingState.Failed -> HapticFeedbackType.Reject
        else -> null
    }
    LaunchedEffect(outcome) { outcome?.let(haptics::performHapticFeedback) }

    val still = LocalStill.current
    val (height, place) = when (state) {
        is PairingState.Scanning -> 176.dp to 0.10f
        is PairingState.Confirm -> 208.dp to 0.42f
        is PairingState.Enrolling -> 208.dp to 0.72f
        is PairingState.Done -> 340.dp to 1f
        is PairingState.Failed -> 300.dp to 0f
    }
    val tall by animateDpAsState(height, if (still) snap() else spring(dampingRatio = 0.9f, stiffness = 160f), label = "hill")
    val climb = animateFloatAsState(place, if (still) snap() else spring(dampingRatio = 0.86f, stiffness = 26f), label = "climb")
    // It is night until the phone and the server know each other; the sun comes up over the paired phone.
    val sun = when (state) {
        is PairingState.Scanning -> -11f
        is PairingState.Confirm -> -6f
        is PairingState.Enrolling -> -2.5f
        is PairingState.Done -> 9f
        is PairingState.Failed -> -16f
    }
    val dawn = animateFloatAsState(sun, if (still) snap() else tween(2_400, easing = FastOutSlowInEasing), label = "sun")
    val sky = remember { derivedStateOf { skyOf(dawn.value.toDouble(), -78.0 + dawn.value, phase = 0.62) } }
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).navigationBarsPadding()) {
        SkyUnderStatusBar(skyOf(sun.toDouble(), -78.0 + sun, phase = 0.62))
        Hillside({ climb.value }, Modifier.fillMaxWidth().height(tall), sky = { sky.value }, working = state is PairingState.Enrolling)
        // Each slot draws the state it was made for (not the live one), so the outgoing slot of a change never
        // shows the incoming page too (two scanners on one camera); the key keeps a same-page change from animating.
        AnimatedContent(
            targetState = state, contentKey = { it::class }, label = "pairing", modifier = Modifier.weight(1f),
            transitionSpec = {
                (slideInVertically(Motion.slide) { if (still) 0 else it / 14 } + fadeIn(Motion.slowFade())) togetherWith fadeOut(Motion.fade())
            },
        ) { s ->
            when (s) {
                is PairingState.Scanning -> ScanContent(s.notice, viewModel::onScanned)
                is PairingState.Confirm -> ConfirmContent(s.payload, s.keySummary, enrolling = false, viewModel)
                is PairingState.Enrolling -> ConfirmContent(s.payload, s.keySummary, enrolling = true, viewModel)
                is PairingState.Done -> DoneContent(s, onFinished)
                is PairingState.Failed -> FailedContent(s.message, viewModel::retry)
            }
        }
    }
}

/** A page: its title stands on the slope, its actions at the bottom within reach of the thumb. */
@Composable
private fun Page(step: String?, title: String, actions: @Composable () -> Unit = {}, content: @Composable () -> Unit) {
    Column(Modifier.fillMaxSize()) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp)) {
            if (step != null) Text(step, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.stone.muted)
            Text(title, style = MaterialTheme.typography.headlineLarge, color = MaterialTheme.colorScheme.onBackground)
            content()
        }
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 16.dp), Arrangement.spacedBy(8.dp)) { actions() }
    }
}

// --- Scan ------------------------------------------------------------------------------------------------

@Composable
private fun ScanContent(notice: String?, onQr: (String) -> Unit) {
    var torch by remember { mutableStateOf(false) }
    var cameraError by remember { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxSize().padding(start = 20.dp, end = 20.dp, bottom = 16.dp)) {
        Text(stringResource(R.string.pairing_step_1), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.stone.muted)
        Text(stringResource(R.string.pairing_scan_title), style = MaterialTheme.typography.headlineLarge, color = MaterialTheme.colorScheme.onBackground)
        Spacer(Modifier.height(8.dp))
        Text(scanHint(), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(16.dp))
        Viewfinder(
            torch = torch, onTorch = { torch = !torch }, onQr = onQr, onError = { cameraError = it },
            status = notice ?: cameraError ?: stringResource(R.string.pairing_scan_status),
            isProblem = notice != null || cameraError != null,
            modifier = Modifier.weight(1f).fillMaxWidth(),
        )
        Spacer(Modifier.height(12.dp))
        Text(stringResource(R.string.pairing_scan_window), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.stone.muted)
    }
}

@Composable
private fun scanHint(): AnnotatedString {
    val before = stringResource(R.string.pairing_scan_hint_before)
    val command = stringResource(R.string.pairing_scan_command)
    val after = stringResource(R.string.pairing_scan_hint_after)
    return buildAnnotatedString {
        append("$before ")
        withStyle(
            SpanStyle(
                fontFamily = Mono, fontSize = 14.sp, background = MaterialTheme.colorScheme.surfaceContainerHigh,
                color = MaterialTheme.colorScheme.onBackground,
            ),
        ) { append(" $command ") }
        append(" $after")
    }
}

@Composable
private fun Viewfinder(
    torch: Boolean,
    onTorch: () -> Unit,
    onQr: (String) -> Unit,
    onError: (String) -> Unit,
    status: String,
    isProblem: Boolean,
    modifier: Modifier,
) {
    val torchState = stringResource(if (torch) R.string.state_on else R.string.state_off)
    val scheme = MaterialTheme.colorScheme
    // The camera's place is dark in both themes, as a camera is.
    Box(modifier.clip(MaterialTheme.shapes.extraLarge).background(Color(0xFF121311))) {
        QrScanner(torch = torch, onQr = onQr, onError = onError, modifier = Modifier.fillMaxSize()) {
            Box(Modifier.align(Alignment.Center).size(212.dp).drawBehind { corners(Color(0xFFECEBE3)) })
            IconButton(
                onClick = onTorch,
                modifier = Modifier.align(Alignment.TopEnd).padding(12.dp).size(48.dp).semantics { stateDescription = torchState },
                colors = IconButtonDefaults.iconButtonColors(
                    containerColor = if (torch) scheme.primary else Color(0xCC242622),
                    contentColor = if (torch) scheme.onPrimary else Color(0xFFECEBE3),
                ),
            ) { Icon(Icons.Outlined.FlashlightOn, contentDescription = stringResource(R.string.pairing_torch)) }
            Row(
                Modifier.align(Alignment.BottomCenter).padding(16.dp)
                    .background(if (isProblem) scheme.errorContainer else Color(0xE6242622), MaterialTheme.shapes.medium)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                Arrangement.spacedBy(10.dp), Alignment.CenterVertically,
            ) {
                if (!isProblem) ClimbingStone(height = 16.dp, color = Color(0xFFE2AE5C))
                Text(status, style = MaterialTheme.typography.bodySmall, color = if (isProblem) scheme.onErrorContainer else Color(0xFFECEBE3))
            }
        }
    }
}

/** The four rounded corners of the square to aim with. */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.corners(color: Color) {
    val length = 34.dp.toPx()
    val round = 20.dp.toPx()
    val stroke = Stroke(4.dp.toPx(), cap = StrokeCap.Round)
    listOf(Offset.Zero to Offset(1f, 1f), Offset(size.width, 0f) to Offset(-1f, 1f), Offset(0f, size.height) to Offset(1f, -1f), Offset(size.width, size.height) to Offset(-1f, -1f))
        .forEach { (corner, way) ->
            val path = Path().apply {
                moveTo(corner.x, corner.y + way.y * (round + length))
                lineTo(corner.x, corner.y + way.y * round)
                quadraticTo(corner.x, corner.y, corner.x + way.x * round, corner.y)
                lineTo(corner.x + way.x * (round + length), corner.y)
            }
            drawPath(path, color, style = stroke)
        }
}

// --- Confirm / enrolling -----------------------------------------------------------------------------------

@Composable
private fun ConfirmContent(payload: QrPayload, summary: String, enrolling: Boolean, vm: PairingViewModel) {
    Page(
        stringResource(R.string.pairing_step_2), stringResource(R.string.pairing_same_question),
        actions = {
            if (enrolling) {
                StoneButton(stringResource(R.string.pairing_cancel), vm::cancel, Modifier.fillMaxWidth(), ButtonKind.QUIET)
            } else {
                StoneButton(stringResource(R.string.pairing_confirm_button), vm::confirm, Modifier.fillMaxWidth())
                StoneButton(stringResource(R.string.pairing_back), vm::cancel, Modifier.fillMaxWidth(), ButtonKind.QUIET)
            }
        },
    ) {
        Spacer(Modifier.height(16.dp))
        // The summary is what the owner has to compare: the biggest thing on the page, in four parts as in the terminal.
        Column(
            Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.primaryContainer, MaterialTheme.shapes.large).padding(20.dp),
            Arrangement.spacedBy(6.dp),
        ) {
            Text(stringResource(R.string.pairing_key_summary), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onPrimaryContainer)
            Text(
                summary, style = MetricStyle.copy(fontFamily = Mono, fontSize = 25.sp, lineHeight = 34.sp),
                color = MaterialTheme.colorScheme.onPrimaryContainer,
            )
        }
        Spacer(Modifier.height(16.dp))
        if (enrolling) {
            Progress()
        } else {
            Text(sameBody(), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(16.dp))
            Text(
                stringResource(R.string.pairing_terminal_line, payload.name, summary),
                Modifier.fillMaxWidth().background(MaterialTheme.stone.code, MaterialTheme.shapes.medium).padding(16.dp),
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono), color = MaterialTheme.stone.codeText,
            )
            Spacer(Modifier.height(16.dp))
            Group { row { LabelRow(payload.name, detail = payload.enroll) } }
        }
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun sameBody(): AnnotatedString {
    val one = stringResource(R.string.pairing_same_body_1)
    val two = stringResource(R.string.pairing_same_body_2)
    val three = stringResource(R.string.pairing_same_body_3)
    val strong = SpanStyle(fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onBackground)
    return buildAnnotatedString {
        append("$one ")
        withStyle(strong) { append("e") }
        append(" $two ")
        withStyle(strong) { append("H") }
        append(" $three")
    }
}

@Composable
private fun Progress() {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Step(stringResource(R.string.pairing_progress_qr), StepState.Done)
        Step(stringResource(R.string.pairing_progress_key), StepState.Done, stringResource(R.string.pairing_progress_keystore))
        Step(stringResource(R.string.pairing_progress_waiting), StepState.Active)
        Step(stringResource(R.string.pairing_progress_saving), StepState.Pending)
    }
}

private enum class StepState { Done, Active, Pending }

@Composable
private fun Step(label: String, state: StepState, trailing: String? = null) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 44.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        val quiet = MaterialTheme.stone.muted
        Box(Modifier.width(34.dp), Alignment.Center) {
            when (state) {
                StepState.Done -> Icon(Icons.Outlined.Check, null, Modifier.size(22.dp), MaterialTheme.colorScheme.primary)
                StepState.Active -> ClimbingStone(height = 20.dp)
                StepState.Pending -> Spacer(
                    Modifier.size(12.dp).drawBehind { drawRoundRect(quiet, size = Size(size.width, size.height), cornerRadius = CornerRadius(size.width), style = Stroke(1.5.dp.toPx())) },
                )
            }
        }
        Text(
            label, Modifier.weight(1f), style = if (state == StepState.Active) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyLarge,
            color = if (state == StepState.Pending) quiet else MaterialTheme.colorScheme.onBackground,
        )
        if (trailing != null) Text(trailing, style = MaterialTheme.typography.labelSmall, color = quiet)
    }
}

// --- Done / failed -----------------------------------------------------------------------------------------

@Composable
private fun DoneContent(done: PairingState.Done, onFinished: () -> Unit) {
    val format = DateFormat.getDateInstance(DateFormat.LONG, Locale.forLanguageTag("tr-TR"))
    val date = format.format(Date(done.validUntilMillis))
    Page(
        null, stringResource(R.string.pairing_success_title),
        actions = { StoneButton(stringResource(R.string.pairing_to_chats), onFinished, Modifier.fillMaxWidth()) },
    ) {
        Spacer(Modifier.height(8.dp))
        Text(
            stringResource(R.string.pairing_success_body, done.deviceName), style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(20.dp))
        Group {
            row { Fact(stringResource(R.string.pairing_row_cert), stringResource(R.string.pairing_row_cert_value, date)) }
            row { Fact(stringResource(R.string.pairing_row_lan), done.lanEndpoint) }
            row { Fact(stringResource(R.string.pairing_row_public), done.publicEndpoint) }
            row { Fact(stringResource(R.string.pairing_key_summary), done.keySummary) }
        }
        Spacer(Modifier.height(12.dp))
        Text(stringResource(R.string.pairing_settings_note), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.stone.muted)
        Spacer(Modifier.height(12.dp))
    }
}

@Composable
private fun Fact(label: String, value: String) = LabelRow(value, detail = label)

@Composable
private fun FailedContent(message: String, onRetry: () -> Unit) {
    Page(
        null, stringResource(R.string.pairing_failed_title),
        actions = { StoneButton(stringResource(R.string.pairing_rescan), onRetry, Modifier.fillMaxWidth()) },
    ) {
        Spacer(Modifier.height(8.dp))
        Text(message, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
