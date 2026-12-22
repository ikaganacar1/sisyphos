package net.sisyphos.app.ui.conversations

import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import net.sisyphos.app.data.db.ConversationEntity
import net.sisyphos.app.data.db.LastMessage
import net.sisyphos.app.data.db.RunEntity
import net.sisyphos.app.net.api.RunStage
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

private class FakeConversationsBackend : ConversationsBackend {
    val list = MutableStateFlow<List<ConversationEntity>>(emptyList())
    val last = MutableStateFlow<List<LastMessage>>(emptyList())
    val runs = MutableStateFlow<List<RunEntity>>(emptyList())
    var refreshFails = false
    val calls = mutableListOf<String>()
    override fun conversations(): Flow<List<ConversationEntity>> = list
    override fun lastMessages(): Flow<List<LastMessage>> = last
    override fun activeRuns(): Flow<List<RunEntity>> = runs
    override suspend fun refresh() {
        calls += "refresh"
        if (refreshFails) throw IOException("offline")
    }

    override val nextCursor: Flow<String?> = MutableStateFlow(null)
    var loadMoreGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null

    override suspend fun loadMore() {
        calls += "loadMore"
        loadMoreGate?.await()
        if (refreshFails) throw IOException("offline")
    }

    override suspend fun rename(id: String, title: String) {
        calls += "rename:$id:$title"
    }

    override suspend fun delete(id: String) {
        calls += "delete:$id"
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class ConversationsViewModelTest {
    private val backend = FakeConversationsBackend()
    private val now = Instant.parse("2026-12-22T11:00:00Z")

    @Before
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun vm() = ConversationsViewModel(backend, { now }, ZoneId.of("UTC"))

    private fun conv(id: String, title: String, updated: String) =
        ConversationEntity(id, title, "muse-fast", updated, updated)

    @Test
    fun rowsGroupByDayAndCarryThePreview() {
        backend.list.value = listOf(
            conv("a", "Bugün", "2026-12-22T10:00:00Z"),
            conv("b", "Dün", "2026-12-21T10:00:00Z"),
        )
        backend.last.value = listOf(LastMessage("a", "assistant", "**Kalın** [1] cevap\nikinci satır", "done", null))
        val rows = vm().state.value.rows
        assertTrue(rows[0].today)
        assertEquals("Kalın cevap ikinci satır", rows[0].preview)
        assertEquals(false, rows[1].today)
    }

    @Test
    fun statusIsRunningFailedAnswerOrFailedSend() {
        backend.list.value = listOf(
            conv("run", "r", "2026-12-22T10:00:00Z"),
            conv("err", "e", "2026-12-22T09:00:00Z"),
            conv("snd", "s", "2026-12-22T08:00:00Z"),
        )
        backend.last.value = listOf(
            LastMessage("run", "assistant", "", "pending", null),
            LastMessage("err", "assistant", "yarım", "error", "x"),
            LastMessage("snd", "user", "merhaba", "send_failed", "network"),
        )
        backend.runs.value = listOf(RunEntity("r1", "run", "a", "reading", "3/4", "running"))
        val rows = vm().state.value.rows.associateBy { it.id }
        assertEquals(RowStatus.Running(RunStage.READING, "3/4"), rows.getValue("run").status)
        assertEquals(RowStatus.FailedAnswer, rows.getValue("err").status)
        assertEquals(RowStatus.FailedSend, rows.getValue("snd").status)
    }

    @Test
    fun searchFiltersByTitleAndPreviewIgnoringTurkishCase() {
        backend.list.value = listOf(
            conv("a", "ISPARTA planı", "2026-12-22T10:00:00Z"),
            conv("b", "Başka", "2026-12-22T09:00:00Z"),
        )
        backend.last.value = listOf(LastMessage("b", "assistant", "ışık ayarı", "done", null))
        val vm = vm()
        vm.setSearching(true)
        vm.setQuery("ısparta")
        assertEquals(listOf("a"), vm.state.value.rows.map { it.id })
        vm.setQuery("ışık")
        assertEquals(listOf("b"), vm.state.value.rows.map { it.id })
        vm.setSearching(false)
        assertEquals(2, vm.state.value.rows.size)
        assertEquals("", vm.state.value.query)
    }

    @Test
    fun refreshFailureIsReportedOnceAndClearsTheSpinner() = runTest {
        backend.refreshFails = true
        val vm = vm()
        assertEquals(ListError.REFRESH, vm.events.first())
        assertEquals(false, vm.state.value.refreshing)
    }

    @Test
    fun renameTrimsAndDeleteCallsTheBackend() {
        val vm = vm()
        vm.rename("a", "  Yeni ad ")
        vm.rename("a", "   ")
        vm.delete("b")
        assertEquals(listOf("refresh", "rename:a:Yeni ad", "delete:b"), backend.calls)
    }

    @Test
    fun nearTheEndOfTheListTheNextPageIsLoadedOnceAtATime() {
        val vm = vm()
        backend.loadMoreGate = kotlinx.coroutines.CompletableDeferred()
        vm.loadMore()
        vm.loadMore() // the list is still near the end while the page is on its way
        backend.loadMoreGate!!.complete(Unit)
        assertEquals(1, backend.calls.count { it == "loadMore" })
        vm.loadMore()
        assertEquals(2, backend.calls.count { it == "loadMore" })
    }

    @Test
    fun aPageThatCannotBeLoadedIsNotAnErrorForTheOwnerAndCanBeTriedAgain() {
        val vm = vm()
        backend.refreshFails = true
        vm.loadMore()
        backend.refreshFails = false
        vm.loadMore()
        assertEquals(2, backend.calls.count { it == "loadMore" })
    }
}
