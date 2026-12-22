package net.sisyphos.app.ui.chat

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import net.sisyphos.app.R
import net.sisyphos.app.data.db.JournalEntity
import net.sisyphos.app.tools.ProposalCoordinator
import net.sisyphos.app.tools.Risk
import net.sisyphos.app.tools.ToolRegistry
import net.sisyphos.app.ui.components.ButtonKind
import net.sisyphos.app.ui.components.StoneButton
import net.sisyphos.app.ui.theme.Mono

/** What an approval card shows (spec §5 "Onay kartı"). */
data class ProposalCard(
    val proposalId: String,
    val assistantMessageId: String,
    val tool: String,
    /** Null: a tool this phone does not know. */
    val titleRes: Int?,
    val risk: Risk?,
    val reason: String,
    val argsLines: List<String>,
    val forced: Boolean,
)

/** The card's model: the reason is data, shown short; arguments as at most 6 short lines. */
fun JournalEntity.toCard(registry: ToolRegistry): ProposalCard {
    val args = ProposalCoordinator.parseArgs(argsJson) ?: JsonObject(emptyMap())
    val lines = args.entries.map { (key, value) ->
        val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: value.toString()
        "$key: ${text.take(ARG_CHARS)}${if (text.length > ARG_CHARS) "…" else ""}"
    }
    val spec = registry.get(tool)
    return ProposalCard(
        proposalId = proposalId, assistantMessageId = assistantMessageId, tool = tool,
        titleRes = spec?.titleRes, risk = spec?.risk, reason = reason.take(REASON_CHARS),
        argsLines = if (lines.size > MAX_LINES) lines.take(MAX_LINES) + "…" else lines, forced = forcedAsk,
    )
}

private const val ARG_CHARS = 80
private const val MAX_LINES = 6
private const val REASON_CHARS = 300

@StringRes
private fun riskLabel(risk: Risk): Int = when (risk) {
    Risk.LOW -> R.string.tool_risk_low
    Risk.SENSITIVE -> R.string.tool_risk_sensitive
    Risk.CRITICAL -> R.string.tool_risk_critical
}

/** The inline approval card under an answer. It disappears when the journal row leaves `received`. */
@Composable
fun ProposalCardView(card: ProposalCard, onAllow: (String) -> Unit, onDeny: (String) -> Unit) {
    val haptics = LocalHapticFeedback.current
    val text = MaterialTheme.colorScheme.onTertiaryContainer
    Surface(Modifier.fillMaxWidth(), MaterialTheme.shapes.large, MaterialTheme.colorScheme.tertiaryContainer, text) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                card.risk?.let {
                    Text(
                        stringResource(riskLabel(it)), style = MaterialTheme.typography.labelMedium,
                        color = if (it == Risk.CRITICAL) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.tertiary,
                    )
                }
                Text(card.titleRes?.let { stringResource(it) } ?: card.tool, style = MaterialTheme.typography.titleMedium)
            }
            if (card.reason.isNotBlank()) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(stringResource(R.string.card_reason), style = MaterialTheme.typography.labelMedium, color = text.copy(alpha = 0.8f))
                    Text(card.reason, style = MaterialTheme.typography.bodyMedium)
                }
            }
            card.argsLines.forEach { Text(it, style = MaterialTheme.typography.bodySmall.copy(fontFamily = Mono)) }
            if (card.forced) Text(stringResource(R.string.card_forced), style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StoneButton(stringResource(R.string.card_deny), {
                    haptics.performHapticFeedback(HapticFeedbackType.Reject)
                    onDeny(card.proposalId)
                }, Modifier.weight(1f), ButtonKind.QUIET)
                StoneButton(stringResource(R.string.card_allow), {
                    haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                    onAllow(card.proposalId)
                }, Modifier.weight(1f))
            }
        }
    }
}
