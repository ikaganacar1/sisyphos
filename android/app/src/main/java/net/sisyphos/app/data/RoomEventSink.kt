package net.sisyphos.app.data

import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import net.sisyphos.app.data.db.ConversationDao
import net.sisyphos.app.data.db.DraftDao
import net.sisyphos.app.data.db.HistoryDao
import net.sisyphos.app.data.db.MessageDao
import net.sisyphos.app.data.db.MessageEntity
import net.sisyphos.app.data.db.RunDao
import net.sisyphos.app.data.db.RunEntity
import net.sisyphos.app.data.db.SyncDao
import net.sisyphos.app.data.db.SyncEntity
import net.sisyphos.app.data.db.TransactionRunner
import net.sisyphos.app.data.db.append
import net.sisyphos.app.net.api.ApiException
import net.sisyphos.app.net.api.MessageStatus
import net.sisyphos.app.net.api.RunDto
import net.sisyphos.app.net.api.RunStage
import net.sisyphos.app.net.api.RunState
import net.sisyphos.app.net.events.EventEnvelope
import net.sisyphos.app.net.events.EventSink
import net.sisyphos.app.net.events.RunDeltaData
import net.sisyphos.app.net.events.RunDoneData
import net.sisyphos.app.net.events.RunErrorData
import net.sisyphos.app.net.events.RunHealthData
import net.sisyphos.app.net.events.RunSourcesData
import net.sisyphos.app.net.events.RunStatusData
import net.sisyphos.app.net.events.ServerEvent
import net.sisyphos.app.tools.NoopToolEvents
import net.sisyphos.app.tools.ToolEvents

/** What the service layer does with alerts and finished answers (Task 7 implements it). */
interface EventNotifier {
    fun onAlert(alert: ActiveAlert) {}
    fun onAlertResolved(alertId: String) {}

    /** The open alerts of a fresh snapshot: a notification of any other alert is stale (it resolved unseen). */
    fun onAlertsSnapshot(openIds: Set<String>) {}

    /** A run ended; `error` is null for `run.done`. */
    fun onRunFinished(conversationId: String?, assistantMessageId: String, error: RunErrorData?) {}
}

object NoopEventNotifier : EventNotifier

/**
 * Applies server events to Room (A9, A10, spec §5.2). Each event and the advance of `last_seq` are written in
 * one transaction. REST reads that an event needs happen outside it: a delta resync before the transaction,
 * the terminal text read and the model refresh after it (in [scope], best effort, so the stream never waits
 * on them).
 */
class RoomEventSink(
    private val tx: TransactionRunner,
    private val messages: MessageDao,
    private val runs: RunDao,
    private val sync: SyncDao,
    private val conversations: ConversationDao,
    private val history: HistoryDao,
    private val drafts: DraftDao,
    private val deleted: DeletedConversations,
    private val refresher: RestRefresher,
    private val models: ModelsState,
    private val alerts: AlertsState,
    private val notifier: EventNotifier,
    private val scope: CoroutineScope,
    private val tools: ToolEvents = NoopToolEvents,
) : EventSink {

    override suspend fun lastSeq(): Long? = sync.lastSeq()

    /** Bumped by every [reset]; a finished reload clears `needs_resync` only if no newer reset came meanwhile. */
    private val resyncGeneration = AtomicLong()

    override suspend fun apply(envelope: EventEnvelope, event: ServerEvent) {
        if (event is ServerEvent.SyncReset) return reset(event.data.latestSeq)
        val resynced = if (event is ServerEvent.RunDelta) resyncFor(event.data) else null
        val after = tx.run {
            if (envelope.seq <= (lastSeq() ?: -1L)) {
                null
            } else {
                applyEvent(event, resynced, envelope.ts).also {
                    sync.upsert(SyncEntity(lastSeq = envelope.seq, needsResync = sync.get()?.needsResync ?: false))
                }
            }
        }
        after?.invoke()
    }

    /**
     * The cursor jumps forward, so the events in between are lost; the REST reload makes up for them. The jump
     * and the `needs_resync` flag are written together, and the flag is cleared only after the reload worked
     * (here or on the next connect, see [onConnected]); otherwise a failed refresh would lose the gap for good.
     */
    override suspend fun reset(latestSeq: Long) {
        resyncGeneration.incrementAndGet()
        tx.run {
            sync.upsert(SyncEntity(lastSeq = latestSeq, needsResync = true))
            tools.onSyncReset()
        }
        tools.afterSyncReset()
        background { resync() }
    }

    override suspend fun onConnected() {
        tools.onConnected()
        if (sync.get()?.needsResync == true) background { resync() }
    }

    private suspend fun resync() {
        val generation = resyncGeneration.get()
        refresher.refreshList()
        val open = refresher.openConversationId()?.takeIf { it.isNotBlank() }
        open?.let { refresher.refreshConversation(it) }
        // Runs that were active when events were skipped: reading their conversations finishes the ones that ended.
        runs.active().map { it.conversationId }.filter { it.isNotBlank() && it != open }.distinct()
            .forEach { refresher.refreshConversation(it) }
        refresher.refreshModels()
        refresher.refreshAlerts()
        tx.run {
            val row = sync.get()
            if (row != null && row.needsResync && generation == resyncGeneration.get()) {
                sync.upsert(row.copy(needsResync = false))
            }
        }
    }

    /** A delta that starts past the local text needs the run's saved text first (spec §5.2.1 step 3). */
    private suspend fun resyncFor(delta: RunDeltaData): RunDto? {
        val message = messages.get(delta.assistantMessageId) ?: return null
        if (DeltaMerge.merge(message.text, delta.offset, delta.text) !is MergeResult.NeedsResync) return null
        return try {
            refresher.fetchRun(delta.runId)
        } catch (_: ApiException) {
            // The run is gone on the server; the delta cannot be placed, so reload the conversation instead of
            // leaving a hole in the text.
            if (message.conversationId.isNotBlank()) background { refresher.refreshConversation(message.conversationId) }
            null
        }
    }

    /** Changes the rows and returns what has to happen after the commit, or null. */
    private suspend fun applyEvent(event: ServerEvent, resynced: RunDto?, ts: String): (suspend () -> Unit)? = when (event) {
        is ServerEvent.RunStatus -> status(event.data).let { null }
        is ServerEvent.RunSources -> sources(event.data).let { null }
        is ServerEvent.RunHealth -> health(event.data).let { null }
        is ServerEvent.RunDelta -> delta(event.data, resynced).let { null }
        is ServerEvent.RunDone -> done(event.data)
        is ServerEvent.RunError -> failed(event.data)
        is ServerEvent.ConversationUpdated -> {
            val id = event.data.conversationId
            suspend { background { refresher.refreshConversation(id) } }
        }
        is ServerEvent.ModelState -> suspend {
            models.onState(event.data)
            background { refresher.refreshModels() }
        }
        is ServerEvent.ModelLoading -> suspend { models.onLoading(event.data) }
        is ServerEvent.ConversationDeleted -> conversationDeleted(event.data.conversationId)
        is ServerEvent.MonitorAlert -> suspend { notifier.onAlert(alerts.raise(event.data)) }
        is ServerEvent.MonitorResolved -> suspend {
            alerts.resolve(event.data.alertId)
            notifier.onAlertResolved(event.data.alertId)
        }
        is ServerEvent.SyncReset -> null // handled in apply()
        is ServerEvent.ToolProposal -> {
            val data = event.data
            val conversationId = runs.get(data.runId)?.conversationId?.takeIf { it.isNotBlank() }
                ?: messages.get(data.assistantMessageId)?.conversationId
                ?: data.conversationId
            if (tools.record(data, ts, conversationId)) suspend { tools.process(data.proposalId) } else null
        }
        is ServerEvent.ToolResolved -> {
            tools.recordResolved(event.data)
            suspend { tools.resolved(event.data.proposalId) }
        }
        is ServerEvent.Unknown -> null // skipped, but last_seq still advances
    }

    /**
     * Another device deleted the conversation: drop it here too, with its messages, runs, journal rows and history
     * mark. Text that has not reached the server (`sending`, `send_failed`) and what was typed in its draft exist
     * only on this phone, so it moves to the draft of the new chat (after what is there, `external` as it was) and
     * the row goes: nothing typed is lost and no half-dead conversation remains. The id is remembered first, so a
     * POST answer or reload already under way cannot write it back; the open screen is told once Room is done.
     */
    private suspend fun conversationDeleted(id: String): suspend () -> Unit {
        deleted.mark(id)
        val now = System.currentTimeMillis()
        var moved = false
        for (unsent in messages.unsentIn(id)) {
            drafts.append(LEFTOVER_DRAFT, unsent.text, unsent.external, now)
            moved = true
        }
        drafts.get(id)?.let { own ->
            drafts.append(LEFTOVER_DRAFT, own.text, own.external, now)
            drafts.delete(id)
            moved = moved || own.text.isNotBlank()
        }
        messages.deleteByConversation(id)
        runs.deleteByConversation(id)
        history.delete(id)
        val afterTools = tools.onConversationDeleted(id)
        conversations.deleteAll(listOf(id))
        return suspend {
            afterTools()
            deleted.announce(id, moved)
        }
    }

    private suspend fun status(data: RunStatusData) {
        // The run's first events can arrive before the POST /messages answer creates its rows (measured live: an image
        // message's queued/loading_model came in the same millisecond as the 202). Keep them in a shadow row with no
        // conversation yet; ChatRepository.commit fills the conversation in without losing the stage.
        val run = runFor(data.runId, data.assistantMessageId)
            ?: shadowRun(data.runId, data.assistantMessageId, RunStage.QUEUED, RunState.QUEUED)
        if (RunState.parse(run.state).isTerminal) return
        val stage = data.stageValue
        runs.upsert(
            run.copy(
                stage = data.stage,
                detail = data.detail,
                state = if (stage == RunStage.QUEUED) run.state else RunState.RUNNING.wire,
            ),
        )
    }

    /**
     * Sources or text that outran the POST answer: there is no answer row to put them on yet. A shadow run row
     * records that something came early; `ChatRepository.commit` then reads the run over REST (text so far,
     * sources, state) and settles the answer.
     */
    private suspend fun noteEarly(runId: String, assistantMessageId: String) {
        if (runs.get(runId) != null) return
        runs.upsert(shadowRun(runId, assistantMessageId, RunStage.QUEUED, RunState.RUNNING))
    }

    private suspend fun sources(data: RunSourcesData) {
        val message = messages.get(data.assistantMessageId)
        if (message == null) return noteEarly(data.runId, data.assistantMessageId)
        messages.upsert(message.copy(sourcesJson = encodeSources(data.sources)))
    }

    private suspend fun health(data: RunHealthData) {
        val message = messages.get(data.assistantMessageId)
        if (message == null) return noteEarly(data.runId, data.assistantMessageId)
        messages.upsert(message.copy(healthJson = encodeHealth(data.health)))
    }

    private suspend fun delta(data: RunDeltaData, resynced: RunDto?) {
        val message = messages.get(data.assistantMessageId)
        if (message == null) return noteEarly(data.runId, data.assistantMessageId)
        var base = message.text
        var merged = DeltaMerge.merge(base, data.offset, data.text)
        if (merged is MergeResult.NeedsResync && resynced != null) {
            base = resynced.textSoFar
            merged = DeltaMerge.merge(base, data.offset, data.text)
        }
        val text = (merged as? MergeResult.Merged)?.text ?: base
        if (text != message.text) messages.upsert(message.copy(text = text))
    }

    private suspend fun done(data: RunDoneData): suspend () -> Unit {
        val message = messages.get(data.assistantMessageId)
        if (message != null) {
            messages.upsert(
                message.copy(
                    status = MessageStatus.DONE.wire,
                    errorCode = null,
                    errorMessage = null,
                    finishReason = data.finishReason,
                ),
            )
        }
        finishRun(data.runId, data.assistantMessageId, RunState.DONE, RunStage.DONE)
        val conversationId = knownConversation(message, data.runId)
        return suspend {
            notifier.onRunFinished(conversationId, data.assistantMessageId, null)
            refreshAfterRun(conversationId)
        }
    }

    private suspend fun failed(data: RunErrorData): suspend () -> Unit {
        val cancelled = data.code == "cancelled"
        val message = messages.get(data.assistantMessageId)
        if (message != null) {
            messages.upsert(
                message.copy(
                    status = (if (cancelled) MessageStatus.CANCELLED else MessageStatus.ERROR).wire,
                    errorCode = data.code,
                    errorMessage = data.message,
                ),
            )
        }
        val state = if (cancelled) RunState.CANCELLED else RunState.ERROR
        val stage = if (cancelled) RunStage.CANCELLED else RunStage.ERROR
        finishRun(data.runId, data.assistantMessageId, state, stage)
        val conversationId = knownConversation(message, data.runId)
        return suspend {
            notifier.onRunFinished(conversationId, data.assistantMessageId, data)
            refreshAfterRun(conversationId)
        }
    }

    private suspend fun finishRun(runId: String, assistantMessageId: String, state: RunState, stage: RunStage) {
        // A run nobody knows yet (its end outran the POST answer) gets a shadow row with the terminal state;
        // ChatRepository.commit then finishes the answer from it.
        val run = runFor(runId, assistantMessageId) ?: shadowRun(runId, assistantMessageId, stage, state)
        runs.upsert(run.copy(stage = stage.wire, state = state.wire))
    }

    private fun shadowRun(runId: String, assistantMessageId: String, stage: RunStage, state: RunState) = RunEntity(
        id = runId,
        conversationId = "",
        assistantMessageId = assistantMessageId,
        stage = stage.wire,
        state = state.wire,
    )

    /** The conversation of a finished run, or null when it is not known (a blank id is never a conversation). */
    private suspend fun knownConversation(message: MessageEntity?, runId: String): String? =
        (message?.conversationId ?: runs.get(runId)?.conversationId)?.takeIf { it.isNotBlank() }

    /** The saved run text is the truth at the end (spec §5.2.1 step 4), and the swap may have moved models. */
    private fun refreshAfterRun(conversationId: String?) {
        background {
            (conversationId?.takeIf { it.isNotBlank() } ?: refresher.openConversationId()?.takeIf { it.isNotBlank() })
                ?.let { refresher.refreshConversation(it) }
        }
        background { refresher.refreshModels() }
    }

    /** The run row, created from the assistant message when only the message is known locally. */
    private suspend fun runFor(runId: String, assistantMessageId: String): RunEntity? {
        val message: MessageEntity? = messages.get(assistantMessageId)
        runs.get(runId)?.let { run ->
            return if (run.conversationId.isBlank() && message != null) run.copy(conversationId = message.conversationId) else run
        }
        if (message == null) return null
        return RunEntity(
            id = runId,
            conversationId = message.conversationId,
            assistantMessageId = assistantMessageId,
            stage = RunStage.QUEUED.wire,
            state = RunState.QUEUED.wire,
        )
    }

    private fun background(block: suspend () -> Unit) {
        scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Best effort: the next open of the screen reads the same data again.
            }
        }
    }
}
