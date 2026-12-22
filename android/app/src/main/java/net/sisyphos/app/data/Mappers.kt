package net.sisyphos.app.data

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import net.sisyphos.app.data.db.ConversationEntity
import net.sisyphos.app.data.db.MessageEntity
import net.sisyphos.app.net.api.ApiJson
import net.sisyphos.app.net.api.ConversationDto
import net.sisyphos.app.net.api.HealthDto
import net.sisyphos.app.net.api.MessageDto
import net.sisyphos.app.net.api.MessageStatus
import net.sisyphos.app.net.api.SourceDto

private val sourcesSerializer = ListSerializer(SourceDto.serializer())
private val idsSerializer = ListSerializer(String.serializer())

fun encodeSources(sources: List<SourceDto>): String = ApiJson.encodeToString(sourcesSerializer, sources)

fun decodeSources(json: String): List<SourceDto> =
    runCatching { ApiJson.decodeFromString(sourcesSerializer, json) }.getOrDefault(emptyList())

fun encodeHealth(health: HealthDto): String = ApiJson.encodeToString(HealthDto.serializer(), health)

fun decodeHealth(json: String?): HealthDto? =
    json?.let { runCatching { ApiJson.decodeFromString(HealthDto.serializer(), it) }.getOrNull() }

fun encodeIds(ids: List<String>): String = ApiJson.encodeToString(idsSerializer, ids)

fun decodeIds(json: String): List<String> =
    runCatching { ApiJson.decodeFromString(idsSerializer, json) }.getOrDefault(emptyList())

fun ConversationDto.toEntity(deleted: Boolean = false) =
    ConversationEntity(id, title, model, createdAt, updatedAt, deleted)

/**
 * Maps a server message into a row. `existing` is what Room holds for the id; a REST snapshot can be older than
 * what the event stream already wrote, so it never moves an answer backwards:
 *  - a locally finished answer (done, error, cancelled) is not turned back into `pending`; the row is kept;
 *  - while both sides are pending, the longer text wins and non-empty local sources are not replaced by an
 *    empty list; the same goes for the doctor's report, which only grows while the answer is written.
 * The client-only fields survive.
 */
fun MessageDto.toEntity(conversationId: String, existing: MessageEntity?): MessageEntity {
    val stillPending = statusValue == MessageStatus.PENDING
    if (stillPending && existing != null && existing.status in TERMINAL_STATUSES) return existing
    val bothPending = stillPending && existing?.status == MessageStatus.PENDING.wire
    val localText = existing?.takeIf { bothPending && DeltaMerge.length(it.text) > DeltaMerge.length(text) }?.text
    val keepSources = bothPending && sources.isEmpty() && existing != null &&
        decodeSources(existing.sourcesJson).isNotEmpty()
    val localHealth = existing?.healthJson
    val keepHealth = health == null || bothPending && (decodeHealth(localHealth)?.checks?.size ?: -1) > health.checks.size
    return MessageEntity(
        id = id,
        conversationId = conversationId,
        role = role,
        text = localText ?: text,
        status = status,
        model = model,
        sourcesJson = if (keepSources) existing!!.sourcesJson else encodeSources(sources),
        attachmentsJson = encodeIds(attachments),
        errorCode = error?.code,
        errorMessage = error?.message,
        runId = runId,
        createdAt = createdAt,
        clientMsgId = null,
        web = existing?.web ?: false,
        tools = existing?.tools ?: false,
        external = existing?.external ?: false,
        tainted = tainted || existing?.tainted == true,
        server = existing?.server ?: false,
        healthJson = if (keepHealth) localHealth else encodeHealth(health!!),
        finishReason = existing?.finishReason,
    )
}

private val TERMINAL_STATUSES = setOf(MessageStatus.DONE.wire, MessageStatus.ERROR.wire, MessageStatus.CANCELLED.wire)
