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

@Dao
interface ConversationDao {
    @Query("SELECT * FROM conversations WHERE deleted = 0 ORDER BY updated_at DESC, id DESC")
    fun observeVisible(): Flow<List<ConversationEntity>>

    @Query("SELECT * FROM conversations WHERE id = :id")
    suspend fun get(id: String): ConversationEntity?

    @Query("SELECT id FROM conversations")
    suspend fun allIds(): List<String>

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

    @Upsert
    suspend fun upsertAll(messages: List<MessageEntity>)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(message: MessageEntity)

    @Query("DELETE FROM messages WHERE id = :id")
    suspend fun delete(id: String)

    @Query("DELETE FROM messages WHERE conversation_id = :conversationId")
    suspend fun deleteByConversation(conversationId: String)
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
