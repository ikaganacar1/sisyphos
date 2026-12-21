package net.sisyphos.app.ui.chat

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
import net.sisyphos.app.data.db.MessageEntity
import net.sisyphos.app.data.db.RunEntity
import net.sisyphos.app.data.db.SisyphosDb
import net.sisyphos.app.net.api.UploadDto
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn

/** [ChatBackend] over the real repositories and Room. */
class RepositoryChatBackend(
    private val chat: ChatRepository,
    private val conversations: ConversationsRepository,
    private val modelsRepository: ModelsRepository,
    private val modelsState: ModelsState,
    private val db: SisyphosDb,
    scope: CoroutineScope,
) : ChatBackend {
    override fun messages(conversationId: String): Flow<List<MessageEntity>> = chat.observe(conversationId)

    override fun conversation(conversationId: String): Flow<ConversationEntity?> =
        conversations.observe().map { list -> list.firstOrNull { it.id == conversationId } }

    override fun run(assistantMessageId: String): Flow<RunEntity?> = db.runs().observeForMessage(assistantMessageId)

    override val models: StateFlow<List<ModelInfo>> get() = modelsState.models

    override val defaultTextModel: StateFlow<String?> =
        modelsState.defaults.map { it.first }.stateIn(scope, SharingStarted.Eagerly, null)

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
    ) = chat.send(conversationId, text, model, web, attachments)

    override suspend fun resend(pendingId: String) = chat.resend(pendingId)
    override suspend fun retry(assistantMessageId: String) = chat.retry(assistantMessageId)
    override suspend fun cancel(runId: String) = chat.cancel(runId)
    override suspend fun upload(bytes: ByteArray, filename: String, mime: String): UploadDto =
        chat.upload(bytes, filename, mime)

    override suspend fun changeModel(conversationId: String, model: String) =
        conversations.changeModel(conversationId, model)

    override suspend fun rename(conversationId: String, title: String) = conversations.rename(conversationId, title)
    override suspend fun delete(conversationId: String) = conversations.delete(conversationId)
    override fun setOpen(conversationId: String?) {
        chat.openConversationId = conversationId
    }
}
