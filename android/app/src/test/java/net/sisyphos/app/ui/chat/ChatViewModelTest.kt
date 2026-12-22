package net.sisyphos.app.ui.chat

import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first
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
    ): String {
        sentTools += tools
        calls += "send:$conversationId:$text:$model:$web:${attachments.joinToString(",")}"
        failSend?.let { throw it }
        return "k"
    }

    override suspend fun resend(pendingId: String) {
        calls += "resend:$pendingId"
    }

    override suspend fun retry(assistantMessageId: String): String? {
        calls += "retry:$assistantMessageId"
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
    }

    override suspend fun rename(conversationId: String, title: String) {
        calls += "rename:$conversationId:$title"
    }

    override suspend fun delete(conversationId: String) {
        calls += "delete:$conversationId"
    }

    override fun setOpen(conversationId: String?) {
        openId = conversationId
    }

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

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        backend = FakeChatBackend()
        backend.conversations.value = mapOf("c1" to ConversationEntity("c1", "Başlık", "muse-fast", "t", "t"))
    }

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun vm(id: String? = "c1") = ChatViewModel(backend, id) { uri -> PreparedFile(ByteArray(3), "f-$uri.jpg",
        "image/jpeg") }

    @Test
    fun openingMarksTheConversationOpenAndLoadsIt() {
        val vm = vm()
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
        vm.selectModel("qwen")
        vm.setDraft("selam")
        vm.send()
        assertEquals(listOf("create:qwen"), backend.calls.filter { it.startsWith("create") })
        assertTrue(backend.calls.contains("send:new-c:selam:qwen:false:"))
        assertEquals("new-c", vm.state.value.conversationId)
        assertEquals("new-c", backend.openId)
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
    fun failedSendIsReportedWithoutLosingTheMessage() = runTest {
        backend.failSend = IOException("x")
        val vm = vm()
        vm.setDraft("selam")
        vm.send()
        assertEquals(ChatEvent.Error(ChatError.SEND), vm.effects.first())
    }

    @Test
    fun deleteLeavesTheScreenAfterTheBackendCall() = runTest {
        val vm = vm()
        vm.delete()
        assertEquals("delete:c1", backend.calls.last())
        assertEquals(ChatEvent.Left, vm.effects.first())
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
