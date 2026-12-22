package net.sisyphos.app.data

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import java.util.concurrent.ConcurrentHashMap

/** A conversation was deleted somewhere else; [movedText] says that unsent text went to the draft of the new chat. */
data class ConversationGone(val id: String, val movedText: Boolean)

/**
 * The conversations deleted while this process lives (by `conversation.deleted`, or by the owner's own delete), and
 * the signal for the screens. A POST answer, a REST reload or a list answer that was already under way when the
 * deletion arrived asks here before it writes, so it cannot bring the conversation or its messages back. Ids are
 * ULIDs and never come back, so nothing needs to be forgotten.
 */
class DeletedConversations {
    private val ids = ConcurrentHashMap.newKeySet<String>()
    private val _gone = MutableSharedFlow<ConversationGone>(extraBufferCapacity = 16)

    /** Fires after the deletion is applied to Room; the open chat screen of that conversation leaves. */
    val gone: SharedFlow<ConversationGone> = _gone.asSharedFlow()

    fun mark(id: String) {
        ids.add(id)
    }

    fun isDeleted(id: String): Boolean = id in ids

    fun announce(id: String, movedText: Boolean) {
        _gone.tryEmit(ConversationGone(id, movedText))
    }
}
