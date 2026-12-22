package net.sisyphos.app.ui.chat

import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import net.sisyphos.app.R
import net.sisyphos.app.data.db.JournalEntity
import net.sisyphos.app.tools.ProposalCoordinator
import net.sisyphos.app.tools.Risk
import net.sisyphos.app.tools.ToolRegistry
import net.sisyphos.app.ui.components.Tones
import net.sisyphos.app.ui.components.settings.StatusChip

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
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = Tones.AmberSurface,
        border = BorderStroke(1.dp, Tones.AmberBorder),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    card.titleRes?.let { stringResource(it) } ?: card.tool,
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = Tones.BodyText,
                )
                card.risk?.let {
                    StatusChip(
                        stringResource(riskLabel(it)),
                        if (it == Risk.CRITICAL) Tones.Red else MaterialTheme.colorScheme.primary,
                    )
                }
            }
            if (card.reason.isNotBlank()) {
                Text(
                    stringResource(R.string.card_reason),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(card.reason, style = MaterialTheme.typography.bodyMedium, color = Tones.SoftText)
            }
            card.argsLines.forEach {
                Text(it, style = MaterialTheme.typography.bodySmall, color = Tones.SoftText)
            }
            if (card.forced) {
                Text(
                    stringResource(R.string.card_forced),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(onClick = { onAllow(card.proposalId) }, modifier = Modifier.heightIn(min = 44.dp)) {
                    Text(stringResource(R.string.card_allow))
                }
                OutlinedButton(onClick = { onDeny(card.proposalId) }, modifier = Modifier.heightIn(min = 44.dp)) {
                    Text(stringResource(R.string.card_deny))
                }
            }
        }
    }
}
