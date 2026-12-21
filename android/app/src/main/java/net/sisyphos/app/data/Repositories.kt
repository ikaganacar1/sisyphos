package net.sisyphos.app.data

import java.io.IOException
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import net.sisyphos.app.data.db.ConversationDao
import net.sisyphos.app.data.db.ConversationEntity
import net.sisyphos.app.data.db.LocalStatus
import net.sisyphos.app.data.db.MessageDao
import net.sisyphos.app.data.db.MessageEntity
import net.sisyphos.app.data.db.RunDao
import net.sisyphos.app.data.db.RunEntity
import net.sisyphos.app.data.db.TransactionRunner
import net.sisyphos.app.net.api.ApiException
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
    fun openConversationId(): String?
}

class ConversationsRepository(
    private val api: SisyphosApi,
    private val tx: TransactionRunner,
    private val conversations: ConversationDao,
    private val messages: MessageDao,
    private val runs: RunDao,
) {
    private val _nextCursor = MutableStateFlow<String?>(null)

    /** The cursor of the next older page, or null when the list is complete (or not loaded yet). */
    val nextCursor: StateFlow<String?> = _nextCursor.asStateFlow()

    fun observe(): Flow<List<ConversationEntity>> = conversations.observeVisible()

    /** Reloads the first page into Room and drops local rows the server no longer lists inside that window. */
    suspend fun refresh() {
        val page = api.conversations()
        tx.run {
            val fresh = page.items.map { it.toEntity() }
            conversations.upsertAll(fresh)
            val listed = fresh.map { it.id }.toSet()
            val window = if (page.nextCursor == null) {
                conversations.allIds()
            } else {
                fresh.minOfOrNull { it.updatedAt }?.let { conversations.idsUpdatedSince(it) }.orEmpty()
            }
            val gone = window.filterNot { it in listed }
            if (gone.isNotEmpty()) purge(gone)
        }
        _nextCursor.value = page.nextCursor
    }

    /** Loads the page after [nextCursor]; does nothing when the list is complete. */
    suspend fun loadMore() {
        val cursor = _nextCursor.value ?: return
        val page = api.conversations(cursor)
        conversations.upsertAll(page.items.map { it.toEntity() })
        _nextCursor.value = page.nextCursor
    }

    suspend fun create(title: String? = null, model: String? = null): ConversationEntity {
        val entity = api.createConversation(title, model).toEntity()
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
        tx.run { purge(listOf(id)) }
    }

    private suspend fun purge(ids: List<String>) {
        conversations.deleteAll(ids)
        for (id in ids) {
            messages.deleteByConversation(id)
            runs.deleteByConversation(id)
        }
    }
}

class ChatRepository(
    private val api: SisyphosApi,
    private val tx: TransactionRunner,
    private val conversations: ConversationDao,
    private val messages: MessageDao,
    private val runs: RunDao,
    /** Waits between network retries of one send; tests pass zeros. */
    private val retryDelaysMs: List<Long> = listOf(1_000, 2_000, 4_000),
    private val pause: suspend (Long) -> Unit = { delay(it) },
    private val newKey: () -> String = { Ulid.generate() },
    // The gateway's own format (millisecond precision, "Z"): created_at is compared as a string when ordering.
    private val now: () -> String = { ISO_MILLIS.format(Instant.now()) },
) {
    /** The conversation on screen; the sink reloads it on `sync.reset` and after a run ends. */
    @Volatile
    var openConversationId: String? = null

    fun observe(conversationId: String): Flow<List<MessageEntity>> = messages.observe(conversationId)

    /** Loads the newest page; returns `has_more`. */
    suspend fun refresh(conversationId: String): Boolean = store(conversationId, api.conversation(conversationId))

    /** Loads the page before the oldest message the server knows; returns `has_more`. */
    suspend fun loadOlder(conversationId: String): Boolean {
        val before = messages.oldestServerId(conversationId) ?: return refresh(conversationId)
        return store(conversationId, api.conversation(conversationId, before))
    }

    private suspend fun store(conversationId: String, detail: net.sisyphos.app.net.api.ConversationDetail): Boolean {
        tx.run {
            conversations.upsert(detail.conversation.toEntity())
            messages.upsertAll(detail.messages.map { it.toEntity(conversationId, messages.get(it.id)) })
        }
        return detail.hasMore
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
    ): String {
        val key = newKey()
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
            ),
        )
        deliver(key)
        return key
    }

    /** Tries a stored outgoing message again with the same `client_msg_id` (a network retry, A12). */
    suspend fun resend(pendingId: String) = deliver(pendingId)

    /** Delivers what a restart left in `sending`. */
    suspend fun resumePending() {
        for (row in messages.sending()) deliver(row.id)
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
            web = decodeSources(answer.sourcesJson).isNotEmpty(),
            attachments = decodeIds(question.attachmentsJson),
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
        val row = messages.get(pendingId) ?: return
        val key = row.clientMsgId ?: return
        val request = PostMessageRequest(key, row.text, row.model, row.web, decodeIds(row.attachmentsJson))
        messages.upsert(row.copy(status = LocalStatus.SENDING, errorCode = null, errorMessage = null))
        var attempt = 0
        while (true) {
            try {
                commit(row, api.postMessage(row.conversationId, request))
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                if (attempt >= retryDelaysMs.size) return fail(row, NETWORK_ERROR, null)
                pause(retryDelaysMs[attempt++])
            } catch (e: ApiException) {
                return fail(row, e.code, e.message)
            }
        }
    }

    private suspend fun fail(row: MessageEntity, code: String, message: String?) {
        messages.upsert(row.copy(status = LocalStatus.SEND_FAILED, errorCode = code, errorMessage = message))
    }

    /** The server accepted the message: swap the pending row for the real ones, in one transaction. */
    private suspend fun commit(row: MessageEntity, response: PostMessageResponse) = tx.run {
        messages.delete(row.id)
        messages.upsert(
            row.copy(
                id = response.userMessageId,
                status = MessageStatus.DONE.wire,
                runId = response.runId,
                clientMsgId = null,
            ),
        )
        // Events can outrun this response; never clobber what they already wrote.
        messages.insertIgnore(
            MessageEntity(
                id = response.assistantMessageId,
                conversationId = row.conversationId,
                role = "assistant",
                text = "",
                status = MessageStatus.PENDING.wire,
                model = row.model,
                runId = response.runId,
                createdAt = row.createdAt,
            ),
        )
        // Events may already have written this run (a shadow row without a conversation): keep their stage.
        val early = runs.get(response.runId)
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
    }

    companion object {
        const val NETWORK_ERROR = "network"
    }
}

class ModelsRepository(private val api: SisyphosApi, private val state: ModelsState) {
    suspend fun refresh() = state.replaceAll(api.models())
}

class MonitorRepository(private val api: SisyphosApi, private val alerts: AlertsState) {
    /** Reads the snapshot, seeds the open alerts, and returns it for the server screen. */
    suspend fun refresh() = api.monitorSnapshot().also { alerts.replaceAll(it.alerts) }
}

/** The REST side of the sink, built from the repositories. */
class ApiRestRefresher(
    private val api: SisyphosApi,
    private val conversations: ConversationsRepository,
    private val chat: ChatRepository,
    private val models: ModelsRepository,
) : RestRefresher {
    override suspend fun fetchRun(id: String): RunDto = api.run(id)
    override suspend fun refreshList() = conversations.refresh()
    override suspend fun refreshConversation(id: String) {
        chat.refresh(id)
    }

    override suspend fun refreshModels() = models.refresh()
    override fun openConversationId(): String? = chat.openConversationId
}
