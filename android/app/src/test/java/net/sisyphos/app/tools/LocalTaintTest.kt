package net.sisyphos.app.tools

import kotlinx.coroutines.test.runTest
import net.sisyphos.app.data.Fakes
import net.sisyphos.app.data.db.MessageEntity
import net.sisyphos.app.data.db.markComplete
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalTaintTest {
    private val fakes = Fakes()
    private var pages = 0
    private var older: suspend (String) -> Boolean = { pages++; false }
    private val taint = LocalTaint(
        fakes.messages, fakes.history, fakes.journal, ToolRegistry.default(FakeDeviceProbe()),
    ) { older(it) }

    private suspend fun message(id: String, sources: String = "[]", attachments: String = "[]", web: Boolean = false) =
        fakes.messages.upsert(
            MessageEntity(
                id, "c1", "user", "x", "done", null, sourcesJson = sources, attachmentsJson = attachments, web = web,
                createdAt = "2026-12-22T10:00:00.$id",
            ),
        )

    @Test
    fun aCleanCompleteHistoryIsClean() = runTest {
        message("1")
        fakes.history.markComplete("c1")
        assertFalse(taint.isTainted("c1"))
    }

    @Test
    fun aMessageWithSourcesTaints() = runTest {
        fakes.history.markComplete("c1")
        message("1", sources = """[{"url":"u"}]""")
        assertTrue(taint.isTainted("c1"))
    }

    @Test
    fun anAttachmentTaints() = runTest {
        fakes.history.markComplete("c1")
        message("1", attachments = """["up1"]""")
        assertTrue(taint.isTainted("c1"))
    }

    @Test
    fun aWebSendTaints() = runTest {
        fakes.history.markComplete("c1")
        message("1", web = true)
        assertTrue(taint.isTainted("c1"))
    }

    @Test
    fun aMessageFromAnotherAppTaints() = runTest {
        fakes.history.markComplete("c1")
        fakes.messages.upsert(
            MessageEntity("1", "c1", "user", "x", "done", null, createdAt = "2026-12-22T10:00:00.1", external = true),
        )
        assertTrue(taint.isTainted("c1"))
    }

    @Test
    fun anIncompleteHistoryLoadsOlderPagesUntilComplete() = runTest {
        message("1")
        older = { id ->
            pages++
            if (pages >= 2) fakes.history.markComplete(id)
            pages < 2
        }
        assertFalse(taint.isTainted("c1"))
        assertEquals(2, pages)
    }

    @Test
    fun aHistoryThatNeverEndsTaintsAfterFourPages() = runTest {
        message("1")
        older = { pages++; true }
        assertTrue(taint.isTainted("c1"))
        assertEquals(LocalTaint.MAX_PAGES, pages)
    }

    @Test
    fun aHistoryThatCannotBeLoadedTaints() = runTest {
        message("1")
        older = { throw java.io.IOException("offline") }
        assertTrue(taint.isTainted("c1"))
    }

    @Test
    fun twoHundredLocalMessagesAreEnough() = runTest {
        repeat(LocalTaint.CONTEXT_MESSAGES) { message(it.toString().padStart(4, '0')) }
        older = { error("must not load") }
        assertFalse(taint.isTainted("c1"))
    }

    @Test
    fun aBlankConversationTaints() = runTest {
        assertTrue(taint.isTainted(""))
        assertTrue(taint.isTainted("  "))
    }

    @Test
    fun anUntrustedToolResultTaints() = runTest {
        fakes.history.markComplete("c1")
        val spec = ToolSpec(
            "sms.read", 1, Risk.SENSITIVE, 0, 0, untrusted = true, defaultPolicy = Policy.ASK,
        ) { kotlinx.serialization.json.JsonObject(emptyMap()) }
        val local = LocalTaint(fakes.messages, fakes.history, fakes.journal, ToolRegistry(listOf(spec))) { false }
        assertFalse(local.isTainted("c1"))
        fakes.journal.insertIgnore(
            net.sisyphos.app.data.db.JournalEntity(
                "P", "r", "c1", "a", "sms.read", "{}", "sensitive", "", false, state = "reported",
                reportStatus = "ok", receivedAt = 1, deadlineAt = 2, updatedAt = 1,
            ),
        )
        assertTrue(local.isTainted("c1"))
    }
}
