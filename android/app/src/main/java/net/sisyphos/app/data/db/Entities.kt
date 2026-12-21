package net.sisyphos.app.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/** Local-only message statuses, next to the server's `pending`, `done`, `error`, `cancelled` (spec §5.2.2). */
object LocalStatus {
    /** An outgoing message whose POST has not been accepted yet. Its id is its `client_msg_id`. */
    const val SENDING = "sending"

    /** An outgoing message the POST gave up on (network exhausted, or the server refused it). */
    const val SEND_FAILED = "send_failed"

    fun isLocalOnly(status: String): Boolean = status == SENDING || status == SEND_FAILED
}

@Entity(tableName = "conversations")
data class ConversationEntity(
    @PrimaryKey val id: String,
    val title: String,
    val model: String?,
    @ColumnInfo(name = "created_at") val createdAt: String,
    @ColumnInfo(name = "updated_at") val updatedAt: String,
    val deleted: Boolean = false,
)

@Entity(
    tableName = "messages",
    indices = [Index(value = ["conversation_id", "created_at"]), Index(value = ["run_id"])],
)
data class MessageEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "conversation_id") val conversationId: String,
    val role: String,
    val text: String,
    val status: String,
    val model: String?,
    @ColumnInfo(name = "sources_json") val sourcesJson: String = "[]",
    /** A JSON array of upload ids. */
    @ColumnInfo(name = "attachments_json") val attachmentsJson: String = "[]",
    @ColumnInfo(name = "error_code") val errorCode: String? = null,
    @ColumnInfo(name = "error_message") val errorMessage: String? = null,
    @ColumnInfo(name = "run_id") val runId: String? = null,
    @ColumnInfo(name = "created_at") val createdAt: String,
    /** Set on an outgoing message that is not accepted yet; kept so a network retry reuses the key (A12). */
    @ColumnInfo(name = "client_msg_id") val clientMsgId: String? = null,
    /** The `web` flag of an outgoing message, kept for the retry. */
    val web: Boolean = false,
    /** `stop`, `length`, ... from `run.done`; the app says so when the answer was cut at the token limit. */
    @ColumnInfo(name = "finish_reason") val finishReason: String? = null,
)

@Entity(tableName = "runs", indices = [Index(value = ["assistant_message_id"]), Index(value = ["conversation_id"])])
data class RunEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "conversation_id") val conversationId: String,
    @ColumnInfo(name = "assistant_message_id") val assistantMessageId: String,
    val stage: String,
    val detail: String = "",
    val state: String,
)

/**
 * The singleton row holding the highest event `seq` applied so far. No row means "never synced" (the first run
 * asks `GET /hello`); `last_seq` 0 is a real cursor. [needsResync] is set together with a jump of `last_seq`
 * (`sync.reset`, first run) and cleared only after the REST reload that makes up for the skipped events.
 */
@Entity(tableName = "sync")
data class SyncEntity(
    @PrimaryKey val id: Int = SINGLETON_ID,
    @ColumnInfo(name = "last_seq") val lastSeq: Long,
    @ColumnInfo(name = "needs_resync", defaultValue = "0") val needsResync: Boolean = false,
) {
    companion object {
        const val SINGLETON_ID = 1
    }
}
