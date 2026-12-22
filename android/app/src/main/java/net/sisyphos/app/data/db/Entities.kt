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
    /** The `tools` flag of an outgoing message, kept for the retry. */
    val tools: Boolean = false,
    /** The text came from another app or was pasted: it counts as untrusted for the tools taint (kept for the retry). */
    val external: Boolean = false,
    /** The gateway says this message may carry untrusted text (web, an upload, shared or pasted text); not [external]. */
    val tainted: Boolean = false,
    /** The question is about the server itself (kept for the retry). */
    val server: Boolean = false,
    /** The server doctor's report an answer was written with, or null. */
    @ColumnInfo(name = "health_json") val healthJson: String? = null,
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

/** One proposal and what became of it (spec §11.3). Written in the same transaction as the event's last_seq. */
@Entity(tableName = "tool_journal", indices = [Index(value = ["conversation_id"]), Index(value = ["state"])])
data class JournalEntity(
    @PrimaryKey @ColumnInfo(name = "proposal_id") val proposalId: String,
    @ColumnInfo(name = "run_id") val runId: String,
    @ColumnInfo(name = "conversation_id") val conversationId: String,
    @ColumnInfo(name = "assistant_message_id") val assistantMessageId: String,
    val tool: String,
    @ColumnInfo(name = "args_json") val argsJson: String,
    /** The phone's own risk class of the tool; "" for a tool this phone does not know. */
    val risk: String,
    val reason: String,
    @ColumnInfo(name = "forced_ask") val forcedAsk: Boolean,
    /** auto | ask | deny, once decided. */
    val decision: String? = null,
    val state: String,
    /** What the gateway is told: ok | denied | failed | unsupported. */
    @ColumnInfo(name = "report_status") val reportStatus: String? = null,
    /** The bounded result, kept only until it is reported. */
    @ColumnInfo(name = "result_json") val resultJson: String? = null,
    val reported: Boolean = false,
    @ColumnInfo(name = "received_at") val receivedAt: Long,
    @ColumnInfo(name = "deadline_at") val deadlineAt: Long,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
)

/** A conversation whose whole history this phone has seen (plan P4a T19). Its own table: upserts cannot reset it. */
@Entity(tableName = "history_marks")
data class HistoryMarkEntity(@PrimaryKey @ColumnInfo(name = "conversation_id") val conversationId: String)

/**
 * One receipt per proposal, for the hourly quota only. Its own table, so "Geçmişi sil" (which clears the journal's
 * finished rows) cannot reset the count. Rows older than an hour are pruned.
 */
@Entity(tableName = "tool_quota")
data class QuotaEntity(
    @PrimaryKey @ColumnInfo(name = "proposal_id") val proposalId: String,
    @ColumnInfo(name = "received_at") val receivedAt: Long,
)

/**
 * What is typed and not sent yet, one row per conversation; [conversationId] `""` is the new chat that has no
 * conversation yet. It outlives the screen, the process and a failed send, and goes with the pairing's wipe.
 */
@Entity(tableName = "drafts")
data class DraftEntity(
    @PrimaryKey @ColumnInfo(name = "conversation_id") val conversationId: String,
    val text: String,
    /** The text came from another app or was pasted (the tools taint), kept until the draft is gone. */
    val external: Boolean,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
)
