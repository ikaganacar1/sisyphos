package net.sisyphos.app.ui.chat

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import net.sisyphos.app.data.ChatRepository
import net.sisyphos.app.data.ConversationsRepository
import net.sisyphos.app.data.ModelInfo
import net.sisyphos.app.data.ModelsRepository
import net.sisyphos.app.data.ModelsState
import net.sisyphos.app.data.db.ConversationEntity
import net.sisyphos.app.data.db.JournalEntity
import net.sisyphos.app.data.db.MessageEntity
import net.sisyphos.app.data.db.RunEntity
import net.sisyphos.app.data.db.SisyphosDb
import net.sisyphos.app.net.api.UploadDto
import net.sisyphos.app.tools.ProposalCoordinator
import net.sisyphos.app.tools.ToolRegistry
import net.sisyphos.app.tools.ToolSettings
import kotlinx.coroutines.flow.distinctUntilChanged
import net.sisyphos.app.data.DeletedConversations
import net.sisyphos.app.data.DraftStore
import net.sisyphos.app.data.db.DraftEntity

/** [ChatBackend] over the real repositories and Room. */
class RepositoryChatBackend(
    private val chat: ChatRepository,
    private val conversations: ConversationsRepository,
    private val modelsRepository: ModelsRepository,
    private val modelsState: ModelsState,
    private val db: SisyphosDb,
    override val toolRegistry: ToolRegistry,
    private val toolSettings: ToolSettings,
    private val coordinator: ProposalCoordinator,
    override val scope: CoroutineScope,
    private val drafts: DraftStore,
    private val deleted: DeletedConversations,
) : ChatBackend {
    override fun messages(conversationId: String): Flow<List<MessageEntity>> = chat.observe(conversationId)

    override fun conversation(conversationId: String): Flow<ConversationEntity?> =
        conversations.observe().map { list -> list.firstOrNull { it.id == conversationId } }

    override fun run(assistantMessageId: String): Flow<RunEntity?> = db.runs().observeForMessage(assistantMessageId)

    override val models: StateFlow<List<ModelInfo>> get() = modelsState.models

    // A cold flow: it lives and dies with whoever collects it (the ViewModel), nothing is shared in an app scope.
    override val defaultTextModel: Flow<String?> = modelsState.defaults.map { it.first }.distinctUntilChanged()

    override suspend fun refresh(conversationId: String) = chat.refresh(conversationId)
    override suspend fun loadOlder(conversationId: String) = chat.loadOlder(conversationId)
    override suspend fun refreshModels() = modelsRepository.refresh()
    override suspend fun create(model: String?): String = conversations.create(model = model).id
    override suspend fun send(
        conversationId: String,
        text: String,
        model: String?,
        web: Boolean,
        attachments: List<String>,
        tools: Boolean,
        external: Boolean,
        draftKey: String?,
        draftText: String,
    ) = chat.send(conversationId, text, model, web, attachments, tools, external, draftKey, draftText)

    override suspend fun resend(pendingId: String) = chat.resend(pendingId)
    override suspend fun retry(assistantMessageId: String) = chat.retry(assistantMessageId)
    override suspend fun cancel(runId: String) = chat.cancel(runId)
    override suspend fun upload(bytes: ByteArray, filename: String, mime: String): UploadDto =
        chat.upload(bytes, filename, mime)

    override suspend fun changeModel(conversationId: String, model: String) =
        conversations.changeModel(conversationId, model)

    override suspend fun rename(conversationId: String, title: String) = conversations.rename(conversationId, title)
    override suspend fun delete(conversationId: String) = conversations.delete(conversationId)
    override fun proposals(conversationId: String): Flow<List<JournalEntity>> =
        db.journal().openCards().map { rows -> rows.filter { it.conversationId == conversationId } }

    override fun toolsEnabled(): Flow<Boolean> =
        toolSettings.all.map { all -> all.values.any { it.enabled } }.distinctUntilChanged()

    override fun approveProposal(proposalId: String) = coordinator.approve(proposalId)
    override fun denyProposal(proposalId: String) = coordinator.deny(proposalId)

    override suspend fun discard(pendingId: String): Boolean = chat.discard(pendingId)
    override fun markOpen(conversationId: String) = chat.markOpen(conversationId)
    override fun clearOpen(conversationId: String) = chat.clearOpen(conversationId)
    override suspend fun loadDraft(key: String) = drafts.load(key)

    override suspend fun saveDraft(key: String, text: String, external: Boolean, expected: String) =
        drafts.save(key, text, external, expected)

    override suspend fun appendDraft(key: String, text: String, external: Boolean) = drafts.append(key, text, external)

    override suspend fun deleteDraftIf(key: String, text: String) = drafts.deleteIfText(key, text)

    override suspend fun holdDraft(from: String, holdKey: String, text: String, external: Boolean) =
        drafts.hold(from, holdKey, text, external)

    override suspend fun giveBackDraft(key: String, text: String, external: Boolean, holdKey: String?) =
        drafts.giveBack(key, text, external, holdKey)

    override suspend fun takeOverDraft(moved: String, text: String, external: Boolean) =
        drafts.takeOver(moved, text, external)

    override val deletions = deleted.gone
}
