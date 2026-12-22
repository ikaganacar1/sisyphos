package net.sisyphos.app.tools

import net.sisyphos.app.data.db.JournalDao

enum class JournalState(val wire: String) {
    RECEIVED("received"), APPROVED("approved"), EXECUTING("executing"), EXECUTED("executed"),
    REPORTED("reported"), DENIED("denied"), EXPIRED("expired"), UNCERTAIN("uncertain");

    val isTerminal: Boolean get() = this == REPORTED || this == DENIED || this == EXPIRED || this == UNCERTAIN

    companion object {
        /**
         * The only moves there are (spec §11.3); every write is a compare-and-set over the sources of its target.
         * APPROVED → DENIED is an addition to the spec's table: a tool the owner disabled while its card was open
         * (or between the approval and the run) is refused at the last moment instead of executed.
         */
        val MOVES: Map<JournalState, Set<JournalState>> = mapOf(
            RECEIVED to setOf(APPROVED, DENIED, EXPIRED),
            APPROVED to setOf(EXECUTING, EXPIRED, DENIED),
            EXECUTING to setOf(EXECUTED, UNCERTAIN),
            EXECUTED to setOf(REPORTED, EXPIRED),
        )

        fun sources(to: JournalState): List<JournalState> = MOVES.filterValues { to in it }.keys.toList()

        fun parse(raw: String): JournalState = entries.first { it.wire == raw }
    }
}

/** Move a journal row to [to] if, and only if, it is in a state that may move there. */
suspend fun JournalDao.moveTo(
    id: String,
    to: JournalState,
    now: Long,
    decision: String? = null,
    reportStatus: String? = null,
    resultJson: String? = null,
): Boolean = move(id, JournalState.sources(to).map { it.wire }, to.wire, decision, reportStatus, resultJson, now) == 1
