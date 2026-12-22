package net.sisyphos.app.ui.chat

import kotlinx.serialization.json.JsonObject
import net.sisyphos.app.data.db.JournalEntity
import net.sisyphos.app.tools.Policy
import net.sisyphos.app.tools.Risk
import net.sisyphos.app.tools.ToolRegistry
import net.sisyphos.app.tools.ToolSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProposalCardTest {
    private val registry = ToolRegistry(
        listOf(ToolSpec("test.low", 1, Risk.LOW, 11, 12, defaultPolicy = Policy.AUTO) { JsonObject(emptyMap()) }),
    )

    private fun row(
        tool: String = "test.low",
        args: String = "{}",
        reason: String = "",
        forced: Boolean = false,
    ) = JournalEntity(
        proposalId = "p1", runId = "r1", conversationId = "c1", assistantMessageId = "a1", tool = tool,
        argsJson = args, risk = "", reason = reason, forcedAsk = forced, state = "received", receivedAt = 1,
        deadlineAt = 2, updatedAt = 1,
    )

    @Test
    fun theReasonIsCutTo300() {
        assertEquals(300, row(reason = "x".repeat(1000)).toCard(registry).reason.length)
    }

    @Test
    fun aCutArgumentSaysItWasCutAndAnUncutOneDoesNot() {
        val lines = row(args = """{"long":"${"v".repeat(81)}","exact":"${"w".repeat(80)}"}""").toCard(registry).argsLines
        assertEquals("long: ${"v".repeat(80)}…", lines[0])
        assertEquals("exact: ${"w".repeat(80)}", lines[1])
    }

    @Test
    fun argumentLinesAreShortAndAtMostSix() {
        val args = (1..9).joinToString(",", "{", "}") { "\"k$it\":\"${"v".repeat(200)}\"" }
        val lines = row(args = args).toCard(registry).argsLines
        assertEquals(7, lines.size) // six lines and the ellipsis
        assertEquals("…", lines.last())
        assertTrue(lines.take(6).all { it.length <= "k1: ".length + 80 + 1 }) // 80 characters and the cut mark
        assertEquals(listOf("n: 5", "b: true"), row(args = """{"n":5,"b":true}""").toCard(registry).argsLines)
    }

    @Test
    fun theForcedNoteFollowsForcedAsk() {
        assertTrue(row(forced = true).toCard(registry).forced)
        assertFalse(row(forced = false).toCard(registry).forced)
    }

    @Test
    fun anUnknownToolHasNoRisk() {
        val card = row(tool = "other.tool").toCard(registry)
        assertNull(card.risk)
        assertNull(card.titleRes)
        assertEquals("other.tool", card.tool)
        assertEquals(Risk.LOW, row().toCard(registry).risk)
        assertEquals(11, row().toCard(registry).titleRes)
    }

    @Test
    fun brokenArgumentsGiveNoLines() {
        assertTrue(row(args = "not json").toCard(registry).argsLines.isEmpty())
    }
}
