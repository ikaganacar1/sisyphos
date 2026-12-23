package net.sisyphos.app.ui.chat

import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import net.sisyphos.app.data.LEFTOVER_DRAFT
import net.sisyphos.app.data.SEPARATOR
import net.sisyphos.app.data.db.DraftEntity

/**
 * The text and how many times the app replaced it ([version]); one value, so the two never disagree. [external]: the
 * text came from another app or one edit pasted a lot at once, so a send marks it (tools taint); it stays set until
 * the draft is emptied.
 */
data class Draft(val text: String = "", val version: Int = 0, val external: Boolean = false)

/**
 * What is being written in one chat screen: the field's text and its copy in Room, read when the screen opens and
 * written as the owner types. Writes run in the session's scope, so nothing typed is lost with the screen. Sending is
 * the view model's; while one is under way ([sending]) the text is in its hands and nothing is stored here.
 */
class ChatDraft(
    private val backend: ChatBackend,
    private val conversationId: StateFlow<String?>,
    /**
     * Where this screen keeps its text while it has no conversation: a key of its own. Nothing else writes there, so
     * no other chat can show or overwrite it.
     */
    private val newChatKey: String,
    /** Whether a new chat starts with texts that lost their screen; not when it opens for a share. */
    leftovers: Boolean,
) {
    private val _state = MutableStateFlow(Draft())
    val state: StateFlow<Draft> = _state.asStateFlow()

    /** True from the tap on "send" until the message is stored or its text is given back; blocks a double tap. */
    @Volatile var sending = false // cleared on the session's thread, read on the main thread

    /** No more draft writes: the conversation is gone, or the screen is leaving with its text moved elsewhere. */
    @Volatile var detached = false
        private set

    /** True once the stored draft is in the field. Until then an empty field says nothing: it must not be stored. */
    @Volatile var loaded = false
        private set

    @Volatile private var screenGone = false
    private var persistJob: Job? = null
    private val writeSeq = AtomicLong()
    private var writtenSeq = 0L
    private val writeLock = Mutex()

    /** The stored draft, read in the session's scope: a new chat moves the leftovers to its key while it reads. */
    private val opened: Deferred<DraftEntity?> = backend.scope.async {
        try {
            if (conversationId.value == null) backend.openNewDraft(newChatKey, leftovers) else backend.loadDraft(key())
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    /** What the store holds for [persistedKey] as far as this screen knows (read or written last). */
    @Volatile private var persisted = Draft()
    @Volatile private var persistedKey: String = ""

    /** The key of this chat's draft. */
    fun key(): String = conversationId.value ?: newChatKey

    // ---- the field ----

    /**
     * The field's new text. [pasted]: the clipboard was read for this edit (any length). Without it, one edit that
     * inserts [PASTE_CHARS] or more characters counts as a paste too (a keyboard's clipboard chip, dictation): what
     * was inserted is what differs from the old text after the common start and end, so replacing a selection counts
     * even when the text got shorter.
     */
    fun type(text: String, pasted: Boolean) {
        _state.update {
            val marked = pasted || insertedChars(it.text, text) >= PASTE_CHARS
            it.copy(text = text, external = text.isNotEmpty() && (it.external || marked))
        }
        store()
    }

    /** A change the owner did not make in the field (dictated, shared, prepared): the field has to show it. */
    fun put(external: Boolean = false, transform: (String) -> String) {
        replace(external, transform)
        store()
    }

    /** The text is on its way as a message. */
    fun clear() = replace { "" }

    private fun replace(external: Boolean = false, transform: (String) -> String) = _state.update {
        val text = transform(it.text)
        Draft(text, it.version + 1, text.isNotEmpty() && (it.external || external))
    }

    // ---- reading the store ----

    /** Puts the stored draft into the field; once, when the screen opens. */
    suspend fun restore() {
        val key = key()
        val stored = opened.await()
        loaded = true
        persistedKey = key
        if (stored == null) {
            if (_state.value.text.isNotEmpty()) store() // typed before the read came back
            return
        }
        persisted = Draft(stored.text, 0, stored.external)
        if (key == newChatKey && _state.value.text.isNotEmpty() && _state.value.text != stored.text) {
            // The owner is typing already: what waited goes back to wait for the next new chat.
            if (runCatching { backend.moveDraft(key, LEFTOVER_DRAFT, stored.text, stored.external) }.isSuccess) persisted = Draft()
            store()
            return
        }
        // Typed before the read came back: this conversation's own text stays in front of it, nothing is overwritten.
        _state.update { cur ->
            when {
                cur.text.isEmpty() -> Draft(stored.text, cur.version + 1, stored.external)
                cur.text == stored.text -> cur
                else -> Draft(stored.text + "\n" + cur.text, cur.version + 1, cur.external || stored.external)
            }
        }
        if (_state.value.text != stored.text) store()
    }

    /**
     * Back on screen: another screen of the same conversation may have sent or changed the draft meanwhile. Only a
     * field that was not edited since it was last stored follows the store; an edited one is never overwritten.
     */
    suspend fun reread() {
        val key = conversationId.value ?: return // a new chat's key belongs to this screen alone
        if (detached || sending) return
        val stored = try {
            backend.loadDraft(key)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return
        }
        val cur = _state.value
        if (cur.text != persisted.text || cur.text == (stored?.text ?: "")) return
        persisted = Draft(stored?.text ?: "", 0, stored?.external == true)
        persistedKey = key
        replace(external = stored?.external == true) { stored?.text ?: "" }
    }

    // ---- writing the store ----

    /** Writes the field a moment after the last change. */
    fun store() {
        if (detached || sending || !loaded) return
        persistJob?.cancel()
        // The session's scope: a write that is due still happens when the screen goes away.
        persistJob = backend.scope.launch {
            delay(PERSIST_DEBOUNCE_MS)
            write(snapshot())
        }
    }

    /** Writes the field now (screen paused or going away, or a send is about to start); true once it is stored. */
    fun flush(): Deferred<Boolean> {
        persistJob?.cancel()
        val snap = snapshot()
        return backend.scope.async { write(snap) }
    }

    /** The store no longer holds the text: it went with the message. The same words typed again are a new draft. */
    fun sent() {
        persisted = Draft()
    }

    private class Snapshot(val seq: Long, val key: String, val text: String, val external: Boolean)

    private fun snapshot(): Snapshot {
        val cur = _state.value
        return Snapshot(writeSeq.incrementAndGet(), key(), cur.text, cur.external)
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
            if (snap.key == key()) {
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

    // ---- when the screen or the conversation goes ----

    /** The screen went away (another screen on top, or the app left the front): what is typed must survive that. */
    fun screenPaused() {
        if (!sending && !detached && loaded) flush()
    }

    /** The view model is cleared. A send that is under way looks after its text itself. */
    fun screenClosed() {
        screenGone = true
        if (sending || detached) return
        settle(key(), _state.value.text, _state.value.external)
    }

    /**
     * The screen is gone and its text goes to its conversation's draft, or to the leftovers when there is none; nothing
     * of this screen writes afterwards. Runs in the session's scope: it outlives the view model.
     */
    private fun settle(from: String, text: String, external: Boolean) {
        val to = conversationId.value ?: LEFTOVER_DRAFT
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
     * The conversation is gone. Unsent messages and its stored draft were moved to the draft of the new chat by the data
     * layer ([movedText]); what is in the field right now goes the same way. Whether any text was kept.
     */
    fun conversationGone(movedText: Boolean): Deferred<Boolean> {
        detached = true // no more writes of this conversation's draft
        persistJob?.cancel()
        val typed = _state.value
        clear()
        return backend.scope.async {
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
            movedText || typed.text.isNotBlank()
        }
    }

    /**
     * A message that did not get as far as a stored row goes back where it came from: into the field (in front of what
     * has been typed since). When the screen is gone, both go to the draft of the conversation that was created
     * meanwhile, or to the leftovers, and the answer is false. [typedIn] is the draft that still holds the text; it is
     * emptied only when the text is stored elsewhere.
     */
    suspend fun giveBack(text: String, external: Boolean, typedIn: String = key()): Boolean {
        if (screenGone || detached) {
            val since = _state.value
            settle(typedIn, listOf(text, since.text).filter { it.isNotBlank() }.joinToString(SEPARATOR), external || since.external)
            return false
        }
        _state.update {
            Draft(if (it.text.isEmpty()) text else text + "\n" + it.text, it.version + 1, it.external || external)
        }
        // Created, but the message was not stored: the text now belongs to the conversation's own draft.
        if (typedIn != key() && flush().await()) runCatching { backend.saveDraft(typedIn, "", false) }
        store()
        return true
    }

    companion object {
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
    }
}
