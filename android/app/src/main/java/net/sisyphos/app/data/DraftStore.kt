package net.sisyphos.app.data

import net.sisyphos.app.data.db.DraftDao
import net.sisyphos.app.data.db.DraftEntity
import net.sisyphos.app.data.db.TransactionRunner
import net.sisyphos.app.data.db.append

/** The key of the draft of a new chat, which has no conversation yet. */
const val NEW_CHAT_DRAFT = ""

/** Prefix of the key that holds a text while its first send creates the conversation; see [DraftStore.hold]. */
const val IN_FLIGHT_DRAFT = "sending:"

/** Between two texts that share a draft. */
const val SEPARATOR = "\n\n"

/** The drafts in Room (one home for typed text, see [DraftEntity]); the chat screens read and write through it. */
class DraftStore(
    private val tx: TransactionRunner,
    private val dao: DraftDao,
    private val now: () -> Long = System::currentTimeMillis,
) {
    suspend fun load(key: String): DraftEntity? = dao.get(key)

    /**
     * Stores the draft of [key] and returns what is stored now; blank text removes it. [expected] is what the writer
     * last knew to be there. Text that something else added behind it since (a send that failed, a conversation that
     * was deleted) is kept after [text]: a screen that is open on a draft must never overwrite what it has not seen.
     */
    suspend fun save(key: String, text: String, external: Boolean, expected: String = ""): DraftEntity? = tx.run {
        val stored = dao.get(key)
        val there = stored?.text.orEmpty()
        val added = when {
            there.isBlank() || there == expected || there == text -> ""
            expected.isBlank() -> there
            there.startsWith(expected + SEPARATOR) -> there.removePrefix(expected + SEPARATOR)
            key == NEW_CHAT_DRAFT -> there // shared by every new chat: it may be another chat's text
            else -> "" // another screen of the same conversation rewrote it: the one edited last wins
        }
        val merged = listOf(text, added).filter { it.isNotBlank() }.joinToString(SEPARATOR)
        if (merged.isBlank()) {
            dao.delete(key)
            null
        } else {
            DraftEntity(key, merged, external || (added.isNotBlank() && stored?.external == true), now()).also { dao.upsert(it) }
        }
    }

    /** Adds [text] after what the draft of [key] holds. */
    suspend fun append(key: String, text: String, external: Boolean) = tx.run { dao.append(key, text, external, now()) }

    suspend fun deleteIfText(key: String, text: String) = dao.deleteIfText(key, text)

    /**
     * Moves the draft [from], if it still is [text], to a key of its own. Every new chat shares [NEW_CHAT_DRAFT]:
     * while one send waits for its conversation, the next new chat must neither show that text nor lose its own
     * draft when the send completes.
     */
    suspend fun hold(from: String, holdKey: String, text: String, external: Boolean) = tx.run {
        dao.upsert(DraftEntity(holdKey, text, external, now()))
        val stored = dao.get(from)
        if (stored != null && stored.text.startsWith(text + SEPARATOR)) { // something was added behind it: that stays
            dao.upsert(stored.copy(text = stored.text.removePrefix(text + SEPARATOR), updatedAt = now()))
        } else {
            dao.deleteIfText(from, text)
        }
    }

    /**
     * A text whose send failed goes back to the draft [key], unless it is still there, and its held copy goes, in
     * one step: if this fails, the held copy is still there and the next start brings it back.
     */
    suspend fun giveBack(key: String, text: String, external: Boolean, holdKey: String?) = tx.run {
        val there = dao.get(key)?.text
        if (there != text && there?.startsWith(text + SEPARATOR) != true) dao.append(key, text, external, now())
        if (holdKey != null && holdKey != key) dao.deleteIfText(holdKey, text)
    }

    /**
     * What a screen still holds of a conversation that is gone goes to the new chat's draft. The data layer moved
     * the stored draft [moved] there already; [text] replaces that copy instead of following it.
     */
    suspend fun takeOver(moved: String, text: String, external: Boolean) = tx.run {
        val old = dao.get(NEW_CHAT_DRAFT)
        if (moved.isNotBlank() && old != null && old.text.endsWith(moved)) {
            dao.upsert(DraftEntity(NEW_CHAT_DRAFT, old.text.removeSuffix(moved) + text, external || old.external, now()))
        } else {
            dao.append(NEW_CHAT_DRAFT, text, external, now())
        }
    }

    /** At process start: a text whose send died before its message row existed goes back to the new chat's draft. */
    suspend fun recoverInFlight(before: Long) = tx.run {
        for (held in dao.inFlightBefore(before)) {
            dao.append(NEW_CHAT_DRAFT, held.text, held.external, now())
            dao.delete(held.conversationId)
        }
    }
}
