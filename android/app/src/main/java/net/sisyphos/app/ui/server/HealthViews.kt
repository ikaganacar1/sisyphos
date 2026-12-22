package net.sisyphos.app.ui.server

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import net.sisyphos.app.R
import net.sisyphos.app.net.api.FindingDto
import net.sisyphos.app.net.api.FindingLevel
import net.sisyphos.app.net.api.HealthDto
import net.sisyphos.app.net.api.UnseenDto
import net.sisyphos.app.ui.components.Beside
import net.sisyphos.app.ui.components.ButtonKind
import net.sisyphos.app.ui.components.Group
import net.sisyphos.app.ui.components.StatusDot
import net.sisyphos.app.ui.components.StoneButton
import net.sisyphos.app.ui.components.sinks
import net.sisyphos.app.ui.stone.ClimbingStone
import net.sisyphos.app.ui.theme.stone

/** `HH:MM` of the server's own clock, or null when there was no report. */
internal fun HealthDto.clock(): String? = at?.takeIf { it.length >= 16 }?.substring(11, 16)

/** The findings in the order they matter; the doctor's own order within a level. */
internal fun HealthDto.sorted(): List<FindingDto> = findings.sortedBy { it.level.ordinal }

@Composable
private fun levelColor(level: FindingLevel): Color = when (level) {
    FindingLevel.CRITICAL -> MaterialTheme.colorScheme.error
    FindingLevel.WARNING -> MaterialTheme.stone.working
    FindingLevel.INFO -> MaterialTheme.stone.muted
}

@Composable
private fun LevelDot(level: FindingLevel, modifier: Modifier = Modifier) {
    val name = stringResource(
        when (level) {
            FindingLevel.CRITICAL -> R.string.health_level_critical
            FindingLevel.WARNING -> R.string.health_level_warning
            FindingLevel.INFO -> R.string.health_level_info
        },
    )
    StatusDot(levelColor(level), modifier.semantics { contentDescription = name })
}

/** One finding in full: what it is, how the doctor knows, what can be done. With [onAsk] the model can be asked about it,
 * with [onRepair] the server can be told to do something about it. */
@Composable
internal fun FindingRow(finding: FindingDto, onAsk: (() -> Unit)? = null, onRepair: (() -> Unit)? = null, repairing: Boolean = false) {
    Row(Modifier.padding(start = 16.dp, end = 8.dp, top = 14.dp, bottom = 14.dp), Arrangement.spacedBy(12.dp)) {
        LevelDot(finding.level, Modifier.padding(top = 8.dp))
        Beside(
            side = { if (onAsk != null) TextButton(onAsk, Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.health_why)) } },
            gap = 4.dp,
        ) {
            Text(finding.title, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
            Text(finding.evidence, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.stone.muted)
            Text(
                finding.advice, Modifier.padding(top = 4.dp, end = 8.dp), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (repairing) {
                Row(Modifier.heightIn(min = 48.dp).padding(top = 8.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
                    ClimbingStone(height = 18.dp)
                    Text(stringResource(R.string.repair_running_now), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.stone.working)
                }
            } else if (onRepair != null) {
                StoneButton(stringResource(R.string.repair_do), onRepair, Modifier.padding(top = 8.dp), ButtonKind.QUIET)
            }
        }
    }
}

@Composable
internal fun UnseenRow(unseen: List<UnseenDto>) {
    Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp), Arrangement.spacedBy(2.dp)) {
        Text(stringResource(R.string.health_unseen_title), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.stone.working)
        unseen.forEach {
            Text("${it.name}: ${it.reason}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
internal fun QuietRow() {
    Row(Modifier.heightIn(min = 60.dp).padding(horizontal = 16.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
        StatusDot(MaterialTheme.colorScheme.primary)
        Text(stringResource(R.string.health_quiet), style = MaterialTheme.typography.bodyLarge)
    }
}

/**
 * What the doctor measured for this question, above the answer and independent of it: the model may be wrong, these lines
 * are not its own. Only what needs a look is named here; a tap shows the whole report.
 */
@Composable
internal fun HealthCard(health: HealthDto, onOpen: () -> Unit) {
    if (health.error != null) return Failed(health.error)
    val press = remember { MutableInteractionSource() }
    val (pressing, notes) = health.sorted().partition { it.level != FindingLevel.INFO }
    Surface(Modifier.fillMaxWidth().sinks(press), MaterialTheme.shapes.large, MaterialTheme.colorScheme.surfaceContainer) {
        Column(
            Modifier.clip(MaterialTheme.shapes.large).clickable(press, ripple(), onClick = onOpen).padding(start = 16.dp, end = 12.dp, top = 12.dp, bottom = 14.dp),
            Arrangement.spacedBy(8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    health.clock()?.let { stringResource(R.string.health_report_at, it) } ?: stringResource(R.string.health_report),
                    Modifier.weight(1f), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.stone.muted,
                )
                Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, Modifier.size(20.dp), MaterialTheme.stone.muted)
            }
            pressing.take(SHOWN).forEach { finding ->
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    LevelDot(finding.level, Modifier.padding(top = 7.dp))
                    Text(finding.title, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
                }
            }
            if (pressing.isEmpty()) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    StatusDot(MaterialTheme.colorScheme.primary)
                    Text(stringResource(R.string.health_quiet), style = MaterialTheme.typography.bodyMedium)
                }
            }
            val rest = listOfNotNull(
                (pressing.size - SHOWN).takeIf { it > 0 }?.let { stringResource(R.string.health_more, it) },
                notes.size.takeIf { it > 0 }?.let { stringResource(R.string.health_notes, it) },
            )
            if (rest.isNotEmpty()) {
                Text(rest.joinToString(", "), Modifier.padding(start = 18.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.stone.muted)
            }
            if (health.unknown.isNotEmpty()) {
                Text(
                    stringResource(R.string.health_unseen_count, health.unknown.size), Modifier.padding(start = 18.dp),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.stone.working,
                )
            }
        }
    }
}

private const val SHOWN = 3

@Composable
private fun Failed(reason: String) {
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp), Arrangement.spacedBy(2.dp)) {
        Text(stringResource(R.string.health_failed), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.stone.working)
        Text(reason, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Under the answer: what the model looked at besides the report, and the one warning that never changes. */
@Composable
internal fun HealthFooter(health: HealthDto) {
    if (health.error != null) return
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        if (health.checks.isNotEmpty()) {
            Text(
                stringResource(R.string.health_checks, health.checks.joinToString(", ")), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(stringResource(R.string.health_caution), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.stone.muted)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HealthSheet(health: HealthDto, onDismiss: () -> Unit) {
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheet, containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
        Text(
            health.clock()?.let { stringResource(R.string.health_report_at, it) } ?: stringResource(R.string.health_report),
            Modifier.padding(start = 24.dp, end = 24.dp, bottom = 16.dp), style = MaterialTheme.typography.headlineSmall,
        )
        Column(Modifier.verticalScroll(rememberScrollState()).padding(PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp))) {
            Group {
                health.sorted().forEach { row { FindingRow(it) } }
                if (health.findings.isEmpty()) row { QuietRow() }
                if (health.unknown.isNotEmpty()) row { UnseenRow(health.unknown) }
            }
        }
    }
}
