package net.sisyphos.app.ui.conversations

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import net.sisyphos.app.debug.DebugSeed
import net.sisyphos.app.data.ConversationsRepository
import net.sisyphos.app.data.db.ConversationEntity
import net.sisyphos.app.data.db.LastMessage
import net.sisyphos.app.data.db.LocalStatus
import net.sisyphos.app.data.db.RunEntity
import net.sisyphos.app.data.db.SisyphosDb
import net.sisyphos.app.net.api.MessageStatus
import net.sisyphos.app.net.api.RunStage

/** What the list needs from the data layer; the app wires the repositories, tests a fake. */
interface ConversationsBackend {
    fun conversations(): Flow<List<ConversationEntity>>
    fun lastMessages(): Flow<List<LastMessage>>
    fun activeRuns(): Flow<List<RunEntity>>
    suspend fun refresh()

    /** The next older page, if there is one. */
    suspend fun loadMore()

    /** The cursor of the next older page, null when the list is complete: the loader asks again while it moves. */
    val nextCursor: Flow<String?>
    suspend fun rename(id: String, title: String)
    suspend fun delete(id: String)
}

class RepositoryConversationsBackend(
    private val repository: ConversationsRepository,
    private val db: SisyphosDb,
) : ConversationsBackend {
    override fun conversations() = repository.observe()
    override fun lastMessages() = db.messages().observeLastMessages()
    override fun activeRuns() = db.runs().observeActive()
    override suspend fun refresh() {
        if (!DebugSeed.active) repository.refresh()
    }
    override suspend fun loadMore() = repository.loadMore()
    override val nextCursor: Flow<String?> = repository.nextCursor
    override suspend fun rename(id: String, title: String) = repository.rename(id, title)
    override suspend fun delete(id: String) = repository.delete(id)
}

sealed interface RowStatus {
    data object None : RowStatus

    /** A run of this conversation is in flight. */
    data class Running(val stage: RunStage, val detail: String) : RowStatus

    /** The newest answer ended in an error. */
    data object FailedAnswer : RowStatus

    /** The newest message of the phone could not be delivered. */
    data object FailedSend : RowStatus
}

data class ConversationRow(
    val id: String,
    val title: String,
    val model: String?,
    val updatedAt: String,
    val today: Boolean,
    val preview: String,
    val status: RowStatus,
)

data class ConversationsUiState(
    val rows: List<ConversationRow> = emptyList(),
    val query: String = "",
    val searching: Boolean = false,
    val refreshing: Boolean = false,
    /** True once the first list has arrived from Room (an empty list then really is empty). */
    val loaded: Boolean = false,
    /** Where the next older page starts; null when there is none. */
    val cursor: String? = null,
    val loadingMore: Boolean = false,
)

enum class ListError { REFRESH, RENAME, DELETE }

class ConversationsViewModel(
    private val backend: ConversationsBackend,
    private val clock: () -> Instant = { Instant.now() },
    private val zone: ZoneId = ZoneId.systemDefault(),
) : ViewModel() {
    private val query = MutableStateFlow("")
    private val searching = MutableStateFlow(false)
    private val refreshing = MutableStateFlow(false)
    private val loadingMore = MutableStateFlow(false)
    private val errors = Channel<ListError>(Channel.BUFFERED)

    /** One-shot failures for a snackbar. */
    val events: Flow<ListError> = errors.receiveAsFlow()

    private val data = combine(backend.conversations(), backend.lastMessages(), backend.activeRuns()) { c, m, r ->
        buildRows(c, m, r)
    }

    val state: StateFlow<ConversationsUiState> = combine(data, query, searching, refreshing, combine(backend.nextCursor, loadingMore) { c, l -> c to l }) { rows, q, s, r, (c, l) ->
        ConversationsUiState(filter(rows, q), q, s, r, loaded = true, cursor = c, loadingMore = l)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, ConversationsUiState())

    init {
        refresh()
    }

    fun refresh() {
        viewModelScope.launch {
            refreshing.value = true
            try {
                backend.refresh()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                errors.send(ListError.REFRESH)
            } finally {
                refreshing.value = false
            }
        }
    }

    /** Called near the end of the list; one page at a time. A failure stays quiet: the next scroll asks again. */
    fun loadMore() {
        if (!loadingMore.compareAndSet(false, true)) return
        viewModelScope.launch {
            try {
                backend.loadMore()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // the pull-to-refresh and the next scroll are the retries
            } finally {
                loadingMore.value = false
            }
        }
    }

    fun setQuery(text: String) = query.update { text }

    fun setSearching(on: Boolean) {
        searching.value = on
        if (!on) query.value = ""
    }

    fun rename(id: String, title: String) {
        val clean = title.trim()
        if (clean.isEmpty()) return
        viewModelScope.launch { guarded(ListError.RENAME) { backend.rename(id, clean) } }
    }

    fun delete(id: String) {
        viewModelScope.launch { guarded(ListError.DELETE) { backend.delete(id) } }
    }

    private suspend fun guarded(error: ListError, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            errors.send(error)
        }
    }

    private fun buildRows(
        conversations: List<ConversationEntity>,
        last: List<LastMessage>,
        runs: List<RunEntity>,
    ): List<ConversationRow> {
        val now = clock()
        val lastBy = last.associateBy { it.conversationId }
        val runBy = runs.groupBy { it.conversationId }.mapValues { (_, list) -> list.last() }
        return conversations.map { c ->
            val message = lastBy[c.id]
            ConversationRow(
                id = c.id,
                title = c.title,
                model = c.model,
                updatedAt = c.updatedAt,
                today = TimeLabels.isToday(c.updatedAt, now, zone),
                preview = message?.text?.let(::previewOf).orEmpty(),
                status = statusOf(message, runBy[c.id]),
            )
        }
    }

    private fun statusOf(message: LastMessage?, run: RunEntity?): RowStatus = when {
        run != null -> RowStatus.Running(RunStage.parse(run.stage), run.detail)
        message?.status == LocalStatus.SEND_FAILED -> RowStatus.FailedSend
        message?.role == "assistant" && message.status == MessageStatus.ERROR.wire -> RowStatus.FailedAnswer
        else -> RowStatus.None
    }

    private fun filter(rows: List<ConversationRow>, query: String): List<ConversationRow> {
        val needle = query.trim().lowercase(TR)
        if (needle.isEmpty()) return rows
        return rows.filter { it.title.lowercase(TR).contains(needle) || it.preview.lowercase(TR).contains(needle) }
    }

    class Factory(private val backend: ConversationsBackend) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T = ConversationsViewModel(backend) as T
    }

    companion object {
        private val TR = Locale("tr")
        private val MARKDOWN_NOISE = Regex("""[*`#>~]|\[(\d+)]""")

        /** One plain line of an answer: markdown marks and citation markers dropped, whitespace folded. */
        fun previewOf(text: String): String =
            text.replace(MARKDOWN_NOISE, "").replace(Regex("""\s+"""), " ").trim().take(160)
    }
}
