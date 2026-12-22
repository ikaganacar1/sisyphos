package net.sisyphos.app.ui.tools

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import java.text.DateFormat
import java.util.Date
import net.sisyphos.app.R
import net.sisyphos.app.tools.Policy
import net.sisyphos.app.tools.Risk
import net.sisyphos.app.ui.components.ButtonKind
import net.sisyphos.app.ui.components.Choices
import net.sisyphos.app.ui.components.Group
import net.sisyphos.app.ui.components.LabelRow
import net.sisyphos.app.ui.components.StoneButton
import net.sisyphos.app.ui.theme.stone

/** The "Araçlar" screen (spec §6): a switch and a policy per tool, and the tool history. */
@Composable
fun ToolsScreen(viewModel: ToolsViewModel, onBack: () -> Unit) {
    val ui by viewModel.state.collectAsState()
    // Edge-to-edge window (MainActivity): a full-screen route keeps clear of the bars itself, as the chat screen does.
    // The Surface gives the back arrow and the title the theme's content colour (outside one it is black).
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize().statusBarsPadding()) {
            IconButton(onClick = onBack, Modifier.padding(4.dp)) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, stringResource(R.string.tools_back)) }
            Column(
                Modifier.weight(1f).verticalScroll(rememberScrollState()).navigationBarsPadding()
                    .padding(start = 16.dp, end = 16.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(24.dp),
            ) {
                Column(Modifier.padding(horizontal = 4.dp), Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.tools_title), style = MaterialTheme.typography.headlineLarge)
                    Text(
                        stringResource(R.string.tools_intro), style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                ui.tools.forEach { ToolCard(it, viewModel::setEnabled, viewModel::setPolicy) }
                History(ui.history, viewModel::clearHistory)
            }
        }
    }
}

@Composable
private fun History(rows: List<HistoryRow>, onClear: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Group(title = stringResource(R.string.tool_history_title)) {
            if (rows.isEmpty()) row { LabelRow(stringResource(R.string.tool_history_empty)) }
            rows.forEach { entry ->
                row {
                    LabelRow(
                        entry.titleRes?.let { stringResource(it) } ?: entry.rawName,
                        detail = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(entry.receivedAt)),
                    ) { Text(stringResource(entry.stateRes), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.stone.muted) }
                }
            }
        }
        if (rows.isNotEmpty()) StoneButton(stringResource(R.string.tool_history_clear), onClear, kind = ButtonKind.QUIET)
    }
}

@Composable
private fun ToolCard(tool: ToolRow, onEnabled: (String, Boolean) -> Unit, onPolicy: (String, Policy) -> Unit) {
    val risk = stringResource(
        when (tool.risk) {
            Risk.LOW -> R.string.tool_risk_low
            Risk.SENSITIVE -> R.string.tool_risk_sensitive
            Risk.CRITICAL -> R.string.tool_risk_critical
        },
    )
    Group {
        row {
            LabelRow(
                stringResource(tool.titleRes),
                Modifier.toggleable(value = tool.enabled, role = Role.Switch, onValueChange = { onEnabled(tool.name, it) }),
                stringResource(tool.descriptionRes),
            ) { Switch(checked = tool.enabled, onCheckedChange = null) }
        }
        row {
            Column(Modifier.padding(16.dp), Arrangement.spacedBy(12.dp)) {
                Text(
                    risk, style = MaterialTheme.typography.labelMedium,
                    color = if (tool.risk == Risk.CRITICAL) MaterialTheme.colorScheme.error else MaterialTheme.stone.muted,
                )
                Choices(
                    tool.policies.map {
                        it to stringResource(
                            when (it) {
                                Policy.AUTO -> R.string.tool_policy_auto
                                Policy.ASK -> R.string.tool_policy_ask
                                Policy.DENY -> R.string.tool_policy_deny
                            },
                        )
                    },
                    tool.policy, { onPolicy(tool.name, it) }, enabled = tool.enabled,
                )
            }
        }
    }
}
