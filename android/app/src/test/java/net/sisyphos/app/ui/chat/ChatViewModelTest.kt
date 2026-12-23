package net.sisyphos.app.ui.chat

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.CreationExtras
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import net.sisyphos.app.data.ModelInfo
import net.sisyphos.app.data.db.ConversationEntity
import net.sisyphos.app.data.db.JournalEntity
import net.sisyphos.app.data.db.LocalStatus
import net.sisyphos.app.data.db.MessageEntity
import net.sisyphos.app.data.db.RunEntity
import net.sisyphos.app.data.encodeSources
import net.sisyphos.app.net.api.ModelState
import net.sisyphos.app.net.api.RunStage
import net.sisyphos.app.net.api.SourceDto
import net.sisyphos.app.net.api.UploadDto
import net.sisyphos.app.tools.Policy
import net.sisyphos.app.tools.Risk
import net.sisyphos.app.tools.ToolRegistry
import net.sisyphos.app.tools.ToolSpec
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class FakeChatBackend : ChatBackend {
    val rows = MutableStateFlow<List<MessageEntity>>(emptyList())
    val conversations = MutableStateFlow<Map<String, ConversationEntity>>(emptyMap())
    val runs = MutableStateFlow<Map<String, RunEntity>>(emptyMap())
    override val models = MutableStateFlow(
        listOf(
            ModelInfo("muse-fast", state = ModelState.READY),
            ModelInfo("qwen", vision = true, state = ModelState.LOADING, loadingStage = "KV belleği",
                loadingElapsedS = 42.0),
        ),
    )
    override val defaultTextModel: StateFlow<String?> = MutableStateFlow("muse-fast")
    val calls = mutableListOf<String>()
    var failCreate = false
    var createGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
    var failSend: Exception? = null
    var retryResult: String? = "new-key"
    var failUpload = false
    var hasMore = false
    var openId: String? = "unset"
    val sentTools = mutableListOf<Boolean>()
    val sentExternal = mutableListOf<Boolean>()
    val sentServer = mutableListOf<Boolean>()
    /** The draft store: key `""` is the new chat. */
    val drafts = mutableMapOf<String, net.sisyphos.app.data.db.DraftEntity>()
    val savedDrafts = mutableListOf<Pair<String, String>>()
    val gone = kotlinx.coroutines.flow.MutableSharedFlow<net.sisyphos.app.data.ConversationGone>(extraBufferCapacity = 8)
    var failDiscard = false
    var sendGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
    var loadGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
    var discardResult: Boolean? = null
    var failRefresh = false
    var modelGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
    var retryGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
    /** The "session scope": it ends with the test, not with a view model. */
    override val scope: kotlinx.coroutines.CoroutineScope =
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Main)
    val cards = MutableStateFlow<List<JournalEntity>>(emptyList())
    val toolsOn = MutableStateFlow(false)
    override val toolRegistry: ToolRegistry = ToolRegistry(
        listOf(ToolSpec("test.low", 1, Risk.LOW, 77, 78, defaultPolicy = Policy.AUTO) { JsonObject(emptyMap()) }),
    )

    override fun proposals(conversationId: String): Flow<List<JournalEntity>> =
        cards.map { l -> l.filter { it.conversationId == conversationId } }

    override fun toolsEnabled(): Flow<Boolean> = toolsOn
    override fun approveProposal(proposalId: String) {
        calls += "approve:$proposalId"
    }

    override fun denyProposal(proposalId: String) {
        calls += "deny:$proposalId"
    }

    override fun messages(conversationId: String): Flow<List<MessageEntity>> =
        rows.map { l -> l.filter { it.conversationId == conversationId } }

    override fun conversation(conversationId: String): Flow<ConversationEntity?> =
        conversations.map { it[conversationId] }

    override fun run(assistantMessageId: String): Flow<RunEntity?> =
        runs.map { m -> m.values.firstOrNull { it.assistantMessageId == assistantMessageId } }

    override suspend fun refresh(conversationId: String): Boolean {
        calls += "refresh:$conversationId"
        if (failRefresh) throw IOException("offline")
        return hasMore
    }

    override suspend fun loadOlder(conversationId: String): Boolean {
        calls += "older:$conversationId"
        return false
    }

    override suspend fun refreshModels() {
        calls += "models"
    }

    override suspend fun create(model: String?): String {
        calls += "create:$model"
        createGate?.await()
        if (failCreate) throw IOException("offline")
        conversations.value = conversations.value + ("new-c" to ConversationEntity("new-c", "", model, "t", "t"))
        return "new-c"
    }

    override suspend fun send(
        conversationId: String,
        text: String,
        model: String?,
        web: Boolean,
        attachments: List<String>,
        tools: Boolean,
        external: Boolean,
        server: Boolean,
        draftKey: String?,
        draftText: String,
    ): String {
        sentTools += tools
        sentServer += server
        sentExternal += external
        calls += "send:$conversationId:$text:$model:$web:${attachments.joinToString(",")}"
        sendGate?.await()
        failSend?.let { throw it }
        draftKey?.let { if (drafts[it]?.text == draftText) drafts.remove(it) } // the real one does this in the transaction of the pending row
        return "k"
    }

    override suspend fun resend(pendingId: String) {
        calls += "resend:$pendingId"
    }

    override suspend fun retry(assistantMessageId: String): String? {
        calls += "retry:$assistantMessageId"
        retryGate?.await()
        return retryResult
    }

    override suspend fun cancel(runId: String) {
        calls += "cancel:$runId"
    }

    override suspend fun upload(bytes: ByteArray, filename: String, mime: String): UploadDto {
        calls += "upload:$filename:${bytes.size}"
        if (failUpload) throw IOException("x")
        return UploadDto("up-$filename")
    }

    override suspend fun changeModel(conversationId: String, model: String) {
        calls += "model:$conversationId:$model"
        modelGate?.await()
        conversations.value[conversationId]?.let {
            conversations.value = conversations.value + (conversationId to it.copy(model = model))
        }
    }

    override suspend fun rename(conversationId: String, title: String) {
        calls += "rename:$conversationId:$title"
    }

    override suspend fun delete(conversationId: String) {
        calls += "delete:$conversationId"
    }

    override suspend fun discard(pendingId: String): Boolean {
        calls += "discard:$pendingId"
        if (failDiscard) throw IOException("x")
        discardResult?.let { return it }
        val existed = rows.value.any { it.id == pendingId }
        rows.value = rows.value.filterNot { it.id == pendingId }
        return existed
    }

    override fun markOpen(conversationId: String) {
        openId = conversationId
    }

    override fun clearOpen(conversationId: String) {
        if (openId == conversationId) openId = null
    }

    /** The real store on the fake table: the view model is tested against the real merge rules. */
    private val store = net.sisyphos.app.data.DraftStore(
        object : net.sisyphos.app.data.db.TransactionRunner {
            override suspend fun <T> run(block: suspend () -> T): T = block()
        },
        object : net.sisyphos.app.data.db.DraftDao {
            override suspend fun get(key: String) = drafts[key]
            override suspend fun upsert(draft: net.sisyphos.app.data.db.DraftEntity) {
                if (failDraftWrites) throw IOException("disk full")
                drafts[draft.conversationId] = draft
            }
            override suspend fun delete(key: String) { drafts.remove(key) }
            override suspend fun deleteIfText(key: String, text: String) {
                if (drafts[key]?.text == text) drafts.remove(key)
            }
            override suspend fun newChatsBefore(before: Long) =
                drafts.values.filter { it.conversationId.startsWith("new:") && it.updatedAt < before }
        },
    ) { 10 }
    var failDraftWrites = false

    override suspend fun loadDraft(key: String): net.sisyphos.app.data.db.DraftEntity? {
        loadGate?.await()
        return store.load(key)
    }

    override suspend fun openNewDraft(key: String, leftovers: Boolean): net.sisyphos.app.data.db.DraftEntity? {
        val found = store.openNew(key, leftovers) // the leftovers have moved before the screen hears of it
        loadGate?.await()
        return found
    }

    override suspend fun saveDraft(key: String, text: String, external: Boolean) {
        savedDrafts += key to text
        store.save(key, text, external)
    }

    override suspend fun moveDraft(from: String, to: String, text: String, external: Boolean) =
        store.move(from, to, text, external)
    override suspend fun takeOverDraft(moved: String, text: String, external: Boolean) = store.takeOver(moved, text, external)

    /** The drafts of new-chat screens, whose keys are random. */
    fun newDrafts() = drafts.filterKeys { it.startsWith("new:") }.values.map { it.text }

    override val deletions: kotlinx.coroutines.flow.Flow<net.sisyphos.app.data.ConversationGone> get() = gone

    fun message(
        id: String,
        role: String,
        status: String,
        text: String = "",
        runId: String? = null,
        sources: List<SourceDto> = emptyList(),
        finish: String? = null,
        conversation: String = "c1",
        model: String? = null,
    ) = MessageEntity(
        id = id, conversationId = conversation, role = role, text = text, status = status, model = model,
        sourcesJson = encodeSources(sources), runId = runId,
        createdAt = "2026-12-22T10:00:${rows.value.size.toString().padStart(2, '0')}Z",
        finishReason = finish,
    )
}

@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModelTest {
    private lateinit var backend: FakeChatBackend
    private val mainDispatcher = UnconfinedTestDispatcher()

    private fun later(ms: Long) = mainDispatcher.scheduler.advanceTimeBy(ms)

    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
        backend = FakeChatBackend()
        backend.conversations.value = mapOf("c1" to ConversationEntity("c1", "Başlık", "muse-fast", "t", "t"))
    }

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun vm(id: String? = "c1") = ChatViewModel(backend, id) { uri -> PreparedFile(ByteArray(3), "f-$uri.jpg",
        "image/jpeg") }

    @Test
    fun theServerToggleGoesWithTheMessageAndStaysOn() {
        val vm = vm()
        vm.setDraft("Wi-Fi neden çalışmıyor?")
        vm.toggleServer()
        assertTrue(vm.state.value.server)
        vm.send()
        vm.toggleServer()
        vm.setDraft("Teşekkürler")
        vm.send()
        assertEquals(listOf(true, false), backend.sentServer)
    }

    @Test
    fun whyPutsTheQuestionInTheFieldAndLeavesSendingToTheOwner() {
        val vm = vm(null)
        vm.askAboutServer("Bu neden oluyor?")
        assertEquals("Bu neden oluyor?", vm.state.value.draft)
        assertTrue(vm.state.value.server && vm.state.value.draftVersion > 0)
        assertEquals(emptyList<Boolean>(), backend.sentServer)
        vm.send()
        assertEquals(listOf(true), backend.sentServer)
        assertEquals("this app's own words are not text from outside", listOf(false), backend.sentExternal)
    }

    @Test
    fun aConversationBeingOpenedIsLoadingNotEmpty() {
        Dispatchers.setMain(StandardTestDispatcher()) // nothing has run yet: this is what the first frame shows
        assertEquals(ChatLoad.LOADING, vm("c1").state.value.load)
        assertEquals(ChatLoad.LOADED, vm(null).state.value.load)
    }

    @Test
    fun openingLoadsTheConversationAndOnlyAResumedScreenMarksItOpen() {
        val vm = vm()
        assertEquals("unset", backend.openId) // not on screen yet
        vm.screenResumed()
        assertEquals("c1", backend.openId)
        assertTrue("refresh:c1" in backend.calls)
        assertEquals("Başlık", vm.state.value.title)
        assertEquals(ModelState.READY, vm.state.value.modelState)
    }

    @Test
    fun sendPassesDraftModelWebAndAttachments() {
        val vm = vm()
        vm.toggleWeb()
        vm.attach("1")
        vm.setDraft("  merhaba  ")
        vm.send()
        assertTrue(backend.calls.contains("send:c1:merhaba:muse-fast:true:up-f-1.jpg"))
        assertEquals("", vm.state.value.draft)
        assertTrue(vm.state.value.attachments.isEmpty())
    }

    @Test
    fun aDoubleTapOnANewChatCreatesOnlyOneConversation() {
        val vm = vm(null)
        backend.createGate = kotlinx.coroutines.CompletableDeferred()
        vm.setDraft("merhaba")
        vm.send()
        assertEquals("", vm.state.value.draft) // cleared before the create returns
        vm.setDraft("merhaba") // the user taps again with the same text
        vm.send()
        backend.createGate!!.complete(Unit)
        assertEquals(1, backend.calls.count { it.startsWith("create") })
        assertEquals(1, backend.calls.count { it.startsWith("send:new-c") })
    }

    @Test
    fun aFailedCreateBringsTheDraftBack() {
        val vm = vm(null)
        backend.failCreate = true
        vm.setDraft("merhaba")
        vm.send()
        assertEquals("merhaba", vm.state.value.draft)
    }

    @Test
    fun typingKeepsTheDraftVersionButReplacementsBumpIt() {
        // The composer shows the ViewModel's draft only when draftVersion moves (found live: shared text and a
        // restored draft never reached the field).
        val vm = vm(null)
        vm.setDraft("mer")
        assertEquals(0, vm.state.value.draftVersion)
        vm.appendDraft("paylaşılan")
        assertEquals("mer\npaylaşılan", vm.state.value.draft)
        assertEquals(1, vm.state.value.draftVersion)
        backend.failCreate = true
        vm.send() // cleared (2), then restored (3)
        assertEquals("mer\npaylaşılan", vm.state.value.draft)
        assertEquals(3, vm.state.value.draftVersion)
    }

    @Test
    fun blankDraftOrBusyRunDoesNotSend() {
        val vm = vm()
        vm.setDraft("   ")
        vm.send()
        backend.rows.value = listOf(backend.message("a1", "assistant", "pending", runId = "r1"))
        vm.setDraft("x")
        vm.send()
        assertFalse(backend.calls.any { it.startsWith("send") })
        assertFalse(vm.state.value.canSend)
    }

    @Test
    fun newConversationIsCreatedOnFirstSendWithThePickedModel() {
        val vm = vm(null)
        vm.screenResumed()
        vm.selectModel("qwen")
        vm.setDraft("selam")
        vm.send()
        assertEquals("new-c", backend.openId) // the screen is up: the new conversation is the open one
        assertEquals(listOf("create:qwen"), backend.calls.filter { it.startsWith("create") })
        assertTrue(backend.calls.contains("send:new-c:selam:qwen:false:"))
        assertEquals("new-c", vm.state.value.conversationId)
    }

    @Test
    fun failedCreateKeepsTheDraftAndReportsIt() = runTest {
        backend.failCreate = true
        val vm = vm(null)
        vm.setDraft("selam")
        vm.send()
        assertEquals(ChatEvent.Error(ChatError.CREATE), vm.effects.first())
        assertEquals("selam", vm.state.value.draft)
        assertFalse(backend.calls.any { it.startsWith("send") })
    }

    @Test
    fun failedSendRowOffersResendAndResendCallsTheBackend() {
        val vm = vm()
        backend.rows.value = listOf(backend.message("k1", "user", LocalStatus.SEND_FAILED, "merhaba"))
        val item = vm.state.value.items.single() as ChatItem.User
        assertEquals(UserDelivery.FAILED, item.delivery)
        vm.resend("k1")
        assertEquals("resend:k1", backend.calls.last())
        backend.rows.value = listOf(backend.message("k1", "user", LocalStatus.SENDING, "merhaba"))
        assertEquals(UserDelivery.SENDING, (vm.state.value.items.single() as ChatItem.User).delivery)
        assertTrue(vm.state.value.running)
    }

    @Test
    fun retryOnAFailedAnswerAsksTheRepositoryAndReportsAMissingQuestion() = runTest {
        val vm = vm()
        backend.rows.value = listOf(
            backend.message("u1", "user", "done", "soru", runId = "r1"),
            backend.message("a1", "assistant", "error", "yarım", runId = "r1"),
        )
        assertTrue((vm.state.value.items.last() as ChatItem.Assistant).failed)
        vm.retry("a1")
        assertEquals("retry:a1", backend.calls.last())
        backend.retryResult = null
        vm.retry("a1")
        assertEquals(ChatEvent.Error(ChatError.RETRY_UNAVAILABLE), vm.effects.first())
    }

    @Test
    fun liveRunDrivesTheStatusAndStopCancelsIt() {
        val vm = vm()
        backend.rows.value = listOf(
            backend.message("u1", "user", "done", "soru", runId = "r1"),
            backend.message("a1", "assistant", "pending", runId = "r1", model = "qwen"),
        )
        backend.runs.value = mapOf("r1" to RunEntity("r1", "c1", "a1", "loading_model", "", "running"))
        val live = (vm.state.value.items.last() as ChatItem.Assistant).live!!
        assertEquals(RunStage.LOADING_MODEL, live.stage)
        assertEquals("KV belleği", live.loadingStage)
        assertEquals(42, live.elapsedS)
        assertEquals("r1", vm.state.value.activeRunId)
        backend.runs.value = mapOf("r1" to RunEntity("r1", "c1", "a1", "reading", "3/4", "running"))
        val reading = (vm.state.value.items.last() as ChatItem.Assistant).live!!
        assertEquals(RunStage.READING, reading.stage)
        assertNull(reading.loadingStage)
        vm.stop()
        assertEquals("cancel:r1", backend.calls.last())
    }

    @Test
    fun finishedAnswerCarriesSourcesAndTruncationAndNoLiveStatus() {
        val vm = vm()
        val src = listOf(SourceDto(1, "T", "https://a.example", "a.example"))
        backend.rows.value = listOf(
            backend.message("a1", "assistant", "done", "Cevap [1]", runId = "r1", sources = src, finish = "length"),
        )
        val item = vm.state.value.items.single() as ChatItem.Assistant
        assertNull(item.live)
        assertTrue(item.truncated)
        assertEquals(1, item.sources.size)
        assertFalse(vm.state.value.running)
    }

    @Test
    fun uploadFailureRemovesTheChipAndTheLimitIsEnforced() = runTest {
        val vm = vm()
        backend.failUpload = true
        vm.attach("1")
        assertEquals(ChatEvent.Error(ChatError.UPLOAD), vm.effects.first())
        assertTrue(vm.state.value.attachments.isEmpty())
        backend.failUpload = false
        repeat(ChatViewModel.MAX_ATTACHMENTS) { vm.attach("$it") }
        vm.attach("extra")
        assertEquals(ChatEvent.Error(ChatError.UPLOAD_LIMIT), vm.effects.first())
        assertEquals(ChatViewModel.MAX_ATTACHMENTS, vm.state.value.attachments.size)
    }

    @Test
    fun modelChoiceOnAnExistingConversationPatchesIt() {
        val vm = vm()
        vm.selectModel("qwen")
        assertEquals("model:c1:qwen", backend.calls.last())
    }

    @Test
    fun aSendThatFailsBeforeAnyRowExistsPutsTheMessageBackAndReportsIt() = runTest {
        backend.failSend = IOException("x")
        val vm = vm()
        vm.setDraft("selam")
        vm.send()
        assertEquals(ChatEvent.Error(ChatError.SEND), vm.effects.first())
        assertEquals("selam", vm.state.value.draft) // it is not lost: it is in the field again
        assertTrue(vm.state.value.canSend)
    }

    @Test
    fun deleteLeavesTheScreenAfterTheBackendCall() = runTest {
        val vm = vm()
        vm.delete()
        assertEquals("delete:c1", backend.calls.last())
        assertEquals(ChatEvent.Left, vm.effects.first())
    }

    // ---- review findings ----

    private fun dying(id: String?, saved: SavedStateHandle = SavedStateHandle()): Pair<ViewModelStore, ChatViewModel> {
        val store = ViewModelStore()
        val vm = ViewModelProvider.create(store, object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T =
                ChatViewModel(backend, id, saved) { PreparedFile(ByteArray(3), "f.jpg", "image/jpeg") } as T
        }).get(ChatViewModel::class.java)
        return store to vm
    }

    @Test
    fun aNewChatThatWasCreatedIsStillThatChatAfterTheScreenIsRestored() {
        val saved = SavedStateHandle()
        val (_, first) = dying(null, saved)
        first.setDraft("ilk soru")
        first.send()
        assertEquals("new-c", first.state.value.conversationId)
        // process death: the view model is gone, only what was saved survives
        val restored = SavedStateHandle(saved.keys().associateWith { saved.get<Any>(it) })
        val (_, second) = dying(null, restored)
        assertEquals("new-c", second.state.value.conversationId)
        second.setDraft("devam")
        second.send()
        assertEquals(1, backend.calls.count { it.startsWith("create") }) // no second conversation
        assertTrue(backend.calls.contains("send:new-c:devam:muse-fast:false:"))
    }

    @Test
    fun aMessageIsStillCreatedAndSentWhenTheScreenIsLeftRightAfterSend() {
        val (store, vm) = dying(null)
        backend.createGate = kotlinx.coroutines.CompletableDeferred()
        vm.setDraft("merhaba")
        vm.send()
        store.clear() // "Geri" before the create call has returned
        backend.createGate!!.complete(Unit)
        assertTrue(backend.calls.toString(), backend.calls.contains("send:new-c:merhaba:muse-fast:false:"))
    }

    @Test
    fun aCreateThatFailsAfterTheScreenWasLeftKeepsTheTextForTheNextNewChat() {
        val (store, vm) = dying(null)
        backend.createGate = kotlinx.coroutines.CompletableDeferred()
        backend.failCreate = true
        vm.setDraft("kaybolmasın")
        vm.send()
        store.clear()
        backend.createGate!!.complete(Unit)
        assertFalse(backend.calls.any { it.startsWith("send") })
        val next = vm(null)
        assertEquals("kaybolmasın", next.state.value.draft)
    }

    // ---- the draft lives in the store ----

    private fun stored(key: String, text: String, external: Boolean = false) {
        backend.drafts[key] = net.sisyphos.app.data.db.DraftEntity(key, text, external, 0)
    }

    @Test
    fun aStoredDraftAndItsExternalMarkComeBackWhenTheScreenOpens() {
        stored("c1", "yarım kalan", external = true)
        val vm = vm()
        assertEquals("yarım kalan", vm.state.value.draft)
        vm.send()
        assertEquals(listOf(true), backend.sentExternal) // the mark came with the text
    }

    @Test
    fun textTypedBeforeTheStoredDraftArrivedIsNotOverwritten() {
        stored("c1", "eski")
        backend.loadGate = kotlinx.coroutines.CompletableDeferred()
        val vm = vm()
        vm.setDraft("yeni")
        backend.loadGate!!.complete(Unit)
        assertEquals("eski\nyeni", vm.state.value.draft)
    }

    @Test
    fun typingIsWrittenAfterAPauseAndOnlyTheLastTextOfABurst() {
        val vm = vm()
        vm.setDraft("a")
        vm.setDraft("ab")
        vm.setDraft("abc")
        later(100)
        assertTrue(backend.savedDrafts.isEmpty())
        later(600)
        assertEquals(listOf("c1" to "abc"), backend.savedDrafts)
    }

    @Test
    fun theDraftIsFlushedWhenTheScreenPausesAndWhenTheViewModelGoesAway() {
        val (store, vm) = dying("c1")
        vm.setDraft("bir")
        vm.screenPaused()
        assertEquals("bir", backend.drafts["c1"]!!.text) // no waiting for the debounce
        vm.setDraft("bir iki")
        store.clear() // the write is in the session's scope: it survives the screen
        assertEquals("bir iki", backend.drafts["c1"]!!.text)
    }

    @Test
    fun aDraftThatIsEmptiedIsRemovedFromTheStore() {
        stored("c1", "x")
        val vm = vm()
        vm.setDraft("")
        vm.screenPaused()
        assertNull(backend.drafts["c1"])
    }

    @Test
    fun theSecondScreenOfTheSameConversationShowsWhatTheFirstOneTyped() {
        // E1: typing in chat A, then opening A again from a notification showed an empty field.
        val first = vm()
        first.setDraft("yazıyordum")
        first.screenPaused() // the new entry covers it
        val second = vm()
        assertEquals("yazıyordum", second.state.value.draft)
    }

    @Test
    fun theFirstScreenFollowsTheStoreWhenItIsBackAndItsFieldWasNotEditedSince() {
        val first = vm()
        first.screenResumed()
        first.setDraft("yazıyordum")
        first.screenPaused()
        val second = vm()
        second.screenResumed()
        second.send() // sent from the second screen: the store no longer holds it
        first.screenResumed() // back on the first: it must not offer the sent text again
        assertEquals("", first.state.value.draft)
    }

    @Test
    fun anEditedFieldIsNeverOverwrittenByTheStoreOnResume() {
        val vm = vm()
        vm.screenResumed()
        vm.setDraft("bir")
        vm.screenPaused()
        backend.drafts["c1"] = net.sisyphos.app.data.db.DraftEntity("c1", "başka", false, 0)
        vm.setDraft("bir iki") // typed after the last write
        vm.screenResumed()
        assertEquals("bir iki", vm.state.value.draft)
    }

    @Test
    fun aSentTextIsInTheStoreBeforeTheSendAndLeavesItWhenTheRowExists() {
        val vm = vm()
        vm.setDraft("gönder")
        vm.send()
        assertEquals("c1" to "gönder", backend.savedDrafts.first()) // flushed before anything else
        assertNull(backend.drafts["c1"]) // the send removed it with the row
        assertEquals("", vm.state.value.draft)
    }

    @Test
    fun aFailedSendKeepsTheTextInTheFieldAndTheStoreOfItsOwnConversation() {
        val vm = vm()
        backend.failSend = IOException("x")
        vm.setDraft("kalsın")
        vm.send()
        assertEquals("kalsın", vm.state.value.draft)
        assertEquals("kalsın", backend.drafts["c1"]!!.text)
        assertNull(backend.drafts[""])
    }

    @Test
    fun aSendThatFailsAfterTheScreenWasLeftKeepsTheTextOnceInItsOwnConversation() {
        val (store, vm) = dying("c1")
        backend.createGate = null
        backend.sendGate = kotlinx.coroutines.CompletableDeferred()
        backend.failSend = IOException("x")
        vm.setDraft("kaybolmasın")
        vm.send()
        store.clear()
        backend.sendGate!!.complete(Unit)
        assertEquals("kaybolmasın", backend.drafts["c1"]!!.text) // once, not twice
        assertNull(backend.drafts[""])
    }

    @Test
    fun aNewChatWhoseSendFailedAfterTheCreateKeepsTheTextInTheCreatedConversationNotInAnother() {
        val (store, vm) = dying(null)
        backend.sendGate = kotlinx.coroutines.CompletableDeferred()
        backend.failSend = IOException("x")
        vm.setDraft("yeni sohbetin metni")
        vm.send()
        store.clear()
        backend.sendGate!!.complete(Unit)
        assertEquals("yeni sohbetin metni", backend.drafts["new-c"]!!.text)
        assertNull(backend.drafts[""]) // not in the next new chat
        assertEquals("", vm(null).state.value.draft)
    }

    @Test
    fun aNewChatWhoseSendFailedOnScreenHasItsTextInOneDraftOnly() {
        val vm = vm(null)
        backend.failSend = IOException("x")
        vm.setDraft("tek yerde")
        vm.send()
        assertEquals("tek yerde", vm.state.value.draft)
        assertEquals("tek yerde", backend.drafts["new-c"]!!.text) // the conversation exists now: it is its draft
        assertEquals(emptyList<String>(), backend.newDrafts()) // and no longer one of a new chat
    }

    // ---- new chats: every screen has a draft of its own ----

    @Test
    fun aSecondNewChatNeitherShowsNorLosesTextWhileTheFirstOneIsStillBeingCreated() {
        val (store, first) = dying(null)
        backend.createGate = kotlinx.coroutines.CompletableDeferred()
        first.setDraft("ilk sohbetin metni")
        first.send()
        store.clear() // left while the create call waits
        val second = vm(null)
        assertEquals("", second.state.value.draft) // the first text is on its way, not a draft
        second.setDraft("ikinci sohbetin metni")
        second.screenPaused()
        backend.createGate!!.complete(Unit)
        assertTrue(backend.calls.contains("send:new-c:ilk sohbetin metni:muse-fast:false:"))
        assertEquals(listOf("ikinci sohbetin metni"), backend.drafts.values.map { it.text }) // nothing of the first is left
    }

    @Test
    fun aFirstNewChatThatFailsWhileASecondOneIsOpenLosesNeitherTextAndMixesNothing() {
        val (store, first) = dying(null)
        backend.createGate = kotlinx.coroutines.CompletableDeferred()
        first.setDraft("birinci sohbetin metni")
        first.send()
        store.clear()
        val (secondStore, second) = dying(null)
        second.setDraft("ikinci")
        second.screenPaused()
        backend.failCreate = true
        backend.createGate!!.complete(Unit) // the create times out
        second.setDraft("ikinci taslak")
        second.screenPaused()
        second.screenResumed()
        assertEquals("ikinci taslak", second.state.value.draft) // the field the owner types in is left alone
        assertEquals(listOf("ikinci taslak"), backend.newDrafts())
        assertEquals("birinci sohbetin metni", backend.drafts[""]!!.text)
        backend.failCreate = false
        second.send()
        assertTrue(backend.calls.toString(), backend.calls.contains("send:new-c:ikinci taslak:muse-fast:false:"))
        secondStore.clear()
        assertEquals("birinci sohbetin metni", vm(null).state.value.draft) // the next new chat offers it
        assertNull(backend.drafts[""])
    }

    @Test
    fun twoNewChatsOnTopOfEachOtherKeepTheirTextsApart() {
        val below = vm(null)
        below.setDraft("alttaki")
        below.screenPaused()
        val above = ChatViewModel(backend, null, leftovers = false) { PreparedFile(ByteArray(3), "f.jpg", "image/jpeg") } // a share
        assertEquals("", above.state.value.draft)
        above.setDraft("üstteki")
        above.screenPaused()
        below.screenResumed()
        assertEquals("alttaki", below.state.value.draft)
        assertEquals(setOf("alttaki", "üstteki"), backend.newDrafts().toSet())
    }

    @Test
    fun aNewChatThatIsLeftOffersItsTextToTheNextOneButNotToAShare() {
        val (store, first) = dying(null)
        first.setDraft("yarım")
        store.clear()
        assertEquals("yarım", backend.drafts[""]!!.text)
        val share = ChatViewModel(backend, null, leftovers = false) { PreparedFile(ByteArray(3), "f.jpg", "image/jpeg") }
        assertEquals("", share.state.value.draft)
        assertEquals("yarım", vm(null).state.value.draft)
        assertNull(backend.drafts[""])
    }

    @Test
    fun aRestoredNewChatFindsItsOwnTextAndAForgottenOneGoesToTheNextNewChat() {
        val saved = SavedStateHandle()
        val (_, first) = dying(null, saved)
        first.setDraft("süreç ölmeden önce")
        first.screenPaused()
        backend.drafts["new:kayıp"] = net.sisyphos.app.data.db.DraftEntity("new:kayıp", "ekranı olmayan", false, 1)
        val restored = SavedStateHandle(saved.keys().associateWith { saved.get<Any>(it) })
        val (_, again) = dying(null, restored)
        assertEquals("süreç ölmeden önce\n\nekranı olmayan", again.state.value.draft)
        assertEquals(1, backend.drafts.size)
    }

    @Test
    fun aScreenLeftBeforeItsDraftWasReadLosesNothing() {
        stored("", "bekleyen")
        stored("c1", "sohbetin taslağı")
        backend.loadGate = kotlinx.coroutines.CompletableDeferred()
        val (newStore, _) = dying(null)
        val (chatStore, chat) = dying("c1")
        chat.screenPaused()
        newStore.clear()
        chatStore.clear()
        backend.loadGate!!.complete(Unit)
        assertEquals("bekleyen", backend.drafts[""]!!.text)
        assertEquals("sohbetin taslağı", backend.drafts["c1"]!!.text)
        assertEquals(2, backend.drafts.size)
    }

    @Test
    fun whatWaitedIsNotPutIntoANewChatTheOwnerIsAlreadyTypingIn() {
        stored("", "bekleyen")
        backend.loadGate = kotlinx.coroutines.CompletableDeferred()
        val vm = vm(null)
        vm.setDraft("yeni soru")
        backend.loadGate!!.complete(Unit)
        assertEquals("yeni soru", vm.state.value.draft)
        assertEquals("bekleyen", backend.drafts[""]!!.text) // it waits for the next new chat
        later(600)
        assertEquals(listOf("yeni soru"), backend.newDrafts())
    }

    @Test
    fun theSameWordsTypedAgainRightAfterASendAreStored() {
        val (store, vm) = dying("c1")
        vm.setDraft("evet")
        vm.send()
        assertNull(backend.drafts["c1"])
        vm.setDraft("evet") // before the next periodic write
        store.clear()
        assertEquals("evet", backend.drafts["c1"]!!.text)
    }

    @Test
    fun whenAFailedTextCannotBeWrittenItIsStillWhereItWasTyped() {
        val (store, vm) = dying(null)
        backend.createGate = kotlinx.coroutines.CompletableDeferred()
        backend.failCreate = true
        vm.setDraft("tek kopya")
        vm.send()
        store.clear()
        backend.failDraftWrites = true // the disk is full when the text should move to the leftovers
        backend.createGate!!.complete(Unit)
        assertEquals(listOf("tek kopya"), backend.newDrafts())
        assertNull(backend.drafts[""])
    }

    @Test
    fun whatWasTypedAfterSendGoesAlongWhenTheSendFailsAfterTheScreenWasLeft() {
        val (store, vm) = dying(null)
        backend.createGate = kotlinx.coroutines.CompletableDeferred()
        backend.failCreate = true
        vm.setDraft("gönderilen")
        vm.send()
        vm.setDraft("sonra yazılan")
        store.clear()
        backend.createGate!!.complete(Unit)
        assertEquals("gönderilen\n\nsonra yazılan", backend.drafts[""]!!.text)
    }

    @Test
    fun theDraftOfAConversationDeletedElsewhereMovesOnceWithWhatWasTypedSince() {
        val vm = vm()
        vm.setDraft("yarım kalan")
        vm.screenPaused() // stored
        vm.screenResumed()
        vm.setDraft("yarım kalan cümle") // not stored yet
        // the data layer applies the deletion: the stored draft goes to the new chat
        backend.drafts.remove("c1")
        backend.drafts[""] = net.sisyphos.app.data.db.DraftEntity("", "eski taslak\n\nyarım kalan", false, 0)
        backend.gone.tryEmit(net.sisyphos.app.data.ConversationGone("c1", true))
        assertEquals("eski taslak\n\nyarım kalan cümle", backend.drafts[""]!!.text)
    }

    @Test
    fun retryIsOfferedOnTheNewestAnswerOnlyAndGoesOutOnce() {
        val vm = vm()
        backend.rows.value = listOf(
            backend.message("u1", "user", "done", "soru", runId = "r1"),
            backend.message("a1", "assistant", "error", "yarım", runId = "r1"),
            backend.message("u2", "user", "done", "soru 2", runId = "r2"),
            backend.message("a2", "assistant", "error", "yarım", runId = "r2"),
        )
        val items = vm.state.value.items.filterIsInstance<ChatItem.Assistant>()
        assertEquals(listOf(false, true), items.map { it.canRetry })
        vm.retry("a1") // an older answer: ignored
        assertFalse(backend.calls.any { it.startsWith("retry") })
        backend.retryGate = kotlinx.coroutines.CompletableDeferred()
        vm.retry("a2")
        vm.retry("a2") // a double tap
        backend.retryGate!!.complete(Unit)
        assertEquals(1, backend.calls.count { it.startsWith("retry") })
    }

    @Test
    fun noRetryWhileAnotherAnswerIsRunning() {
        val vm = vm()
        backend.rows.value = listOf(
            backend.message("u1", "user", "done", "soru", runId = "r1"),
            backend.message("a1", "assistant", "error", "yarım", runId = "r1"),
            backend.message("k2", "user", LocalStatus.SENDING, "yeni"),
        )
        assertFalse((vm.state.value.items.filterIsInstance<ChatItem.Assistant>().single()).canRetry)
        vm.retry("a1")
        assertFalse(backend.calls.any { it.startsWith("retry") })
    }

    @Test
    fun messagesQueuedBehindOneThatFailedOnTheNetworkReadAsWaitingForTheConnection() {
        val vm = vm()
        backend.rows.value = listOf(
            backend.message("k1", "user", LocalStatus.SEND_FAILED, "bir").copy(errorCode = "network"),
            backend.message("k2", "user", LocalStatus.SENDING, "iki"),
            backend.message("k3", "user", LocalStatus.SENDING, "üç"),
        )
        assertEquals(
            listOf(UserDelivery.FAILED, UserDelivery.WAITING, UserDelivery.WAITING),
            vm.state.value.items.map { (it as ChatItem.User).delivery },
        )
        // a refused message does not hold the later ones up: they are really being sent
        backend.rows.value = listOf(
            backend.message("k1", "user", LocalStatus.SEND_FAILED, "bir").copy(errorCode = "model_busy"),
            backend.message("k2", "user", LocalStatus.SENDING, "iki"),
        )
        assertEquals(UserDelivery.SENDING, (vm.state.value.items.last() as ChatItem.User).delivery)
    }

    @Test
    fun messagesWaitingForTheConnectionDoNotLockSend() {
        val vm = vm()
        backend.rows.value = listOf(
            backend.message("k1", "user", LocalStatus.SEND_FAILED, "bir").copy(errorCode = "network"),
            backend.message("k2", "user", LocalStatus.SENDING, "iki"),
        )
        vm.setDraft("üç")
        assertFalse(vm.state.value.running)
        assertTrue(vm.state.value.canSend)
        // a message that is really on its way still does
        backend.rows.value = listOf(backend.message("k3", "user", LocalStatus.SENDING, "yolda"))
        assertTrue(vm.state.value.running)
        assertFalse(vm.state.value.canSend)
    }

    @Test
    fun aRefusedMessageCanBeDeletedOrTakenBackIntoTheField() {
        val vm = vm()
        backend.rows.value = listOf(
            backend.message("k1", "user", LocalStatus.SEND_FAILED, "yanlış model").copy(
                errorCode = "model_not_found", errorMessage = "Bu model yok.", external = true,
            ),
            backend.message("k2", "user", LocalStatus.SEND_FAILED, "başka").copy(errorCode = "model_busy"),
        )
        vm.edit("k1")
        assertEquals("discard:k1", backend.calls.last())
        assertEquals("yanlış model", vm.state.value.draft)
        assertEquals(listOf("k2"), vm.state.value.items.map { it.key })
        vm.discard("k2")
        assertEquals("discard:k2", backend.calls.last())
        assertTrue(vm.state.value.items.isEmpty())
        backend.setExternalCheck(vm)
    }

    @Test
    fun takingBackAMessageThatWasSentMeanwhileDoesNotPutItInTheFieldToo() {
        val vm = vm()
        backend.rows.value = listOf(
            backend.message("k1", "user", LocalStatus.SEND_FAILED, "gitti").copy(errorCode = "model_busy"),
        )
        backend.discardResult = false // a resume delivered it between the tap and the delete
        vm.edit("k1")
        assertEquals("", vm.state.value.draft)
    }

    private fun FakeChatBackend.setExternalCheck(vm: ChatViewModel) {
        vm.send()
        assertEquals(listOf(true), sentExternal) // the taint of the original message came back with its text
    }

    @Test
    fun anUncachedChatOpenedOfflineIsFailedNotEmptyAndLoadsWhenTheConnectionComesBack() {
        backend.failRefresh = true
        val vm = vm()
        assertEquals(ChatLoad.FAILED, vm.state.value.load)
        backend.failRefresh = false
        backend.hasMore = true
        vm.onConnected()
        assertEquals(ChatLoad.LOADED, vm.state.value.load)
        assertTrue(vm.state.value.hasMore) // the older messages are reachable now
        assertEquals(2, backend.calls.count { it == "refresh:c1" })
        vm.onConnected() // loaded: nothing more to do
        assertEquals(2, backend.calls.count { it == "refresh:c1" })
    }

    @Test
    fun aNewChatIsLoadedNotLoading() {
        assertEquals(ChatLoad.LOADED, vm(null).state.value.load)
    }

    @Test
    fun theOpenMarkerFollowsResumeAndPause() {
        val vm = vm()
        vm.screenResumed()
        assertEquals("c1", backend.openId)
        backend.openId = "other" // another screen took the marker meanwhile
        vm.screenPaused()
        assertEquals("other", backend.openId) // only its own marker is cleared
        backend.openId = "c1"
        vm.screenPaused()
        assertNull(backend.openId)
        vm.screenResumed()
        assertEquals("c1", backend.openId)
        assertEquals(2, backend.calls.count { it == "refresh:c1" }) // read again after having been away
    }

    @Test
    fun sharedTextAndALargePasteMarkTheSendAsExternalUntilTheDraftIsEmptied() {
        val vm = vm()
        vm.setDraft("a".repeat(39))
        vm.setDraft("a".repeat(39 + 39)) // two edits of 39: typing
        vm.send()
        assertEquals(listOf(false), backend.sentExternal)
        backend.rows.value = emptyList()
        vm.setDraft("b".repeat(80)) // one edit of 80: a paste
        vm.setDraft("b") // cut down to one character: still marked
        vm.send()
        assertEquals(listOf(false, true), backend.sentExternal)
        vm.appendDraft("paylaşılan")
        vm.setDraft("")
        vm.setDraft("elle")
        backend.rows.value = emptyList()
        vm.send()
        assertEquals(listOf(false, true, false), backend.sentExternal)
        vm.appendDraft("paylaşılan")
        vm.send()
        assertEquals(true, backend.sentExternal.last())
    }

    @Test
    fun whatWasInsertedInOneEditCountsNotTheNetGrowth() {
        val vm = vm()
        vm.setDraft("x".repeat(100))
        vm.setDraft("y".repeat(45)) // a long selection replaced by 45 other characters: shorter, but pasted
        vm.send()
        assertEquals(listOf(true), backend.sentExternal)
        backend.rows.value = emptyList()
        vm.setDraft("")
        vm.setDraft("k".repeat(39)) // below the limit
        vm.setDraft("k".repeat(39) + "z") // one more typed character
        vm.send()
        assertEquals(false, backend.sentExternal.last())
        backend.rows.value = emptyList()
        vm.setDraft("")
        vm.setDraft("ab")
        vm.setDraft("ab" + "c".repeat(40)) // exactly 40 added at the end
        vm.send()
        assertEquals(true, backend.sentExternal.last())
    }

    @Test
    fun aClipboardPasteOfAnyLengthMarksTheMessageExternal() {
        val vm = vm()
        vm.setDraft("merhaba ")
        vm.setDraft("merhaba kısa", pasted = true)
        vm.send()
        assertEquals(listOf(true), backend.sentExternal)
    }

    @Test
    fun aMessageGivenBackAfterAFailureKeepsItsExternalMark() {
        val vm = vm()
        backend.failSend = IOException("x")
        vm.setDraft("c".repeat(100))
        vm.send()
        backend.failSend = null
        backend.rows.value = emptyList()
        vm.send()
        assertEquals(listOf(true, true), backend.sentExternal)
    }

    @Test
    fun aDeletionSignalMovesWhatIsTypedToTheNewChatsDraftAndLeaves() = runTest {
        val vm = vm()
        vm.setDraft("yazdığım")
        backend.drafts[""] = net.sisyphos.app.data.db.DraftEntity("", "gitmedi", true, 0) // moved by the data layer
        backend.gone.emit(net.sisyphos.app.data.ConversationGone("c1", movedText = true))
        assertEquals(ChatEvent.Deleted(kept = true), vm.effects.first())
        assertEquals("gitmedi\n\nyazdığım", backend.drafts[""]!!.text)
        assertEquals("", vm.state.value.draft)
    }

    @Test
    fun aDeletionSignalOfAnotherConversationIsNotMine() = runTest {
        val vm = vm()
        vm.setDraft("kalsın")
        backend.gone.emit(net.sisyphos.app.data.ConversationGone("c2", movedText = true))
        assertEquals("kalsın", vm.state.value.draft)
        assertTrue(backend.drafts.isEmpty())
    }

    @Test
    fun aConversationDeletedElsewhereWithNothingUnsentJustLeaves() = runTest {
        val vm = vm()
        backend.conversations.value = emptyMap()
        assertEquals(ChatEvent.Deleted(kept = false), vm.effects.first())
        assertTrue(backend.drafts.isEmpty())
    }

    @Test
    fun theOwnersDeleteLeavesOnceAndIsNotTakenForADeletionElsewhere() = runTest {
        val vm = vm()
        vm.delete()
        backend.conversations.value = emptyMap()
        assertEquals(ChatEvent.Left, vm.effects.first())
        assertTrue(backend.drafts.isEmpty())
    }

    @Test
    fun aModelPickedBeforeTheFirstMessageDoesNotHideALaterChangeMadeElsewhere() {
        val vm = vm(null)
        vm.selectModel("qwen")
        vm.setDraft("selam")
        vm.send()
        assertEquals("qwen", vm.state.value.model)
        // the conversation's model is changed from another device
        backend.conversations.value = backend.conversations.value +
            ("new-c" to ConversationEntity("new-c", "", "muse-big", "t", "t"))
        assertEquals("muse-big", vm.state.value.model)
    }

    @Test
    fun thePickedModelIsUsedAtOnceAndTheSavedOneTakesOver() {
        val vm = vm()
        backend.modelGate = kotlinx.coroutines.CompletableDeferred()
        vm.selectModel("qwen") // the patch is still on its way
        vm.setDraft("selam")
        vm.send()
        assertTrue(backend.calls.toString(), backend.calls.contains("send:c1:selam:qwen:false:"))
        backend.modelGate!!.complete(Unit)
        assertEquals("qwen", vm.state.value.model) // now it is the conversation's own
    }

    @Test
    fun aSecondModelChoiceSurvivesTheSaveOfTheFirst() = runTest {
        val vm = vm()
        val first = kotlinx.coroutines.CompletableDeferred<Unit>()
        backend.modelGate = first
        vm.selectModel("qwen")
        backend.modelGate = kotlinx.coroutines.CompletableDeferred()
        vm.selectModel("muse-fast")
        first.complete(Unit) // the first save ends while the second is still on its way
        assertEquals("muse-fast", vm.state.value.model)
    }

    // ---- tools (Task 10) ----

    private fun journalRow(id: String, answer: String, conversation: String = "c1") = JournalEntity(
        proposalId = id, runId = "r1", conversationId = conversation, assistantMessageId = answer,
        tool = "test.low", argsJson = "{}", risk = "low", reason = "neden", forcedAsk = false, decision = "ask",
        state = "received", receivedAt = 1, deadlineAt = 2, updatedAt = 1,
    )

    private fun withToolModel() {
        backend.models.value = listOf(
            ModelInfo("muse-fast", tools = true, state = ModelState.READY),
            ModelInfo("plain", state = ModelState.READY),
        )
    }

    @Test
    fun theToolsToggleIsHiddenWithoutAToolModel() {
        backend.toolsOn.value = true
        backend.models.value = listOf(ModelInfo("muse-fast", state = ModelState.READY))
        assertFalse(vm().state.value.toolsAvailable)
    }

    @Test
    fun theToolsToggleIsHiddenWhenNoToolIsEnabled() {
        withToolModel()
        backend.toolsOn.value = false
        assertFalse(vm().state.value.toolsAvailable)
        backend.toolsOn.value = true
        assertTrue(vm().state.value.toolsAvailable)
    }

    @Test
    fun toolsAreOffOnANewScreen() {
        withToolModel()
        backend.toolsOn.value = true
        val first = vm()
        first.toggleTools()
        assertTrue(first.state.value.tools)
        assertFalse(vm().state.value.tools)
    }

    @Test
    fun sendingWithToolsOnPassesTools() {
        withToolModel()
        backend.toolsOn.value = true
        val vm = vm()
        vm.setDraft("a")
        vm.send()
        vm.toggleTools()
        backend.rows.value = emptyList()
        vm.setDraft("b")
        vm.send()
        assertEquals(listOf(false, true), backend.sentTools)
    }

    @Test
    fun toolsStayOffWhenTheModelOrTheSettingsTakeThemAway() {
        withToolModel()
        backend.toolsOn.value = true
        val vm = vm()
        vm.toggleTools()
        backend.toolsOn.value = false // the owner switched the last tool off meanwhile
        vm.setDraft("a")
        vm.send()
        assertEquals(listOf(false), backend.sentTools)
    }

    @Test
    fun anOpenProposalAppearsUnderItsAnswer() {
        backend.rows.value = listOf(
            backend.message("a1", "assistant", "pending", runId = "r1"),
            backend.message("a2", "assistant", "done", text = "x"),
        )
        backend.cards.value = listOf(journalRow("p1", "a1"), journalRow("other", "a1", conversation = "c2"))
        val items = vm().state.value.items.filterIsInstance<ChatItem.Assistant>()
        assertEquals(listOf("p1"), items.first { it.message.id == "a1" }.proposals.map { it.proposalId })
        assertTrue(items.first { it.message.id == "a2" }.proposals.isEmpty())
        backend.cards.value = emptyList() // the journal row left `received`: the card is gone
        assertTrue(vm().state.value.items.filterIsInstance<ChatItem.Assistant>().all { it.proposals.isEmpty() })
    }

    @Test
    fun aProposalOfAnUnknownAnswerGoesUnderTheLastAnswer() {
        backend.rows.value = listOf(
            backend.message("a1", "assistant", "done", text = "x"),
            backend.message("a2", "assistant", "pending", runId = "r1"),
        )
        backend.cards.value = listOf(journalRow("p1", "missing"))
        val items = vm().state.value.items.filterIsInstance<ChatItem.Assistant>()
        assertTrue(items.first { it.message.id == "a1" }.proposals.isEmpty())
        assertEquals(listOf("p1"), items.first { it.message.id == "a2" }.proposals.map { it.proposalId })
    }

    @Test
    fun approveAndDenyReachTheBackend() {
        val vm = vm()
        vm.approve("p1")
        vm.deny("p2")
        val calls = backend.calls.filter { it.startsWith("approve") || it.startsWith("deny") }
        assertEquals(listOf("approve:p1", "deny:p2"), calls)
    }
}
