package net.sisyphos.app.ui.chat

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import net.sisyphos.app.data.ChatRepository
import net.sisyphos.app.data.ConversationGone
import net.sisyphos.app.data.LEFTOVER_DRAFT
import net.sisyphos.app.data.ModelInfo
import net.sisyphos.app.data.NEW_CHAT_DRAFT
import net.sisyphos.app.data.SEPARATOR
import net.sisyphos.app.data.db.ConversationEntity
import net.sisyphos.app.data.db.DraftEntity
import net.sisyphos.app.data.db.JournalEntity
import net.sisyphos.app.data.db.LocalStatus
import net.sisyphos.app.data.db.MessageEntity
import net.sisyphos.app.data.db.RunEntity
import net.sisyphos.app.data.decodeHealth
import net.sisyphos.app.data.decodeIds
import net.sisyphos.app.data.decodeSources
import net.sisyphos.app.net.api.HealthDto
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
        attachments: List<String>, tools: Boolean, external: Boolean, server: Boolean, draftKey: String?, draftText: String): String
    suspend fun resend(pendingId: String)
    suspend fun retry(assistantMessageId: String): String?
    suspend fun cancel(runId: String)
    suspend fun upload(bytes: ByteArray, filename: String, mime: String): UploadDto
    suspend fun changeModel(conversationId: String, model: String)
    suspend fun rename(conversationId: String, title: String)
    suspend fun delete(conversationId: String)

    /** Drops an outgoing message the server did not accept (the owner chose "Sil" or took the text back). */
    suspend fun discard(pendingId: String): Boolean

    /** This chat is on screen (resumed): notifications for it are not needed and a reset reloads it. */
    fun markOpen(conversationId: String)

    /** This chat left the screen (paused); only clears the marker while it still names this chat. */
    fun clearOpen(conversationId: String)

    /** Where a send runs so that it outlives the screen: the pairing's session. */
    val scope: CoroutineScope

    /** The stored draft of a conversation, or null. */
    suspend fun loadDraft(key: String): DraftEntity?

    /** A new-chat screen opens on its own key; with [leftovers] it takes the texts that have no screen any more. */
    suspend fun openNewDraft(key: String, leftovers: Boolean): DraftEntity?

    /** Stores the draft of [key]; blank text removes it. */
    suspend fun saveDraft(key: String, text: String, external: Boolean)

    /** Puts [text] behind the draft [to] and empties [from], in one step. */
    suspend fun moveDraft(from: String, to: String, text: String, external: Boolean)

    /** What the field of a deleted conversation holds goes to the leftovers, in place of the stored copy [moved]. */
    suspend fun takeOverDraft(moved: String, text: String, external: Boolean)

    /** Conversations deleted somewhere else (after Room has been changed). */
    val deletions: Flow<ConversationGone>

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

/** WAITING: queued behind a message that failed on the network, so it goes out only when the connection is back. */
enum class UserDelivery { SENT, SENDING, WAITING, FAILED }

/** Whether the conversation's messages are there: still loading, or the load failed (offline), or done. */
enum class ChatLoad { LOADING, LOADED, FAILED }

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
        /** The server doctor's report this answer was written with, or null. */
        val health: HealthDto? = null,
        /** Non-null while the run of this answer is in flight. */
        val live: RunStatus?,
        val runId: String?,
        val failed: Boolean,
        val cancelled: Boolean,
        /** The answer was cut at the token limit (`finish_reason == "length"`). */
        val truncated: Boolean,
        /** Open approval cards of this answer's run (the card goes away when the journal row leaves `received`). */
        val proposals: List<ProposalCard> = emptyList(),
        /** "Yeniden dene" is offered: only on the newest answer, only when nothing is running. */
        val canRetry: Boolean = false,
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
    /** The "Sunucu" toggle: the next question is about the server itself. */
    val server: Boolean = false,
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
    val load: ChatLoad = ChatLoad.LOADED,
)

enum class ChatError { CREATE, SEND, RETRY_UNAVAILABLE, UPLOAD, UPLOAD_LIMIT, MODEL, CANCEL, RENAME, DELETE }

sealed interface ChatEvent {
    /** The answer to a question that was asked aloud has begun. */
    data class SpokenAnswer(val messageId: String) : ChatEvent

    data class Error(val error: ChatError) : ChatEvent

    /** The owner deleted the conversation; leave the screen. */
    data object Left : ChatEvent

    /** The conversation was deleted somewhere else; [kept] says that unsent text waits in the next new chat. */
    data class Deleted(val kept: Boolean) : ChatEvent
}

@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModel(
    private val backend: ChatBackend,
    initialConversationId: String?,
    /** Holds the id of a conversation created from this screen, so a restored screen does not start a second one. */
    private val saved: SavedStateHandle = SavedStateHandle(),
    /** Whether a new chat starts with texts that lost their screen; not when it opens for a share. */
    private val leftovers: Boolean = true,
    private val prepare: suspend (uri: String) -> PreparedFile,
) : ViewModel() {
    private val conversationId = MutableStateFlow(initialConversationId ?: saved.get<String>(SAVED_ID))

    /**
     * The draft and how many times the ViewModel replaced it; one flow, so the two never disagree. [external]: the
     * text came from another app or one edit pasted a lot at once, so a send marks it (tools taint); it stays set
     * until the draft is emptied.
     */
    private data class Draft(val text: String = "", val version: Int = 0, val external: Boolean = false)

    private val draft = MutableStateFlow(Draft())

    /** A change the composer did not make itself: the field has to show it. */
    private fun replaceDraft(external: Boolean = false, transform: (String) -> String) = draft.update {
        val text = transform(it.text)
        Draft(text, it.version + 1, text.isNotEmpty() && (it.external || external))
    }
    private val web = MutableStateFlow(false)
    private val tools = MutableStateFlow(false)
    private val server = MutableStateFlow(false)
    private val attachments = MutableStateFlow<List<AttachmentUi>>(emptyList())
    private val chosenModel = MutableStateFlow<String?>(null)
    private val hasMore = MutableStateFlow(false)
    private val load = MutableStateFlow(if (conversationId.value == null) ChatLoad.LOADED else ChatLoad.LOADING)
    private var nextLocalId = 1L
    private var loadingOlder = false
    private var loadJob: Job? = null
    private var resumed = false
    private var pausedOnce = false
    @Volatile private var cleared = false
    private var deletingSelf = false
    private var retrying = false

    /** Part of the draft was spoken. */
    @Volatile private var askedAloud = false

    /** The answers that were there when a spoken question went out: the next other one is its answer. */
    @Volatile private var answersBefore: Set<String>? = null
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

    private val toolState = combine(tools, backend.toolsEnabled(), cards, server) { on, enabled, rows, aboutServer ->
        ToolState(on, enabled, rows, aboutServer)
    }

    private data class Extras(val picked: String?, val more: Boolean, val tools: ToolState, val load: ChatLoad)

    val state: StateFlow<ChatUiState> = combine(
        remote, draft, web, attachments,
        combine(chosenModel, hasMore, toolState, load) { m, h, t, l -> Extras(m, h, t, l) },
    ) { r, text, webOn, files, extras ->
        build(r, text, webOn, files, extras)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, ChatUiState(conversationId = conversationId.value, load = load.value))

    // Declared before `init`: it starts reading the draft, and a property further down would be reset afterwards.

    /** No more draft writes: the conversation is gone, or the screen is leaving with its text moved elsewhere. */
    @Volatile private var detached = false
    private var persistJob: Job? = null
    private val writeSeq = AtomicLong()
    private var writtenSeq = 0L
    private val writeLock = Mutex()

    /**
     * Where this screen keeps its text while it has no conversation: a key of its own, saved so that a restored
     * screen finds it again. Nothing else writes there, so no other chat can show or overwrite it.
     */
    private val newChatKey: String = saved.get<String>(SAVED_DRAFT)
        ?: (NEW_CHAT_DRAFT + java.util.UUID.randomUUID()).also { saved[SAVED_DRAFT] = it }

    /** True once the stored draft is in the field. Until then an empty field says nothing: it must not be stored. */
    @Volatile private var loaded = false

    /** The stored draft, read in the session's scope: a new chat moves the leftovers to its key while it reads. */
    private val opened: Deferred<DraftEntity?> = backend.scope.async {
        try {
            if (conversationId.value == null) backend.openNewDraft(newChatKey, leftovers) else backend.loadDraft(draftKey())
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    /** What the store holds for [persistedKey] as far as this screen knows (read or written last). */
    @Volatile private var persisted = Draft()
    @Volatile private var persistedKey: String = ""

    init {
        conversationId.value?.let { open(it) }
        viewModelScope.launch { restoreDraft() }
        viewModelScope.launch { runCatching { backend.refreshModels() } }
        viewModelScope.launch { watchForDeletion() }
        viewModelScope.launch {
            messages.collect { list ->
                val newest = list.lastOrNull { it.role == "assistant" }?.id ?: return@collect
                val before = answersBefore ?: return@collect
                if (newest in before) return@collect
                answersBefore = null
                events.trySend(ChatEvent.SpokenAnswer(newest))
            }
        }
        viewModelScope.launch {
            backend.deletions.collect { if (it.id == conversationId.value) conversationGone(it.movedText) }
        }
    }

    private fun open(id: String) {
        load.value = ChatLoad.LOADING
        loadJob = viewModelScope.launch {
            try {
                hasMore.value = backend.refresh(id)
                load.value = ChatLoad.LOADED
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Offline: Room still shows what it has (if anything); the screen offers to try again.
                load.value = ChatLoad.FAILED
            }
        }
    }

    /** "Yeniden dene" on a conversation that could not be loaded. */
    fun reload() {
        val id = conversationId.value ?: return
        if (loadJob?.isActive == true) return
        open(id)
    }

    /** The connection is back: a chat that could not be loaded is loaded now. */
    fun onConnected() {
        if (load.value == ChatLoad.FAILED) reload()
    }

    /** The screen came to the front: it is the open conversation (and is read again if it was away). */
    fun screenResumed() {
        resumed = true
        conversationId.value?.let { backend.markOpen(it) }
        if (pausedOnce) {
            reload()
            viewModelScope.launch { refreshDraftFromStore() }
        }
    }

    /** The screen went away (another screen on top, or the app left the front). */
    fun screenPaused() {
        resumed = false
        pausedOnce = true
        conversationId.value?.let { backend.clearOpen(it) }
        if (!sending && !detached && loaded) flushDraft() // what is typed must survive the screen being left
    }

    override fun onCleared() {
        cleared = true
        conversationId.value?.let { backend.clearOpen(it) }
        if (sending || detached) return // a send that is under way looks after its text itself
        settle(draftKey(), conversationId.value ?: LEFTOVER_DRAFT, draft.value.text, draft.value.external)
    }

    /**
     * The screen is gone and its text goes to [to]; nothing of this screen writes afterwards. Runs in the session's
     * scope: it outlives this view model.
     */
    private fun settle(from: String, to: String, text: String, external: Boolean) {
        val wasLoaded = loaded
        detached = true
        persistJob?.cancel()
        backend.scope.launch {
            writeLock.withLock {
                // Left before the stored draft reached the field: it is still part of the text.
                val stored = if (wasLoaded) null else opened.await()
                val all = listOfNotNull(stored?.text, text).filter { it.isNotBlank() }.joinToString("\n")
                // Unchanged: writing it again could bring back what another screen of this chat has sent.
                if (from == to && (if (wasLoaded) from == persistedKey && all == persisted.text else text.isBlank())) return@withLock
                // If this fails, the text is still under [from]: a later process takes it from there.
                runCatching { backend.moveDraft(from, to, all, external || stored?.external == true) }
            }
        }
    }

    /**
     * The conversation vanished from the local data after it had been there without a signal (a list reload no
     * longer lists it). The owner's own delete leaves through [ChatEvent.Left]; a delete elsewhere comes through
     * [ChatBackend.deletions] and ends in the same place, [conversationGone].
     */
    private suspend fun watchForDeletion() {
        var seen = false
        conversation.collect { row ->
            if (row != null) {
                seen = true
            } else if (seen && !deletingSelf) {
                seen = false
                conversationGone(movedText = false)
            }
        }
    }

    /**
     * The conversation is gone. Unsent messages and its stored draft were moved to the draft of the new chat by the
     * data layer; what is in the field right now goes the same way. The screen says so and leaves.
     */
    private fun conversationGone(movedText: Boolean) {
        if (deletingSelf || detached) return
        detached = true // no more writes of this conversation's draft
        persistJob?.cancel()
        val typed = draft.value
        replaceDraft { "" }
        backend.scope.launch {
            val kept = movedText || typed.text.isNotBlank()
            if (typed.text.isNotBlank()) {
                try {
                    val moved = if (persistedKey == conversationId.value) persisted.text else ""
                    backend.takeOverDraft(moved, typed.text, typed.external)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Still in the stored draft of this conversation, which the data layer moved or keeps.
                }
            }
            events.trySend(ChatEvent.Deleted(kept = kept))
        }
    }

    // ---- the draft: stored in Room, written as the owner types ----

    /** The key of this chat's draft. */
    private fun draftKey(): String = conversationId.value ?: newChatKey

    private suspend fun restoreDraft() {
        val key = draftKey()
        val stored = opened.await()
        loaded = true
        persistedKey = key
        if (stored == null) {
            if (draft.value.text.isNotEmpty()) schedulePersist() // typed before the read came back
            return
        }
        persisted = Draft(stored.text, 0, stored.external)
        if (key == newChatKey && draft.value.text.isNotEmpty() && draft.value.text != stored.text) {
            // The owner is typing already: what waited goes back to wait for the next new chat.
            if (runCatching { backend.moveDraft(key, LEFTOVER_DRAFT, stored.text, stored.external) }.isSuccess) persisted = Draft()
            schedulePersist()
            return
        }
        // Typed before the read came back: this conversation's own text stays in front of it, nothing is overwritten.
        draft.update { cur ->
            when {
                cur.text.isEmpty() -> Draft(stored.text, cur.version + 1, stored.external)
                cur.text == stored.text -> cur
                else -> Draft(stored.text + "\n" + cur.text, cur.version + 1, cur.external || stored.external)
            }
        }
        if (draft.value.text != stored.text) schedulePersist()
    }

    /**
     * Back on screen: another screen of the same conversation may have sent or changed the draft meanwhile. Only a
     * field that was not edited since it was last stored follows the store; an edited one is never overwritten.
     */
    private suspend fun refreshDraftFromStore() {
        val key = conversationId.value ?: return // a new chat's key belongs to this screen alone
        if (detached || sending) return
        val stored = try {
            backend.loadDraft(key)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return
        }
        val cur = draft.value
        if (cur.text != persisted.text || cur.text == (stored?.text ?: "")) return
        persisted = Draft(stored?.text ?: "", 0, stored?.external == true)
        persistedKey = key
        replaceDraft(external = stored?.external == true) { stored?.text ?: "" }
    }

    private fun schedulePersist() {
        if (detached || sending || !loaded) return
        persistJob?.cancel()
        // The session's scope: a write that is due still happens when the screen goes away.
        persistJob = backend.scope.launch {
            delay(PERSIST_DEBOUNCE_MS)
            write(snapshot())
        }
    }

    private class Snapshot(val seq: Long, val key: String, val text: String, val external: Boolean)

    private fun snapshot(): Snapshot {
        val cur = draft.value
        return Snapshot(writeSeq.incrementAndGet(), draftKey(), cur.text, cur.external)
    }

    /** Writes the field now (screen paused or going away, or a send is about to start); true once it is stored. */
    private fun flushDraft(): Deferred<Boolean> {
        persistJob?.cancel()
        val snap = snapshot()
        return backend.scope.async { write(snap) }
    }

    /** Writes in order: a snapshot older than one already written is dropped. False when it could not be written. */
    private suspend fun write(snap: Snapshot): Boolean = writeLock.withLock {
        if (snap.seq < writtenSeq) return true
        // Nothing new to say: writing it again could bring back what another screen has sent or cleared.
        if (snap.key == persistedKey && snap.text == persisted.text && snap.external == persisted.external) {
            writtenSeq = snap.seq
            return true
        }
        try {
            backend.saveDraft(snap.key, snap.text, snap.external)
            writtenSeq = snap.seq
            if (snap.key == draftKey()) {
                persisted = Draft(snap.text, 0, snap.external)
                persistedKey = snap.key
            }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false // the next change writes again; the text is still in the field
        }
    }

    // ---- intents ----

    /**
     * The field's new text. [pasted]: the clipboard was read for this edit (any length). Without it, one edit that
     * inserts [PASTE_CHARS] or more characters counts as a paste too (a keyboard's clipboard chip, dictation): what
     * was inserted is what differs from the old text after the common start and end, so replacing a selection counts
     * even when the text got shorter.
     */
    fun setDraft(text: String, pasted: Boolean = false) {
        if (text.isEmpty()) askedAloud = false
        draft.update {
            val marked = pasted || insertedChars(it.text, text) >= PASTE_CHARS
            it.copy(text = text, external = text.isNotEmpty() && (it.external || marked))
        }
        schedulePersist()
    }

    /** What was said joins the draft; sending it stays the owner's tap. */
    fun appendSpoken(text: String) {
        askedAloud = true
        replaceDraft { if (it.isBlank()) text else it.trimEnd() + " " + text }
        schedulePersist()
    }

    fun toggleWeb() = web.update { !it }

    fun toggleTools() = tools.update { !it }

    fun toggleServer() = server.update { !it }

    /** "Neden?" on the server screen: the question stands ready with "Sunucu" on. Sending it is the owner's tap. */
    fun askAboutServer(question: String) {
        server.value = true
        replaceDraft { question }
        schedulePersist()
    }

    /** "İzin ver" on a card. */
    fun approve(proposalId: String) = backend.approveProposal(proposalId)

    /** "Reddet" on a card. */
    fun deny(proposalId: String) = backend.denyProposal(proposalId)

    fun selectModel(name: String) {
        val id = conversationId.value
        chosenModel.value = name
        if (id == null) return
        viewModelScope.launch {
            guarded(ChatError.MODEL) { backend.changeModel(id, name) }
            // Saved (the conversation names it now) or refused (the old one stays): either way the server decides.
            // A model picked meanwhile stays picked: its own save is still on the way.
            chosenModel.compareAndSet(name, null)
        }
    }

    /** True from the tap on "send" until the conversation exists and the message is stored; blocks a double tap. */
    @Volatile private var sending = false // cleared on the session's thread, read on the main thread

    fun send() {
        val text = draft.value.text.trim()
        if (sending || !loaded || text.isEmpty() || state.value.running || attachments.value.any { it.uploading }) return
        val sentDraft = draft.value.text
        val external = draft.value.external
        val sentAttachments = attachments.value
        val files = sentAttachments.mapNotNull { it.uploadId }
        val webOn = web.value
        val toolsOn = tools.value && state.value.toolsAvailable
        val aboutServer = server.value
        val model = state.value.model
        val typedIn = draftKey()
        // The text is in the store before anything else happens; it stays there until the message row exists.
        val stored = flushDraft()
        // Cleared before the (slow) create, otherwise a second tap would create a second conversation.
        sending = true
        if (askedAloud) answersBefore = state.value.items.filterIsInstance<ChatItem.Assistant>().mapTo(HashSet()) { it.key }
        askedAloud = false
        replaceDraft { "" }
        attachments.value = emptyList()
        // The session's scope, not the screen's: leaving the screen must neither lose the message nor stop it.
        backend.scope.launch {
            try {
                stored.join()
                val id = conversationId.value ?: try {
                    backend.create(model).also { created ->
                        conversationId.value = created
                        // The conversation names its model now; a pick made before it existed must not outlive it.
                        chosenModel.compareAndSet(model, null)
                        if (resumed) backend.markOpen(created)
                        viewModelScope.launch {
                            saved[SAVED_ID] = created
                            open(created)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    giveBack(sentDraft, external, sentAttachments, typedIn)
                    events.trySend(ChatEvent.Error(ChatError.CREATE))
                    return@launch
                }
                try {
                    // The draft goes in the same transaction that stores the pending row (never both, never neither).
                    backend.send(id, text, model, webOn, files, toolsOn, external, aboutServer, typedIn, sentDraft)
                    persisted = Draft() // the store no longer holds it: the same words typed again are a new draft
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    giveBack(sentDraft, external, sentAttachments, typedIn)
                    events.trySend(ChatEvent.Error(ChatError.SEND))
                }
            } finally {
                sending = false
                // What is in the field now (typed meanwhile, or given back) is the draft of this chat.
                if (!detached) schedulePersist()
            }
        }
    }

    /**
     * A message that did not get as far as a stored row goes back where it came from: into the field (in front of
     * what has been typed since). When the screen is gone, both go to the draft of the conversation that was created
     * meanwhile, or to the leftovers. [typedIn] is the draft that still holds the text; it is emptied only when the
     * text is stored elsewhere.
     */
    private suspend fun giveBack(text: String, external: Boolean, files: List<AttachmentUi>, typedIn: String = draftKey()) {
        if (answersBefore != null) askedAloud = true
        answersBefore = null
        if (cleared || detached) {
            val since = draft.value
            val all = listOf(text, since.text).filter { it.isNotBlank() }.joinToString(SEPARATOR)
            settle(typedIn, conversationId.value ?: LEFTOVER_DRAFT, all, external || since.external)
            return
        }
        draft.update {
            Draft(if (it.text.isEmpty()) text else text + "\n" + it.text, it.version + 1, it.external || external)
        }
        // Created, but the message was not stored: the text now belongs to the conversation's own draft.
        if (typedIn != draftKey() && flushDraft().await()) runCatching { backend.saveDraft(typedIn, "", false) }
        if (attachments.value.isEmpty()) attachments.value = files
        schedulePersist()
    }

    fun resend(pendingId: String) {
        viewModelScope.launch { guarded(ChatError.SEND) { backend.resend(pendingId) } }
    }

    /** "Sil" on a message the server did not accept. */
    fun discard(pendingId: String) {
        viewModelScope.launch { guarded(ChatError.SEND) { backend.discard(pendingId) } }
    }

    /** "Düzenle": the text of a message that failed goes back into the field and the message goes. */
    fun edit(pendingId: String) {
        val item = state.value.items.firstOrNull { it.key == pendingId } as? ChatItem.User ?: return
        if (item.delivery != UserDelivery.FAILED || item.attachmentCount > 0) return
        viewModelScope.launch {
            guarded(ChatError.SEND) {
                // Only when the row really went: a resume may have sent it meanwhile, and then it must not also
                // be back in the field.
                if (backend.discard(pendingId)) giveBack(item.message.text, item.message.external, emptyList())
            }
        }
    }

    /** "Yeniden dene" on the newest failed answer: once, and never while something is running (A12). */
    fun retry(assistantMessageId: String) {
        val item = state.value.items.firstOrNull { it.key == assistantMessageId } as? ChatItem.Assistant
        if (retrying || item?.canRetry != true) return
        retrying = true
        viewModelScope.launch {
            try {
                guarded(ChatError.SEND) {
                    if (backend.retry(assistantMessageId) == null) events.send(ChatEvent.Error(ChatError.RETRY_UNAVAILABLE))
                }
            } finally {
                retrying = false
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
        replaceDraft(external = true) { if (it.isBlank()) text else it + "\n" + text }
        schedulePersist()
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
        deletingSelf = true
        viewModelScope.launch {
            guarded(ChatError.DELETE) {
                try {
                    backend.delete(id)
                } catch (e: Exception) {
                    deletingSelf = false
                    throw e
                }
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

    private class ToolState(val on: Boolean, val enabled: Boolean, val rows: List<JournalEntity>, val server: Boolean)

    private fun build(
        r: Remote,
        text: Draft,
        webOn: Boolean,
        files: List<AttachmentUi>,
        extras: Extras,
    ): ChatUiState {
        val picked = extras.picked
        val more = extras.more
        val toolsNow = extras.tools
        // What the owner just picked counts at once; the conversation's own model takes over when it is saved.
        val model = picked ?: r.conversation?.model ?: r.defaultModel
        val info = r.models.firstOrNull { it.name == model }
        val mapped = withCards(
            r.messages.filter { it.role == "user" || it.role == "assistant" }.map { toItem(it, r, info) },
            toolsNow.rows.map { it.toCard(backend.toolRegistry) },
        )
        val live = mapped.filterIsInstance<ChatItem.Assistant>().lastOrNull { it.live != null }
        val items0 = markWaitingAndRetry(mapped, busy = false)
        // A message waiting for the connection is queued, not running: the owner can write the next one (or delete it).
        val sending = items0.any { it is ChatItem.User && it.delivery == UserDelivery.SENDING }
        val busy = live != null || sending
        val items = markWaitingAndRetry(mapped, busy)
        return ChatUiState(
            conversationId = conversationId.value,
            title = r.conversation?.title.orEmpty(),
            model = model,
            modelState = info?.state,
            models = r.models,
            web = webOn,
            tools = toolsNow.on,
            toolsAvailable = info?.tools == true && toolsNow.enabled,
            server = toolsNow.server,
            draft = text.text,
            draftVersion = text.version,
            attachments = files,
            items = items,
            activeRunId = live?.runId,
            running = busy,
            hasMore = more,
            canSend = text.text.isNotBlank() && !busy && files.none { it.uploading },
            load = extras.load,
        )
    }

    /**
     * Messages after one that failed on the network are only queued behind it (nothing is posted past it), so they
     * read as waiting for the connection, not as a hang; "Yeniden dene" goes on the newest answer only.
     */
    private fun markWaitingAndRetry(items: List<ChatItem>, busy: Boolean): List<ChatItem> {
        var blocked = false
        val lastAnswer = items.lastOrNull { it is ChatItem.Assistant }?.key
        return items.map { item ->
            when {
                item is ChatItem.User && item.delivery == UserDelivery.FAILED &&
                    item.message.errorCode == ChatRepository.NETWORK_ERROR -> item.also { blocked = true }
                item is ChatItem.User && item.delivery == UserDelivery.SENDING && blocked ->
                    item.copy(delivery = UserDelivery.WAITING)
                item is ChatItem.Assistant && item.failed && item.key == lastAnswer && !busy ->
                    item.copy(canRetry = true)
                else -> item
            }
        }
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
            health = decodeHealth(m.healthJson),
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
        private val leftovers: Boolean = true,
        private val prepare: suspend (String) -> PreparedFile,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T =
            ChatViewModel(backend, conversationId, extras.createSavedStateHandle(), leftovers, prepare) as T
    }

    companion object {
        const val MAX_ATTACHMENTS = 4

        /** One edit that adds this many characters or more is taken for a paste. */
        const val PASTE_CHARS = 40

        /** How many characters of [new] were inserted into [old]: the middle part that is neither start nor end. */
        internal fun insertedChars(old: String, new: String): Int {
            val limit = minOf(old.length, new.length)
            var start = 0
            while (start < limit && old[start] == new[start]) start++
            var end = 0
            while (end < limit - start && old[old.length - 1 - end] == new[new.length - 1 - end]) end++
            return new.length - start - end
        }

        /** The field is written to the store this long after the last change. */
        const val PERSIST_DEBOUNCE_MS = 500L
        private const val SAVED_ID = "conversationId"
        private const val SAVED_DRAFT = "draftKey"
    }
}
