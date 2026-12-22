package net.sisyphos.app.tools

import kotlinx.coroutines.CancellationException
import net.sisyphos.app.data.db.HistoryDao
import net.sisyphos.app.data.db.JournalDao
import net.sisyphos.app.data.db.MessageDao

/**
 * The phone's own taint check (spec §5 "Telefon da aynı kuralı kendi tarafında bağımsız uygular", §11.1, plan P4a
 * T19). True when untrusted text may be in the model's context, or when the phone cannot tell.
 */
class LocalTaint(
    private val messages: MessageDao,
    private val history: HistoryDao,
    private val journal: JournalDao,
    private val registry: ToolRegistry,
    private val loadOlder: suspend (conversationId: String) -> Boolean, // returns has_more
) {
    suspend fun isTainted(conversationId: String): Boolean {
        if (conversationId.isBlank()) return true
        if (!seesContext(conversationId)) return true
        if (messages.untrustedIn(conversationId) > 0) return true
        val untrusted = registry.all.filter { it.untrusted }.map { it.name }
        return untrusted.isNotEmpty() && journal.okResultsOf(conversationId, untrusted) > 0
    }

    /** The whole context window (the gateway's last 200 messages) is on the phone. Loads up to 4 older pages. */
    private suspend fun seesContext(conversationId: String): Boolean {
        repeat(MAX_PAGES + 1) { attempt ->
            if (history.isComplete(conversationId) || messages.countIn(conversationId) >= CONTEXT_MESSAGES) return true
            if (attempt == MAX_PAGES) return false
            val more = try {
                loadOlder(conversationId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return false
            }
            if (!more) return true
        }
        return false
    }

    companion object {
        const val CONTEXT_MESSAGES = 200
        const val MAX_PAGES = 4
    }
}
