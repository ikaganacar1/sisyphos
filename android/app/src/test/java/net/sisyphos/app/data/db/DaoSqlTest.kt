package net.sisyphos.app.data.db

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import net.sisyphos.app.tools.JournalState
import net.sisyphos.app.tools.moveTo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The DAO queries that the JVM fakes stand in for, run against real SQLite. Above all the compare-and-set moves of
 * the tool journal: a tool must never run twice or without authorization, and that rests on these statements.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DaoSqlTest {
    private lateinit var db: SisyphosDb

    @Before
    fun open() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), SisyphosDb::class.java)
            .allowMainThreadQueries().build()
    }

    @After
    fun close() = db.close()

    private fun journal(id: String = "p1", state: String = "received", decision: String? = null, tool: String = "device.time") =
        JournalEntity(
            proposalId = id, runId = "r1", conversationId = "c1", assistantMessageId = "a1", tool = tool,
            argsJson = "{}", risk = "low", reason = "why", forcedAsk = false, decision = decision, state = state,
            receivedAt = 1_000, deadlineAt = 2_000, updatedAt = 1_000,
        )

    private fun message(
        id: String, conversation: String = "c1", status: String = "done", createdAt: String = "2026-12-22T10:00:00.000Z",
        errorCode: String? = null, web: Boolean = false, external: Boolean = false, sources: String = "[]",
    ) = MessageEntity(
        id, conversation, "user", "text-$id", status, null, sourcesJson = sources, createdAt = createdAt,
        errorCode = errorCode, web = web, external = external,
    )

    // ---- the tool journal ----

    @Test
    fun aReplayedProposalNeverCreatesASecondRow() = runBlocking {
        assertEquals(1L, db.journal().insertIgnore(journal()).coerceAtMost(1))
        assertEquals(-1L, db.journal().insertIgnore(journal(state = "executed")))
        assertEquals("received", db.journal().get("p1")!!.state)
    }

    @Test
    fun aMoveChangesTheRowOnlyFromAllowedStates() = runBlocking {
        val dao = db.journal()
        dao.insertIgnore(journal())
        assertFalse(dao.moveTo("p1", JournalState.EXECUTING, now = 5)) // received may not jump to executing
        assertEquals("received", dao.get("p1")!!.state)
        assertTrue(dao.moveTo("p1", JournalState.APPROVED, now = 6, decision = "auto"))
        assertTrue(dao.moveTo("p1", JournalState.EXECUTING, now = 7))
        val executing = dao.get("p1")!!
        assertEquals("executing", executing.state)
        assertEquals("auto", executing.decision) // COALESCE keeps the decision when the move brings none
        assertEquals(7L, executing.updatedAt)
        assertFalse(dao.moveTo("p1", JournalState.APPROVED, now = 8)) // never back
        assertFalse(dao.moveTo("p1", JournalState.EXPIRED, now = 8)) // an executing row cannot expire
        assertTrue(dao.moveTo("p1", JournalState.EXECUTED, now = 9, reportStatus = "ok", resultJson = "{\"v\":1}"))
        val executed = dao.get("p1")!!
        assertEquals("ok", executed.reportStatus)
        assertEquals("{\"v\":1}", executed.resultJson)
        assertFalse(dao.moveTo("p1", JournalState.EXECUTING, now = 10)) // an executed tool never runs again
    }

    @Test
    fun ofManyRacersOnlyOneWinsTheMoveToExecuting() = runBlocking {
        db.journal().insertIgnore(journal(state = "approved"))
        val results = List(16) { async(Dispatchers.IO) { db.journal().moveTo("p1", JournalState.EXECUTING, now = 1) } }
            .awaitAll()
        assertEquals(1, results.count { it })
    }

    @Test
    fun aDecisionIsSetOnceAndOnlyWhileReceived() = runBlocking {
        val dao = db.journal()
        dao.insertIgnore(journal())
        assertEquals(1, dao.setDecision("p1", "ask", 5))
        assertEquals(0, dao.setDecision("p1", "auto", 6)) // a second decision loses
        assertEquals("ask", dao.get("p1")!!.decision)
        dao.insertIgnore(journal("p2", state = "approved"))
        assertEquals(0, dao.setDecision("p2", "auto", 6))
        assertNull(dao.get("p2")!!.decision)
    }

    @Test
    fun forcedAskIsMarkedOnlyOnAReceivedRow() = runBlocking {
        val dao = db.journal()
        dao.insertIgnore(journal())
        dao.insertIgnore(journal("p2", state = "executing"))
        assertEquals(1, dao.markForcedAsk("p1", 5))
        assertEquals(0, dao.markForcedAsk("p2", 5))
        assertTrue(dao.get("p1")!!.forcedAsk)
        assertFalse(dao.get("p2")!!.forcedAsk)
    }

    @Test
    fun reportedClearsTheResultOnlyInReportableStates() = runBlocking {
        val dao = db.journal()
        dao.insertIgnore(journal("p1", state = "reported").copy(resultJson = "{}"))
        dao.insertIgnore(journal("p2", state = "executed").copy(resultJson = "{}"))
        dao.markReported("p1", 5)
        dao.markReported("p2", 5)
        assertTrue(dao.get("p1")!!.reported)
        assertNull(dao.get("p1")!!.resultJson)
        assertFalse(dao.get("p2")!!.reported) // still has to be reported
        assertEquals("{}", dao.get("p2")!!.resultJson)
    }

    @Test
    fun unfinishedAndOpenCardsAndClearFinished() = runBlocking {
        val dao = db.journal()
        dao.insertIgnore(journal("recv-ask", "received", "ask"))
        dao.insertIgnore(journal("recv-auto", "received", "auto"))
        dao.insertIgnore(journal("exec", "executing"))
        dao.insertIgnore(journal("done", "reported").copy(reported = true))
        dao.insertIgnore(journal("old", "expired"))
        dao.insertIgnore(journal("denied-open", "denied").copy(reportStatus = "denied", reported = false))
        dao.insertIgnore(journal("denied-quiet", "denied"))
        assertEquals(
            setOf("recv-ask", "recv-auto", "exec", "denied-open"),
            dao.unfinished().map { it.proposalId }.toSet(),
        )
        assertEquals(listOf("recv-ask"), dao.openCards().first().map { it.proposalId })
        dao.clearFinished()
        assertEquals(
            setOf("recv-ask", "recv-auto", "exec", "denied-open"),
            dao.recent(50).first().map { it.proposalId }.toSet(),
        )
    }

    @Test
    fun theHourlyQuotaCountsReceiptsAndSurvivesClearFinished() = runBlocking {
        val dao = db.journal()
        dao.insertQuota(QuotaEntity("p1", 1_000))
        dao.insertQuota(QuotaEntity("p1", 9_999)) // a replay is ignored
        dao.insertQuota(QuotaEntity("p2", 2_000))
        dao.insertQuota(QuotaEntity("p3", 100))
        assertEquals(2, dao.receivedSince(500, "none"))
        assertEquals(1, dao.receivedSince(500, "p1")) // the proposal asking is not counted against itself
        dao.insertIgnore(journal("p1", "reported").copy(reported = true))
        dao.clearFinished()
        assertEquals(2, dao.receivedSince(500, "none"))
        dao.pruneQuota(1_500)
        assertEquals(1, dao.receivedSince(0, "none"))
    }

    @Test
    fun sameCallAndOkResultQueries() = runBlocking {
        val dao = db.journal()
        dao.insertIgnore(journal("p1", "reported", tool = "web.read").copy(reportStatus = "ok", argsJson = "{\"u\":1}"))
        dao.insertIgnore(journal("p2", "received", tool = "web.read").copy(argsJson = "{\"u\":1}"))
        dao.insertIgnore(journal("p3", "reported", tool = "device.time").copy(reportStatus = "failed"))
        assertEquals(1, dao.sameCallInRun("r1", "web.read", "{\"u\":1}", "p2"))
        assertEquals(0, dao.sameCallInRun("r1", "web.read", "{\"u\":2}", "p2"))
        assertEquals(1, dao.okResultsOf("c1", listOf("web.read", "device.time")))
        assertEquals(0, dao.okResultsOf("c1", listOf("device.time")))
        dao.deleteByConversation("c1")
        assertNull(dao.get("p1"))
    }

    // ---- messages ----

    @Test
    fun resumableTakesSendingAndNetworkFailuresOldestFirst() = runBlocking {
        val dao = db.messages()
        dao.upsertAll(
            listOf(
                message("late", status = "sending", createdAt = "2026-12-22T10:00:02.000Z"),
                message("net", status = "send_failed", errorCode = "network", createdAt = "2026-12-22T10:00:01.000Z"),
                message("refused", status = "send_failed", errorCode = "conversation_busy"),
                message("ok", status = "done"),
            ),
        )
        assertEquals(listOf("net", "late"), dao.resumable().map { it.id })
        assertEquals(listOf("late"), dao.sending().map { it.id })
        assertEquals(setOf("c1"), dao.conversationIdsWithUnsent().toSet())
    }

    @Test
    fun anExternalWebOrSourcedMessageTaintsTheConversation() = runBlocking {
        val dao = db.messages()
        dao.upsert(message("1"))
        assertEquals(0, dao.untrustedIn("c1"))
        dao.upsert(message("t").copy(tainted = true))
        assertEquals(1, dao.untrustedIn("c1"))
        dao.delete("t")
        dao.upsert(message("2", external = true))
        assertEquals(1, dao.untrustedIn("c1"))
        dao.upsert(message("3", web = true))
        dao.upsert(message("4", sources = "[{\"url\":\"u\"}]"))
        assertEquals(3, dao.untrustedIn("c1"))
        assertEquals(4, dao.countIn("c1"))
    }

    @Test
    fun theOldestServerMessageSkipsUnsentOnesAndLastMessagesPickTheNewest() = runBlocking {
        val dao = db.messages()
        dao.upsertAll(
            listOf(
                message("a", createdAt = "2026-12-22T10:00:05.000Z"),
                message("b", createdAt = "2026-12-22T10:00:03.000Z"),
                message("draft", status = "sending", createdAt = "2026-12-22T10:00:01.000Z"),
                message("x", conversation = "c2", createdAt = "2026-12-22T10:00:09.000Z"),
            ),
        )
        assertEquals("b", dao.oldestServerId("c1"))
        val last = dao.observeLastMessages().first().associateBy { it.conversationId }
        assertEquals("text-a", last["c1"]!!.text)
        assertEquals("text-x", last["c2"]!!.text)
        assertEquals(listOf("draft", "b", "a"), dao.observe("c1").first().map { it.id })
        dao.deleteByConversation("c1")
        assertEquals(0, dao.countIn("c1"))
    }

    @Test
    fun aDeletedConversationKeepsOnlyWhatTheServerHasNotAccepted() = runBlocking {
        val dao = db.messages()
        dao.upsertAll(
            listOf(
                message("done", status = "done"), message("pending", status = "pending"),
                message("sending", status = "sending"), message("failed", status = "send_failed"),
                message("other", conversation = "c2"),
            ),
        )
        dao.deleteAcceptedByConversation("c1")
        assertEquals(listOf("sending", "failed").sorted(), dao.observe("c1").first().map { it.id }.sorted())
        assertEquals(1, dao.countIn("c2"))
        db.journal().insertIgnore(journal("p1"))
        assertEquals(listOf("p1"), db.journal().proposalIdsIn("c1"))
        assertEquals(emptyList<String>(), db.journal().proposalIdsIn("c2"))
    }

    @Test
    fun onlyDraftsOfSendsBegunBeforeTheGivenTimeAreInFlight() = runBlocking {
        val dao = db.drafts()
        for ((key, at) in listOf("" to 1L, "c1" to 1L, "sending:a" to 5L, "sending:b" to 3L, "sending:c" to 9L)) {
            dao.upsert(DraftEntity(key, key, false, at))
        }
        assertEquals(listOf("sending:b", "sending:a"), dao.inFlightBefore(9).map { it.conversationId })
    }

    @Test
    fun draftsKeepOneRowPerKeyAndAppendWithABlankLine() = runBlocking {
        val dao = db.drafts()
        assertNull(dao.get(""))
        dao.upsert(DraftEntity("", "ilk", false, 1))
        dao.upsert(DraftEntity("", "ikinci", true, 2)) // the same key: replaced
        assertEquals("ikinci", dao.get("")!!.text)
        dao.append("", "üçüncü", false, 3)
        assertEquals("ikinci\n\nüçüncü", dao.get("")!!.text)
        assertTrue(dao.get("")!!.external) // once external, always until the draft is gone
        dao.append("c1", "yeni", false, 4)
        assertEquals("yeni", dao.get("c1")!!.text)
        dao.deleteIfText("c1", "başka") // someone typed something else since: stays
        assertEquals("yeni", dao.get("c1")!!.text)
        dao.deleteIfText("c1", "yeni")
        assertNull(dao.get("c1"))
        dao.delete("")
        assertNull(dao.get(""))
    }

    @Test
    fun unsentIsOldestFirst() = runBlocking {
        val dao = db.messages()
        dao.upsertAll(
            listOf(
                message("b", status = "send_failed", createdAt = "2026-12-22T10:00:02.000Z"),
                message("a", status = "sending", createdAt = "2026-12-22T10:00:01.000Z"),
                message("x", status = "done"),
                message("o", conversation = "c2", status = "sending"),
            ),
        )
        assertEquals(listOf("a", "b"), dao.unsentIn("c1").map { it.id })
    }

    // ---- conversations, runs, sync, history ----

    @Test
    fun conversationQueries() = runBlocking {
        val dao = db.conversations()
        fun conv(id: String, updated: String, deleted: Boolean = false) =
            ConversationEntity(id, id, null, "t", updated, deleted)
        dao.upsertAll(listOf(conv("a", "2026-12-01"), conv("b", "2026-12-20"), conv("hidden", "2026-12-21", true)))
        assertEquals(listOf("b", "a"), dao.observeVisible().first().map { it.id })
        assertEquals(setOf("b", "hidden"), dao.idsUpdatedSince("2026-12-10").toSet())
        assertEquals(mapOf("a" to "2026-12-01", "b" to "2026-12-20", "hidden" to "2026-12-21"),
            dao.stamps().associate { it.id to it.updatedAt })
        dao.setDeleted("a", true)
        assertEquals(listOf("b"), dao.observeVisible().first().map { it.id })
        dao.deleteAll(listOf("a", "b"))
        assertEquals(listOf("hidden"), dao.allIds())
    }

    @Test
    fun runSyncAndHistoryQueries() = runBlocking {
        db.runs().upsert(RunEntity("r1", "c1", "a1", "generating", "", "running"))
        db.runs().upsert(RunEntity("r2", "c1", "a2", "done", "", "done"))
        db.runs().insertIgnore(RunEntity("r1", "c1", "a1", "queued", "", "queued")) // ignored: the row exists
        assertEquals(listOf("r1"), db.runs().active().map { it.id })
        assertEquals("generating", db.runs().get("r1")!!.stage)
        assertEquals("r2", db.runs().observeForMessage("a2").first()!!.id)
        db.runs().deleteByConversation("c1")
        assertNull(db.runs().get("r1"))

        assertNull(db.sync().lastSeq()) // no row: never synced, not 0
        db.sync().upsert(SyncEntity(lastSeq = 0))
        assertEquals(0L, db.sync().lastSeq())
        db.sync().upsert(SyncEntity(lastSeq = 7, needsResync = true))
        assertTrue(db.sync().get()!!.needsResync)

        db.history().markComplete("c1")
        db.history().markComplete("c1")
        assertTrue(db.history().isComplete("c1"))
        db.history().delete("c1")
        assertFalse(db.history().isComplete("c1"))
    }
}
