package net.sisyphos.app.net.api

import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/**
 * The `/api/v1` REST client (A3). Each endpoint is one suspend function that returns a DTO or throws
 * [ApiException]; transport failures surface as [IOException]. Cancelling the coroutine cancels the call.
 * `base` is evaluated per request so the endpoint selector can switch between public and LAN addresses; it may
 * suspend (the app waits there for the stored endpoints to be loaded). Response bodies are read on
 * [Dispatchers.IO], whatever dispatcher the caller resumes on (often Main, via a view model).
 */
class SisyphosApi(
    private val client: Call.Factory,
    /** For answers the server may take a while with (the voice); the usual client gives up after 10 seconds. */
    private val patient: Call.Factory = client,
    private val base: suspend () -> HttpUrl,
) : ToolResultApi {

    suspend fun hello(): Hello = get(listOf("hello"), Hello.serializer())

    suspend fun conversations(cursor: String? = null): ConversationPage =
        get(listOf("conversations"), ConversationPage.serializer(), "cursor" to cursor)

    suspend fun createConversation(title: String? = null, model: String? = null): ConversationDto =
        send(
            "POST", listOf("conversations"), json(CreateConversationRequest(title, model)),
            ConversationDto.serializer(),
        )

    suspend fun conversation(id: String, before: String? = null): ConversationDetail =
        get(listOf("conversations", id), ConversationDetail.serializer(), "before" to before)

    suspend fun patchConversation(id: String, title: String? = null, model: String? = null): ConversationDto =
        send(
            "PATCH", listOf("conversations", id), json(PatchConversationRequest(title, model)),
            ConversationDto.serializer(),
        )

    suspend fun deleteConversation(id: String) {
        execute(request("DELETE", listOf("conversations", id), null)).closeOnIo()
    }

    suspend fun postMessage(conversationId: String, request: PostMessageRequest): PostMessageResponse =
        send(
            "POST", listOf("conversations", conversationId, "messages"), json(request),
            PostMessageResponse.serializer(),
        )

    override suspend fun run(id: String): RunDto = get(listOf("runs", id), RunDto.serializer())

    override suspend fun postToolResult(runId: String, request: ToolResultRequest): ToolResultResponse =
        send("POST", listOf("runs", runId, "tool-results"), json(request), ToolResultResponse.serializer())

    suspend fun cancelRun(id: String) {
        execute(request("POST", listOf("runs", id, "cancel"), EMPTY_JSON)).closeOnIo()
    }

    /** Multipart upload; the server reads the part named `file`. */
    suspend fun upload(bytes: ByteArray, filename: String, mime: String): UploadDto {
        val part = bytes.toRequestBody(mime.toMediaTypeOrNull())
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("file", filename, part).build()
        return send("POST", listOf("uploads"), body, UploadDto.serializer())
    }

    suspend fun models(): ModelsResponse = get(listOf("models"), ModelsResponse.serializer())

    /** `action` is `load` or `unload`; the result arrives later as `model.state` events. */
    suspend fun modelAction(name: String, action: String) {
        execute(request("POST", listOf("models", name, action), EMPTY_JSON)).closeOnIo()
    }

    suspend fun monitorSnapshot(): MonitorSnapshot = get(listOf("monitor", "snapshot"), MonitorSnapshot.serializer())

    /** Measured while we wait, about two seconds. */
    suspend fun serverHealth(): HealthDto = get(listOf("server", "health"), HealthDto.serializer())

    /** The owner said yes to the repair of this finding. Answers when it is done and the doctor has looked again. */
    suspend fun repair(finding: String): RepairResponse =
        decode(execute(request("POST", listOf("server", "repairs"), json(RepairRequest(finding))), patient), RepairResponse.serializer())

    /** What was said in 16 kHz mono 16-bit PCM; empty when nobody spoke. */
    suspend fun transcribe(pcm: ByteArray): String {
        val body = pcm.toRequestBody("application/octet-stream".toMediaTypeOrNull())
        return decode(execute(request("POST", listOf("speech", "transcriptions"), body), patient), Transcription.serializer()).text
    }

    /** Piece [piece] of an answer as sound; an answer that is still being written can be read already. */
    suspend fun speech(messageId: String, piece: Int, voice: String): Speech {
        val path = listOf("messages", messageId, "speech", piece.toString())
        val response = execute(request("GET", path, null, listOf("voice" to voice)), patient)
        return withContext(Dispatchers.IO) {
            response.use {
                when (it.code) {
                    202 -> Speech.Later
                    204 -> Speech.End
                    else -> Speech.Sound(it.body?.bytes() ?: ByteArray(0))
                }
            }
        }
    }

    // ---- plumbing ----

    private suspend fun <T> get(
        path: List<String>,
        serializer: KSerializer<T>,
        vararg query: Pair<String, String?>,
    ): T =
        decode(execute(request("GET", path, null, query.toList())), serializer)

    private suspend fun <T> send(method: String, path: List<String>, body: RequestBody, serializer: KSerializer<T>): T =
        decode(execute(request(method, path, body)), serializer)

    private suspend fun request(
        method: String,
        path: List<String>,
        body: RequestBody?,
        query: List<Pair<String, String?>> = emptyList(),
    ): Request {
        val url = base().newBuilder().apply {
            // Segment by segment so ids and model names (which may hold dots, colons, spaces) are escaped.
            addPathSegment("api")
            addPathSegment("v1")
            for (segment in path) addPathSegment(segment)
            for ((key, value) in query) if (value != null) addQueryParameter(key, value)
        }.build()
        return Request.Builder().url(url).method(method, body).header("Accept", "application/json").build()
    }

    private fun <T : Any> json(value: T): RequestBody = when (value) {
        is CreateConversationRequest -> ApiJson.encodeToString(CreateConversationRequest.serializer(), value)
        is PatchConversationRequest -> ApiJson.encodeToString(PatchConversationRequest.serializer(), value)
        is PostMessageRequest -> ApiJson.encodeToString(PostMessageRequest.serializer(), value)
        is RepairRequest -> ApiJson.encodeToString(RepairRequest.serializer(), value)
        is ToolResultRequest -> ApiJson.encodeToString(ToolResultRequest.serializer(), value)
        else -> error("unsupported request type ${value::class}")
    }.toRequestBody(JSON_TYPE)

    private suspend fun <T> decode(response: Response, serializer: KSerializer<T>): T = withContext(Dispatchers.IO) {
        response.use {
            val text = it.body?.string().orEmpty()
            try {
                ApiJson.decodeFromString(serializer, text)
            } catch (e: kotlinx.serialization.SerializationException) {
                throw ApiException(it.code, "bad_response", "Sunucu yanıtı anlaşılamadı.").also { ex -> ex.initCause(e) }
            }
        }
    }

    private suspend fun Response.closeOnIo() = withContext(Dispatchers.IO) { close() }

    /** Runs the call; a non-2xx answer becomes an [ApiException]. The caller closes the returned response. */
    private suspend fun execute(request: Request, by: Call.Factory = client): Response {
        val response = by.newCall(request).await()
        if (response.isSuccessful) return response
        withContext(Dispatchers.IO) {
            response.use { throw ApiException.fromBody(it.code, runCatching { it.body?.string() }.getOrNull()) }
        }
    }

    private companion object {
        val JSON_TYPE = "application/json".toMediaType()
        val EMPTY_JSON: RequestBody = "{}".toRequestBody(JSON_TYPE)

        fun String.toMediaTypeOrNull() = runCatching { toMediaType() }.getOrNull()
    }
}

/** Bridges an OkHttp call to a coroutine; cancelling the coroutine cancels the call. */
internal suspend fun Call.await(): Response = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (continuation.isActive) continuation.resumeWithException(e)
        }

        override fun onResponse(call: Call, response: Response) {
            if (continuation.isActive) {
                continuation.resume(response)
            } else {
                response.close()
            }
        }
    })
}
