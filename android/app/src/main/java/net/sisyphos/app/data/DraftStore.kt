package net.sisyphos.app.data

import net.sisyphos.app.data.db.DraftDao
import net.sisyphos.app.data.db.DraftEntity
import net.sisyphos.app.data.db.TransactionRunner
import net.sisyphos.app.data.db.append

/**
 * The key of text that has no screen: a new chat that was left, a send that failed after its screen was gone, unsent
 * text of a deleted conversation. Only a new chat that is being opened takes it ([DraftStore.openNew]).
 */
const val LEFTOVER_DRAFT = ""

/** Prefix of the key of one new-chat screen, which has no conversation yet. No two screens share a key. */
const val NEW_CHAT_DRAFT = "new:"

/** Between two texts that end up in one draft. */
const val SEPARATOR = "\n\n"

/**
 * The drafts in Room (one home for typed text, see [DraftEntity]); the chat screens read and write through it.
 *
 * Who writes what: a conversation's draft is its id, written by the screens of that conversation. A new-chat screen
 * writes only its own `new:` key. Everything else only ever appends to [LEFTOVER_DRAFT], so nothing can overwrite
 * what a screen holds, and nothing is put into a field the owner is typing in.
 */
class DraftStore(
    private val tx: TransactionRunner,
    private val dao: DraftDao,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val started = now()

    suspend fun load(key: String): DraftEntity? = dao.get(key)

    /** Stores the draft of [key]; blank text removes it. */
    suspend fun save(key: String, text: String, external: Boolean) {
        if (text.isBlank()) dao.delete(key) else dao.upsert(DraftEntity(key, text, external, now()))
    }

    /**
     * A new-chat screen opens on its own [key] (kept over a process death) and takes the leftovers with it: first its
     * own text, then, with [leftovers], what waits under [LEFTOVER_DRAFT] and the new chats that died with an earlier
     * process. In one step, so a text is always in exactly one place.
     */
    suspend fun openNew(key: String, leftovers: Boolean): DraftEntity? = tx.run {
        val own = dao.get(key)
        val others = if (!leftovers) emptyList() else {
            listOfNotNull(dao.get(LEFTOVER_DRAFT)) + dao.newChatsBefore(started).filter { it.conversationId != key }
        }
        if (others.isEmpty()) { // written again: its age says that a screen of this process holds it
            return@run own?.copy(updatedAt = now())?.also { dao.upsert(it) }
        }
        val all = listOfNotNull(own) + others
        others.forEach { dao.delete(it.conversationId) }
        DraftEntity(key, all.joinToString(SEPARATOR) { it.text }, all.any { it.external }, now()).also { dao.upsert(it) }
    }

    /** Puts [text] under [to] and empties [from], in one step; on failure it is still under [from]. */
    suspend fun move(from: String, to: String, text: String, external: Boolean) = tx.run {
        if (from == to) {
            save(to, text, external)
        } else {
            dao.append(to, text, external, now())
            dao.delete(from)
        }
    }

    /**
     * What a screen still holds of a conversation that is gone goes to the leftovers. The data layer moved the stored
     * draft [moved] there already; [text] replaces that copy instead of following it.
     */
    suspend fun takeOver(moved: String, text: String, external: Boolean) = tx.run {
        val old = dao.get(LEFTOVER_DRAFT)
        if (moved.isNotBlank() && old != null && old.text.endsWith(moved)) {
            save(LEFTOVER_DRAFT, old.text.removeSuffix(moved) + text, external || old.external)
        } else {
            dao.append(LEFTOVER_DRAFT, text, external, now())
        }
    }
}
