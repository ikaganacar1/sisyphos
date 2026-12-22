package net.sisyphos.app.net.events

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import net.sisyphos.app.net.api.AlertLevel
import net.sisyphos.app.net.api.ApiJson
import net.sisyphos.app.net.api.HealthDto
import net.sisyphos.app.net.api.RunStage
import net.sisyphos.app.net.api.SourceDto
import net.sisyphos.app.net.api.ModelState as ApiModelState

/** One WebSocket frame from the server (spec §5.2): `{seq, ts, type, data}`. */
@Serializable
data class EventEnvelope(
    val seq: Long,
    val ts: String = "",
    val type: String,
    val data: JsonObject = JsonObject(emptyMap()),
) {
    /** The typed payload; an unknown type or a payload that does not fit gives [ServerEvent.Unknown]. */
    fun decode(): ServerEvent = try {
        when (type) {
            "run.status" -> ServerEvent.RunStatus(data.parse(RunStatusData.serializer()))
            "run.sources" -> ServerEvent.RunSources(data.parse(RunSourcesData.serializer()))
            "run.health" -> ServerEvent.RunHealth(data.parse(RunHealthData.serializer()))
            "run.delta" -> ServerEvent.RunDelta(data.parse(RunDeltaData.serializer()))
            "run.done" -> ServerEvent.RunDone(data.parse(RunDoneData.serializer()))
            "run.error" -> ServerEvent.RunError(data.parse(RunErrorData.serializer()))
            "model.state" -> ServerEvent.ModelState(data.parse(ModelStateData.serializer()))
            "model.loading" -> ServerEvent.ModelLoading(data.parse(ModelLoadingData.serializer()))
            "monitor.alert" -> ServerEvent.MonitorAlert(data.parse(AlertEventData.serializer()))
            "monitor.resolved" -> ServerEvent.MonitorResolved(data.parse(AlertEventData.serializer()))
            "conversation.updated" ->
                ServerEvent.ConversationUpdated(data.parse(ConversationUpdatedData.serializer()))
            "conversation.deleted" ->
                ServerEvent.ConversationDeleted(data.parse(ConversationUpdatedData.serializer()))
            "sync.reset" -> ServerEvent.SyncReset(data.parse(SyncResetData.serializer()))
            "tool.proposal" -> ServerEvent.ToolProposal(data.parse(ToolProposalData.serializer()))
            "tool.resolved" -> ServerEvent.ToolResolved(data.parse(ToolResolvedData.serializer()))
            else -> ServerEvent.Unknown(type)
        }
    } catch (_: kotlinx.serialization.SerializationException) {
        ServerEvent.Unknown(type)
    } catch (_: IllegalArgumentException) {
        ServerEvent.Unknown(type)
    }

    companion object {
        fun parse(frame: String): EventEnvelope = ApiJson.decodeFromString(serializer(), frame)
    }
}

private fun <T> JsonObject.parse(serializer: KSerializer<T>): T = ApiJson.decodeFromJsonElement(serializer, this)

/** Typed events. An unknown type, or a payload that does not fit, arrives as [Unknown]. */
sealed interface ServerEvent {
    data class RunStatus(val data: RunStatusData) : ServerEvent
    data class RunSources(val data: RunSourcesData) : ServerEvent
    data class RunHealth(val data: RunHealthData) : ServerEvent
    data class RunDelta(val data: RunDeltaData) : ServerEvent
    data class RunDone(val data: RunDoneData) : ServerEvent
    data class RunError(val data: RunErrorData) : ServerEvent
    data class ModelState(val data: ModelStateData) : ServerEvent
    data class ModelLoading(val data: ModelLoadingData) : ServerEvent
    data class MonitorAlert(val data: AlertEventData) : ServerEvent
    data class MonitorResolved(val data: AlertEventData) : ServerEvent
    data class ConversationUpdated(val data: ConversationUpdatedData) : ServerEvent
    /** Another device (or the panel) deleted the conversation; the payload is the same as `conversation.updated`. */
    data class ConversationDeleted(val data: ConversationUpdatedData) : ServerEvent
    data class SyncReset(val data: SyncResetData) : ServerEvent
    data class ToolProposal(val data: ToolProposalData) : ServerEvent
    data class ToolResolved(val data: ToolResolvedData) : ServerEvent
    data class Unknown(val type: String) : ServerEvent
}

@Serializable
data class RunStatusData(
    @SerialName("run_id") val runId: String,
    @SerialName("assistant_message_id") val assistantMessageId: String,
    val stage: String = "",
    val detail: String = "",
) {
    val stageValue: RunStage get() = RunStage.parse(stage)
}

@Serializable
data class RunSourcesData(
    @SerialName("run_id") val runId: String,
    @SerialName("assistant_message_id") val assistantMessageId: String,
    val sources: List<SourceDto> = emptyList(),
)

/** The doctor's report for this answer; sent again, whole, after each further look at the server. */
@Serializable
data class RunHealthData(
    @SerialName("run_id") val runId: String,
    @SerialName("assistant_message_id") val assistantMessageId: String,
    val health: HealthDto = HealthDto(),
)

/** `offset` counts Unicode code points of the text before this chunk (spec §5.2.1). */
@Serializable
data class RunDeltaData(
    @SerialName("run_id") val runId: String,
    @SerialName("assistant_message_id") val assistantMessageId: String,
    val offset: Int,
    val text: String,
)

@Serializable
data class RunDoneData(
    @SerialName("run_id") val runId: String,
    @SerialName("assistant_message_id") val assistantMessageId: String,
    val usage: JsonElement? = null,
    @SerialName("finish_reason") val finishReason: String? = null,
)

@Serializable
data class RunErrorData(
    @SerialName("run_id") val runId: String,
    @SerialName("assistant_message_id") val assistantMessageId: String,
    val code: String = "",
    val message: String = "",
)

@Serializable
data class ModelStateData(val name: String, val state: String = "", val message: String? = null) {
    val stateValue: ApiModelState get() = ApiModelState.parse(state)
}

@Serializable
data class ModelLoadingData(
    val name: String,
    val state: String = "",
    val stage: String = "",
    @SerialName("elapsed_s") val elapsedS: Double = 0.0,
) {
    val stateValue: ApiModelState get() = ApiModelState.parse(state)
}

@Serializable
data class AlertEventData(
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
data class ConversationUpdatedData(@SerialName("conversation_id") val conversationId: String)

@Serializable
data class SyncResetData(@SerialName("latest_seq") val latestSeq: Long)

/** `tool.proposal` (spec §3, plan P4a T5). Only the run's own device ever gets it. */
@Serializable
data class ToolProposalData(
    @SerialName("proposal_id") val proposalId: String,
    @SerialName("run_id") val runId: String,
    @SerialName("conversation_id") val conversationId: String = "",
    @SerialName("assistant_message_id") val assistantMessageId: String = "",
    val tool: String,
    val args: JsonObject = JsonObject(emptyMap()),
    val risk: String = "",
    val reason: String = "",
    @SerialName("expires_at") val expiresAt: String = "",
    @SerialName("forced_ask") val forcedAsk: Boolean = false,
    /** The gateway's clock when a REST run view was built (same format as [expiresAt]); absent on events. */
    @SerialName("server_time") val serverTime: String? = null,
)

/** `tool.resolved`: ok, denied, failed, unsupported, timeout, unavailable or cancelled. */
@Serializable
data class ToolResolvedData(
    @SerialName("proposal_id") val proposalId: String,
    @SerialName("run_id") val runId: String = "",
    val status: String = "",
)
