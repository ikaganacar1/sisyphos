package net.sisyphos.app.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class JournalStateTest {
    private fun sources(to: JournalState) = JournalState.sources(to).toSet()

    @Test
    fun everyMoveFollowsTheTable() {
        assertEquals(emptySet<JournalState>(), sources(JournalState.RECEIVED))
        assertEquals(setOf(JournalState.RECEIVED), sources(JournalState.APPROVED))
        assertEquals(setOf(JournalState.RECEIVED, JournalState.APPROVED), sources(JournalState.DENIED))
        assertEquals(setOf(JournalState.RECEIVED, JournalState.APPROVED, JournalState.EXECUTED), sources(JournalState.EXPIRED))
        assertEquals(setOf(JournalState.APPROVED), sources(JournalState.EXECUTING))
        assertEquals(setOf(JournalState.EXECUTING), sources(JournalState.EXECUTED))
        assertEquals(setOf(JournalState.EXECUTING), sources(JournalState.UNCERTAIN))
        assertEquals(setOf(JournalState.EXECUTED), sources(JournalState.REPORTED))
    }

    @Test
    fun terminalStatesHaveNoMoves() {
        val terminal = JournalState.entries.filter { it.isTerminal }
        assertEquals(
            setOf(JournalState.REPORTED, JournalState.DENIED, JournalState.EXPIRED, JournalState.UNCERTAIN),
            terminal.toSet(),
        )
        for (state in terminal) assertTrue(JournalState.MOVES[state].isNullOrEmpty())
    }

    @Test
    fun parseRoundTrips() {
        for (state in JournalState.entries) assertEquals(state, JournalState.parse(state.wire))
    }
}
