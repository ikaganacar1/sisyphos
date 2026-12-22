package net.sisyphos.app.net.api

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import net.sisyphos.app.net.events.ToolProposalData

/** The one lenient JSON configuration of the app (A4): the contract grows backward-compatibly. */
val ApiJson: Json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    coerceInputValues = true
    encodeDefaults = true
}

// ---- Enum-like values: DTO fields stay Strings; these map them, unknown values to UNKNOWN (A4). ----

enum class RunStage(val wire: String) {
    QUEUED("queued"), LOADING_MODEL("loading_model"), SEARCHING("searching"), READING("reading"),
    GENERATING("generating"), WAITING_TOOL("waiting_tool"), DONE("done"), ERROR("error"), CANCELLED("cancelled"), UNKNOWN("");

    val isTerminal: Boolean get() = this == DONE || this == ERROR || this == CANCELLED

    companion object {
        fun parse(raw: String?): RunStage = entries.firstOrNull { it != UNKNOWN && it.wire == raw } ?: UNKNOWN
    }
}

enum class RunState(val wire: String) {
    QUEUED("queued"), RUNNING("running"), DONE("done"), ERROR("error"), CANCELLED("cancelled"), UNKNOWN("");

    val isTerminal: Boolean get() = this == DONE || this == ERROR || this == CANCELLED

    companion object {
        fun parse(raw: String?): RunState = entries.firstOrNull { it != UNKNOWN && it.wire == raw } ?: UNKNOWN
    }
}

enum class MessageStatus(val wire: String) {
    PENDING("pending"), DONE("done"), ERROR("error"), CANCELLED("cancelled"), UNKNOWN("");

    companion object {
        fun parse(raw: String?): MessageStatus = entries.firstOrNull { it != UNKNOWN && it.wire == raw } ?: UNKNOWN
    }
}

enum class ModelState(val wire: String) {
    QUEUED("queued"), LOADING("loading"), READY("ready"), UNLOADING("unloading"), UNLOADED("unloaded"),
    FAILED("failed"), UNKNOWN("unknown");

    companion object {
        fun parse(raw: String?): ModelState = entries.firstOrNull { it.wire == raw } ?: UNKNOWN
    }
}

enum class ReadStatus(val wire: String) {
    FULL("full"), SNIPPET("snippet"), UNKNOWN("");

    companion object {
        fun parse(raw: String?): ReadStatus = entries.firstOrNull { it != UNKNOWN && it.wire == raw } ?: UNKNOWN
    }
}

enum class AlertLevel(val wire: String) {
    WARNING("warning"), CRITICAL("critical"), UNKNOWN("");

    companion object {
        fun parse(raw: String?): AlertLevel = entries.firstOrNull { it != UNKNOWN && it.wire == raw } ?: UNKNOWN
    }
}

// ---- Responses (spec §5.1) ----

@Serializable
data class Hello(
    val server: String = "",
    val version: String = "",
    val protocol: Int = 0,
    val device: String = "",
    @SerialName("server_time") val serverTime: String = "",
    @SerialName("latest_seq") val latestSeq: Long = 0,
    /** The server can write down what is said and read answers aloud. */
    val speech: Boolean = false,
)

@Serializable
data class Transcription(val text: String = "")

/** One piece of an answer that is read aloud. */
sealed interface Speech {
    class Sound(val bytes: ByteArray) : Speech

    /** That sentence is not written yet: ask for the same piece again. */
    data object Later : Speech
    data object End : Speech
}

@Serializable
data class ConversationDto(
    val id: String,
    val title: String = "",
    val model: String? = null,
    @SerialName("created_at") val createdAt: String = "",
    @SerialName("updated_at") val updatedAt: String = "",
)

@Serializable
data class ConversationPage(
    val items: List<ConversationDto> = emptyList(),
    @SerialName("next_cursor") val nextCursor: String? = null,
)

@Serializable
data class ErrorInfo(val code: String = "", val message: String = "")

@Serializable
data class SourceDto(
    val n: Int = 0,
    val title: String = "",
    val url: String = "",
    val domain: String = "",
    val published: String? = null,
    @SerialName("read_status") val readStatus: String = "",
) {
    val readStatusValue: ReadStatus get() = ReadStatus.parse(readStatus)
}

/** One thing the server doctor found. Written by its fixed rules, never by a model. */
@Serializable
data class FindingDto(
    val id: String = "",
    val severity: String = "",
    val title: String = "",
    val evidence: String = "",
    val advice: String = "",
    /** What the server can do about it once the owner says yes; null when there is nothing to do from here. */
    val repair: RepairDto? = null,
) {
    val level: FindingLevel get() = FindingLevel.parse(severity)
}

@Serializable
data class RepairDto(val title: String = "", val effect: String = "")

@Serializable
data class RepairRequest(val finding: String)

@Serializable
data class RepairResponse(val result: String = "", val health: HealthDto = HealthDto())

enum class FindingLevel(val wire: String) {
    CRITICAL("critical"), WARNING("warning"), INFO("info");

    companion object {
        fun parse(raw: String?): FindingLevel = entries.firstOrNull { it.wire == raw } ?: INFO
    }
}

/** A place the doctor could not look at. Never to be mistaken for "no problem there". */
@Serializable
data class UnseenDto(val name: String = "", val reason: String = "")

/** The doctor's report: with an answer (then [checks] names what the model looked at besides), or on its own. */
@Serializable
data class HealthDto(
    /** Local time of the server, `YYYY-MM-DD HH:MM:SS`; null when there was no report. */
    val at: String? = null,
    val findings: List<FindingDto> = emptyList(),
    val unknown: List<UnseenDto> = emptyList(),
    val checks: List<String> = emptyList(),
    /** Why there is no report (Turkish), or null. */
    val error: String? = null,
)

@Serializable
data class MessageDto(
    val id: String,
    val role: String = "",
    val text: String = "",
    @SerialName("text_length") val textLength: Int = 0,
    val model: String? = null,
    val status: String = "",
    val sources: List<SourceDto> = emptyList(),
    /** Upload ids; the server stores and returns the ids of the uploads of the turn. */
    val attachments: List<String> = emptyList(),
    @SerialName("created_at") val createdAt: String = "",
    @SerialName("run_id") val runId: String? = null,
    val error: ErrorInfo? = null,
    /** The gateway's taint of this message (absent on an older gateway: false). */
    val tainted: Boolean = false,
    /** Only on an answer to a question about the server. */
    val health: HealthDto? = null,
) {
    val statusValue: MessageStatus get() = MessageStatus.parse(status)
}

@Serializable
data class ConversationDetail(
    val conversation: ConversationDto,
    val messages: List<MessageDto> = emptyList(),
    @SerialName("has_more") val hasMore: Boolean = false,
)

@Serializable
data class RunDto(
    val id: String,
    @SerialName("conversation_id") val conversationId: String = "",
    @SerialName("user_message_id") val userMessageId: String = "",
    @SerialName("assistant_message_id") val assistantMessageId: String = "",
    val model: String? = null,
    val state: String = "",
    val stage: String = "",
    @SerialName("text_so_far") val textSoFar: String = "",
    @SerialName("text_length") val textLength: Int = 0,
    @SerialName("finish_reason") val finishReason: String? = null,
    val sources: List<SourceDto> = emptyList(),
    val health: HealthDto? = null,
    val error: ErrorInfo? = null,
    @SerialName("pending_proposals") val pendingProposals: List<ToolProposalData> = emptyList(),
) {
    val stateValue: RunState get() = RunState.parse(state)
    val stageValue: RunStage get() = RunStage.parse(stage)
}

@Serializable
data class UploadDto(
    @SerialName("upload_id") val uploadId: String,
    val kind: String = "",
    val pages: Int? = null,
    val chars: Int? = null,
)

@Serializable
data class ModelCapabilities(val text: Boolean = true, val vision: Boolean = false, val tools: Boolean = false)

@Serializable
data class ModelLoading(
    val stage: String = "",
    @SerialName("elapsed_s") val elapsedS: Double = 0.0,
)

@Serializable
data class ModelDto(
    val name: String,
    val backend: String = "",
    val capabilities: ModelCapabilities = ModelCapabilities(),
    val verified: Boolean = false,
    val state: String = "",
    @SerialName("tuning_active") val tuningActive: Boolean = false,
    val loading: ModelLoading? = null,
) {
    val stateValue: ModelState get() = ModelState.parse(state)
}

@Serializable
data class ModelsResponse(
    val items: List<ModelDto> = emptyList(),
    @SerialName("default_text") val defaultText: String? = null,
    @SerialName("default_vision") val defaultVision: String? = null,
)

@Serializable
data class GpuDto(
    val index: Int = 0,
    val name: String? = null,
    @SerialName("temp_c") val tempC: Double? = null,
    @SerialName("mem_used_mib") val memUsedMib: Double? = null,
    @SerialName("mem_total_mib") val memTotalMib: Double? = null,
    @SerialName("util_pct") val utilPct: Double? = null,
    @SerialName("power_w") val powerW: Double? = null,
)

@Serializable
data class RunningModel(val model: String = "", val state: String = "") {
    val stateValue: ModelState get() = ModelState.parse(state)
}

@Serializable
data class AlertDto(
    @SerialName("alert_id") val alertId: String,
    val level: String = "",
    val title: String = "",
    val body: String = "",
    val rule: String? = null,
    val subject: String? = null,
    @SerialName("opened_at") val openedAt: String? = null,
    @SerialName("resolved_at") val resolvedAt: String? = null,
) {
    val levelValue: AlertLevel get() = AlertLevel.parse(level)
}

@Serializable
data class MonitorSnapshot(
    val gpus: List<GpuDto> = emptyList(),
    val running: List<RunningModel> = emptyList(),
    @SerialName("gateway_inflight") val gatewayInflight: Int = 0,
    @SerialName("router_online") val routerOnline: Boolean = false,
    @SerialName("disk_free_bytes") val diskFreeBytes: Long? = null,
    val alerts: List<AlertDto> = emptyList(),
    /** Null before the first sampling: "not known yet". */
    @SerialName("sampled_at") val sampledAt: String? = null,
    /** The last minutes; null from a gateway that does not send them yet. */
    val load: LoadHistory? = null,
)

/** The load of the graphics cards in the last samples ([everyS] seconds apart), newest last. */
@Serializable
data class LoadHistory(@SerialName("every_s") val everyS: Double = 10.0, val gpus: List<CardLoad> = emptyList())

@Serializable
data class CardLoad(val index: Int = 0, @SerialName("util_pct") val utilPct: List<Double> = emptyList())

// ---- Requests ----

@Serializable
data class CreateConversationRequest(val title: String? = null, val model: String? = null)

@Serializable
data class PatchConversationRequest(val title: String? = null, val model: String? = null)

@Serializable
data class PostMessageRequest(
    @SerialName("client_msg_id") val clientMsgId: String,
    val text: String,
    val model: String? = null,
    val web: Boolean = false,
    val attachments: List<String> = emptyList(),
    /** Only sent when on (explicitNulls = false drops null): a request without tools stays byte-identical to P3. */
    val tools: Boolean? = null,
    /** The text came from another app or was pasted. Only sent when true, so an older gateway sees the P4a frame. */
    val external: Boolean? = null,
    /** About the server itself: the gateway adds the doctor's report and tools. Only sent when true. */
    val server: Boolean? = null,
)

@Serializable
data class PostMessageResponse(
    @SerialName("run_id") val runId: String,
    @SerialName("user_message_id") val userMessageId: String,
    @SerialName("assistant_message_id") val assistantMessageId: String,
)

@Serializable
data class ToolResultRequest(
    @SerialName("proposal_id") val proposalId: String,
    val status: String,
    val result: JsonElement? = null,
)

@Serializable
data class ToolResultResponse(val accepted: Boolean = false)
