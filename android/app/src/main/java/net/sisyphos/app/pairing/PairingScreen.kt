package net.sisyphos.app.pairing

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.CheckCircleOutline
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.FlashlightOn
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import net.sisyphos.app.R
import net.sisyphos.app.ui.theme.Amber
import net.sisyphos.app.ui.theme.ErrorRed
import net.sisyphos.app.ui.theme.MetricStyle
import net.sisyphos.app.ui.theme.Outline
import net.sisyphos.app.ui.theme.SurfaceHigh
import net.sisyphos.app.ui.theme.SurfaceLow
import java.text.DateFormat
import java.util.Date
import java.util.Locale

private val Success = Color(0xFF6FD39A)
private val SoftText = Color(0xFFC3C8D3)
private val CardBorder = Color(0xFF262B35)
private val Mono = FontFamily.Monospace

/**
 * The pairing flow screen. [debugQr] is the debug-only intent payload (A15): when present it replaces scanning.
 * [onFinished] runs when the owner leaves the success screen ("Sohbetlere geç").
 */
@Composable
fun PairingScreen(viewModel: PairingViewModel, debugQr: String?, onFinished: () -> Unit) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    LaunchedEffect(debugQr) { if (debugQr != null) viewModel.onScanned(debugQr) }
    BackHandler(enabled = state !is PairingState.Scanning && state !is PairingState.Done) { viewModel.cancel() }

    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).statusBarsPadding()) {
        // Each slot draws the state it was made for (not the live one), so the outgoing slot of a change never
        // shows the incoming page too (two scanners on one camera); the key keeps a same-page change from animating.
        AnimatedContent(targetState = state, contentKey = { it::class }, label = "pairing") { s ->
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

@Composable
private fun Header(right: String) {
    Row(
        Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            stringResource(R.string.app_name),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onBackground,
        )
        Text(right, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

// --- Scan ------------------------------------------------------------------------------------------------

@Composable
private fun ScanContent(notice: String?, onQr: (String) -> Unit) {
    var torch by remember { mutableStateOf(false) }
    var cameraError by remember { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxSize().navigationBarsPadding()) {
        Header(stringResource(R.string.pairing_step_1))
        Column(Modifier.weight(1f).padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 24.dp)) {
            Text(
                stringResource(R.string.pairing_scan_title),
                style = MaterialTheme.typography.headlineMedium.copy(fontSize = 24.sp),
                color = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
            Spacer(Modifier.height(16.dp))
            Viewfinder(
                torch = torch, onTorch = { torch = !torch }, onQr = onQr, onError = { cameraError = it },
                status = notice ?: cameraError ?: stringResource(R.string.pairing_scan_status),
                isProblem = notice != null || cameraError != null,
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )
            Spacer(Modifier.height(16.dp))
            Text(
                scanHint(),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
            Spacer(Modifier.height(10.dp))
            Text(
                stringResource(R.string.pairing_scan_window),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
        }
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
                fontFamily = Mono, fontSize = 13.sp, background = SurfaceHigh,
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
    val shape = RoundedCornerShape(20.dp)
    val torchState = stringResource(if (torch) R.string.state_on else R.string.state_off)
    Box(modifier.clip(shape).background(Color(0xFF07080B)).border(1.dp, Color(0xFF232833), shape)) {
        QrScanner(torch = torch, onQr = onQr, onError = onError, modifier = Modifier.fillMaxSize()) {
            // Corner brackets around the target square, as in the mockup.
            Box(
                Modifier.align(Alignment.Center).size(220.dp).drawBehind {
                    val len = 36.dp.toPx()
                    val stroke = Stroke(width = 3.5.dp.toPx(), cap = StrokeCap.Round)
                    val w = size.width
                    val h = size.height
                    listOf(
                        Offset(0f, 0f) to Offset(1f, 1f), Offset(w, 0f) to Offset(-1f, 1f),
                        Offset(0f, h) to Offset(1f, -1f), Offset(w, h) to Offset(-1f, -1f),
                    ).forEach { (corner, dir) ->
                        drawLine(Amber, corner, Offset(corner.x + dir.x * len, corner.y), stroke.width, StrokeCap.Round)
                        drawLine(Amber, corner, Offset(corner.x, corner.y + dir.y * len), stroke.width, StrokeCap.Round)
                    }
                },
            )
            IconButton(
                onClick = onTorch,
                modifier = Modifier.align(Alignment.TopEnd).padding(12.dp).size(44.dp)
                    .border(1.dp, Outline, CircleShape)
                    .semantics { stateDescription = torchState },
                colors = IconButtonDefaults.iconButtonColors(
                    containerColor = if (torch) Amber else SurfaceLow,
                    contentColor = if (torch) {
                        MaterialTheme.colorScheme.onPrimary
                    } else {
                        MaterialTheme.colorScheme.onBackground
                    },
                ),
            ) { Icon(Icons.Outlined.FlashlightOn, contentDescription = stringResource(R.string.pairing_torch)) }
            Row(
                Modifier.align(Alignment.BottomCenter).padding(bottom = 16.dp, start = 16.dp, end = 16.dp)
                    .clip(RoundedCornerShape(999.dp)).background(SurfaceLow)
                    .border(1.dp, if (isProblem) ErrorRed else Outline, RoundedCornerShape(999.dp))
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (!isProblem) Spinner(16)
                Text(
                    status,
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp),
                    color = MaterialTheme.colorScheme.onBackground,
                )
            }
        }
    }
}

@Composable
private fun Spinner(size: Int) =
    CircularProgressIndicator(
        modifier = Modifier.size(size.dp), strokeWidth = 2.dp, color = Amber, trackColor = Amber.copy(alpha = 0.25f),
    )

// --- Confirm / enrolling -----------------------------------------------------------------------------------

@Composable
private fun ConfirmContent(payload: QrPayload, summary: String, enrolling: Boolean, vm: PairingViewModel) {
    Column(Modifier.fillMaxSize().navigationBarsPadding()) {
        Row(
            Modifier.fillMaxWidth().height(56.dp).padding(start = 6.dp, end = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            IconButton(onClick = vm::cancel, enabled = !enrolling) {
                Icon(
                    Icons.AutoMirrored.Outlined.ArrowBack,
                    contentDescription = stringResource(R.string.pairing_back),
                    tint = MaterialTheme.colorScheme.onBackground,
                )
            }
            Text(
                stringResource(R.string.pairing_title),
                style = MaterialTheme.typography.titleLarge.copy(fontSize = 18.sp),
                color = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier.weight(1f),
            )
            Text(
                stringResource(R.string.pairing_step_2),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Card {
                Label(stringResource(R.string.pairing_device_name))
                Text(
                    payload.name,
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontSize = 17.sp, fontWeight = FontWeight.SemiBold,
                    ),
                    color = MaterialTheme.colorScheme.onBackground,
                )
                Text(
                    payload.enroll,
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
            SummaryCard(payload.name, summary)
            if (enrolling) Progress()
        }
        Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 24.dp, top = 8.dp)) {
            if (enrolling) {
                OutlinedButton(
                    onClick = vm::cancel,
                    modifier = Modifier.fillMaxWidth().height(48.dp),
                    border = BorderStroke(1.dp, Color(0xFF323845)),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.onBackground),
                ) { Text(stringResource(R.string.pairing_cancel), style = MaterialTheme.typography.titleMedium) }
            } else {
                PrimaryButton(stringResource(R.string.pairing_confirm_button), vm::confirm)
            }
        }
    }
}

@Composable
private fun Card(content: @Composable () -> Unit) {
    val shape = RoundedCornerShape(16.dp)
    Column(
        Modifier.fillMaxWidth().clip(shape).background(SurfaceLow).border(1.dp, CardBorder, shape).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) { content() }
}

@Composable
private fun Label(text: String) =
    Text(text, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
private fun SummaryCard(name: String, summary: String) {
    val shape = RoundedCornerShape(16.dp)
    Column(
        Modifier.fillMaxWidth().clip(shape).background(SurfaceLow).border(1.dp, Color(0xFF5A4A2C), shape)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Label(stringResource(R.string.pairing_key_summary))
        Text(
            summary,
            style = MetricStyle.copy(fontFamily = Mono, fontSize = 24.sp, letterSpacing = 0.5.sp),
            color = MaterialTheme.colorScheme.onBackground,
        )
        Text(
            stringResource(R.string.pairing_same_question),
            style = MaterialTheme.typography.titleMedium.copy(
                        fontSize = 17.sp, fontWeight = FontWeight.SemiBold,
                    ),
            color = MaterialTheme.colorScheme.onBackground,
            modifier = Modifier.padding(top = 8.dp),
        )
        Text(sameBody(), style = MaterialTheme.typography.bodyMedium, color = SoftText)
        Text(
            stringResource(R.string.pairing_terminal_line, name, summary),
            style = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono, lineHeight = 18.sp),
            color = SoftText,
            modifier = Modifier.padding(top = 6.dp).fillMaxWidth().clip(RoundedCornerShape(10.dp))
                .background(Color(0xFF0B0D10)).border(1.dp, Color(0xFF232833), RoundedCornerShape(10.dp))
                .padding(horizontal = 12.dp, vertical = 10.dp),
        )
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
    Column(Modifier.padding(horizontal = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            stringResource(R.string.pairing_progress),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Step(stringResource(R.string.pairing_progress_qr), StepState.Done)
        Step(
            stringResource(R.string.pairing_progress_key), StepState.Done,
            stringResource(R.string.pairing_progress_keystore),
        )
        Step(stringResource(R.string.pairing_progress_waiting), StepState.Active)
        Step(stringResource(R.string.pairing_progress_saving), StepState.Pending)
    }
}

private enum class StepState { Done, Active, Pending }

@Composable
private fun Step(label: String, state: StepState, trailing: String? = null) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 40.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        when (state) {
            StepState.Done -> Icon(Icons.Outlined.CheckCircleOutline, null, Modifier.size(20.dp), tint = Success)
            StepState.Active -> Spinner(20)
            StepState.Pending ->
                Icon(Icons.Outlined.RadioButtonUnchecked, null, Modifier.size(20.dp), tint = Color(0xFF4A5060))
        }
        Text(
            label,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium.copy(
                fontWeight = if (state == StepState.Active) FontWeight.Medium else FontWeight.Normal,
            ),
            color = when (state) {
                StepState.Done -> SoftText
                StepState.Active -> MaterialTheme.colorScheme.onBackground
                StepState.Pending -> MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
        if (trailing != null) {
            Text(
                trailing,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun PrimaryButton(text: String, onClick: () -> Unit) =
    Button(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().height(52.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.primary, contentColor = MaterialTheme.colorScheme.onPrimary,
        ),
    ) { Text(text, style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold)) }

// --- Done / failed -----------------------------------------------------------------------------------------

@Composable
private fun DoneContent(done: PairingState.Done, onFinished: () -> Unit) {
    val format = DateFormat.getDateInstance(DateFormat.LONG, Locale.forLanguageTag("tr-TR"))
    val date = format.format(Date(done.validUntilMillis))
    Column(Modifier.fillMaxSize().navigationBarsPadding()) {
        Header(stringResource(R.string.pairing_done_label))
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, top = 36.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            Column(Modifier.padding(horizontal = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(
                    Modifier.padding(bottom = 10.dp).size(56.dp).clip(CircleShape).background(Color(0xFF1B2A23)),
                    contentAlignment = Alignment.Center,
                ) { Icon(Icons.Outlined.Check, null, Modifier.size(28.dp), tint = Success) }
                Text(
                    stringResource(R.string.pairing_success_title),
                    style = MaterialTheme.typography.headlineMedium.copy(fontSize = 28.sp),
                    color = MaterialTheme.colorScheme.onBackground,
                )
                Text(
                    stringResource(R.string.pairing_success_body, done.deviceName),
                    style = MaterialTheme.typography.bodyLarge,
                    color = SoftText,
                )
            }
            val shape = RoundedCornerShape(16.dp)
            Column(
                Modifier.fillMaxWidth().clip(shape).background(SurfaceLow).border(1.dp, CardBorder, shape)
                    .padding(horizontal = 16.dp, vertical = 4.dp),
            ) {
                Row2(stringResource(R.string.pairing_row_device), done.deviceName)
                Row2(stringResource(R.string.pairing_key_summary), done.keySummary, mono = true)
                Row2(stringResource(R.string.pairing_row_cert), stringResource(R.string.pairing_row_cert_value, date))
                Row2(stringResource(R.string.pairing_row_public), done.publicEndpoint, mono = true)
                Row2(stringResource(R.string.pairing_row_lan), done.lanEndpoint, mono = true, last = true)
            }
        }
        Column(
            Modifier.padding(start = 16.dp, end = 16.dp, bottom = 24.dp, top = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            PrimaryButton(stringResource(R.string.pairing_to_chats), onFinished)
            Text(
                stringResource(R.string.pairing_settings_note),
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 19.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth(),
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            )
        }
    }
}

@Composable
private fun Row2(label: String, value: String, mono: Boolean = false, last: Boolean = false) {
    Column {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 46.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                label,
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                value,
                style = if (mono) MaterialTheme.typography.bodySmall.copy(fontFamily = Mono, fontSize = 13.sp)
                else MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                color = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier.padding(start = 12.dp),
            )
        }
        if (!last) HorizontalDivider(color = Color(0xFF232833))
    }
}

@Composable
private fun FailedContent(message: String, onRetry: () -> Unit) {
    Column(Modifier.fillMaxSize().navigationBarsPadding()) {
        Header("")
        Column(
            Modifier.weight(1f).padding(start = 20.dp, end = 20.dp, top = 36.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                Modifier.padding(bottom = 10.dp).size(56.dp).clip(CircleShape).background(Color(0xFF2B1B1B)),
                contentAlignment = Alignment.Center,
            ) { Icon(Icons.Outlined.ErrorOutline, null, Modifier.size(28.dp), tint = ErrorRed) }
            Text(
                stringResource(R.string.pairing_failed_title),
                style = MaterialTheme.typography.headlineMedium.copy(fontSize = 28.sp),
                color = MaterialTheme.colorScheme.onBackground,
            )
            Text(message, style = MaterialTheme.typography.bodyLarge, color = SoftText)
        }
        Box(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 24.dp)) {
            PrimaryButton(stringResource(R.string.pairing_rescan), onRetry)
        }
    }
}
