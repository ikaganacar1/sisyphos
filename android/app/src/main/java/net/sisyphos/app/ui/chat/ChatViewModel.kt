package net.sisyphos.app.ui.chat

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import net.sisyphos.app.data.ModelInfo
import net.sisyphos.app.data.db.ConversationEntity
import net.sisyphos.app.data.db.JournalEntity
import net.sisyphos.app.data.db.LocalStatus
import net.sisyphos.app.data.db.MessageEntity
import net.sisyphos.app.data.db.RunEntity
import net.sisyphos.app.data.decodeIds
import net.sisyphos.app.data.decodeSources
import net.sisyphos.app.net.api.MessageStatus
import net.sisyphos.app.net.api.ModelState
import net.sisyphos.app.net.api.RunStage
import net.sisyphos.app.net.api.SourceDto
import net.sisyphos.app.net.api.UploadDto
import net.sisyphos.app.tools.ToolRegistry

/** What the chat screen needs from the data layer; the app wires the repositories, tests a fake. */
interface ChatBackend {
    fun messages(conversationId: String): Flow<List<MessageEntity>>
    fun conversation(conversationId: String): Flow<ConversationEntity?>
    fun run(assistantMessageId: String): Flow<RunEntity?>
    val models: StateFlow<List<ModelInfo>>
    val defaultTextModel: Flow<String?>
    suspend fun refresh(conversationId: String): Boolean
    suspend fun loadOlder(conversationId: String): Boolean
    suspend fun refreshModels()
    suspend fun create(model: String?): String
    suspend fun send(conversationId: String, text: String, model: String?, web: Boolean,
        attachments: List<String>, tools: Boolean): String
    suspend fun resend(pendingId: String)
    suspend fun retry(assistantMessageId: String): String?
    suspend fun cancel(runId: String)
    suspend fun upload(bytes: ByteArray, filename: String, mime: String): UploadDto
    suspend fun changeModel(conversationId: String, model: String)
    suspend fun rename(conversationId: String, title: String)
    suspend fun delete(conversationId: String)
    fun setOpen(conversationId: String?)

    /** The phone's tool registry: titles and risk classes of the cards. */
    val toolRegistry: ToolRegistry

    /** The open approval cards of this conversation (journal rows still waiting for the owner). */
    fun proposals(conversationId: String): Flow<List<JournalEntity>>

    /** True while at least one tool is switched on in the Araçlar screen. */
    fun toolsEnabled(): Flow<Boolean>
    fun approveProposal(proposalId: String)
    fun denyProposal(proposalId: String)
}

/** A picked file after the app has read (and, for photos, downscaled) it. */
class PreparedFile(val bytes: ByteArray, val name: String, val mime: String)

enum class UserDelivery { SENT, SENDING, FAILED }

sealed interface ChatItem {
    val key: String

    data class User(
        val message: MessageEntity,
        val delivery: UserDelivery,
        val attachmentCount: Int,
    ) : ChatItem {
        override val key: String get() = message.id
    }

    data class Assistant(
        val message: MessageEntity,
        val sources: List<SourceDto>,
        /** Non-null while the run of this answer is in flight. */
        val live: RunStatus?,
        val runId: String?,
        val failed: Boolean,
        val cancelled: Boolean,
        /** The answer was cut at the token limit (`finish_reason == "length"`). */
        val truncated: Boolean,
        /** Open approval cards of this answer's run (the card goes away when the journal row leaves `received`). */
        val proposals: List<ProposalCard> = emptyList(),
    ) : ChatItem {
        override val key: String get() = message.id
    }
}

data class AttachmentUi(val localId: Long, val name: String, val uploadId: String?, val uploading: Boolean)

data class ChatUiState(
    val conversationId: String? = null,
    val title: String = "",
    val model: String? = null,
    val modelState: ModelState? = null,
    val models: List<ModelInfo> = emptyList(),
    val web: Boolean = false,
    /** The "Araçlar" toggle; only ever true for a model with tools while at least one tool is on. */
    val tools: Boolean = false,
    val toolsAvailable: Boolean = false,
    val draft: String = "",
    /** Bumped only when the ViewModel itself replaces the draft (send, restore, share), never by typing. */
    val draftVersion: Int = 0,
    val attachments: List<AttachmentUi> = emptyList(),
    val items: List<ChatItem> = emptyList(),
    /** The run to stop, while one is in flight. */
    val activeRunId: String? = null,
    val running: Boolean = false,
    val hasMore: Boolean = false,
    val canSend: Boolean = false,
)

enum class ChatError { CREATE, SEND, RETRY_UNAVAILABLE, UPLOAD, UPLOAD_LIMIT, MODEL, CANCEL, RENAME, DELETE }

sealed interface ChatEvent {
    data class Error(val error: ChatError) : ChatEvent

    /** The conversation was deleted; leave the screen. */
    data object Left : ChatEvent
}

@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModel(
    private val backend: ChatBackend,
    initialConversationId: String?,
    private val prepare: suspend (uri: String) -> PreparedFile,
) : ViewModel() {
    private val conversationId = MutableStateFlow(initialConversationId)
    /** The draft and how many times the ViewModel replaced it; one flow, so the two never disagree. */
    private data class Draft(val text: String = "", val version: Int = 0)

    private val draft = MutableStateFlow(Draft())

    /** A change the composer did not make itself: the field has to show it. */
    private fun replaceDraft(transform: (String) -> String) = draft.update { Draft(transform(it.text), it.version + 1) }
    private val web = MutableStateFlow(false)
    private val tools = MutableStateFlow(false)
    private val attachments = MutableStateFlow<List<AttachmentUi>>(emptyList())
    private val chosenModel = MutableStateFlow<String?>(null)
    private val hasMore = MutableStateFlow(false)
    private var nextLocalId = 1L
    private var loadingOlder = false
    private val events = Channel<ChatEvent>(Channel.BUFFERED)

    /** One-shot results for a snackbar or navigation. */
    val effects: Flow<ChatEvent> = events.receiveAsFlow()

    private val messages = conversationId.flatMapLatest { id ->
        if (id == null) flowOf(emptyList()) else backend.messages(id)
    }
    private val conversation = conversationId.flatMapLatest { id ->
        if (id == null) flowOf(null) else backend.conversation(id)
    }

    /** The newest answer that is still pending; its run drives the status line. */
    private val liveRun: Flow<RunEntity?> = messages
        .map { list -> list.lastOrNull { it.role == "assistant" && it.status == MessageStatus.PENDING.wire }?.id }
        .distinctUntilChanged()
        .flatMapLatest { id -> if (id == null) flowOf(null) else backend.run(id) }

    private val cards = conversationId.flatMapLatest { id ->
        if (id == null) flowOf(emptyList()) else backend.proposals(id)
    }

    private val remote = combine(
        messages, conversation, liveRun, backend.models, backend.defaultTextModel,
    ) { list, conv, run, models, default -> Remote(list, conv, run, models, default) }

    private val toolState = combine(tools, backend.toolsEnabled(), cards) { on, enabled, rows ->
        ToolState(on, enabled, rows)
    }

    val state: StateFlow<ChatUiState> = combine(
        remote, draft, web, attachments, combine(chosenModel, hasMore, toolState) { m, h, t -> Triple(m, h, t) },
    ) { r, text, webOn, files, (picked, more, toolsNow) ->
        build(r, text, webOn, files, picked, more, toolsNow)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, ChatUiState(conversationId = initialConversationId))

    init {
        conversationId.value?.let { open(it) }
        viewModelScope.launch { runCatching { backend.refreshModels() } }
    }

    private fun open(id: String) {
        backend.setOpen(id)
        viewModelScope.launch {
            try {
                hasMore.value = backend.refresh(id)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Offline: Room still shows what it has; the connection banner says why.
            }
        }
    }

    override fun onCleared() {
        backend.setOpen(null)
    }

    // ---- intents ----

    fun setDraft(text: String) {
        draft.update { it.copy(text = text) }
    }

    fun toggleWeb() = web.update { !it }

    fun toggleTools() = tools.update { !it }

    /** "İzin ver" on a card. */
    fun approve(proposalId: String) = backend.approveProposal(proposalId)

    /** "Reddet" on a card. */
    fun deny(proposalId: String) = backend.denyProposal(proposalId)

    fun selectModel(name: String) {
        val id = conversationId.value
        chosenModel.value = name
        if (id == null) return
        viewModelScope.launch { guarded(ChatError.MODEL) { backend.changeModel(id, name) } }
    }

    /** True from the tap on "send" until the conversation exists and the message is stored; blocks a double tap. */
    private var sending = false

    fun send() {
        val text = draft.value.text.trim()
        if (sending || text.isEmpty() || state.value.running || attachments.value.any { it.uploading }) return
        val sentDraft = draft.value.text
        val sentAttachments = attachments.value
        val files = sentAttachments.mapNotNull { it.uploadId }
        val webOn = web.value
        val toolsOn = tools.value && state.value.toolsAvailable
        val model = state.value.model
        // Cleared before the (slow) create, otherwise a second tap would create a second conversation.
        sending = true
        replaceDraft { "" }
        attachments.value = emptyList()
        viewModelScope.launch {
            try {
                val id = try {
                    conversationId.value ?: backend.create(model).also {
                        conversationId.value = it
                        open(it)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    replaceDraft { it.ifEmpty { sentDraft } }
                    if (attachments.value.isEmpty()) attachments.value = sentAttachments
                    events.send(ChatEvent.Error(ChatError.CREATE))
                    return@launch
                }
                guarded(ChatError.SEND) { backend.send(id, text, model, webOn, files, toolsOn) }
            } finally {
                sending = false
            }
        }
    }

    fun resend(pendingId: String) {
        viewModelScope.launch { guarded(ChatError.SEND) { backend.resend(pendingId) } }
    }

    /** "Yeniden dene" on a failed answer: a new message with the same content (A12). */
    fun retry(assistantMessageId: String) {
        viewModelScope.launch {
            guarded(ChatError.SEND) {
                if (backend.retry(assistantMessageId) == null) events.send(ChatEvent.Error(ChatError.RETRY_UNAVAILABLE))
            }
        }
    }

    fun stop() {
        val runId = state.value.activeRunId ?: return
        viewModelScope.launch { guarded(ChatError.CANCEL) { backend.cancel(runId) } }
    }

    fun loadOlder() {
        val id = conversationId.value ?: return
        if (loadingOlder || !hasMore.value) return
        loadingOlder = true
        viewModelScope.launch {
            try {
                hasMore.value = backend.loadOlder(id)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Try again on the next scroll to the top.
            } finally {
                loadingOlder = false
            }
        }
    }

    fun attach(uri: String) = addAttachment { prepare(uri) }

    /** A file that is already read (the share target copies it while the read grant lasts). */
    fun attachPrepared(file: PreparedFile) = addAttachment { file }

    /** Puts shared text in front of what is typed; it is never sent by itself. */
    fun appendDraft(text: String) {
        replaceDraft { if (it.isBlank()) text else it + "\n" + text }
    }

    private fun addAttachment(load: suspend () -> PreparedFile) {
        if (attachments.value.size >= MAX_ATTACHMENTS) {
            viewModelScope.launch { events.send(ChatEvent.Error(ChatError.UPLOAD_LIMIT)) }
            return
        }
        val localId = nextLocalId++
        attachments.update { it + AttachmentUi(localId, "", null, uploading = true) }
        viewModelScope.launch {
            try {
                val file = load()
                attachments.update { list -> list.map { if (it.localId == localId) it.copy(name = file.name) else it } }
                val uploaded = backend.upload(file.bytes, file.name, file.mime)
                attachments.update { list ->
                    list.map { if (it.localId == localId) it.copy(uploadId = uploaded.uploadId,
                        uploading = false) else it }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                attachments.update { list -> list.filterNot { it.localId == localId } }
                events.send(ChatEvent.Error(ChatError.UPLOAD))
            }
        }
    }

    fun removeAttachment(localId: Long) = attachments.update { list -> list.filterNot { it.localId == localId } }

    fun rename(title: String) {
        val id = conversationId.value ?: return
        val clean = title.trim()
        if (clean.isEmpty()) return
        viewModelScope.launch { guarded(ChatError.RENAME) { backend.rename(id, clean) } }
    }

    fun delete() {
        val id = conversationId.value
        if (id == null) {
            events.trySend(ChatEvent.Left)
            return
        }
        viewModelScope.launch {
            guarded(ChatError.DELETE) {
                backend.delete(id)
                events.send(ChatEvent.Left)
            }
        }
    }

    private suspend fun guarded(error: ChatError, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            events.send(ChatEvent.Error(error))
        }
    }

    // ---- state ----

    private class Remote(
        val messages: List<MessageEntity>,
        val conversation: ConversationEntity?,
        val run: RunEntity?,
        val models: List<ModelInfo>,
        val defaultModel: String?,
    )

    private class ToolState(val on: Boolean, val enabled: Boolean, val rows: List<JournalEntity>)

    private fun build(
        r: Remote,
        text: Draft,
        webOn: Boolean,
        files: List<AttachmentUi>,
        picked: String?,
        more: Boolean,
        toolsNow: ToolState,
    ): ChatUiState {
        val model = r.conversation?.model ?: picked ?: r.defaultModel
        val info = r.models.firstOrNull { it.name == model }
        val items = withCards(
            r.messages.filter { it.role == "user" || it.role == "assistant" }.map { toItem(it, r, info) },
            toolsNow.rows.map { it.toCard(backend.toolRegistry) },
        )
        val live = items.filterIsInstance<ChatItem.Assistant>().lastOrNull { it.live != null }
        val sending = items.any { it is ChatItem.User && it.delivery == UserDelivery.SENDING }
        val busy = live != null || sending
        return ChatUiState(
            conversationId = conversationId.value,
            title = r.conversation?.title.orEmpty(),
            model = model,
            modelState = info?.state,
            models = r.models,
            web = webOn,
            tools = toolsNow.on,
            toolsAvailable = info?.tools == true && toolsNow.enabled,
            draft = text.text,
            draftVersion = text.version,
            attachments = files,
            items = items,
            activeRunId = live?.runId,
            running = busy,
            hasMore = more,
            canSend = text.text.isNotBlank() && !busy && files.none { it.uploading },
        )
    }

    /** A card goes under its own answer; one whose answer is not in the list goes under the last answer. */
    private fun withCards(items: List<ChatItem>, cards: List<ProposalCard>): List<ChatItem> {
        if (cards.isEmpty()) return items
        val ids = items.filterIsInstance<ChatItem.Assistant>().map { it.message.id }
        val last = ids.lastOrNull() ?: return items
        val owner = cards.associate { it.proposalId to (it.assistantMessageId.takeIf { id -> id in ids } ?: last) }
        return items.map { item ->
            if (item !is ChatItem.Assistant) return@map item
            item.copy(proposals = cards.filter { owner[it.proposalId] == item.message.id })
        }
    }

    private fun toItem(m: MessageEntity, r: Remote, info: ModelInfo?): ChatItem {
        if (m.role == "user") {
            val delivery = when (m.status) {
                LocalStatus.SENDING -> UserDelivery.SENDING
                LocalStatus.SEND_FAILED -> UserDelivery.FAILED
                else -> UserDelivery.SENT
            }
            return ChatItem.User(m, delivery, decodeIds(m.attachmentsJson).size)
        }
        val pending = m.status == MessageStatus.PENDING.wire
        val run = r.run?.takeIf { it.assistantMessageId == m.id }
        // A photo can move the run to the vision model, so the loading progress may belong to another model than
        // the one the message names: llama-swap loads one model at a time, so take the one that is loading.
        val modelInfo = r.models.firstOrNull { it.name == m.model && it.loadingStage != null }
            ?: r.models.firstOrNull { it.loadingStage != null }
            ?: r.models.firstOrNull { it.name == m.model } ?: info
        return ChatItem.Assistant(
            message = m,
            sources = decodeSources(m.sourcesJson),
            live = if (pending) liveStatus(run, modelInfo) else null,
            runId = m.runId ?: run?.id,
            failed = m.status == MessageStatus.ERROR.wire,
            cancelled = m.status == MessageStatus.CANCELLED.wire,
            truncated = m.finishReason == "length",
        )
    }

    private fun liveStatus(run: RunEntity?, model: ModelInfo?): RunStatus {
        val stage = run?.let { RunStage.parse(it.stage) } ?: RunStage.QUEUED
        val loading = stage == RunStage.LOADING_MODEL
        return RunStatus(
            stage = if (stage == RunStage.UNKNOWN) RunStage.QUEUED else stage,
            detail = run?.detail.orEmpty(),
            loadingStage = if (loading) model?.loadingStage else null,
            elapsedS = if (loading) model?.loadingElapsedS?.toInt() else null,
        )
    }

    class Factory(
        private val backend: ChatBackend,
        private val conversationId: String?,
        private val prepare: suspend (String) -> PreparedFile,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            ChatViewModel(backend, conversationId, prepare) as T
    }

    companion object {
        const val MAX_ATTACHMENTS = 4
    }
}
