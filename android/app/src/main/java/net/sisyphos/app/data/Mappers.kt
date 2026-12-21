package net.sisyphos.app.data

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import net.sisyphos.app.data.db.ConversationEntity
import net.sisyphos.app.data.db.MessageEntity
import net.sisyphos.app.net.api.ApiJson
import net.sisyphos.app.net.api.ConversationDto
import net.sisyphos.app.net.api.MessageDto
import net.sisyphos.app.net.api.MessageStatus
import net.sisyphos.app.net.api.SourceDto

private val sourcesSerializer = ListSerializer(SourceDto.serializer())
private val idsSerializer = ListSerializer(String.serializer())

fun encodeSources(sources: List<SourceDto>): String = ApiJson.encodeToString(sourcesSerializer, sources)

fun decodeSources(json: String): List<SourceDto> =
    runCatching { ApiJson.decodeFromString(sourcesSerializer, json) }.getOrDefault(emptyList())

fun encodeIds(ids: List<String>): String = ApiJson.encodeToString(idsSerializer, ids)

fun decodeIds(json: String): List<String> =
    runCatching { ApiJson.decodeFromString(idsSerializer, json) }.getOrDefault(emptyList())

fun ConversationDto.toEntity(deleted: Boolean = false) =
    ConversationEntity(id, title, model, createdAt, updatedAt, deleted)

/**
 * Maps a server message into a row. `existing` is what Room holds for the id: a streaming answer that is
 * already longer than the REST snapshot keeps its text (the next delta or the terminal read settles it),
 * and the client-only fields survive.
 */
fun MessageDto.toEntity(conversationId: String, existing: MessageEntity?): MessageEntity {
    val localText = existing?.takeIf {
        statusValue == MessageStatus.PENDING && it.status == MessageStatus.PENDING.wire &&
            DeltaMerge.length(it.text) > DeltaMerge.length(text)
    }?.text
    return MessageEntity(
        id = id,
        conversationId = conversationId,
        role = role,
        text = localText ?: text,
        status = status,
        model = model,
        sourcesJson = encodeSources(sources),
        attachmentsJson = encodeIds(attachments),
        errorCode = error?.code,
        errorMessage = error?.message,
        runId = runId,
        createdAt = createdAt,
        clientMsgId = null,
        web = existing?.web ?: false,
        finishReason = existing?.finishReason,
    )
}
