package net.sisyphos.app.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import net.sisyphos.app.data.db.MessageDao
import net.sisyphos.app.data.db.MessageEntity
import net.sisyphos.app.data.db.RunDao
import net.sisyphos.app.data.db.RunEntity
import net.sisyphos.app.data.db.SyncDao
import net.sisyphos.app.data.db.SyncEntity
import net.sisyphos.app.data.db.TransactionRunner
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
import net.sisyphos.app.net.events.RunSourcesData
import net.sisyphos.app.net.events.RunStatusData
import net.sisyphos.app.net.events.ServerEvent

/** What the service layer does with alerts and finished answers (Task 7 implements it). */
interface EventNotifier {
    fun onAlert(alert: ActiveAlert) {}
    fun onAlertResolved(alertId: String) {}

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
    private val refresher: RestRefresher,
    private val models: ModelsState,
    private val alerts: AlertsState,
    private val notifier: EventNotifier,
    private val scope: CoroutineScope,
) : EventSink {

    override suspend fun lastSeq(): Long = sync.lastSeq() ?: 0L

    override suspend fun apply(envelope: EventEnvelope, event: ServerEvent) {
        if (event is ServerEvent.SyncReset) return reset(event.data.latestSeq)
        val resynced = if (event is ServerEvent.RunDelta) resyncFor(event.data) else null
        val after = tx.run {
            if (envelope.seq <= lastSeq()) {
                null
            } else {
                applyEvent(event, resynced).also { sync.upsert(SyncEntity(lastSeq = envelope.seq)) }
            }
        }
        after?.invoke()
    }

    override suspend fun reset(latestSeq: Long) {
        tx.run { sync.upsert(SyncEntity(lastSeq = latestSeq)) }
        background {
            refresher.refreshList()
            refresher.openConversationId()?.let { refresher.refreshConversation(it) }
        }
    }

    /** A delta that starts past the local text needs the run's saved text first (spec §5.2.1 step 3). */
    private suspend fun resyncFor(delta: RunDeltaData): RunDto? {
        val local = messages.get(delta.assistantMessageId)?.text ?: return null
        if (DeltaMerge.merge(local, delta.offset, delta.text) !is MergeResult.NeedsResync) return null
        return try {
            refresher.fetchRun(delta.runId)
        } catch (_: ApiException) {
            null // the run is gone on the server; the delta cannot be placed, the next refresh settles it
        }
    }

    /** Changes the rows and returns what has to happen after the commit, or null. */
    private suspend fun applyEvent(event: ServerEvent, resynced: RunDto?): (suspend () -> Unit)? = when (event) {
        is ServerEvent.RunStatus -> status(event.data).let { null }
        is ServerEvent.RunSources -> sources(event.data).let { null }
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
        is ServerEvent.MonitorAlert -> suspend { notifier.onAlert(alerts.raise(event.data)) }
        is ServerEvent.MonitorResolved -> suspend {
            alerts.resolve(event.data.alertId)
            notifier.onAlertResolved(event.data.alertId)
        }
        is ServerEvent.SyncReset -> null // handled in apply()
        is ServerEvent.Unknown -> null // includes tool.proposal (P4, A17): reserved, nothing in v1
    }

    private suspend fun status(data: RunStatusData) {
        // The run's first events can arrive before the POST /messages answer creates its rows (measured live: an image
        // message's queued/loading_model came in the same millisecond as the 202). Keep them in a shadow row with no
        // conversation yet; ChatRepository.commit fills the conversation in without losing the stage.
        val run = runFor(data.runId, data.assistantMessageId) ?: RunEntity(
            id = data.runId,
            conversationId = "",
            assistantMessageId = data.assistantMessageId,
            stage = RunStage.QUEUED.wire,
            state = RunState.QUEUED.wire,
        )
        val stage = data.stageValue
        runs.upsert(
            run.copy(
                stage = data.stage,
                detail = data.detail,
                state = if (stage == RunStage.QUEUED) run.state else RunState.RUNNING.wire,
            ),
        )
    }

    private suspend fun sources(data: RunSourcesData) {
        val message = messages.get(data.assistantMessageId) ?: return
        messages.upsert(message.copy(sourcesJson = encodeSources(data.sources)))
    }

    private suspend fun delta(data: RunDeltaData, resynced: RunDto?) {
        val message = messages.get(data.assistantMessageId) ?: return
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
        val conversationId = message?.conversationId ?: runs.get(data.runId)?.conversationId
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
        val conversationId = message?.conversationId ?: runs.get(data.runId)?.conversationId
        return suspend {
            notifier.onRunFinished(conversationId, data.assistantMessageId, data)
            refreshAfterRun(conversationId)
        }
    }

    private suspend fun finishRun(runId: String, assistantMessageId: String, state: RunState, stage: RunStage) {
        val run = runFor(runId, assistantMessageId) ?: return
        runs.upsert(run.copy(stage = stage.wire, state = state.wire))
    }

    /** The saved run text is the truth at the end (spec §5.2.1 step 4), and the swap may have moved models. */
    private fun refreshAfterRun(conversationId: String?) {
        background {
            (conversationId ?: refresher.openConversationId())?.let { refresher.refreshConversation(it) }
        }
        background { refresher.refreshModels() }
    }

    /** The run row, created from the assistant message when only the message is known locally. */
    private suspend fun runFor(runId: String, assistantMessageId: String): RunEntity? {
        runs.get(runId)?.let { return it }
        val message: MessageEntity = messages.get(assistantMessageId) ?: return null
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
