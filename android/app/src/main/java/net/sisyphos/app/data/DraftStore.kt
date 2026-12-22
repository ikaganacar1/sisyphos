package net.sisyphos.app.data

import net.sisyphos.app.data.db.DraftDao
import net.sisyphos.app.data.db.DraftEntity
import net.sisyphos.app.data.db.TransactionRunner
import net.sisyphos.app.data.db.append

/** The key of the draft of a new chat, which has no conversation yet. */
const val NEW_CHAT_DRAFT = ""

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
}
