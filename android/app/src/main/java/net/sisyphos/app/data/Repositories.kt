package net.sisyphos.app.data

import java.io.IOException
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import net.sisyphos.app.data.db.ConversationDao
import net.sisyphos.app.data.db.ConversationEntity
import net.sisyphos.app.data.db.DraftDao
import net.sisyphos.app.data.db.HistoryDao
import net.sisyphos.app.data.db.JournalDao
import net.sisyphos.app.data.db.LocalStatus
import net.sisyphos.app.data.db.MessageDao
import net.sisyphos.app.data.db.MessageEntity
import net.sisyphos.app.data.db.RunDao
import net.sisyphos.app.data.db.RunEntity
import net.sisyphos.app.data.db.TransactionRunner
import net.sisyphos.app.data.db.append
import net.sisyphos.app.data.db.markComplete
import net.sisyphos.app.net.api.ApiException
import net.sisyphos.app.net.api.HealthDto
import net.sisyphos.app.net.api.RepairResponse
import net.sisyphos.app.net.api.MessageStatus
import net.sisyphos.app.net.api.PostMessageRequest
import net.sisyphos.app.net.api.PostMessageResponse
import net.sisyphos.app.net.api.RunDto
import net.sisyphos.app.net.api.RunStage
import net.sisyphos.app.net.api.RunState
import net.sisyphos.app.net.api.SisyphosApi
import net.sisyphos.app.net.api.UploadDto

/** `2026-12-22T01:02:03.456Z`, as the gateway writes timestamps (store.iso). */
internal val ISO_MILLIS: java.time.format.DateTimeFormatter =
    java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(java.time.ZoneOffset.UTC)

/** The REST reads the event sink and the screens trigger; an interface so the sink tests need no server. */
interface RestRefresher {
    suspend fun fetchRun(id: String): RunDto
    suspend fun refreshList()
    suspend fun refreshConversation(id: String)
    suspend fun refreshModels()
    suspend fun refreshAlerts()
    fun openConversationId(): String?
}

class ConversationsRepository(
    private val api: SisyphosApi,
    private val tx: TransactionRunner,
    private val conversations: ConversationDao,
    private val messages: MessageDao,
    private val runs: RunDao,
    private val journal: JournalDao,
    private val history: HistoryDao,
    private val drafts: DraftDao,
    private val deleted: DeletedConversations = DeletedConversations(),
) {
    private val _nextCursor = MutableStateFlow<String?>(null)
    private val createdSeq = java.util.concurrent.atomic.AtomicLong()
    private val created = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** The cursor of the next older page, or null when the list is complete (or not loaded yet). */
    val nextCursor: StateFlow<String?> = _nextCursor.asStateFlow()

    fun observe(): Flow<List<ConversationEntity>> = conversations.observeVisible()

    /** Reloads the first page into Room and drops local rows the server no longer lists inside that window. */
    suspend fun refresh() {
        val mark = createdSeq.get()
        val before = conversations.stamps().associate { it.id to it.updatedAt }
        val page = api.conversations()
        // A conversation created here while the request was in flight is missing from the answer; it is not gone.
        val createdSince = created.filterValues { it > mark }.keys
        created.values.removeAll { it <= mark }
        tx.run {
            // Asked inside the transaction: a deletion that commits just before it must not be undone.
            val fresh = page.items.filterNot { deleted.isDeleted(it.id) }.map { it.toEntity() }
            conversations.upsertAll(fresh)
            val listed = fresh.map { it.id }.toSet()
            val window = if (page.nextCursor == null) {
                conversations.allIds()
            } else {
                fresh.minOfOrNull { it.updatedAt }?.let { conversations.idsUpdatedSince(it) }.orEmpty()
            }
            // Never purge a conversation that holds a message the server has not accepted yet, or a new one.
            // A row that changed here while the request was in flight (a reload of that chat) is newer than the answer.
            val changed = conversations.stamps().filter { before[it.id] != it.updatedAt }.map { it.id }
            val keep = messages.conversationIdsWithUnsent().toSet() + createdSince + changed
            val gone = window.filterNot { it in listed || it in keep }
            // Deleted elsewhere while this phone was away: what was typed there moves to the new chat.
            for (id in gone) drafts.get(id)?.let {
                drafts.append(LEFTOVER_DRAFT, it.text, it.external, System.currentTimeMillis())
            }
            if (gone.isNotEmpty()) purge(gone)
        }
        _nextCursor.value = page.nextCursor
    }

    /** Loads the page after [nextCursor]; does nothing when the list is complete. */
    suspend fun loadMore() {
        val cursor = _nextCursor.value ?: return
        val page = api.conversations(cursor)
        tx.run { conversations.upsertAll(page.items.filterNot { deleted.isDeleted(it.id) }.map { it.toEntity() }) }
        _nextCursor.value = page.nextCursor
    }

    suspend fun create(title: String? = null, model: String? = null): ConversationEntity {
        val entity = api.createConversation(title, model).toEntity()
        created[entity.id] = createdSeq.incrementAndGet()
        conversations.upsert(entity)
        return entity
    }

    suspend fun rename(id: String, title: String) {
        conversations.upsert(api.patchConversation(id, title = title).toEntity())
    }

    suspend fun changeModel(id: String, model: String) {
        conversations.upsert(api.patchConversation(id, model = model).toEntity())
    }

    /** Hides the row at once, deletes on the server, then drops its data; a failed call brings the row back. */
    suspend fun delete(id: String) {
        conversations.setDeleted(id, true)
        try {
            try {
                api.deleteConversation(id)
            } catch (e: ApiException) {
                if (e.code != "conversation_not_found") throw e
            }
        } catch (e: Exception) {
            conversations.setDeleted(id, false)
            throw e
        }
        deleted.mark(id) // an answer that was under way must not bring it back
        tx.run { purge(listOf(id)) }
    }

    private suspend fun purge(ids: List<String>) {
        conversations.deleteAll(ids)
        for (id in ids) {
            messages.deleteByConversation(id)
            runs.deleteByConversation(id)
            journal.deleteByConversation(id) // spec §11.8: Room too
            history.delete(id)
            drafts.delete(id)
        }
    }
}

class ChatRepository(
    private val api: SisyphosApi,
    private val tx: TransactionRunner,
    private val conversations: ConversationDao,
    private val messages: MessageDao,
    private val runs: RunDao,
    private val history: HistoryDao,
    private val drafts: DraftDao,
    /** Waits between network retries of one send; tests pass zeros. */
    private val retryDelaysMs: List<Long> = listOf(1_000, 2_000, 4_000),
    private val pause: suspend (Long) -> Unit = { delay(it) },
    private val newKey: () -> String = { Ulid.generate() },
    // The gateway's own format (millisecond precision, "Z"): created_at is compared as a string when ordering.
    private val now: () -> String = { ISO_MILLIS.format(Instant.now()) },
    /**
     * Where deliveries run. The app passes the pairing's session scope, so a send outlives the screen that
     * started it and ends with the pairing; the view model only observes Room. Null delivers inline (the caller
     * waits for the POST), which is what the unit tests use.
     */
    private val scope: CoroutineScope? = null,
    private val deleted: DeletedConversations = DeletedConversations(),
    /** Whether the events connection is up; see [retryLater]. */
    private val connected: () -> Boolean = { false },
    private val retryLaterMs: Long = 30_000,
) {
    private val retryPlanned = java.util.concurrent.atomic.AtomicBoolean()
    private val locks = ConcurrentHashMap<String, Mutex>()

    /** The conversation on screen; the sink reloads it on `sync.reset` and after a run ends. */
    @Volatile
    var openConversationId: String? = null

    /** A chat screen came to the front (resume): it is the open conversation now. */
    fun markOpen(conversationId: String) {
        openConversationId = conversationId
    }

    /** A chat screen went away (pause): clears the marker only while it still names that screen's own chat. */
    @Synchronized
    fun clearOpen(conversationId: String) {
        if (openConversationId == conversationId) openConversationId = null
    }

    fun observe(conversationId: String): Flow<List<MessageEntity>> = messages.observe(conversationId)

    /** Loads the newest page; returns `has_more`. */
    suspend fun refresh(conversationId: String): Boolean = store(conversationId, api.conversation(conversationId))

    /** Loads the page before the oldest message the server knows; returns `has_more`. */
    suspend fun loadOlder(conversationId: String): Boolean {
        val before = messages.oldestServerId(conversationId) ?: return refresh(conversationId)
        return store(conversationId, api.conversation(conversationId, before))
    }

    private suspend fun store(conversationId: String, detail: net.sisyphos.app.net.api.ConversationDetail): Boolean {
        var stored = false
        tx.run {
            // A reload that was under way when the conversation was deleted elsewhere must not write it back. Asked
            // inside the transaction, so a deletion that commits just before it counts too.
            if (deleted.isDeleted(conversationId)) return@run
            stored = true
            conversations.upsert(detail.conversation.toEntity())
            if (!detail.hasMore) history.markComplete(conversationId)
            messages.upsertAll(detail.messages.map { it.toEntity(conversationId, messages.get(it.id)) })
            // A run whose terminal event was missed (a sync.reset skipped it) must not stay "running" in the list.
            // Only the answer says how the run ended: the question carries the same run_id and is always "done"
            // (measured live: counting it ended every new conversation's first run as soon as it was opened).
            for (m in detail.messages) {
                if (m.role != "assistant") continue
                val runId = m.runId ?: continue
                val ended = when (m.statusValue) {
                    MessageStatus.DONE -> RunState.DONE to RunStage.DONE
                    MessageStatus.ERROR -> RunState.ERROR to RunStage.ERROR
                    MessageStatus.CANCELLED -> RunState.CANCELLED to RunStage.CANCELLED
                    else -> continue
                }
                val run = runs.get(runId) ?: continue
                if (!RunState.parse(run.state).isTerminal) {
                    runs.upsert(run.copy(state = ended.first.wire, stage = ended.second.wire))
                }
            }
        }
        return stored && detail.hasMore
    }

    /**
     * Sends a new message (A12): a pending row with a fresh `client_msg_id` first, then the POST. Returns the
     * pending row id (which is the key). A network failure retries with the same key before giving up.
     */
    suspend fun send(
        conversationId: String,
        text: String,
        model: String? = null,
        web: Boolean = false,
        attachments: List<String> = emptyList(),
        tools: Boolean = false,
        external: Boolean = false,
        server: Boolean = false,
        /**
         * The draft this text was typed in: removed in the same transaction that stores the pending row, but only
         * while it still is [draftText]. Another screen may have written a new one under the same key meanwhile.
         */
        draftKey: String? = null,
        draftText: String = text,
    ): String {
        val key = newKey()
        if (deleted.isDeleted(conversationId)) {
            // Deleted elsewhere while the owner wrote: there is nothing to send it to, and nothing typed is lost.
            drafts.append(LEFTOVER_DRAFT, text, external, System.currentTimeMillis())
            draftKey?.let { drafts.deleteIfText(it, draftText) }
            return key
        }
        tx.run {
            messages.upsert(
                MessageEntity(
                    id = key,
                    conversationId = conversationId,
                    role = "user",
                    text = text,
                    status = LocalStatus.SENDING,
                    model = model,
                    attachmentsJson = encodeIds(attachments),
                    createdAt = now(),
                    clientMsgId = key,
                    web = web,
                    tools = tools,
                    external = external,
                    server = server,
                ),
            )
            draftKey?.let { drafts.deleteIfText(it, draftText) }
        }
        dispatch(conversationId)
        return key
    }

    /** Tries a stored outgoing message again with the same `client_msg_id` (a network retry, A12). */
    suspend fun resend(pendingId: String) {
        val conversationId = messages.get(pendingId)?.conversationId ?: return
        // Then the messages that waited behind it go on, in the same turn under the same lock.
        launchInOrder(conversationId) { deliver(pendingId); drain(conversationId, mutableSetOf(pendingId)) }
    }

    /**
     * Drops an outgoing message the server did not accept (the owner chose "Sil" or took the text back to edit):
     * one that failed, or one that only waits behind a failed one. Under the conversation's lock, so no delivery of
     * it is in flight. Returns whether a row was deleted (false: it was accepted meanwhile, or is gone), and lets
     * the messages behind it go on.
     */
    suspend fun discard(pendingId: String): Boolean {
        val conversationId = messages.get(pendingId)?.conversationId ?: return false
        var deleted = false
        inOrder(conversationId) {
            val row = messages.get(pendingId)
            if (row != null && LocalStatus.isLocalOnly(row.status)) {
                messages.delete(pendingId)
                deleted = true
            }
        }
        if (deleted) dispatch(conversationId)
        return deleted
    }

    /**
     * Delivers what a restart (or a cleared view model) left in `sending`. Called when the events connection
     * comes up and once at start; one conversation at a time keeps its order, see [drain].
     */
    suspend fun resumePending() {
        for (conversationId in messages.resumable().map { it.conversationId }.distinct()) {
            launchInOrder(conversationId) { drain(conversationId) }
        }
    }

    /** Runs [work] outside the caller when there is a [scope] (a send outlives its screen), inline otherwise. */
    private suspend fun launchInOrder(conversationId: String, work: suspend () -> Unit) {
        val owner = scope ?: return inOrder(conversationId, work)
        owner.launch {
            try {
                inOrder(conversationId, work)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Never crash the process from a background send; each row says what happened to it.
            }
        }
    }

    /** One delivery at a time per conversation: the next message is not posted before the one before it is settled. */
    private suspend fun inOrder(conversationId: String, work: suspend () -> Unit) {
        val lock = locks.getOrPut(conversationId) { Mutex() }
        lock.withLock { work() }
    }

    /**
     * Delivers the conversation's undelivered messages oldest first. A message the server refused is settled (it
     * will not arrive), so the ones after it still go. A message that failed on the network may have reached the
     * server anyway, so nothing is posted past it: the later ones stay `sending` until the next resume retries
     * the oldest first. Messages of other conversations are not held up.
     */
    private suspend fun drain(conversationId: String, tried: MutableSet<String> = mutableSetOf()) {
        while (true) {
            val row = messages.resumable().firstOrNull { it.conversationId == conversationId } ?: return
            if (!tried.add(row.id)) return
            try {
                deliver(row.id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                messages.get(row.id)?.takeIf { it.status == LocalStatus.SENDING }?.let { fail(it, INTERNAL_ERROR, null) }
            }
            val after = messages.get(row.id)
            if (after != null && after.status == LocalStatus.SEND_FAILED && after.errorCode == NETWORK_ERROR) {
                retryLater()
                return
            }
        }
    }

    /**
     * The queue is resumed when the events connection comes up. A POST can fail while that connection stays up
     * (measured live: the proxy was replaced and kept the open socket), and then nothing would ever resume it. So
     * look again after a while, as long as the connection is up; without it the reconnect does the resume.
     */
    private fun retryLater() {
        val owner = scope ?: return
        if (!retryPlanned.compareAndSet(false, true)) return
        owner.launch {
            try {
                delay(retryLaterMs)
            } finally {
                retryPlanned.set(false)
            }
            if (connected()) resumePending()
        }
    }

    private suspend fun dispatch(conversationId: String) {
        launchInOrder(conversationId) { drain(conversationId) }
    }

    /**
     * "Yeniden dene" on a failed answer: a new message with the same content and a new key (A12). Returns the
     * new pending id, or null when the question behind the answer is not known locally.
     */
    suspend fun retry(assistantMessageId: String): String? {
        val answer = messages.get(assistantMessageId) ?: return null
        val runId = answer.runId ?: return null
        val question = messages.byRun(runId).firstOrNull { it.role == "user" } ?: return null
        return send(
            conversationId = answer.conversationId,
            text = question.text,
            model = answer.model ?: question.model,
            // The question remembers the choices; what the answer carries is the fallback for rows that lost them (REST reload).
            web = question.web || decodeSources(answer.sourcesJson).isNotEmpty(),
            attachments = decodeIds(question.attachmentsJson),
            tools = question.tools,
            external = question.external,
            server = question.server || answer.healthJson != null,
        )
    }

    /** Cancels a run; a run that is already finished is not an error. */
    suspend fun cancel(runId: String) {
        try {
            api.cancelRun(runId)
        } catch (e: ApiException) {
            if (e.code != "run_finished") throw e
        }
    }

    suspend fun upload(bytes: ByteArray, filename: String, mime: String): UploadDto = api.upload(bytes, filename, mime)

    private suspend fun deliver(pendingId: String) {
        // Read and marked in one step: a deletion in between must not be undone by the write.
        val row = tx.run {
            messages.get(pendingId)?.takeIf { it.clientMsgId != null }?.also {
                messages.upsert(it.copy(status = LocalStatus.SENDING, errorCode = null, errorMessage = null))
            }
        } ?: return
        val key = row.clientMsgId ?: return
        val request = PostMessageRequest(
            key, row.text, row.model, row.web, decodeIds(row.attachmentsJson),
            tools = if (row.tools) true else null, external = if (row.external) true else null,
            server = if (row.server) true else null,
        )
        val response = post(row, request) ?: return
        val early = commit(row, response)
        if (early != null) reconcile(row.conversationId, response, early)
    }

    /** The POST with its network retries (same key); null after the row was marked `send_failed`. */
    private suspend fun post(row: MessageEntity, request: PostMessageRequest): PostMessageResponse? {
        var attempt = 0
        while (true) {
            try {
                return api.postMessage(row.conversationId, request)
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                if (attempt >= retryDelaysMs.size) return fail(row, NETWORK_ERROR, null).let { null }
                pause(retryDelaysMs[attempt++])
            } catch (e: ApiException) {
                if (e.status !in NOT_THROUGH) return fail(row, e.code, e.message).let { null }
                // The gateway or a proxy in front of it could not take the message right now (a restart): the same as
                // no network, but the answer's own text stays for the screen.
                if (attempt >= retryDelaysMs.size) return fail(row, NETWORK_ERROR, e.message).let { null }
                pause(retryDelaysMs[attempt++])
            }
        }
    }

    private suspend fun fail(row: MessageEntity, code: String, message: String?) = tx.run {
        // Only a row that is still there: when its conversation was deleted while the POST was on its way, the text
        // has moved to the new chat's draft, and writing the row back would send it again into nowhere.
        if (messages.get(row.id) != null) {
            messages.upsert(row.copy(status = LocalStatus.SEND_FAILED, errorCode = code, errorMessage = message))
        }
    }

    /**
     * The server accepted the message: swap the pending row for the real ones, in one transaction. Returns the
     * run row that events had already written (a shadow row), or null when none did.
     */
    private suspend fun commit(row: MessageEntity, response: PostMessageResponse): RunEntity? = tx.run {
        if (deleted.isDeleted(row.conversationId)) {
            // Accepted, but the conversation was deleted meanwhile: it must not come back. The text is not lost: the
            // deletion moved it to the new chat's draft, unless this row was written after it.
            if (messages.get(row.id) != null) {
                messages.delete(row.id)
                drafts.append(LEFTOVER_DRAFT, row.text, row.external, System.currentTimeMillis())
            }
            return@run null
        }
        messages.delete(row.id)
        messages.upsert(
            row.copy(
                id = response.userMessageId,
                status = MessageStatus.DONE.wire,
                runId = response.runId,
                clientMsgId = null,
            ),
        )
        // Events may already have written this run (a shadow row without a conversation): keep their stage.
        val early = runs.get(response.runId)
        // A run that already ended must not get a `pending` answer next to it, even if the REST read below fails.
        val ended = early?.let { RunState.parse(it.state) }?.takeIf { it.isTerminal }
        // Events can outrun this response; never clobber what they already wrote.
        messages.insertIgnore(
            MessageEntity(
                id = response.assistantMessageId,
                conversationId = row.conversationId,
                role = "assistant",
                text = "",
                status = ended?.let { messageStatusOf(it) } ?: MessageStatus.PENDING.wire,
                model = row.model,
                runId = response.runId,
                createdAt = row.createdAt,
            ),
        )
        runs.upsert(
            early?.copy(conversationId = row.conversationId, assistantMessageId = response.assistantMessageId)
                ?: RunEntity(
                    id = response.runId,
                    conversationId = row.conversationId,
                    assistantMessageId = response.assistantMessageId,
                    stage = RunStage.QUEUED.wire,
                    state = RunState.QUEUED.wire,
                ),
        )
        early
    }

    private fun messageStatusOf(state: RunState): String = when (state) {
        RunState.DONE -> MessageStatus.DONE.wire
        RunState.ERROR -> MessageStatus.ERROR.wire
        RunState.CANCELLED -> MessageStatus.CANCELLED.wire
        else -> MessageStatus.PENDING.wire
    }

    /**
     * Events for this run arrived before the 202, and the sink could only keep their stage. Read the run over
     * REST (text so far, sources, state) to settle the answer; a terminal run also reloads the conversation so
     * the answer row gets its final text, status and sources. Best effort: the send itself already succeeded,
     * so a failure here must never retry the POST.
     */
    private suspend fun reconcile(conversationId: String, response: PostMessageResponse, early: RunEntity) {
        val dto = try {
            api.run(response.runId)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        if (dto != null) {
            tx.run {
                val answer = messages.get(response.assistantMessageId) ?: return@run
                var updated = answer
                if (DeltaMerge.length(dto.textSoFar) > DeltaMerge.length(answer.text)) {
                    updated = updated.copy(text = dto.textSoFar)
                }
                if (dto.sources.isNotEmpty() && decodeSources(answer.sourcesJson).isEmpty()) {
                    updated = updated.copy(sourcesJson = encodeSources(dto.sources))
                }
                dto.health?.takeIf { answer.healthJson == null }?.let { updated = updated.copy(healthJson = encodeHealth(it)) }
                if (updated != answer) messages.upsert(updated)
            }
        }
        val terminal = dto?.stateValue?.isTerminal ?: RunState.parse(early.state).isTerminal
        if (terminal) {
            try {
                refresh(conversationId)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The local rows already carry the terminal status; the next open reloads the details.
            }
        }
    }

    companion object {
        const val NETWORK_ERROR = "network"

        /** HTTP statuses that mean "did not get through" (too many requests, bad gateway, unavailable, timeout). */
        private val NOT_THROUGH = setOf(429, 502, 503, 504)
        const val INTERNAL_ERROR = "internal"
    }
}

class ModelsRepository(private val api: SisyphosApi, private val state: ModelsState) {
    suspend fun refresh() = state.replaceAll(api.models())
}

class MonitorRepository(
    private val api: SisyphosApi,
    private val alerts: AlertsState,
    /** Told the ids of the open alerts after each snapshot, so that notifications of resolved ones go away. */
    private val onSnapshot: (Set<String>) -> Unit = {},
) {
    /** The doctor's report, measured now. */
    suspend fun health(): HealthDto = api.serverHealth()
    suspend fun repair(finding: String): RepairResponse = api.repair(finding)

    /** Reads the snapshot, seeds the open alerts, and returns it for the server screen. */
    suspend fun refresh() = api.monitorSnapshot().also {
        alerts.replaceAll(it.alerts)
        // Before the first sampling (a gateway that just restarted) the list is empty because nothing is known yet,
        // not because the alerts are over: it must not cancel the notifications of alerts that are still open.
        if (it.sampledAt != null) onSnapshot(it.alerts.map { alert -> alert.alertId }.toSet())
    }
}

/** The REST side of the sink, built from the repositories. */
class ApiRestRefresher(
    private val api: SisyphosApi,
    private val conversations: ConversationsRepository,
    private val chat: ChatRepository,
    private val models: ModelsRepository,
    private val monitor: MonitorRepository,
) : RestRefresher {
    override suspend fun fetchRun(id: String): RunDto = api.run(id)
    override suspend fun refreshList() = conversations.refresh()
    override suspend fun refreshConversation(id: String) {
        chat.refresh(id)
    }

    override suspend fun refreshModels() = models.refresh()
    override suspend fun refreshAlerts() {
        monitor.refresh()
    }

    override fun openConversationId(): String? = chat.openConversationId
}
