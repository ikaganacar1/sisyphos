package net.sisyphos.app.data

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import net.sisyphos.app.data.db.JournalEntity
import net.sisyphos.app.data.db.MessageEntity
import net.sisyphos.app.data.db.RunEntity
import net.sisyphos.app.net.api.AlertLevel
import net.sisyphos.app.net.api.ApiException
import net.sisyphos.app.net.api.ModelState
import net.sisyphos.app.net.api.RunDto
import net.sisyphos.app.net.events.EventEnvelope
import net.sisyphos.app.net.events.RunErrorData
import net.sisyphos.app.net.events.ToolProposalData
import net.sisyphos.app.net.events.ToolResolvedData
import net.sisyphos.app.tools.ToolEvents
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RoomEventSinkTest {
    private val smile = "\uD83D\uDE00"
    private val fakes = Fakes()
    private val refresher = FakeRefresher()
    private val deleted = DeletedConversations()
    private val models = ModelsState()
    private val alerts = AlertsState()
    private val finished = mutableListOf<Pair<String?, RunErrorData?>>()
    private val raised = mutableListOf<ActiveAlert>()
    private val resolved = mutableListOf<String>()
    private lateinit var sink: RoomEventSink
    private val toolCalls = mutableListOf<String>()
    private var failRecord = false

    /** Records into the fake journal like the coordinator does; can fail after writing, to prove the rollback. */
    private val toolEvents = object : ToolEvents {
        override suspend fun record(data: ToolProposalData, eventTs: String, conversationId: String): Boolean {
            val row = JournalEntity(
                proposalId = data.proposalId, runId = data.runId, conversationId = conversationId,
                assistantMessageId = data.assistantMessageId, tool = data.tool, argsJson = "{}", risk = "low",
                reason = "", forcedAsk = false, state = "received", receivedAt = 1, deadlineAt = 2, updatedAt = 1,
            )
            val fresh = fakes.journal.insertIgnore(row) != -1L
            if (failRecord) error("boom")
            return fresh
        }

        override suspend fun recordResolved(data: ToolResolvedData) {
            toolCalls += "recorded:${data.proposalId}:${data.status}"
        }

        override suspend fun onConversationDeleted(conversationId: String): () -> Unit {
            val ids = fakes.journal.proposalIdsIn(conversationId)
            fakes.journal.deleteByConversation(conversationId)
            return { toolCalls += "cancelled:${ids.joinToString()}" }
        }

        override suspend fun onSyncReset() = fakes.history.clear()
        override fun afterSyncReset() {
            toolCalls += "afterReset"
        }

        override fun process(proposalId: String) {
            toolCalls += "process:$proposalId"
        }

        override fun resolved(proposalId: String) {
            toolCalls += "resolved:$proposalId"
        }

        override fun onConnected() {
            toolCalls += "connected"
        }
    }

    private val notifier = object : EventNotifier {
        override fun onAlert(alert: ActiveAlert) {
            raised += alert
        }

        override fun onAlertResolved(alertId: String) {
            resolved += alertId
        }

        override fun onRunFinished(conversationId: String?, assistantMessageId: String, error: RunErrorData?) {
            finished += conversationId to error
        }
    }

    @Before
    fun setUp() {
        val scope = TestScope(UnconfinedTestDispatcher())

        sink = RoomEventSink(
            fakes.tx, fakes.messages, fakes.runs, fakes.sync, fakes.conversations, fakes.history, fakes.drafts, deleted, refresher, models,
            alerts, notifier, scope, toolEvents,
        )
    }

    private fun envelope(seq: Long, type: String, data: String) =
        EventEnvelope.parse("""{"seq":$seq,"ts":"2026-12-22T10:00:00Z","type":"$type","data":$data}""")

    private suspend fun feed(seq: Long, type: String, data: String) {
        val env = envelope(seq, type, data)
        sink.apply(env, env.decode())
    }

    private suspend fun seedAnswer(text: String = "", status: String = "pending") {
        fakes.messages.upsert(
            MessageEntity("a1", "c1", "assistant", text, status, "m", runId = "r1", createdAt = "2026-12-22T10:00:00Z"),
        )
        fakes.runs.upsert(RunEntity("r1", "c1", "a1", "queued", "", "queued"))
    }

    private fun quote(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    private suspend fun feedDelta(seq: Long, offset: Int, text: String) =
        feed(
            seq, "run.delta",
            """{"run_id":"r1","assistant_message_id":"a1","offset":$offset,"text":${quote(text)}}""",
        )

    @Test
    fun aStatusThatOutrunsThePostAnswerIsKeptInAShadowRun() = runTest {
        // measured live: an image message's queued/loading_model events arrived before the 202 created any row
        feed(1, "run.status", """{"run_id":"r1","assistant_message_id":"a1","stage":"queued","detail":"Fotoğraf için q kullanılacak."}""")
        feed(2, "run.status", """{"run_id":"r1","assistant_message_id":"a1","stage":"loading_model","detail":"Model yükleniyor."}""")
        val shadow = fakes.runs.get("r1")!!
        assertEquals("loading_model", shadow.stage)
        assertEquals("running", shadow.state)
        assertEquals("", shadow.conversationId) // the POST answer fills it in
        assertEquals("a1", shadow.assistantMessageId)
    }

    @Test
    fun deltasMergeInCodePointsAndAdvanceLastSeq() = runTest {
        seedAnswer()
        feedDelta(1, 0, "a$smile")
        feedDelta(2, 2, "b")
        assertEquals("a${smile}b", fakes.messages.get("a1")!!.text)
        assertEquals(2L, sink.lastSeq())
    }

    @Test
    fun overlappingAndReplayedDeltasAreIdempotent() = runTest {
        seedAnswer()
        feedDelta(1, 0, "hello")
        feedDelta(2, 3, "lo world") // overlaps two code points
        assertEquals("hello world", fakes.messages.get("a1")!!.text)
        feedDelta(2, 3, "lo world BAD") // same seq again: ignored entirely
        assertEquals("hello world", fakes.messages.get("a1")!!.text)
        feedDelta(1, 0, "hello") // an older seq
        assertEquals(2L, sink.lastSeq())
    }

    @Test
    fun aGapFetchesTheRunAndContinues() = runTest {
        seedAnswer("ab")
        refresher.run = RunDto("r1", textSoFar = "abcd${smile}")
        feedDelta(5, 5, "ef") // local length 2, saved text has 5 code points: offset 5 now fits
        assertEquals(listOf("run:r1"), refresher.calls)
        assertEquals("abcd${smile}ef", fakes.messages.get("a1")!!.text)
        assertEquals(5L, sink.lastSeq())
    }

    @Test
    fun aGapThatTheSavedTextAlreadyCoversKeepsTheSavedText() = runTest {
        seedAnswer("ab")
        refresher.run = RunDto("r1", textSoFar = "abcdef")
        feedDelta(5, 4, "ef")
        assertEquals("abcdef", fakes.messages.get("a1")!!.text)
    }

    @Test
    fun aFailedResyncReadLeavesLastSeqAlone() = runTest {
        seedAnswer("ab")
        refresher.failFetch = java.io.IOException("offline")
        try {
            feedDelta(5, 9, "x")
            throw AssertionError("expected the IOException to propagate")
        } catch (_: java.io.IOException) {
        }
        assertNull(sink.lastSeq())
        assertEquals("ab", fakes.messages.get("a1")!!.text)
    }

    @Test
    fun aVanishedRunIsSkippedButTheSeqAdvances() = runTest {
        seedAnswer("ab")
        refresher.failFetch = ApiException(404, "run_not_found", "yok")
        feedDelta(5, 9, "x")
        assertEquals("ab", fakes.messages.get("a1")!!.text)
        assertEquals(5L, sink.lastSeq())
    }

    @Test
    fun deltaForAnUnknownMessageOnlyAdvancesTheSeq() = runTest {
        feedDelta(3, 0, "x")
        assertNull(fakes.messages.get("a1"))
        assertEquals(3L, sink.lastSeq())
    }

    @Test
    fun statusUpdatesTheRunAndSourcesTheMessage() = runTest {
        seedAnswer()
        feed(1, "run.status", """{"run_id":"r1","assistant_message_id":"a1","stage":"searching","detail":"web"}""")
        assertEquals("searching", fakes.runs.get("r1")!!.stage)
        assertEquals("web", fakes.runs.get("r1")!!.detail)
        assertEquals("running", fakes.runs.get("r1")!!.state)
        feed(
            2, "run.sources",
            """{"run_id":"r1","assistant_message_id":"a1","sources":""" +
                """[{"n":1,"title":"T","url":"https://x.test/","domain":"x.test","read_status":"full"}]}""",
        )
        val sources = decodeSources(fakes.messages.get("a1")!!.sourcesJson)
        assertEquals(1, sources.size)
        assertEquals("x.test", sources[0].domain)
    }

    @Test
    fun theDoctorsReportGoesToItsAnswerAndGrows() = runTest {
        seedAnswer()
        fun health(checks: String) = """{"run_id":"r1","assistant_message_id":"a1","health":{"at":"2026-12-22 21:04:00","checks":$checks}}"""
        feed(1, "run.health", health("[]"))
        assertEquals("21:04", decodeHealth(fakes.messages.get("a1")!!.healthJson)!!.at!!.substring(11, 16))
        feed(2, "run.health", health("""["ağ"]"""))
        assertEquals(listOf("ağ"), decodeHealth(fakes.messages.get("a1")!!.healthJson)!!.checks)
        feed(3, "run.health", """{"run_id":"r9","assistant_message_id":"a9","health":{}}""") // before the 202
        assertEquals("", fakes.runs.get("r9")!!.conversationId)
        assertEquals(3L, sink.lastSeq())
    }

    @Test
    fun doneSetsStatusKeepsFinishReasonAndRefreshes() = runTest {
        seedAnswer("partial")
        refresher.open = "c1"
        feed(1, "run.done", """{"run_id":"r1","assistant_message_id":"a1","usage":null,"finish_reason":"length"}""")
        val m = fakes.messages.get("a1")!!
        assertEquals("done", m.status)
        assertEquals("length", m.finishReason)
        assertEquals("done", fakes.runs.get("r1")!!.state)
        assertEquals("done", fakes.runs.get("r1")!!.stage)
        assertTrue("conv:c1" in refresher.calls)
        assertTrue("models" in refresher.calls)
        assertEquals(listOf<Pair<String?, RunErrorData?>>("c1" to null), finished)
    }

    @Test
    fun errorAndCancelSetTheStatusAndTheError() = runTest {
        seedAnswer("partial")
        feed(
            1, "run.error",
            """{"run_id":"r1","assistant_message_id":"a1","code":"stream_interrupted","message":"x"}""",
        )
        var m = fakes.messages.get("a1")!!
        assertEquals("error", m.status)
        assertEquals("stream_interrupted", m.errorCode)
        assertEquals("partial", m.text)
        assertEquals("error", fakes.runs.get("r1")!!.state)

        seedAnswer("x")
        feed(2, "run.error", """{"run_id":"r1","assistant_message_id":"a1","code":"cancelled","message":"İptal"}""")
        m = fakes.messages.get("a1")!!
        assertEquals("cancelled", m.status)
        assertEquals("cancelled", fakes.runs.get("r1")!!.state)
        assertEquals("cancelled", finished.last().second!!.code)
    }

    @Test
    fun runEndingForAnUnknownMessageRefreshesTheOpenConversation() = runTest {
        refresher.open = "c9"
        feed(1, "run.done", """{"run_id":"rX","assistant_message_id":"aX","finish_reason":"stop"}""")
        assertTrue("conv:c9" in refresher.calls)
        assertEquals(1L, sink.lastSeq())
    }

    @Test
    fun conversationUpdatedRefreshesThatConversation() = runTest {
        feed(1, "conversation.updated", """{"conversation_id":"c2"}""")
        assertEquals(listOf("conv:c2"), refresher.calls)
    }

    @Test
    fun conversationDeletedDropsTheConversationAndEverythingOfIt() = runTest {
        fakes.conversations.upsert(net.sisyphos.app.data.db.ConversationEntity("c1", "T", null, "t", "u"))
        fakes.conversations.upsert(net.sisyphos.app.data.db.ConversationEntity("c2", "T", null, "t", "u"))
        seedAnswer(text = "cevap", status = "done")
        fakes.messages.upsert(MessageEntity("m2", "c2", "user", "x", "done", null, createdAt = "t"))
        fakes.history.insert(net.sisyphos.app.data.db.HistoryMarkEntity("c1"))
        feed(1, "tool.proposal", """{"proposal_id":"P1","run_id":"r1","conversation_id":"c1","assistant_message_id":"a1","tool":"device.time"}""")
        toolCalls.clear()

        feed(2, "conversation.deleted", """{"conversation_id":"c1"}""")

        assertNull(fakes.conversations.get("c1"))
        assertNull(fakes.messages.get("a1"))
        assertNull(fakes.runs.get("r1"))
        assertNull(fakes.journal.get("P1"))
        assertFalse(fakes.history.isComplete("c1"))
        assertEquals(listOf("cancelled:P1"), toolCalls.filter { it.startsWith("cancelled") })
        // the other conversation is untouched, and the cursor moved on
        assertTrue(fakes.conversations.get("c2") != null)
        assertTrue(fakes.messages.get("m2") != null)
        assertEquals(2L, sink.lastSeq())
    }

    @Test
    fun conversationDeletedMovesWhatTheServerHasNotAcceptedToTheNewChatsDraftAndDropsTheRow() = runTest {
        fakes.conversations.upsert(net.sisyphos.app.data.db.ConversationEntity("c1", "T", null, "t", "u"))
        seedAnswer(text = "cevap", status = "done")
        fakes.messages.upsert(
            MessageEntity("K1", "c1", "user", "yazdım", "sending", null, createdAt = "t1", clientMsgId = "K1", external = true),
        )
        fakes.messages.upsert(
            MessageEntity("K2", "c1", "user", "olmadı", "send_failed", null, createdAt = "t2", clientMsgId = "K2"),
        )
        fakes.drafts.upsert(net.sisyphos.app.data.db.DraftEntity("c1", "yarısı", false, 1))
        fakes.drafts.upsert(net.sisyphos.app.data.db.DraftEntity("", "eski", false, 1))
        val signals = mutableListOf<ConversationGone>()
        val collector = launch(kotlinx.coroutines.Dispatchers.Unconfined) { deleted.gone.collect { signals += it } }

        feed(1, "conversation.deleted", """{"conversation_id":"c1"}""")

        assertNull(fakes.messages.get("a1"))
        assertNull(fakes.messages.get("K1")) // no half-dead conversation: the rows go ...
        assertNull(fakes.messages.get("K2"))
        assertNull(fakes.conversations.get("c1"))
        // ... and what was typed lands after what the new chat already holds, oldest first, then the draft itself
        assertEquals("eski\n\nyazdım\n\nolmadı\n\nyarısı", fakes.drafts.get("")!!.text)
        assertTrue(fakes.drafts.get("")!!.external) // as the sent text was marked
        assertNull(fakes.drafts.get("c1"))
        assertEquals(listOf(ConversationGone("c1", movedText = true)), signals) // the open screen is told explicitly
        assertTrue(deleted.isDeleted("c1"))
        collector.cancel()
    }

    @Test
    fun conversationDeletedWithNothingUnsentSaysSoAndLeavesTheNewChatsDraftAlone() = runTest {
        fakes.conversations.upsert(net.sisyphos.app.data.db.ConversationEntity("c1", "T", null, "t", "u"))
        val signals = mutableListOf<ConversationGone>()
        val collector = launch(kotlinx.coroutines.Dispatchers.Unconfined) { deleted.gone.collect { signals += it } }
        feed(1, "conversation.deleted", """{"conversation_id":"c1"}""")
        assertEquals(listOf(ConversationGone("c1", movedText = false)), signals)
        assertNull(fakes.drafts.get(""))
        collector.cancel()
    }

    @Test
    fun anOlderGatewayThatNeverSendsConversationDeletedChangesNothing() = runTest {
        // an unknown type is skipped but still advances the cursor
        fakes.conversations.upsert(net.sisyphos.app.data.db.ConversationEntity("c1", "T", null, "t", "u"))
        feed(1, "conversation.removed", """{"conversation_id":"c1"}""")
        assertTrue(fakes.conversations.get("c1") != null)
    }

    @Test
    fun modelEventsGoToTheInMemoryState() = runTest {
        feed(1, "model.state", """{"name":"qwen","state":"loading"}""")
        assertEquals(ModelState.LOADING, models.models.value.single().state)
        feed(2, "model.loading", """{"name":"qwen","state":"loading","stage":"Ağırlıklar okunuyor","elapsed_s":4.5}""")
        assertEquals("Ağırlıklar okunuyor", models.models.value.single().loadingStage)
        feed(3, "model.state", """{"name":"qwen","state":"ready"}""")
        val m = models.models.value.single()
        assertEquals(ModelState.READY, m.state)
        assertNull(m.loadingStage)
        assertTrue("models" in refresher.calls)
        assertEquals(3L, sink.lastSeq())
    }

    @Test
    fun alertsGoToTheInMemoryStateAndTheNotifier() = runTest {
        feed(1, "monitor.alert", """{"alert_id":"al1","level":"critical","title":"GPU sıcak","body":"91 C"}""")
        assertEquals(listOf("al1"), alerts.alerts.value.map { it.id })
        assertEquals(AlertLevel.CRITICAL, raised.single().level)
        feed(2, "monitor.resolved", """{"alert_id":"al1","level":"critical","title":"GPU sıcak","body":""}""")
        assertTrue(alerts.alerts.value.isEmpty())
        assertEquals(listOf("al1"), resolved)
    }

    @Test
    fun unknownEventsAndToolProposalsOnlyAdvanceTheSeq() = runTest {
        feed(7, "tool.proposal", """{"proposal_id":"p1"}""")
        feed(8, "future.thing", "{}")
        assertEquals(8L, sink.lastSeq())
        assertTrue(fakes.messages.rows.value.isEmpty())
    }

    @Test
    fun syncResetJumpsToLatestSeqAndReloads() = runTest {
        refresher.open = "c1"
        feed(1, "run.status", """{"run_id":"r1","assistant_message_id":"a1","stage":"queued","detail":""}""")
        feed(2, "sync.reset", """{"latest_seq":900}""")
        assertEquals(900L, sink.lastSeq())
        assertEquals(listOf("list", "conv:c1", "models", "alerts"), refresher.calls)
        sink.reset(1000)
        assertEquals(1000L, sink.lastSeq())
    }

    @Test
    fun aThrowingEventLeavesNoPartialWrite() = runTest {
        seedAnswer("ab")
        val before = fakes.messages.rows.value
        refresher.failFetch = java.io.IOException("x")
        runCatching { feedDelta(4, 9, "z") }
        assertFalse(fakes.sync.value == 4L)
        assertEquals(before, fakes.messages.rows.value)
    }

    // ---- findings 3, 4 (events that outrun the 202, lost gaps) ----

    @Test
    fun sourcesAndDeltasForAnUnknownMessageLeaveAShadowRunForCommit() = runTest {
        feed(1, "run.sources", """{"run_id":"r9","assistant_message_id":"a9","sources":[]}""")
        val run = fakes.runs.get("r9")!!
        assertEquals("", run.conversationId)
        assertEquals("running", run.state)
        feed(2, "run.delta", """{"run_id":"r8","assistant_message_id":"a8","offset":0,"text":"x"}""")
        assertEquals("", fakes.runs.get("r8")!!.conversationId)
        assertEquals(2L, sink.lastSeq())
        assertTrue(refresher.calls.none { it == "conv:" })
    }

    @Test
    fun doneAndErrorForAnUnknownRunWriteATerminalShadowAndNeverRefreshABlankConversation() = runTest {
        feed(1, "run.done", """{"run_id":"r9","assistant_message_id":"a9","finish_reason":"stop"}""")
        assertEquals("done", fakes.runs.get("r9")!!.state)
        assertEquals("", fakes.runs.get("r9")!!.conversationId)
        feed(2, "run.error", """{"run_id":"r8","assistant_message_id":"a8","code":"boom","message":"x"}""")
        assertEquals("error", fakes.runs.get("r8")!!.state)
        feed(3, "run.error", """{"run_id":"r7","assistant_message_id":"a7","code":"cancelled","message":""}""")
        assertEquals("cancelled", fakes.runs.get("r7")!!.state)
        assertTrue(refresher.calls.none { it == "conv:" })
        assertEquals(listOf<String?>(null, null, null), finished.map { it.first })
    }

    @Test
    fun aLateStatusDoesNotReviveAFinishedShadowRun() = runTest {
        feed(1, "run.done", """{"run_id":"r9","assistant_message_id":"a9"}""")
        feed(2, "run.status", """{"run_id":"r9","assistant_message_id":"a9","stage":"generating","detail":""}""")
        assertEquals("done", fakes.runs.get("r9")!!.state)
    }

    @Test
    fun aFailedReloadAfterSyncResetKeepsTheFlagAndTheNextConnectRepeatsIt() = runTest {
        refresher.open = "c1"
        refresher.failList = java.io.IOException("offline")
        sink.reset(500)
        assertEquals(500L, sink.lastSeq())
        assertTrue(fakes.sync.needsResync)
        // events that arrive meanwhile advance the cursor but keep the flag
        feed(501, "conversation.updated", """{"conversation_id":"c1"}""")
        assertTrue(fakes.sync.needsResync)
        refresher.failList = null
        refresher.calls.clear()
        sink.onConnected()
        assertEquals(listOf("list", "conv:c1", "models", "alerts"), refresher.calls)
        assertFalse(fakes.sync.needsResync)
        refresher.calls.clear()
        sink.onConnected() // nothing left to do
        assertTrue(refresher.calls.isEmpty())
    }

    @Test
    fun syncResetReloadsTheConversationsOfRunsThatWereStillActive() = runTest {
        fakes.runs.upsert(RunEntity("r5", "c5", "a5", "generating", "", "running"))
        refresher.open = "c1"
        sink.reset(10)
        assertEquals(listOf("list", "conv:c1", "conv:c5", "models", "alerts"), refresher.calls)
    }

    @Test
    fun aDeltaGapWhoseRunIsGoneSchedulesAConversationReload() = runTest {
        seedAnswer("ab")
        refresher.failFetch = ApiException(404, "run_not_found", "x")
        feedDelta(4, 9, "z")
        assertEquals(listOf("run:r1", "conv:c1"), refresher.calls)
        assertEquals(4L, sink.lastSeq())
    }

    @Test
    fun anEmptyLogIsARealCursorAndNotFirstRun() = runTest {
        assertNull(sink.lastSeq())
        sink.reset(0)
        assertEquals(0L, sink.lastSeq())
    }

    @Test
    fun aSeqGapIsNotALoss() = runTest {
        // plan P4a T5: device-scoped events leave holes in the sequence; the phone must not treat them as loss
        feed(1, "conversation.updated", """{"conversation_id":"c"}""")
        refresher.calls.clear()
        feed(7, "conversation.updated", """{"conversation_id":"c"}""")
        assertEquals(7L, sink.lastSeq())
        assertFalse(fakes.sync.needsResync)
        assertEquals(listOf("conv:c"), refresher.calls) // only the event's own refresh, no resync
    }

    @Test
    fun toolEventsAdvanceLastSeq() = runTest {
        feed(2, "tool.proposal", """{"proposal_id":"P1","run_id":"R1","tool":"device.status","args":{}}""")
        assertEquals(2L, sink.lastSeq())
    }

    private val proposal =
        """{"proposal_id":"P1","run_id":"r1","assistant_message_id":"a1","tool":"device.time","args":{},""" +
            """"expires_at":"2026-12-22T10:00:30Z"}"""

    @Test
    fun aToolProposalIsRecordedInTheSameTransactionAsLastSeq() = runTest {
        seedAnswer()
        feedDelta(1, 0, "x")
        failRecord = true
        try {
            feed(2, "tool.proposal", proposal)
            org.junit.Assert.fail("expected the failure to propagate")
        } catch (_: IllegalStateException) {
        }
        assertEquals(1L, sink.lastSeq())
        assertTrue(fakes.journal.rows.value.isEmpty())
        assertTrue(toolCalls.isEmpty())
    }

    @Test
    fun aRecordedProposalIsProcessedAfterTheCommit() = runTest {
        seedAnswer()
        feed(1, "tool.proposal", proposal)
        assertEquals("c1", fakes.journal.get("P1")!!.conversationId)
        assertEquals(listOf("process:P1"), toolCalls)
    }

    @Test
    fun aReplayedProposalIsNotProcessedAgain() = runTest {
        seedAnswer()
        feed(1, "tool.proposal", proposal)
        feed(1, "tool.proposal", proposal) // same seq
        feed(2, "tool.proposal", proposal) // a new seq for a known proposal: the journal says "known"
        assertEquals(listOf("process:P1"), toolCalls)
        assertEquals(1, fakes.journal.rows.value.size)
    }

    @Test
    fun toolResolvedIsRecorded() = runTest {
        feed(1, "tool.resolved", """{"proposal_id":"P1","run_id":"r1","status":"timeout"}""")
        assertEquals(listOf("recorded:P1:timeout", "resolved:P1"), toolCalls)
    }

    @Test
    fun syncResetForgetsHistoryMarks() = runTest {
        fakes.history.insert(net.sisyphos.app.data.db.HistoryMarkEntity("c1"))
        feed(5, "sync.reset", """{"latest_seq":40}""")
        assertFalse(fakes.history.isComplete("c1"))
        assertEquals(40L, sink.lastSeq())
    }

    @Test
    fun syncResetAsksTheToolSideToRecoverMissedProposalsAfterTheCommit() = runTest {
        feed(5, "sync.reset", """{"latest_seq":40}""")
        assertTrue("afterReset" in toolCalls)
    }
}
