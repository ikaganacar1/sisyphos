package net.sisyphos.app.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

/** One row of [MessageDao.observeLastMessages]. */
data class LastMessage(
    val conversationId: String,
    val role: String,
    val text: String,
    val status: String,
    val errorCode: String?,
)

/** One row of [ConversationDao.stamps]. */
data class ConversationStamp(val id: String, val updatedAt: String)

@Dao
interface ConversationDao {
    @Query("SELECT * FROM conversations WHERE deleted = 0 ORDER BY updated_at DESC, id DESC")
    fun observeVisible(): Flow<List<ConversationEntity>>

    @Query("SELECT * FROM conversations WHERE id = :id")
    suspend fun get(id: String): ConversationEntity?

    @Query("SELECT id FROM conversations")
    suspend fun allIds(): List<String>

    /** Every row's `updated_at`, to tell which rows changed while a list request was in flight. */
    @Query("SELECT id, updated_at AS updatedAt FROM conversations")
    suspend fun stamps(): List<ConversationStamp>

    @Query("SELECT id FROM conversations WHERE updated_at >= :since")
    suspend fun idsUpdatedSince(since: String): List<String>

    @Upsert
    suspend fun upsert(conversation: ConversationEntity)

    @Upsert
    suspend fun upsertAll(conversations: List<ConversationEntity>)

    @Query("UPDATE conversations SET deleted = :deleted WHERE id = :id")
    suspend fun setDeleted(id: String, deleted: Boolean)

    @Query("DELETE FROM conversations WHERE id IN (:ids)")
    suspend fun deleteAll(ids: List<String>)
}

@Dao
interface MessageDao {
    @Query("SELECT * FROM messages WHERE conversation_id = :conversationId ORDER BY created_at ASC, id ASC")
    fun observe(conversationId: String): Flow<List<MessageEntity>>

    @Query("SELECT * FROM messages WHERE id = :id")
    suspend fun get(id: String): MessageEntity?

    /** The newest message of every conversation, text cut to a preview, for the conversation list. */
    @Query(
        "SELECT m.conversation_id AS conversationId, m.role AS role, substr(m.text, 1, 240) AS text, " +
            "m.status AS status, m.error_code AS errorCode FROM messages m WHERE m.id = (SELECT id FROM messages " +
            "WHERE conversation_id = m.conversation_id ORDER BY created_at DESC, id DESC LIMIT 1)",
    )
    fun observeLastMessages(): Flow<List<LastMessage>>

    @Query("SELECT * FROM messages WHERE run_id = :runId")
    suspend fun byRun(runId: String): List<MessageEntity>

    /** Rows the phone still has to deliver; picked up again after a restart. */
    @Query("SELECT * FROM messages WHERE status = 'sending' ORDER BY created_at ASC, id ASC")
    suspend fun sending(): List<MessageEntity>

    /**
     * Rows to deliver when the connection comes back: still `sending`, or given up on because the network failed
     * (`error_code = 'network'`). A message the server refused is never sent again on its own.
     */
    @Query(
        "SELECT * FROM messages WHERE status = 'sending' OR (status = 'send_failed' AND error_code = 'network') " +
            "ORDER BY created_at ASC, id ASC",
    )
    suspend fun resumable(): List<MessageEntity>

    /** Conversations that hold an outgoing message the server has not accepted (yet, or at all). */
    @Query("SELECT DISTINCT conversation_id FROM messages WHERE status IN ('sending', 'send_failed')")
    suspend fun conversationIdsWithUnsent(): List<String>

    /** The oldest message the server knows, the `before` cursor for the next older page. */
    @Query(
        "SELECT id FROM messages WHERE conversation_id = :conversationId " +
            "AND status NOT IN ('sending', 'send_failed') ORDER BY created_at ASC, id ASC LIMIT 1",
    )
    suspend fun oldestServerId(conversationId: String): String?

    @Upsert
    suspend fun upsert(message: MessageEntity)

    @Query("SELECT COUNT(*) FROM messages WHERE conversation_id = :id")
    suspend fun countIn(id: String): Int

    /** Messages that brought outside text into the conversation: web sources, attachments, a web send. */
    @Query(
        "SELECT COUNT(*) FROM messages WHERE conversation_id = :id " +
            "AND (sources_json != '[]' OR attachments_json != '[]' OR web = 1 OR external = 1 OR tainted = 1)",
    )
    suspend fun untrustedIn(id: String): Int

    @Upsert
    suspend fun upsertAll(messages: List<MessageEntity>)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(message: MessageEntity)

    @Query("DELETE FROM messages WHERE id = :id")
    suspend fun delete(id: String)

    @Query("DELETE FROM messages WHERE conversation_id = :conversationId")
    suspend fun deleteByConversation(conversationId: String)

    /** The outgoing messages of a conversation the server has not accepted, oldest first. */
    @Query(
        "SELECT * FROM messages WHERE conversation_id = :conversationId AND status IN ('sending', 'send_failed') " +
            "ORDER BY created_at ASC, id ASC",
    )
    suspend fun unsentIn(conversationId: String): List<MessageEntity>

    /** Everything of the conversation except what the server has not accepted yet (those exist only here). */
    @Query(
        "DELETE FROM messages WHERE conversation_id = :conversationId AND status NOT IN ('sending', 'send_failed')",
    )
    suspend fun deleteAcceptedByConversation(conversationId: String)
}

@Dao
interface RunDao {
    @Query("SELECT * FROM runs WHERE id = :id")
    suspend fun get(id: String): RunEntity?

    @Query("SELECT * FROM runs WHERE state IN ('queued', 'running')")
    fun observeActive(): Flow<List<RunEntity>>

    @Query("SELECT * FROM runs WHERE state IN ('queued', 'running')")
    suspend fun active(): List<RunEntity>

    @Query("SELECT * FROM runs WHERE assistant_message_id = :assistantMessageId")
    fun observeForMessage(assistantMessageId: String): Flow<RunEntity?>

    @Upsert
    suspend fun upsert(run: RunEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(run: RunEntity)

    @Query("DELETE FROM runs WHERE conversation_id = :conversationId")
    suspend fun deleteByConversation(conversationId: String)
}

@Dao
interface SyncDao {
    @Query("SELECT last_seq FROM sync WHERE id = 1")
    suspend fun lastSeq(): Long?

    @Query("SELECT * FROM sync WHERE id = 1")
    suspend fun get(): SyncEntity?

    @Upsert
    suspend fun upsert(row: SyncEntity)
}

@Dao
interface JournalDao {
    /** -1 when the proposal is known already: a replay never creates a second row. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(entry: JournalEntity): Long

    @Query("SELECT * FROM tool_journal WHERE proposal_id = :id")
    suspend fun get(id: String): JournalEntity?

    /** Compare-and-set: changes the row only while its state is one of [from]. Returns the rows changed. */
    @Query(
        "UPDATE tool_journal SET state = :to, decision = COALESCE(:decision, decision), " +
            "report_status = COALESCE(:reportStatus, report_status), result_json = :resultJson, updated_at = :now " +
            "WHERE proposal_id = :id AND state IN (:from)",
    )
    suspend fun move(
        id: String,
        from: List<String>,
        to: String,
        decision: String?,
        reportStatus: String?,
        resultJson: String?,
        now: Long,
    ): Int

    @Query(
        "UPDATE tool_journal SET decision = :decision, updated_at = :now " +
            "WHERE proposal_id = :id AND state = 'received' AND decision IS NULL",
    )
    suspend fun setDecision(id: String, decision: String, now: Long): Int

    /** The local taint (not the server) turned auto into ask: the card shows the note for it. */
    @Query("UPDATE tool_journal SET forced_ask = 1, updated_at = :now WHERE proposal_id = :id AND state = 'received'")
    suspend fun markForcedAsk(id: String, now: Long): Int

    @Query(
        "UPDATE tool_journal SET reported = 1, result_json = NULL, updated_at = :now " +
            "WHERE proposal_id = :id AND state IN ('reported', 'denied', 'uncertain', 'expired')",
    )
    suspend fun markReported(id: String, now: Long)

    @Query(
        "SELECT * FROM tool_journal WHERE state IN ('received', 'approved', 'executing', 'executed') " +
            "OR (state IN ('denied', 'uncertain') AND reported = 0 AND report_status IS NOT NULL) ORDER BY received_at",
    )
    suspend fun unfinished(): List<JournalEntity>

    @Query("SELECT * FROM tool_journal WHERE state = 'received' AND decision = 'ask' ORDER BY received_at")
    fun openCards(): Flow<List<JournalEntity>>

    /** The hourly quota counts receipts, not journal rows: clearing the history must not reset it. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertQuota(receipt: QuotaEntity)

    @Query("SELECT COUNT(*) FROM tool_quota WHERE received_at >= :since AND proposal_id != :exceptId")
    suspend fun receivedSince(since: Long, exceptId: String): Int

    @Query("DELETE FROM tool_quota WHERE received_at < :before")
    suspend fun pruneQuota(before: Long)

    @Query(
        "SELECT COUNT(*) FROM tool_journal WHERE run_id = :runId AND tool = :tool AND args_json = :argsJson " +
            "AND proposal_id != :exceptId",
    )
    suspend fun sameCallInRun(runId: String, tool: String, argsJson: String, exceptId: String): Int

    @Query(
        "SELECT COUNT(*) FROM tool_journal WHERE conversation_id = :conversationId " +
            "AND state IN ('executed', 'reported') AND report_status = 'ok' AND tool IN (:tools)",
    )
    suspend fun okResultsOf(conversationId: String, tools: List<String>): Int

    @Query("SELECT * FROM tool_journal ORDER BY received_at DESC LIMIT :limit")
    fun recent(limit: Int): Flow<List<JournalEntity>>

    @Query("SELECT proposal_id FROM tool_journal WHERE conversation_id = :conversationId")
    suspend fun proposalIdsIn(conversationId: String): List<String>

    @Query("DELETE FROM tool_journal WHERE conversation_id = :conversationId")
    suspend fun deleteByConversation(conversationId: String)

    /** "Geçmişi sil": only rows with nothing left to do. */
    @Query(
        "DELETE FROM tool_journal WHERE state IN ('reported', 'expired') " +
            "OR (state IN ('denied', 'uncertain') AND (reported = 1 OR report_status IS NULL))",
    )
    suspend fun clearFinished()
}

@Dao
interface HistoryDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(mark: HistoryMarkEntity)

    @Query("SELECT EXISTS(SELECT 1 FROM history_marks WHERE conversation_id = :id)")
    suspend fun isComplete(id: String): Boolean

    @Query("DELETE FROM history_marks WHERE conversation_id = :id")
    suspend fun delete(id: String)

    @Query("DELETE FROM history_marks")
    suspend fun clear()
}

@Dao
interface DraftDao {
    @Query("SELECT * FROM drafts WHERE conversation_id = :key")
    suspend fun get(key: String): DraftEntity?

    @Upsert
    suspend fun upsert(draft: DraftEntity)

    @Query("DELETE FROM drafts WHERE conversation_id = :key")
    suspend fun delete(key: String)

    /** Deletes the draft only while it still holds exactly [text] (someone may have typed something else since). */
    @Query("DELETE FROM drafts WHERE conversation_id = :key AND text = :text")
    suspend fun deleteIfText(key: String, text: String)

    /** Texts whose send had begun before [before] and never got as far as a message row (the process died). */
    @Query("SELECT * FROM drafts WHERE conversation_id LIKE 'sending:%' AND updated_at < :before ORDER BY updated_at")
    suspend fun inFlightBefore(before: Long): List<DraftEntity>
}

/** Puts [text] after what the draft of [key] holds (a blank line between), `external` if either part was. */
suspend fun DraftDao.append(key: String, text: String, external: Boolean, now: Long) {
    if (text.isBlank()) return
    val old = get(key)
    upsert(
        DraftEntity(
            key,
            if (old == null || old.text.isBlank()) text else old.text + net.sisyphos.app.data.SEPARATOR + text,
            external || old?.external == true,
            now,
        ),
    )
}

suspend fun HistoryDao.markComplete(id: String) = insert(HistoryMarkEntity(id))
