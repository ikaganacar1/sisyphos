package net.sisyphos.app.data

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import net.sisyphos.app.data.db.ConversationDao
import net.sisyphos.app.data.db.ConversationEntity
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
        try {
            return block()
        } catch (e: Throwable) {
            daos.conversations.rows.value = conv
            daos.messages.rows.value = msgs
            daos.runs.rows.value = runs
            daos.sync.value = seq
            daos.sync.needsResync = resync
            throw e
        }
    }
}

class Fakes {
    val conversations = FakeConversationDao()
    val messages = FakeMessageDao()
    val runs = FakeRunDao()
    val sync = FakeSyncDao()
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
