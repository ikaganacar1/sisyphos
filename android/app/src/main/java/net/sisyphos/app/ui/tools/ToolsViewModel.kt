package net.sisyphos.app.ui.tools

import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import net.sisyphos.app.R
import net.sisyphos.app.data.db.JournalDao
import net.sisyphos.app.tools.JournalState
import net.sisyphos.app.tools.Policy
import net.sisyphos.app.tools.Risk
import net.sisyphos.app.tools.ToolRegistry
import net.sisyphos.app.tools.ToolSettings

data class ToolRow(
    val name: String,
    @StringRes val titleRes: Int,
    @StringRes val descriptionRes: Int,
    val risk: Risk,
    val enabled: Boolean,
    val policy: Policy,
    /** The policies the owner may pick; a critical tool never offers [Policy.AUTO]. */
    val policies: List<Policy>,
)

data class HistoryRow(
    val proposalId: String,
    /** Null for a tool this phone does not know: the screen shows [rawName]. */
    @StringRes val titleRes: Int?,
    val rawName: String,
    @StringRes val stateRes: Int,
    val receivedAt: Long,
)

data class ToolsUiState(val tools: List<ToolRow> = emptyList(), val history: List<HistoryRow> = emptyList())

/** The "Araçlar" screen: every registry tool with its switch and policy, and the last 50 journal rows. */
class ToolsViewModel(
    private val registry: ToolRegistry,
    private val settings: ToolSettings,
    private val journal: JournalDao,
) : ViewModel() {
    val state: StateFlow<ToolsUiState> = combine(settings.all, journal.recent(HISTORY_ROWS)) { all, rows ->
        ToolsUiState(
            tools = registry.all.map { spec ->
                val setting = all[spec.name]
                ToolRow(
                    name = spec.name, titleRes = spec.titleRes, descriptionRes = spec.descriptionRes, risk = spec.risk,
                    enabled = setting?.enabled ?: false, policy = setting?.policy ?: spec.defaultPolicy,
                    policies = if (spec.risk == Risk.CRITICAL) listOf(Policy.ASK, Policy.DENY) else Policy.entries,
                )
            },
            history = rows.map { row ->
                HistoryRow(
                    proposalId = row.proposalId, titleRes = registry.get(row.tool)?.titleRes, rawName = row.tool,
                    stateRes = stateLabel(row.state), receivedAt = row.receivedAt,
                )
            },
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, ToolsUiState())

    fun setEnabled(name: String, enabled: Boolean) {
        viewModelScope.launch { settings.setEnabled(name, enabled) }
    }

    fun setPolicy(name: String, policy: Policy) {
        if (policy !in (state.value.tools.firstOrNull { it.name == name }?.policies ?: return)) return
        viewModelScope.launch { settings.setPolicy(name, policy) }
    }

    /** "Geçmişi sil": rows with nothing left to do; an open card or an unreported result stays. */
    fun clearHistory() {
        viewModelScope.launch { journal.clearFinished() }
    }

    class Factory(
        private val registry: ToolRegistry,
        private val settings: ToolSettings,
        private val journal: JournalDao,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T = ToolsViewModel(registry, settings, journal) as T
    }

    companion object {
        const val HISTORY_ROWS = 50

        @StringRes
        fun stateLabel(wire: String): Int = when (JournalState.entries.firstOrNull { it.wire == wire }) {
            JournalState.RECEIVED -> R.string.tool_state_received
            JournalState.APPROVED -> R.string.tool_state_approved
            JournalState.EXECUTING -> R.string.tool_state_executing
            JournalState.EXECUTED -> R.string.tool_state_executed
            JournalState.REPORTED -> R.string.tool_state_reported
            JournalState.DENIED -> R.string.tool_state_denied
            JournalState.EXPIRED -> R.string.tool_state_expired
            JournalState.UNCERTAIN -> R.string.tool_state_uncertain
            null -> R.string.tool_state_received
        }
    }
}
