package net.sisyphos.app.tools

import java.io.IOException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import net.sisyphos.app.data.Fakes
import net.sisyphos.app.data.db.JournalEntity
import net.sisyphos.app.data.db.RunEntity
import net.sisyphos.app.net.api.ApiException
import net.sisyphos.app.net.api.RunDto
import net.sisyphos.app.net.api.ToolResultApi
import net.sisyphos.app.net.api.ToolResultRequest
import net.sisyphos.app.net.api.ToolResultResponse
import net.sisyphos.app.net.events.ToolProposalData
import net.sisyphos.app.net.events.ToolResolvedData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProposalCoordinatorTest {
    private class FakeToolApi(private val journal: net.sisyphos.app.data.FakeJournalDao) : ToolResultApi {
        val posted = mutableListOf<Pair<String, ToolResultRequest>>()
        var failWith: Exception? = null
        var blockRun: String? = null
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        /** Proposals the gateway no longer lists as pending (timed out there); every journal row is pending else. */
        val notPending = mutableSetOf<String>()
        var runFailsWith: Exception? = null
        /** Pending at the gateway though this phone never recorded them (a skipped event). */
        val missed = mutableListOf<ToolProposalData>()
        var runCalls = 0

        override suspend fun postToolResult(runId: String, request: ToolResultRequest): ToolResultResponse {
            failWith?.let { failWith = null; throw it }
            if (runId == blockRun) gate.await()
            posted += runId to request
            return ToolResultResponse(true)
        }

        override suspend fun run(id: String): RunDto {
            runCalls++
            runFailsWith?.let { throw it }
            val pending = missed.filter { it.runId == id } + journal.rows.value.values.filter { it.runId == id && it.proposalId !in notPending }
                .map { ToolProposalData(proposalId = it.proposalId, runId = id, tool = it.tool) }
            return RunDto(id = id, pendingProposals = pending)
        }
    }

    private class RecordingNotifier : ToolNotifier {
        val shown = mutableListOf<String>()
        val timeouts = mutableListOf<Long>()
        val cancelled = mutableListOf<String>()
        override fun show(proposalId: String, conversationId: String, timeoutMs: Long) {
            shown += proposalId
            timeouts += timeoutMs
        }

        override fun cancelAll() = Unit

        override fun cancel(proposalId: String) {
            cancelled += proposalId
        }
    }

    private val daos = Fakes()
    private var now = 1_000_000L
    private val api = FakeToolApi(daos.journal)
    private val notifier = RecordingNotifier()
    private val probe = FakeDeviceProbe(battery = 80)
    private var registry = ToolRegistry.default(probe)
    private var settings = mapOf(
        "device.status" to ToolSetting(true, Policy.AUTO),
        "device.time" to ToolSetting(true, Policy.AUTO),
    )
    private var tainted = false
    private var onTaint: () -> Unit = {}
    private var showing = false
    private var permitted = true

    private fun TestScope.coordinator(journal: net.sisyphos.app.data.db.JournalDao = daos.journal) = ProposalCoordinator(
        journal = journal, history = daos.history, runs = daos.runs, registry = registry, settings = { settings },
        permitted = { permitted }, taint = { onTaint(); tainted }, api = api, notifier = notifier, isShowing = { showing },
        scope = this, io = StandardTestDispatcher(testScheduler), clock = { now },
    )

    private fun proposal(
        id: String = "P1",
        tool: String = "device.status",
        args: String = "{}",
        forced: Boolean = false,
        run: String = "R1",
    ) = ToolProposalData(
        proposalId = id, runId = run, conversationId = "C1", assistantMessageId = "A1", tool = tool,
        args = Json.parseToJsonElement(args).jsonObject, risk = "low", reason = "", forcedAsk = forced,
        expiresAt = "2026-12-22T10:00:30.000Z",
    )

    private suspend fun ProposalCoordinator.receive(data: ToolProposalData): Boolean =
        record(data, "2026-12-22T10:00:00.000Z", "C1").also { if (it) process(data.proposalId) }

    private fun row(id: String = "P1") = daos.journal.rows.value.getValue(id)

    private fun testSpec(
        name: String,
        risk: Risk,
        executor: ToolExecutor,
        policy: Policy = Policy.AUTO,
    ) = ToolSpec(name, 1, risk, 0, 0, defaultPolicy = policy, executor = executor)

    private fun seed(
        id: String,
        tool: String,
        state: String,
        receivedAt: Long = now,
        run: String = "R$id",
    ) = daos.journal.rows.let {
        daos.journal.quota.value = daos.journal.quota.value + (id to receivedAt)
        it.value = it.value + (
            id to JournalEntity(
                proposalId = id, runId = run, conversationId = "C1", assistantMessageId = "A1", tool = tool,
                argsJson = "{}", risk = "", reason = "", forcedAsk = false, state = state, receivedAt = receivedAt,
                deadlineAt = now + 30_000, updatedAt = now,
            )
            )
    }

    @Test
    fun anAutoProposalRunsOnceAndIsReported() = runTest {
        val c = coordinator()
        assertTrue(c.receive(proposal()))
        advanceUntilIdle()
        assertEquals(JournalState.REPORTED.wire, row().state)
        val (run, request) = api.posted.single()
        assertEquals("R1", run)
        assertEquals("ok", request.status)
        assertEquals(80, request.result!!.jsonObject["battery_percent"]!!.jsonPrimitive.int)
        assertNull(row().resultJson) // not kept after the report
        assertTrue(row().reported)
    }

    @Test
    fun aReplayedProposalNeverRunsTwice() = runTest {
        val c = coordinator()
        c.receive(proposal())
        advanceUntilIdle()
        assertFalse(c.receive(proposal()))
        c.process("P1")
        c.resume()
        advanceUntilIdle()
        assertEquals(1, probe.reads)
        assertEquals(1, api.posted.size)
    }

    @Test
    fun anAskProposalWaitsForTheOwnerThenApproveRunsIt() = runTest {
        settings = settings + ("device.status" to ToolSetting(true, Policy.ASK))
        val c = coordinator()
        c.receive(proposal())
        advanceUntilIdle()
        assertEquals(JournalState.RECEIVED.wire, row().state)
        assertEquals("ask", row().decision)
        assertTrue(api.posted.isEmpty())
        assertEquals(0, probe.reads)
        c.approve("P1")
        advanceUntilIdle()
        assertEquals(JournalState.REPORTED.wire, row().state)
        assertEquals("ok", api.posted.single().second.status)
    }

    @Test
    fun aToolDisabledWhileItsCardIsOpenIsDeniedOnApprove() = runTest {
        settings = settings + ("device.status" to ToolSetting(true, Policy.ASK))
        val c = coordinator()
        c.receive(proposal())
        advanceUntilIdle()
        settings = settings + ("device.status" to ToolSetting(false, Policy.ASK))
        c.approve("P1")
        advanceUntilIdle()
        assertEquals(JournalState.DENIED.wire, row().state)
        assertEquals("denied", api.posted.single().second.status)
        assertEquals(0, probe.reads)
    }

    @Test
    fun aToolDisabledAfterApprovalButBeforeExecutingIsDenied() = runTest {
        seed("P1", "device.status", "approved", run = "R1")
        settings = settings + ("device.status" to ToolSetting(false, Policy.AUTO))
        coordinator().resume()
        advanceUntilIdle()
        assertEquals(JournalState.DENIED.wire, row().state)
        assertEquals("denied", api.posted.single().second.status)
        assertEquals(0, probe.reads)
    }

    @Test
    fun denyOnTheCardReportsDenied() = runTest {
        settings = settings + ("device.status" to ToolSetting(true, Policy.ASK))
        val c = coordinator()
        c.receive(proposal())
        advanceUntilIdle()
        c.deny("P1")
        advanceUntilIdle()
        assertEquals(JournalState.DENIED.wire, row().state)
        assertEquals("denied", api.posted.single().second.status)
        assertTrue(row().reported)
        assertEquals(0, probe.reads)
    }

    @Test
    fun aDisabledToolIsReportedDeniedWithoutRunning() = runTest {
        settings = settings + ("device.status" to ToolSetting(false, Policy.AUTO))
        coordinator().receive(proposal())
        advanceUntilIdle()
        assertEquals("denied", api.posted.single().second.status)
        assertEquals(0, probe.reads)
    }

    @Test
    fun anUnknownToolIsReportedUnsupported() = runTest {
        coordinator().receive(proposal(tool = "sms.send"))
        advanceUntilIdle()
        assertEquals("unsupported", api.posted.single().second.status)
        assertEquals("", row().risk)
    }

    @Test
    fun aMissingPermissionIsReportedUnsupported() = runTest {
        permitted = false
        coordinator().receive(proposal())
        advanceUntilIdle()
        assertEquals("unsupported", api.posted.single().second.status)
        assertEquals(0, probe.reads)
    }

    @Test
    fun forcedAskTurnsAutoIntoAsk() = runTest {
        coordinator().receive(proposal(forced = true))
        advanceUntilIdle()
        assertEquals("ask", row().decision)
        assertEquals(JournalState.RECEIVED.wire, row().state)
        assertEquals(0, probe.reads)
    }

    @Test
    fun localTaintTurnsAutoIntoAsk() = runTest {
        tainted = true
        coordinator().receive(proposal())
        advanceUntilIdle()
        assertEquals("ask", row().decision)
        assertTrue(row().forcedAsk) // the card shows the forced-ask note
        assertEquals(0, probe.reads)
    }

    @Test
    fun anAskPolicyAloneDoesNotSetTheForcedAskNote() = runTest {
        settings = settings + ("device.status" to ToolSetting(true, Policy.ASK))
        tainted = true
        coordinator().receive(proposal())
        advanceUntilIdle()
        assertEquals("ask", row().decision)
        assertFalse(row().forcedAsk)
    }

    @Test
    fun anExtraArgumentIsReportedFailedWithoutRunning() = runTest {
        coordinator().receive(proposal(args = """{"x":1}"""))
        advanceUntilIdle()
        val request = api.posted.single().second
        assertEquals("failed", request.status)
        assertEquals("invalid_arguments", request.result!!.jsonObject["error"]!!.jsonPrimitive.content)
        assertEquals(0, probe.reads)
    }

    @Test
    fun theSameCallTwiceInARunIsRefused() = runTest {
        val c = coordinator()
        c.receive(proposal("P1"))
        advanceUntilIdle()
        c.receive(proposal("P2"))
        advanceUntilIdle()
        assertEquals(1, probe.reads)
        val second = api.posted.last().second
        assertEquals("failed", second.status)
        assertEquals("duplicate", second.result!!.jsonObject["error"]!!.jsonPrimitive.content)
    }

    @Test
    fun theThirtyFirstProposalInAnHourIsRefused() = runTest {
        repeat(30) { seed("X$it", "device.time", "reported") }
        coordinator().receive(proposal())
        advanceUntilIdle()
        val request = api.posted.single().second
        assertEquals("failed", request.status)
        assertEquals("rate_limited", request.result!!.jsonObject["error"]!!.jsonPrimitive.content)
        assertEquals(0, probe.reads)
    }

    @Test
    fun clearingTheHistoryDoesNotResetTheHourlyQuota() = runTest {
        val c = coordinator()
        repeat(30) { assertTrue(c.receive(proposal(id = "Q$it", run = "RQ$it"))) }
        advanceUntilIdle()
        assertEquals(30, api.posted.size)
        daos.journal.clearFinished() // "Geçmişi sil"
        assertTrue(daos.journal.rows.value.isEmpty())
        api.posted.clear()
        c.receive(proposal(id = "P31", run = "R31"))
        advanceUntilIdle()
        assertEquals("rate_limited", api.posted.single().second.result!!.jsonObject["error"]!!.jsonPrimitive.content)
        assertEquals(30, probe.reads)
    }

    @Test
    fun quotaReceiptsOlderThanAnHourAreForgotten() = runTest {
        val c = coordinator()
        repeat(30) { c.record(proposal(id = "Q$it", run = "RQ$it"), "2026-12-22T10:00:00.000Z", "C1") }
        now += 3_600_001
        c.receive(proposal(id = "P31", run = "R31"))
        advanceUntilIdle()
        assertEquals("ok", api.posted.single { it.second.proposalId == "P31" }.second.status)
        assertEquals(1, daos.journal.quota.value.size)
    }

    @Test
    fun theThirtiethProposalInAnHourStillRuns() = runTest {
        repeat(29) { seed("X$it", "device.time", "reported") }
        coordinator().receive(proposal())
        advanceUntilIdle()
        assertEquals("ok", api.posted.single().second.status)
    }

    @Test
    fun aProposalPastItsDeadlineNeverRuns() = runTest {
        val c = coordinator()
        c.receive(proposal())
        now += 31_000
        advanceUntilIdle()
        assertEquals(JournalState.EXPIRED.wire, row().state)
        assertEquals(0, probe.reads)
        assertTrue(api.posted.isEmpty())
    }

    @Test
    fun aSlowReportOfOneProposalDoesNotHoldUpAnotherCard() = runTest {
        settings = settings + ("device.time" to ToolSetting(true, Policy.ASK))
        val c = coordinator()
        c.receive(proposal("P2", tool = "device.time", run = "R2"))
        advanceUntilIdle()
        api.blockRun = "R1"
        c.receive(proposal("P1")) // its report hangs on the network
        advanceUntilIdle()
        assertEquals(JournalState.EXECUTED.wire, row("P1").state)
        c.approve("P2")
        advanceUntilIdle()
        assertEquals(JournalState.REPORTED.wire, row("P2").state)
        api.gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(JournalState.REPORTED.wire, row("P1").state)
    }

    @Test
    fun oneBadRowNeitherCrashesNorStopsResumeFromTheOthers() = runTest {
        seed("BAD", "device.status", "received", receivedAt = now - 10)
        seed("P1", "device.status", "executing", run = "R1")
        val flaky = object : net.sisyphos.app.data.db.JournalDao by daos.journal {
            override suspend fun get(id: String): JournalEntity? =
                if (id == "BAD") throw IOException("disk") else daos.journal.get(id)
        }
        val c = coordinator(flaky)
        c.resume()
        c.process("BAD")
        c.approve("BAD")
        c.deny("BAD")
        c.onBackground()
        advanceUntilIdle()
        assertEquals(JournalState.REPORTED.wire, row("P1").state)
    }

    @Test
    fun anOpenCardExpiresAtItsDeadlineWithoutAnyOtherEvent() = runTest {
        settings = settings + ("device.status" to ToolSetting(true, Policy.ASK))
        coordinator().receive(proposal())
        runCurrent()
        assertEquals(JournalState.RECEIVED.wire, row().state)
        now += 31_000
        advanceTimeBy(30_001)
        runCurrent()
        assertEquals(JournalState.EXPIRED.wire, row().state)
        assertTrue("P1" in notifier.cancelled)
        advanceUntilIdle()
    }

    @Test
    fun aGatewayTimeoutClosesAnOpenCard() = runTest {
        settings = settings + ("device.status" to ToolSetting(true, Policy.ASK))
        val c = coordinator()
        c.receive(proposal())
        advanceUntilIdle()
        c.recordResolved(ToolResolvedData("P1", "R1", "timeout"))
        assertEquals(JournalState.EXPIRED.wire, row().state)
        c.approve("P1")
        advanceUntilIdle()
        assertEquals(JournalState.EXPIRED.wire, row().state)
        assertEquals(0, probe.reads)
        assertTrue(api.posted.isEmpty())
    }

    @Test
    fun aDeviceResolvedClosesAnExecutedRowAsReported() = runTest {
        seed("P1", "device.status", "executed")
        coordinator().recordResolved(ToolResolvedData("P1", "R1", "ok"))
        assertEquals(JournalState.REPORTED.wire, row().state)
        assertTrue(row().reported)
    }

    @Test
    fun anExecutingReadOnlyToolRunsAgainAfterARestart() = runTest {
        seed("P1", "device.status", "executing", run = "R1")
        coordinator().resume()
        advanceUntilIdle()
        assertEquals(JournalState.REPORTED.wire, row().state)
        assertEquals(1, probe.reads)
    }

    @Test
    fun aSlowTaintCheckThatOutlastsTheDeadlineNeverRuns() = runTest {
        onTaint = { now += 31_000 }
        coordinator().receive(proposal())
        advanceUntilIdle()
        assertEquals(JournalState.EXPIRED.wire, row().state)
        assertEquals(0, probe.reads)
        assertTrue(api.posted.isEmpty())
    }

    @Test
    fun anExecutingReadOnlyToolPastItsDeadlineIsUncertain() = runTest {
        seed("P1", "device.status", "executing", run = "R1")
        now += 31_000
        coordinator().resume()
        advanceUntilIdle()
        assertEquals(0, probe.reads)
        assertEquals(JournalState.UNCERTAIN.wire, row().state)
        val request = api.posted.single().second
        assertEquals("uncertain", request.result!!.jsonObject["error"]!!.jsonPrimitive.content)
    }

    @Test
    fun anExecutingToolWhoseToolWasSwitchedOffIsUncertainAndNeverRuns() = runTest {
        seed("P1", "device.status", "executing", run = "R1")
        settings = settings + ("device.status" to ToolSetting(false, Policy.AUTO))
        coordinator().resume()
        advanceUntilIdle()
        assertEquals(0, probe.reads)
        assertEquals(JournalState.UNCERTAIN.wire, row().state)
        assertEquals("uncertain", api.posted.single().second.result!!.jsonObject["error"]!!.jsonPrimitive.content)
    }

    @Test
    fun anExecutingToolWhoseWindowClosedDuringThePendingCheckIsUncertain() = runTest {
        seed("P1", "device.status", "executing", run = "R1")
        val slow = object : ToolResultApi by api {
            override suspend fun run(id: String): RunDto = api.run(id).also { now += 31_000 }
        }
        val c = ProposalCoordinator(
            journal = daos.journal, history = daos.history, runs = daos.runs, registry = registry, settings = { settings },
            permitted = { permitted }, taint = { tainted }, api = slow, notifier = notifier, isShowing = { showing },
            scope = this, io = StandardTestDispatcher(testScheduler), clock = { now },
        )
        c.resume()
        advanceUntilIdle()
        assertEquals(0, probe.reads)
        assertEquals(JournalState.UNCERTAIN.wire, row().state)
    }

    @Test
    fun anAutoApprovalDoesNotSurviveAPolicyChangeToAsk() = runTest {
        seed("P1", "device.status", "approved", run = "R1")
        daos.journal.rows.value = daos.journal.rows.value + ("P1" to row().copy(decision = "auto"))
        settings = settings + ("device.status" to ToolSetting(true, Policy.ASK))
        coordinator().resume()
        advanceUntilIdle()
        assertEquals(0, probe.reads)
        assertEquals(JournalState.DENIED.wire, row().state)
        assertEquals("denied", api.posted.single().second.status)
    }

    @Test
    fun anAutoApprovalDoesNotSurviveNewTaint() = runTest {
        seed("P1", "device.status", "approved", run = "R1")
        daos.journal.rows.value = daos.journal.rows.value + ("P1" to row().copy(decision = "auto"))
        tainted = true
        coordinator().resume()
        advanceUntilIdle()
        assertEquals(0, probe.reads)
        assertEquals(JournalState.DENIED.wire, row().state)
    }

    @Test
    fun anExecutingAutoRowWhosePolicyBecameAskIsUncertain() = runTest {
        seed("P1", "device.status", "executing", run = "R1")
        daos.journal.rows.value = daos.journal.rows.value + ("P1" to row().copy(decision = "auto"))
        settings = settings + ("device.status" to ToolSetting(true, Policy.ASK))
        coordinator().resume()
        advanceUntilIdle()
        assertEquals(0, probe.reads)
        assertEquals(JournalState.UNCERTAIN.wire, row().state)
    }

    @Test
    fun anOwnerApprovedRowStillRunsWhenThePolicyIsAsk() = runTest {
        settings = settings + ("device.status" to ToolSetting(true, Policy.ASK))
        val c = coordinator()
        c.receive(proposal())
        advanceUntilIdle()
        tainted = true // an ask row was settled by the owner; taint alone does not undo that
        c.approve("P1")
        advanceUntilIdle()
        assertEquals(JournalState.REPORTED.wire, row().state)
        assertEquals(1, probe.reads)
    }

    private fun activeRun(id: String = "R1", state: String = "running") {
        daos.runs.rows.value = daos.runs.rows.value +
            (id to RunEntity(id, "C1", "A1", stage = "tools", state = state))
    }

    private fun missed(serverTime: String? = "2026-12-22T10:00:00.000Z", expires: String = "2026-12-22T10:00:30.000Z") =
        proposal(id = "P9").copy(expiresAt = expires, serverTime = serverTime)

    @Test
    fun aProposalMissedAcrossASyncResetIsRecordedAndRun() = runTest {
        activeRun()
        api.missed += missed()
        val c = coordinator()
        c.afterSyncReset()
        advanceUntilIdle()
        assertEquals(JournalState.REPORTED.wire, row("P9").state)
        assertEquals(1, probe.reads)
        assertEquals("P9", api.posted.single().second.proposalId)
    }

    @Test
    fun aRecoveredProposalGetsTheWindowFromTheGatewaysOwnClock() = runTest {
        settings = settings + ("device.status" to ToolSetting(true, Policy.ASK))
        activeRun()
        api.missed += missed(serverTime = "2026-12-22T10:00:20.000Z") // 10 s left, whatever this phone's clock says
        coordinator().afterSyncReset()
        advanceUntilIdle()
        assertEquals(now + 10_000, row("P9").deadlineAt)
        assertEquals("ask", row("P9").decision)
    }

    @Test
    fun aRecoveredProposalWithoutServerTimeGetsTheThirtySecondFallback() = runTest {
        settings = settings + ("device.status" to ToolSetting(true, Policy.ASK))
        activeRun()
        api.missed += missed(serverTime = null)
        coordinator().afterSyncReset()
        advanceUntilIdle()
        assertEquals(now + 30_000, row("P9").deadlineAt)
    }

    @Test
    fun everyConnectRecoversMissedProposalsOfOpenRunsOnly() = runTest {
        settings = settings + ("device.status" to ToolSetting(true, Policy.ASK))
        activeRun("R1")
        activeRun("R2", state = "done")
        api.missed += missed()
        api.missed += proposal(id = "P8", run = "R2").copy(serverTime = "2026-12-22T10:00:00.000Z")
        coordinator().onConnected()
        advanceUntilIdle()
        assertTrue("P9" in daos.journal.rows.value)
        assertFalse("P8" in daos.journal.rows.value)
    }

    @Test
    fun aNetworkErrorWhileRecoveringIsSkippedAndRetriedOnTheNextConnect() = runTest {
        settings = settings + ("device.status" to ToolSetting(true, Policy.ASK))
        activeRun()
        api.missed += missed()
        api.runFailsWith = IOException()
        val c = coordinator()
        c.onConnected()
        advanceUntilIdle()
        assertTrue(daos.journal.rows.value.isEmpty())
        api.runFailsWith = null
        c.onConnected()
        advanceUntilIdle()
        assertTrue("P9" in daos.journal.rows.value)
    }

    @Test
    fun aKnownProposalIsNotRecordedTwice() = runTest {
        settings = settings + ("device.status" to ToolSetting(true, Policy.ASK))
        activeRun()
        api.missed += missed()
        val c = coordinator()
        c.afterSyncReset()
        c.onConnected()
        advanceUntilIdle()
        assertEquals(1, daos.journal.rows.value.size)
        assertEquals(1, notifier.shown.size)
    }

    @Test
    fun anExecutingReadOnlyToolTheGatewayNoLongerWaitsForIsUncertain() = runTest {
        seed("P1", "device.status", "executing", run = "R1")
        api.notPending += "P1"
        coordinator().resume()
        advanceUntilIdle()
        assertEquals(0, probe.reads)
        assertEquals(JournalState.UNCERTAIN.wire, row().state)
        assertEquals("failed", api.posted.single().second.status)
    }

    @Test
    fun aGatewayErrorLeavesAnExecutingReadOnlyToolForTheNextResume() = runTest {
        seed("P1", "device.status", "executing", run = "R1")
        api.runFailsWith = IOException()
        val c = coordinator()
        c.resume()
        advanceUntilIdle()
        assertEquals(JournalState.EXECUTING.wire, row().state)
        assertEquals(0, probe.reads)
        api.runFailsWith = null
        c.resume()
        advanceUntilIdle()
        assertEquals(JournalState.REPORTED.wire, row().state)
        assertEquals(1, probe.reads)
    }

    @Test
    fun anExecutingCriticalToolIsUncertainAndNeverRunsAgain() = runTest {
        var called = false
        registry = ToolRegistry(
            listOf(testSpec("test.critical", Risk.CRITICAL, { called = true; JsonObject(emptyMap()) }, Policy.ASK)),
        )
        seed("P1", "test.critical", "executing", run = "R1")
        coordinator().resume()
        advanceUntilIdle()
        assertFalse(called)
        assertEquals(JournalState.UNCERTAIN.wire, row().state)
        val request = api.posted.single().second
        assertEquals("failed", request.status)
        assertEquals("uncertain", request.result!!.jsonObject["error"]!!.jsonPrimitive.content)
        assertTrue(row().reported)
    }

    @Test
    fun aCriticalToolChecksPendingProposalsFirst() = runTest {
        var calls = 0
        registry = ToolRegistry(
            listOf(testSpec("test.critical", Risk.CRITICAL, { calls++; JsonObject(emptyMap()) }, Policy.ASK)),
        )
        settings = mapOf("test.critical" to ToolSetting(true, Policy.ASK))
        val c = coordinator()
        c.receive(proposal(tool = "test.critical"))
        advanceUntilIdle()
        assertEquals("ask", row().decision)
        api.notPending += "P1" // the gateway no longer lists it as pending
        c.approve("P1")
        advanceUntilIdle()
        assertEquals(JournalState.EXPIRED.wire, row().state)
        assertEquals(0, calls)
    }

    @Test
    fun aReplayedProposalTheGatewayTimedOutNeverRuns() = runTest {
        api.notPending += "P1"
        val c = coordinator()
        c.receive(proposal())
        advanceUntilIdle()
        assertEquals(JournalState.EXPIRED.wire, row().state)
        assertEquals(0, probe.reads)
        assertTrue(api.posted.isEmpty())
        assertTrue("P1" in notifier.cancelled)
    }

    @Test
    fun aGatewayErrorBeforeExecutingLeavesTheRowApprovedUntilResume() = runTest {
        api.runFailsWith = IOException()
        val c = coordinator()
        c.receive(proposal())
        advanceUntilIdle()
        assertEquals(JournalState.APPROVED.wire, row().state)
        assertEquals(0, probe.reads)
        api.runFailsWith = null
        c.resume()
        advanceUntilIdle()
        assertEquals(JournalState.REPORTED.wire, row().state)
        assertEquals(1, probe.reads)
    }

    @Test
    fun aCriticalToolStillPendingRunsAfterApproval() = runTest {
        var calls = 0
        registry = ToolRegistry(
            listOf(testSpec("test.critical", Risk.CRITICAL, { calls++; JsonObject(emptyMap()) }, Policy.ASK)),
        )
        settings = mapOf("test.critical" to ToolSetting(true, Policy.ASK))
        val c = coordinator()
        c.receive(proposal(tool = "test.critical"))
        advanceUntilIdle()
        c.approve("P1")
        advanceUntilIdle()
        assertEquals(1, calls)
        assertEquals(JournalState.REPORTED.wire, row().state)
    }

    @Test
    fun anOfflineReportIsRetriedByResume() = runTest {
        api.failWith = IOException()
        val c = coordinator()
        c.receive(proposal())
        advanceUntilIdle()
        assertEquals(JournalState.EXECUTED.wire, row().state)
        assertTrue(api.posted.isEmpty())
        c.resume()
        advanceUntilIdle()
        assertEquals(JournalState.REPORTED.wire, row().state)
        assertEquals(1, api.posted.size)
        assertEquals(1, probe.reads) // reported, not run again
    }

    @Test
    fun proposalExpiredEndsTheRow() = runTest {
        api.failWith = ApiException(409, "proposal_expired", "")
        coordinator().receive(proposal())
        advanceUntilIdle()
        assertEquals(JournalState.EXPIRED.wire, row().state)
        assertTrue(row().reported)
        assertNull(row().resultJson)
    }

    @Test
    fun aHangingExecutorFailsWithTimeout() = runTest {
        registry = ToolRegistry(
            listOf(testSpec("test.hang", Risk.LOW, { delay(20_000); JsonObject(emptyMap()) })),
        )
        settings = mapOf("test.hang" to ToolSetting(true, Policy.AUTO))
        coordinator().receive(proposal(tool = "test.hang"))
        advanceUntilIdle()
        val request = api.posted.single().second
        assertEquals("failed", request.status)
        assertEquals("timeout", request.result!!.jsonObject["error"]!!.jsonPrimitive.content)
    }

    @Test
    fun aSecurityExceptionIsReportedUnsupported() = runTest {
        registry = ToolRegistry(listOf(testSpec("test.perm", Risk.LOW, { throw SecurityException("secret") })))
        settings = mapOf("test.perm" to ToolSetting(true, Policy.AUTO))
        coordinator().receive(proposal(tool = "test.perm"))
        advanceUntilIdle()
        val request = api.posted.single().second
        assertEquals("unsupported", request.status)
        assertFalse(request.result.toString().contains("secret"))
    }

    @Test
    fun anOversizedResultIsBoundedBeforeReporting() = runTest {
        registry = ToolRegistry(
            listOf(testSpec("test.big", Risk.LOW, { buildJsonObject { put("blob", "x".repeat(40_000)) } })),
        )
        settings = mapOf("test.big" to ToolSetting(true, Policy.AUTO))
        coordinator().receive(proposal(tool = "test.big"))
        advanceUntilIdle()
        val result = api.posted.single().second.result!!
        assertTrue(result.toString().toByteArray().size <= ResultBounds.LIMIT_BYTES)
        assertEquals("true", result.jsonObject["truncated"]!!.jsonPrimitive.content)
    }

    @Test
    fun aCardOfAConversationOffScreenPostsANotification() = runTest {
        settings = settings + ("device.status" to ToolSetting(true, Policy.ASK))
        coordinator().receive(proposal("P1"))
        advanceUntilIdle()
        assertEquals(listOf("P1"), notifier.shown)
        assertEquals(listOf(30_000L), notifier.timeouts) // what is left of the server's window

        showing = true
        coordinator().receive(proposal("P2", tool = "device.time"))
        advanceUntilIdle()
        assertEquals(listOf("P1"), notifier.shown)
    }

    /** The gateway settles the proposal (tool.resolved) at the very moment the phone is about to show its card. */
    private fun resolvedDuring(onSetDecision: Boolean, onOpenCards: Boolean) =
        object : net.sisyphos.app.data.db.JournalDao by daos.journal {
            private suspend fun resolve() {
                daos.journal.move("P1", listOf("received"), "expired", null, null, null, now)
            }

            override suspend fun setDecision(id: String, decision: String, now: Long): Int {
                if (onSetDecision) resolve()
                return daos.journal.setDecision(id, decision, now)
            }

            override fun openCards() = kotlinx.coroutines.flow.flow {
                val rows = daos.journal.openCards().first()
                if (onOpenCards) resolve()
                emit(rows)
            }
        }

    @Test
    fun noNotificationForAProposalThatWasResolvedBeforeItsDecisionWasStored() = runTest {
        settings = settings + ("device.status" to ToolSetting(true, Policy.ASK))
        coordinator(resolvedDuring(onSetDecision = true, onOpenCards = false)).receive(proposal("P1"))
        advanceUntilIdle()
        assertEquals(JournalState.EXPIRED.wire, row().state)
        assertTrue(notifier.shown.isEmpty())
    }

    @Test
    fun noNotificationOnBackgroundForACardResolvedWhileTheListWasRead() = runTest {
        settings = settings + ("device.status" to ToolSetting(true, Policy.ASK))
        showing = true
        val c = coordinator(resolvedDuring(onSetDecision = false, onOpenCards = true))
        c.receive(proposal("P1"))
        advanceUntilIdle()
        c.onBackground()
        advanceUntilIdle()
        assertTrue(notifier.shown.isEmpty())
    }

    @Test
    fun aDeletedConversationDropsItsJournalRowsAndCancelsTheirNotifications() = runTest {
        settings = settings + ("device.status" to ToolSetting(true, Policy.ASK))
        val c = coordinator()
        c.receive(proposal("P1"))
        advanceUntilIdle()
        val after = c.onConversationDeleted("C1")
        assertTrue(daos.journal.rows.value.isEmpty())
        assertTrue(notifier.cancelled.isEmpty()) // not before the commit
        after()
        assertEquals(listOf("P1"), notifier.cancelled)
    }

    @Test
    fun goingToTheBackgroundNotifiesOpenCards() = runTest {
        settings = settings + ("device.status" to ToolSetting(true, Policy.ASK))
        showing = true
        val c = coordinator()
        c.receive(proposal())
        advanceUntilIdle()
        assertTrue(notifier.shown.isEmpty())
        c.onBackground()
        advanceUntilIdle()
        assertEquals(listOf("P1"), notifier.shown)
    }

    @Test
    fun goingToTheBackgroundExpiresACardPastItsDeadline() = runTest {
        settings = settings + ("device.status" to ToolSetting(true, Policy.ASK))
        showing = true
        val c = coordinator()
        c.receive(proposal())
        advanceUntilIdle()
        now += 31_000
        c.onBackground()
        advanceUntilIdle()
        assertTrue(notifier.shown.isEmpty())
        assertEquals(JournalState.EXPIRED.wire, row().state)
    }

    @Test
    fun windowMsUsesTheServerClockAndClamps() {
        val ts = "2026-12-22T10:00:00.000Z"
        assertEquals(30_000L, ProposalCoordinator.windowMs(ts, "2026-12-22T10:00:30.000Z"))
        assertEquals(180_000L, ProposalCoordinator.windowMs(ts, "2026-12-22T10:15:00.000Z"))
        assertEquals(0L, ProposalCoordinator.windowMs(ts, "2026-12-22T09:00:00.000Z"))
        assertEquals(30_000L, ProposalCoordinator.windowMs("garbage", "nope"))
    }
}
