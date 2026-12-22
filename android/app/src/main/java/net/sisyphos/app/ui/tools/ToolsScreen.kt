package net.sisyphos.app.ui.tools

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import net.sisyphos.app.R
import net.sisyphos.app.tools.Policy
import net.sisyphos.app.tools.Risk
import net.sisyphos.app.ui.components.Tones
import net.sisyphos.app.ui.components.settings.InfoCard
import net.sisyphos.app.ui.components.settings.SectionLabel
import net.sisyphos.app.ui.components.settings.StatusChip
import java.text.DateFormat
import java.util.Date

/** The "Araçlar" screen (spec §6): a switch and a policy per tool, and the tool history. */
@Composable
fun ToolsScreen(viewModel: ToolsViewModel, onBack: () -> Unit) {
    val ui by viewModel.state.collectAsState()
    // Edge-to-edge window (MainActivity): a full-screen route keeps clear of the bars itself, as the chat screen does.
    // The Surface gives the back arrow and the title the theme's content colour (outside one it is black).
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack, modifier = Modifier.size(44.dp)) {
                Icon(Icons.AutoMirrored.Outlined.ArrowBack, stringResource(R.string.tools_back))
            }
            Text(stringResource(R.string.tools_title), style = MaterialTheme.typography.titleLarge)
        }
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                stringResource(R.string.tools_intro),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            ui.tools.forEach { ToolCard(it, viewModel::setEnabled, viewModel::setPolicy) }
            SectionLabel(stringResource(R.string.tool_history_title))
            InfoCard {
                if (ui.history.isEmpty()) {
                    Text(
                        stringResource(R.string.tool_history_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                ui.history.forEach { HistoryLine(it) }
                if (ui.history.isNotEmpty()) {
                    OutlinedButton(onClick = viewModel::clearHistory, modifier = Modifier.heightIn(min = 44.dp)) {
                        Text(stringResource(R.string.tool_history_clear))
                    }
                }
            }
        }
    }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ToolCard(row: ToolRow, onEnabled: (String, Boolean) -> Unit, onPolicy: (String, Policy) -> Unit) {
    InfoCard {
        Row(
            Modifier.toggleable(value = row.enabled, role = Role.Switch, onValueChange = { onEnabled(row.name, it) }),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f).padding(end = 12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(stringResource(row.titleRes), style = MaterialTheme.typography.titleMedium)
                Text(
                    stringResource(row.descriptionRes),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(checked = row.enabled, onCheckedChange = null)
        }
        StatusChip(
            stringResource(
                when (row.risk) {
                    Risk.LOW -> R.string.tool_risk_low
                    Risk.SENSITIVE -> R.string.tool_risk_sensitive
                    Risk.CRITICAL -> R.string.tool_risk_critical
                },
            ),
            if (row.risk == Risk.CRITICAL) Tones.Red else MaterialTheme.colorScheme.primary,
        )
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            row.policies.forEachIndexed { index, policy ->
                SegmentedButton(
                    selected = row.policy == policy,
                    onClick = { onPolicy(row.name, policy) },
                    shape = SegmentedButtonDefaults.itemShape(index, row.policies.size),
                    enabled = row.enabled,
                ) {
                    Text(
                        stringResource(
                            when (policy) {
                                Policy.AUTO -> R.string.tool_policy_auto
                                Policy.ASK -> R.string.tool_policy_ask
                                Policy.DENY -> R.string.tool_policy_deny
                            },
                        ),
                    )
                }
            }
        }
    }
}

@Composable
private fun HistoryLine(row: HistoryRow) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 8.dp)) {
            Text(row.titleRes?.let { stringResource(it) } ?: row.rawName, style = MaterialTheme.typography.bodyMedium)
            Text(
                DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(row.receivedAt)),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(
            stringResource(row.stateRes),
            style = MaterialTheme.typography.labelMedium,
            color = Tones.SoftText,
        )
    }
}
