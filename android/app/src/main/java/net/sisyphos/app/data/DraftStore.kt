package net.sisyphos.app.data

import net.sisyphos.app.data.db.DraftDao
import net.sisyphos.app.data.db.DraftEntity
import net.sisyphos.app.data.db.TransactionRunner
import net.sisyphos.app.data.db.append

/** The key of the draft of a new chat, which has no conversation yet. */
const val NEW_CHAT_DRAFT = ""

/** Prefix of the key that holds a text while its first send creates the conversation; see [DraftStore.hold]. */
const val IN_FLIGHT_DRAFT = "sending:"

/** The drafts in Room (one home for typed text, see [DraftEntity]); the chat screens read and write through it. */
class DraftStore(
    private val tx: TransactionRunner,
    private val dao: DraftDao,
    private val now: () -> Long = System::currentTimeMillis,
) {
    suspend fun load(key: String): DraftEntity? = dao.get(key)

    /** Stores the draft of [key]; blank text removes it. */
    suspend fun save(key: String, text: String, external: Boolean) {
        if (text.isBlank()) dao.delete(key) else dao.upsert(DraftEntity(key, text, external, now()))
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
        dao.deleteIfText(from, text)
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
