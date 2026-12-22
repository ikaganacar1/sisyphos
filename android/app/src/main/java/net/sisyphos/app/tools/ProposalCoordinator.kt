package net.sisyphos.app.tools

import java.io.IOException
import java.time.Duration
import java.time.Instant
import java.time.format.DateTimeParseException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import net.sisyphos.app.data.db.HistoryDao
import net.sisyphos.app.data.db.JournalDao
import net.sisyphos.app.data.db.JournalEntity
import net.sisyphos.app.data.db.QuotaEntity
import net.sisyphos.app.data.db.RunDao
import net.sisyphos.app.net.api.ApiException
import net.sisyphos.app.net.api.ApiJson
import net.sisyphos.app.net.api.ToolResultApi
import net.sisyphos.app.net.api.ToolResultRequest
import net.sisyphos.app.net.events.ToolProposalData
import net.sisyphos.app.net.events.ToolResolvedData

/**
 * From a `tool.proposal` to its report (spec §7, §11.2, §11.3; plan P4a T18–T22). Every journal change is a
 * compare-and-set and one mutex per proposal serialises the work on that proposal (network I/O of one row never holds up another), so a replayed proposal, a second socket or a restart can never
 * run a tool twice.
 */
class ProposalCoordinator(
    private val journal: JournalDao,
    private val history: HistoryDao,
    private val runs: RunDao,
    private val registry: ToolRegistry,
    private val settings: suspend () -> Map<String, ToolSetting>,
    private val permitted: (ToolSpec) -> Boolean,
    private val taint: suspend (conversationId: String) -> Boolean,
    private val api: ToolResultApi,
    private val notifier: ToolNotifier,
    /** True while this conversation is on screen: then the card is enough and no notification is posted. */
    private val isShowing: (conversationId: String) -> Boolean,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val clock: () -> Long = System::currentTimeMillis,
    private val executeTimeoutMs: Long = EXECUTE_TIMEOUT_MS,
) : ToolEvents {
    private val locks = ConcurrentHashMap<String, Mutex>()

    /**
     * One proposal's step under its lock. A failure of that row (a database or DataStore error, a bad state string)
     * ends only that step: it neither crashes the app from a `scope.launch` nor stops the loop over the other rows.
     */
    private suspend fun locked(proposalId: String, block: suspend () -> Unit) =
        guarded { locks.getOrPut(proposalId) { Mutex() }.withLock { block() } }

    private suspend fun guarded(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // left as it is: resume() looks at the row again
        }
    }

    override suspend fun record(data: ToolProposalData, eventTs: String, conversationId: String): Boolean {
        val now = clock()
        val entry = JournalEntity(
            proposalId = data.proposalId, runId = data.runId, conversationId = conversationId,
            assistantMessageId = data.assistantMessageId, tool = data.tool, argsJson = data.args.toString(),
            risk = registry.get(data.tool)?.risk?.wire ?: "", reason = data.reason.take(REASON_CHARS),
            forcedAsk = data.forcedAsk, state = JournalState.RECEIVED.wire, receivedAt = now,
            deadlineAt = now + windowMs(eventTs, data.expiresAt), updatedAt = now,
        )
        journal.pruneQuota(now - HOUR_MS)
        journal.insertQuota(QuotaEntity(data.proposalId, now))
        return journal.insertIgnore(entry) != -1L
    }

    override suspend fun recordResolved(data: ToolResolvedData) {
        val now = clock()
        when (data.status) {
            // The gateway gave up: what has not run yet never will, and an unreported result is not wanted any more.
            "timeout", "unavailable", "cancelled" -> journal.moveTo(data.proposalId, JournalState.EXPIRED, now)
            // A device answer can only be ours: the report arrived even if its HTTP answer was lost.
            else -> {
                journal.moveTo(data.proposalId, JournalState.REPORTED, now)
                journal.markReported(data.proposalId, now)
            }
        }
    }

    override suspend fun onSyncReset() = history.clear()

    override suspend fun onConversationDeleted(conversationId: String): () -> Unit {
        val ids = journal.proposalIdsIn(conversationId)
        journal.deleteByConversation(conversationId)
        return { ids.forEach(notifier::cancel) }
    }

    override fun process(proposalId: String) {
        scope.launch { locked(proposalId) { step(proposalId) } }
    }

    override fun resolved(proposalId: String) = notifier.cancel(proposalId)

    override fun onConnected() {
        resume()
        recoverMissed()
    }

    override fun afterSyncReset() = recoverMissed()

    /**
     * A proposal that arrived while the cursor jumped (`sync.reset`) or the socket was down has no journal row, so
     * no card, and the gateway would wait out its window. Ask for every run this phone still knows as open (one
     * request each, bounded by Room) and record what the gateway lists as pending but the journal lacks. The window
     * is the gateway's own `expires_at − server_time`, as the event path uses `expires_at − ts`.
     */
    fun recoverMissed() {
        scope.launch {
            guarded {
                for (run in runs.active()) {
                    val view = try {
                        api.run(run.id)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        continue // offline or an API error: the next connect asks again
                    }
                    for (proposal in view.pendingProposals) {
                        if (journal.get(proposal.proposalId) != null) continue
                        val conversationId = run.conversationId.takeIf { it.isNotBlank() } ?: proposal.conversationId
                        if (record(proposal, proposal.serverTime.orEmpty(), conversationId)) process(proposal.proposalId)
                    }
                }
            }
        }
    }

    /** At start and on every connect: finish what a restart, a lost answer or an offline phone left open. */
    fun resume() {
        scope.launch {
            guarded { for (row in journal.unfinished()) locked(row.proposalId) { step(row.proposalId) } }
        }
    }

    /** "İzin ver" on a card. */
    fun approve(proposalId: String) {
        scope.launch {
            locked(proposalId) {
                notifier.cancel(proposalId)
                val row = journal.get(proposalId) ?: return@locked
                if (row.decision != DECISION_ASK || expireIfLate(row)) return@locked
                if (journal.moveTo(proposalId, JournalState.APPROVED, clock())) execute(proposalId)
            }
        }
    }

    /** "Reddet" on a card. */
    fun deny(proposalId: String) {
        scope.launch {
            locked(proposalId) {
                notifier.cancel(proposalId)
                val row = journal.get(proposalId) ?: return@locked
                if (row.decision != DECISION_ASK) return@locked
                if (journal.moveTo(proposalId, JournalState.DENIED, clock(), reportStatus = PolicyEngine.DENIED)) {
                    report(proposalId)
                }
            }
        }
    }

    /** The app left the screen: every card still open gets its notification now (T23). */
    fun onBackground() {
        scope.launch {
            guarded {
                for (row in journal.openCards().first()) {
                    locked(row.proposalId) {
                        // The list is a snapshot: the card may have been settled since it was read.
                        val current = journal.get(row.proposalId)
                        if (current == null || current.state != JournalState.RECEIVED.wire || current.decision != DECISION_ASK) {
                            return@locked
                        }
                        if (!expireIfLate(current)) {
                            notifier.show(current.proposalId, current.conversationId, current.deadlineAt - clock())
                        }
                    }
                }
            }
        }
    }

    private suspend fun step(id: String) {
        val row = journal.get(id) ?: return
        when (JournalState.parse(row.state)) {
            JournalState.RECEIVED -> if (!expireIfLate(row) && row.decision == null) decide(row)
            JournalState.APPROVED -> if (!expireIfLate(row)) execute(id)
            JournalState.EXECUTING -> recoverExecuting(row)
            JournalState.EXECUTED -> report(id)
            JournalState.DENIED, JournalState.UNCERTAIN -> if (!row.reported && row.reportStatus != null) report(id)
            JournalState.REPORTED, JournalState.EXPIRED -> Unit
        }
    }

    private suspend fun expireIfLate(row: JournalEntity): Boolean {
        if (clock() <= row.deadlineAt) return false
        journal.moveTo(row.proposalId, JournalState.EXPIRED, clock())
        notifier.cancel(row.proposalId)
        return true
    }

    private suspend fun decide(row: JournalEntity) {
        val spec = registry.get(row.tool)
        val setting = settings()[row.tool]
        val hasPermissions = spec != null && permitted(spec)
        val localTaint = !row.forcedAsk && taint(row.conversationId)
        val decision = PolicyEngine.decide(spec, setting, hasPermissions, tainted = row.forcedAsk || localTaint)
        if (decision is Decision.Deny) {
            val moved = journal.moveTo(row.proposalId, JournalState.DENIED, clock(), decision = DECISION_DENY,
                                       reportStatus = decision.status)
            if (moved) report(row.proposalId)
            return
        }
        val refusal = refusal(row, spec!!)
        if (refusal != null) {
            val moved = journal.moveTo(row.proposalId, JournalState.DENIED, clock(), decision = DECISION_DENY,
                                       reportStatus = FAILED, resultJson = failure(refusal).toString())
            if (moved) report(row.proposalId)
            return
        }
        if (decision == Decision.Auto) {
            if (journal.moveTo(row.proposalId, JournalState.APPROVED, clock(), decision = DECISION_AUTO)) {
                execute(row.proposalId)
            }
        } else {
            // The card shows it; the owner moves it on. 0 rows: the row was settled meanwhile (a replayed
            // tool.resolved), so there is no card and no notification for it.
            if (journal.setDecision(row.proposalId, DECISION_ASK, clock()) == 0) return
            // Only the local taint made it ask: the card has to say so, as it does for the server's forced_ask.
            if (localTaint && PolicyEngine.decide(spec, setting, hasPermissions, tainted = false) == Decision.Auto) {
                journal.markForcedAsk(row.proposalId, clock())
            }
            scheduleExpiry(row)
            if (!isShowing(row.conversationId)) {
                notifier.show(row.proposalId, row.conversationId, row.deadlineAt - clock())
            }
        }
    }

    /** An open card ends at its deadline while the process lives (after a process death resume() handles it). */
    private fun scheduleExpiry(row: JournalEntity) {
        scope.launch {
            delay((row.deadlineAt - clock()).coerceAtLeast(0) + 1)
            locked(row.proposalId) { step(row.proposalId) }
        }
    }

    /**
     * The policy as it is now, as the status to refuse with, or null when the row may still run. A row the owner
     * approved on a card only has to be "not Deny"; a row that was approved automatically also has to be still Auto
     * (the owner may have switched the tool to "Sor", or new taint may have appeared).
     */
    private suspend fun refusedByPolicy(row: JournalEntity, spec: ToolSpec): String? {
        val auto = row.decision == DECISION_AUTO
        val decision = PolicyEngine.decide(
            spec = spec, setting = settings()[row.tool], hasPermissions = permitted(spec),
            tainted = auto && taint(row.conversationId),
        )
        return when {
            decision is Decision.Deny -> decision.status
            auto && decision != Decision.Auto -> PolicyEngine.DENIED
            else -> null
        }
    }

    /** What [authorize] found right before a tool would run. */
    private sealed interface Auth {
        data object Ok : Auth
        /** The gateway could not be asked (network or API error). */
        data object Unknown : Auth
        /** The gateway no longer lists the proposal as pending: it settled it already. */
        data object NotPending : Auth
        data object Late : Auth
        data class Refused(val status: String) : Auth
    }

    /**
     * The one final authorization (§11.3), used by normal execution and by recovery, right before the tool runs:
     * the gateway still waits, the window is open, the policy as it is now still allows it.
     */
    private suspend fun authorize(row: JournalEntity, spec: ToolSpec): Auth {
        when (pendingAtGateway(row)) {
            null -> return Auth.Unknown
            false -> return Auth.NotPending
            true -> Unit
        }
        if (clock() > row.deadlineAt) return Auth.Late
        // A tool switched off (or its permission revoked) since the decision is never run, whoever approved it.
        refusedByPolicy(row, spec)?.let { return Auth.Refused(it) }
        if (clock() > row.deadlineAt) return Auth.Late // the policy lookups may have used up the window
        return Auth.Ok
    }

    /** The checks after the decision (T18): arguments, the loop breaker, the hourly quota. */
    private suspend fun refusal(row: JournalEntity, spec: ToolSpec): String? {
        val args = parseArgs(row.argsJson) ?: return "invalid_arguments"
        return when {
            !ArgsValidator.valid(spec, args) -> "invalid_arguments"
            journal.sameCallInRun(row.runId, row.tool, row.argsJson, row.proposalId) > 0 -> "duplicate"
            journal.receivedSince(clock() - HOUR_MS, row.proposalId) >= HOURLY_LIMIT -> "rate_limited"
            else -> null
        }
    }

    private suspend fun execute(id: String) {
        val row = journal.get(id) ?: return
        val spec = registry.get(row.tool) ?: return
        // §11.3: the gateway's deadline is the authoritative one, so a replayed proposal that already timed out
        // there can never get a fresh window here.
        when (val auth = authorize(row, spec)) {
            Auth.Unknown -> return // cannot tell: stays APPROVED, resume() tries again and expireIfLate ends it
            Auth.NotPending -> {
                journal.moveTo(id, JournalState.EXPIRED, clock()) // the server settled it already: no report
                notifier.cancel(id)
                return
            }
            Auth.Late -> {
                journal.moveTo(id, JournalState.EXPIRED, clock())
                notifier.cancel(id)
                return
            }
            is Auth.Refused -> {
                val moved = journal.moveTo(id, JournalState.DENIED, clock(), decision = DECISION_DENY,
                                           reportStatus = auth.status)
                if (moved) report(id)
                return
            }
            Auth.Ok -> Unit
        }
        // EXECUTING is on disk before the tool runs: a crash in between can never run it twice unnoticed (§11.3).
        if (!journal.moveTo(id, JournalState.EXECUTING, clock())) return
        runTool(row, spec)
    }

    private suspend fun runTool(row: JournalEntity, spec: ToolSpec) {
        val (status, result) = try {
            val args = parseArgs(row.argsJson) ?: JsonObject(emptyMap())
            val value = withContext(io) { withTimeoutOrNull(executeTimeoutMs) { spec.executor.execute(args) } }
            if (value == null) FAILED to failure("timeout") else OK to ResultBounds.bound(value)
        } catch (e: CancellationException) {
            throw e
        } catch (e: SecurityException) {
            PolicyEngine.UNSUPPORTED to failure("permission")
        } catch (e: Exception) {
            FAILED to failure("executor") // never the exception text: it could carry personal data
        }
        val moved = journal.moveTo(row.proposalId, JournalState.EXECUTED, clock(), reportStatus = status,
                                   resultJson = result.toString())
        if (moved) report(row.proposalId)
    }

    private suspend fun recoverExecuting(row: JournalEntity) {
        val spec = registry.get(row.tool)
        if (spec != null && spec.risk != Risk.CRITICAL && clock() <= row.deadlineAt) {
            // Read-only: harmless to run again, but only on the same final authorization as a first run.
            when (authorize(row, spec)) {
                Auth.Unknown -> return // cannot tell: stays EXECUTING for the next resume()
                Auth.Ok -> return runTool(row, spec)
                else -> Unit
            }
        }
        // A critical action may have happened, or the window or the permission is gone: never again. The owner and
        // the model hear "uncertain" (§11.3).
        val moved = journal.moveTo(row.proposalId, JournalState.UNCERTAIN, clock(), reportStatus = FAILED,
                                   resultJson = failure("uncertain").toString())
        if (moved) report(row.proposalId)
    }

    /** Does the gateway still list the proposal as pending? Null when it cannot be told (network or API error). */
    private suspend fun pendingAtGateway(row: JournalEntity): Boolean? = try {
        api.run(row.runId).pendingProposals.any { it.proposalId == row.proposalId }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    private suspend fun report(id: String) {
        val row = journal.get(id) ?: return
        val status = row.reportStatus ?: return
        if (row.reported) return
        val result = row.resultJson?.let { ApiJson.parseToJsonElement(it) }
        try {
            api.postToolResult(row.runId, ToolResultRequest(row.proposalId, status, result))
            val now = clock()
            journal.moveTo(id, JournalState.REPORTED, now)
            journal.markReported(id, now)
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException) {
            if (e.code in GONE) {
                val now = clock()
                journal.moveTo(id, JournalState.EXPIRED, now)
                journal.markReported(id, now)
            } // any other API error: resume() tries again
        } catch (e: IOException) {
            // offline: resume() tries again on the next connect
        }
    }

    companion object {
        const val REASON_CHARS = 300
        const val HOURLY_LIMIT = 30
        const val HOUR_MS = 3_600_000L
        const val EXECUTE_TIMEOUT_MS = 10_000L
        const val MAX_WINDOW_MS = 180_000L
        const val DEFAULT_WINDOW_MS = 30_000L
        const val DECISION_AUTO = "auto"
        const val DECISION_ASK = "ask"
        const val DECISION_DENY = "deny"
        const val OK = "ok"
        const val FAILED = "failed"
        private val GONE = setOf("proposal_expired", "run_not_found", "proposal_not_found")

        /** How long the phone may act: the server's own `expires_at − ts`, so no clock skew matters (T21). */
        fun windowMs(eventTs: String, expiresAt: String): Long = try {
            Duration.between(Instant.parse(eventTs), Instant.parse(expiresAt)).toMillis().coerceIn(0, MAX_WINDOW_MS)
        } catch (e: DateTimeParseException) {
            DEFAULT_WINDOW_MS
        }

        fun failure(code: String): JsonObject = buildJsonObject { put("error", code) }

        fun parseArgs(json: String): JsonObject? = try {
            ApiJson.parseToJsonElement(json) as? JsonObject
        } catch (e: SerializationException) {
            null
        }
    }
}
