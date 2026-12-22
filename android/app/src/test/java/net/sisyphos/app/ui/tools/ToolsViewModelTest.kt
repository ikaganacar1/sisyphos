package net.sisyphos.app.ui.tools

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.JsonObject
import net.sisyphos.app.R
import net.sisyphos.app.data.FakeJournalDao
import net.sisyphos.app.data.db.JournalEntity
import net.sisyphos.app.tools.Policy
import net.sisyphos.app.tools.Risk
import net.sisyphos.app.tools.ToolRegistry
import net.sisyphos.app.tools.ToolSettings
import net.sisyphos.app.tools.ToolSpec
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class ToolsViewModelTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Before
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun tearDown() = Dispatchers.resetMain()

    private val low = ToolSpec("test.low", 1, Risk.LOW, 1, 2, defaultPolicy = Policy.AUTO) { JsonObject(emptyMap()) }
    private val critical =
        ToolSpec("test.critical", 1, Risk.CRITICAL, 3, 4, defaultPolicy = Policy.ASK) { JsonObject(emptyMap()) }
    private val registry = ToolRegistry(listOf(low, critical))
    private val journal = FakeJournalDao()

    private fun TestScope.vm(): Pair<ToolsViewModel, ToolSettings> {
        val store = PreferenceDataStoreFactory.create(scope = backgroundScope) { tmp.newFile("t.preferences_pb") }
        val settings = ToolSettings(store, registry)
        return ToolsViewModel(registry, settings, journal) to settings
    }

    private fun entry(id: String, state: String, at: Long, reported: Boolean = false, tool: String = "test.low") =
        JournalEntity(
            proposalId = id, runId = "r", conversationId = "c", assistantMessageId = "a", tool = tool,
            argsJson = "{}", risk = "low", reason = "", forcedAsk = false, state = state, reported = reported,
            receivedAt = at, deadlineAt = at + 1, updatedAt = at,
        )

    /** The settings store loads on its own scope: wait for the state that satisfies [ready]. */
    private suspend fun ToolsViewModel.until(ready: (ToolsUiState) -> Boolean = { it.tools.isNotEmpty() }) =
        state.first(ready)

    @Test
    fun everyRegistryToolIsListedOff() = runTest {
        val (vm, _) = vm()
        val ui = vm.until()
        assertEquals(listOf("test.low", "test.critical"), ui.tools.map { it.name })
        assertTrue(ui.tools.none { it.enabled })
    }

    @Test
    fun switchAndPolicyPersist() = runTest {
        val (vm, settings) = vm()
        vm.until()
        vm.setEnabled("test.low", true)
        vm.setPolicy("test.low", Policy.ASK)
        val row = vm.until { ui -> ui.tools.any { it.name == "test.low" && it.enabled && it.policy == Policy.ASK } }
            .tools.first { it.name == "test.low" }
        assertTrue(row.enabled)
        assertEquals(Policy.ASK, settings.snapshot()["test.low"]!!.policy)
    }

    @Test
    fun aCriticalToolOffersNoAuto() = runTest {
        val (vm, settings) = vm()
        val ui = vm.until()
        assertEquals(listOf(Policy.ASK, Policy.DENY), ui.tools.first { it.name == "test.critical" }.policies)
        assertEquals(
            listOf(Policy.AUTO, Policy.ASK, Policy.DENY), ui.tools.first { it.name == "test.low" }.policies,
        )
        vm.setPolicy("test.critical", Policy.AUTO) // refused, no crash
        assertEquals(Policy.ASK, settings.snapshot()["test.critical"]!!.policy)
    }

    @Test
    fun historyShowsTheNewestFirst() = runTest {
        journal.insertIgnore(entry("old", "reported", 1))
        journal.insertIgnore(entry("new", "received", 5))
        journal.insertIgnore(entry("mid", "expired", 3, tool = "gone.tool"))
        val (vm, _) = vm()
        val history = vm.until { it.history.size == 3 }.history
        assertEquals(listOf("new", "mid", "old"), history.map { it.proposalId })
        assertEquals(R.string.tool_state_received, history[0].stateRes)
        assertEquals(R.string.tool_state_expired, history[1].stateRes)
        assertEquals(null, history[1].titleRes) // unknown tool: the raw name
        assertEquals("gone.tool", history[1].rawName)
    }

    @Test
    fun clearHistoryKeepsUnfinishedRows() = runTest {
        journal.insertIgnore(entry("done", "reported", 1))
        journal.insertIgnore(entry("open", "received", 2))
        journal.insertIgnore(entry("unreported", "denied", 3).copy(reportStatus = "denied", reported = false))
        val (vm, _) = vm()
        vm.until { it.history.size == 3 }
        vm.clearHistory()
        val left = vm.until { it.history.size == 2 }.history
        assertEquals(setOf("open", "unreported"), left.map { it.proposalId }.toSet())
    }
}
