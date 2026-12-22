package net.sisyphos.app.data

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import net.sisyphos.app.data.db.ConversationDao
import net.sisyphos.app.data.db.ConversationEntity
import net.sisyphos.app.data.db.HistoryDao
import net.sisyphos.app.data.db.HistoryMarkEntity
import net.sisyphos.app.data.db.JournalDao
import net.sisyphos.app.data.db.JournalEntity
import net.sisyphos.app.data.db.LocalStatus
import net.sisyphos.app.data.db.MessageDao
import net.sisyphos.app.data.db.MessageEntity
import net.sisyphos.app.data.db.RunDao
import net.sisyphos.app.data.db.RunEntity
import net.sisyphos.app.data.db.SyncDao
import net.sisyphos.app.data.db.SyncEntity
import net.sisyphos.app.data.db.TransactionRunner
import net.sisyphos.app.net.api.RunDto

class FakeConversationDao : ConversationDao {
    val rows = MutableStateFlow<Map<String, ConversationEntity>>(emptyMap())
    override fun observeVisible(): Flow<List<ConversationEntity>> =
        rows.map { m -> m.values.filter { !it.deleted }.sortedByDescending { it.updatedAt } }

    override suspend fun get(id: String) = rows.value[id]
    override suspend fun allIds() = rows.value.keys.toList()
    override suspend fun stamps() = rows.value.values.map { net.sisyphos.app.data.db.ConversationStamp(it.id, it.updatedAt) }
    override suspend fun idsUpdatedSince(since: String) =
        rows.value.values.filter { it.updatedAt >= since }.map { it.id }
    override suspend fun upsert(conversation: ConversationEntity) {
        rows.value = rows.value + (conversation.id to conversation)
    }

    override suspend fun upsertAll(conversations: List<ConversationEntity>) = conversations.forEach { upsert(it) }
    override suspend fun setDeleted(id: String, deleted: Boolean) {
        rows.value[id]?.let { upsert(it.copy(deleted = deleted)) }
    }

    override suspend fun deleteAll(ids: List<String>) {
        rows.value = rows.value - ids.toSet()
    }
}

class FakeMessageDao : MessageDao {
    val rows = MutableStateFlow<Map<String, MessageEntity>>(emptyMap())
    private fun sorted(list: Collection<MessageEntity>) = list.sortedWith(compareBy({ it.createdAt }, { it.id }))
    override fun observe(conversationId: String): Flow<List<MessageEntity>> =
        rows.map { m -> sorted(m.values.filter { it.conversationId == conversationId }) }

    override suspend fun get(id: String) = rows.value[id]
    override fun observeLastMessages(): Flow<List<net.sisyphos.app.data.db.LastMessage>> = rows.map { m ->
        m.values.groupBy { it.conversationId }.map { (id, list) ->
            val last = sorted(list).last()
            net.sisyphos.app.data.db.LastMessage(id, last.role, last.text.take(240), last.status, last.errorCode)
        }
    }

    override suspend fun byRun(runId: String) = rows.value.values.filter { it.runId == runId }
    override suspend fun sending() = sorted(rows.value.values.filter { it.status == LocalStatus.SENDING })
    override suspend fun resumable() = sorted(
        rows.value.values.filter {
            it.status == LocalStatus.SENDING ||
                (it.status == LocalStatus.SEND_FAILED && it.errorCode == ChatRepository.NETWORK_ERROR)
        },
    )
    override suspend fun conversationIdsWithUnsent() =
        rows.value.values.filter { LocalStatus.isLocalOnly(it.status) }.map { it.conversationId }.distinct()

    override suspend fun oldestServerId(conversationId: String) = sorted(
        rows.value.values.filter { it.conversationId == conversationId && !LocalStatus.isLocalOnly(it.status) },
    ).firstOrNull()?.id

    override suspend fun countIn(id: String) = rows.value.values.count { it.conversationId == id }
    override suspend fun untrustedIn(id: String) = rows.value.values.count {
        it.conversationId == id && (it.sourcesJson != "[]" || it.attachmentsJson != "[]" || it.web || it.external || it.tainted || it.server)
    }

    override suspend fun upsert(message: MessageEntity) {
        rows.value = rows.value + (message.id to message)
    }

    override suspend fun upsertAll(messages: List<MessageEntity>) = messages.forEach { upsert(it) }
    override suspend fun insertIgnore(message: MessageEntity) {
        if (message.id !in rows.value) upsert(message)
    }

    override suspend fun delete(id: String) {
        rows.value = rows.value - id
    }

    override suspend fun deleteByConversation(conversationId: String) {
        rows.value = rows.value.filterValues { it.conversationId != conversationId }
    }

    override suspend fun unsentIn(conversationId: String) =
        sorted(rows.value.values.filter { it.conversationId == conversationId && LocalStatus.isLocalOnly(it.status) })

    override suspend fun deleteAcceptedByConversation(conversationId: String) {
        rows.value = rows.value.filterValues {
            it.conversationId != conversationId || LocalStatus.isLocalOnly(it.status)
        }
    }
}

class FakeRunDao : RunDao {
    val rows = MutableStateFlow<Map<String, RunEntity>>(emptyMap())
    override suspend fun get(id: String) = rows.value[id]
    override suspend fun active() = rows.value.values.filter { it.state == "queued" || it.state == "running" }
    override fun observeActive(): Flow<List<RunEntity>> =
        rows.map { m -> m.values.filter { it.state == "queued" || it.state == "running" } }

    override fun observeForMessage(assistantMessageId: String): Flow<RunEntity?> =
        rows.map { m -> m.values.firstOrNull { it.assistantMessageId == assistantMessageId } }

    override suspend fun upsert(run: RunEntity) {
        rows.value = rows.value + (run.id to run)
    }

    override suspend fun insertIgnore(run: RunEntity) {
        if (run.id !in rows.value) upsert(run)
    }

    override suspend fun deleteByConversation(conversationId: String) {
        rows.value = rows.value.filterValues { it.conversationId != conversationId }
    }
}

class FakeDraftDao : net.sisyphos.app.data.db.DraftDao {
    val rows = MutableStateFlow<Map<String, net.sisyphos.app.data.db.DraftEntity>>(emptyMap())
    override suspend fun get(key: String) = rows.value[key]
    override suspend fun upsert(draft: net.sisyphos.app.data.db.DraftEntity) {
        rows.value = rows.value + (draft.conversationId to draft)
    }

    override suspend fun delete(key: String) {
        rows.value = rows.value - key
    }

    override suspend fun deleteIfText(key: String, text: String) {
        if (rows.value[key]?.text == text) delete(key)
    }

    override suspend fun newChatsBefore(before: Long) =
        rows.value.values.filter { it.conversationId.startsWith("new:") && it.updatedAt < before }.sortedBy { it.updatedAt }
}

class FakeSyncDao : SyncDao {
    var value: Long? = null
    var needsResync = false
    override suspend fun lastSeq() = value
    override suspend fun get() = value?.let { SyncEntity(lastSeq = it, needsResync = needsResync) }
    override suspend fun upsert(row: SyncEntity) {
        value = row.lastSeq
        needsResync = row.needsResync
    }
}

class FakeJournalDao : JournalDao {
    val rows = MutableStateFlow<Map<String, JournalEntity>>(emptyMap())

    override suspend fun insertIgnore(entry: JournalEntity): Long {
        if (entry.proposalId in rows.value) return -1L
        rows.value = rows.value + (entry.proposalId to entry)
        return 1L
    }

    override suspend fun get(id: String) = rows.value[id]

    override suspend fun move(
        id: String, from: List<String>, to: String, decision: String?, reportStatus: String?,
        resultJson: String?, now: Long,
    ): Int {
        val row = rows.value[id] ?: return 0
        if (row.state !in from) return 0
        rows.value = rows.value + (id to row.copy(state = to, decision = decision ?: row.decision,
            reportStatus = reportStatus ?: row.reportStatus, resultJson = resultJson, updatedAt = now))
        return 1
    }

    override suspend fun setDecision(id: String, decision: String, now: Long): Int {
        val row = rows.value[id] ?: return 0
        if (row.state != "received" || row.decision != null) return 0
        rows.value = rows.value + (id to row.copy(decision = decision, updatedAt = now))
        return 1
    }

    override suspend fun markForcedAsk(id: String, now: Long): Int {
        val row = rows.value[id] ?: return 0
        if (row.state != "received") return 0
        rows.value = rows.value + (id to row.copy(forcedAsk = true, updatedAt = now))
        return 1
    }

    override suspend fun markReported(id: String, now: Long) {
        val row = rows.value[id] ?: return
        if (row.state !in setOf("reported", "denied", "uncertain", "expired")) return
        rows.value = rows.value + (id to row.copy(reported = true, resultJson = null, updatedAt = now))
    }

    override suspend fun unfinished() = rows.value.values.filter {
        it.state in setOf("received", "approved", "executing", "executed") ||
            (it.state in setOf("denied", "uncertain") && !it.reported && it.reportStatus != null)
    }.sortedBy { it.receivedAt }

    override fun openCards(): Flow<List<JournalEntity>> = rows.map { m ->
        m.values.filter { it.state == "received" && it.decision == "ask" }.sortedBy { it.receivedAt }
    }

    val quota = MutableStateFlow<Map<String, Long>>(emptyMap())

    override suspend fun insertQuota(receipt: net.sisyphos.app.data.db.QuotaEntity) {
        if (receipt.proposalId !in quota.value) quota.value = quota.value + (receipt.proposalId to receipt.receivedAt)
    }

    override suspend fun receivedSince(since: Long, exceptId: String) =
        quota.value.count { it.value >= since && it.key != exceptId }

    override suspend fun pruneQuota(before: Long) {
        quota.value = quota.value.filterValues { it >= before }
    }

    override suspend fun sameCallInRun(runId: String, tool: String, argsJson: String, exceptId: String) =
        rows.value.values.count {
            it.runId == runId && it.tool == tool && it.argsJson == argsJson && it.proposalId != exceptId
        }

    override suspend fun okResultsOf(conversationId: String, tools: List<String>) = rows.value.values.count {
        it.conversationId == conversationId && it.state in setOf("executed", "reported") &&
            it.reportStatus == "ok" && it.tool in tools
    }

    override fun recent(limit: Int): Flow<List<JournalEntity>> =
        rows.map { m -> m.values.sortedByDescending { it.receivedAt }.take(limit) }

    override suspend fun proposalIdsIn(conversationId: String) =
        rows.value.values.filter { it.conversationId == conversationId }.map { it.proposalId }

    override suspend fun deleteByConversation(conversationId: String) {
        rows.value = rows.value.filterValues { it.conversationId != conversationId }
    }

    override suspend fun clearFinished() {
        rows.value = rows.value.filterValues {
            !(it.state in setOf("reported", "expired") ||
                (it.state in setOf("denied", "uncertain") && (it.reported || it.reportStatus == null)))
        }
    }
}

class FakeHistoryDao : HistoryDao {
    val ids = MutableStateFlow<Set<String>>(emptySet())
    override suspend fun insert(mark: HistoryMarkEntity) {
        ids.value = ids.value + mark.conversationId
    }

    override suspend fun isComplete(id: String) = id in ids.value
    override suspend fun delete(id: String) {
        ids.value = ids.value - id
    }

    override suspend fun clear() {
        ids.value = emptySet()
    }
}

/**
 * A transaction that rolls the fakes back when the block throws, so a test can prove that a failing event does
 * not advance `last_seq`.
 */
class FakeTx(private val daos: Fakes) : TransactionRunner {
    var count = 0
    override suspend fun <T> run(block: suspend () -> T): T {
        count++
        val conv = daos.conversations.rows.value
        val msgs = daos.messages.rows.value
        val runs = daos.runs.rows.value
        val seq = daos.sync.value
        val resync = daos.sync.needsResync
        val journal = daos.journal.rows.value
        val quota = daos.journal.quota.value
        val marks = daos.history.ids.value
        val drafts = daos.drafts.rows.value
        try {
            return block()
        } catch (e: Throwable) {
            daos.conversations.rows.value = conv
            daos.messages.rows.value = msgs
            daos.runs.rows.value = runs
            daos.sync.value = seq
            daos.sync.needsResync = resync
            daos.journal.rows.value = journal
            daos.journal.quota.value = quota
            daos.history.ids.value = marks
            daos.drafts.rows.value = drafts
            throw e
        }
    }
}

class Fakes {
    val conversations = FakeConversationDao()
    val messages = FakeMessageDao()
    val runs = FakeRunDao()
    val sync = FakeSyncDao()
    val journal = FakeJournalDao()
    val history = FakeHistoryDao()
    val drafts = FakeDraftDao()
    val tx = FakeTx(this)
}

class FakeRefresher(var run: RunDto? = null, var open: String? = null) : RestRefresher {
    val calls = mutableListOf<String>()
    var failList: Exception? = null
    var failFetch: Exception? = null
    override suspend fun fetchRun(id: String): RunDto {
        calls += "run:$id"
        failFetch?.let { throw it }
        return run ?: error("no run")
    }

    override suspend fun refreshList() {
        calls += "list"
        failList?.let { throw it }
    }

    override suspend fun refreshConversation(id: String) {
        calls += "conv:$id"
    }

    override suspend fun refreshModels() {
        calls += "models"
    }

    override suspend fun refreshAlerts() {
        calls += "alerts"
    }

    override fun openConversationId() = open
}
