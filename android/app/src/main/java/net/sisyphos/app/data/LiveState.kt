package net.sisyphos.app.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import net.sisyphos.app.net.api.AlertDto
import net.sisyphos.app.net.api.AlertLevel
import net.sisyphos.app.net.api.ModelState
import net.sisyphos.app.net.api.ModelsResponse
import net.sisyphos.app.net.events.AlertEventData
import net.sisyphos.app.net.events.ModelLoadingData
import net.sisyphos.app.net.events.ModelStateData

data class ModelInfo(
    val name: String,
    val backend: String = "",
    val vision: Boolean = false,
    val tools: Boolean = false,
    val verified: Boolean = false,
    val state: ModelState = ModelState.UNKNOWN,
    val tuningActive: Boolean = false,
    /** Set while `loading`: the Turkish stage text and the elapsed seconds from `model.loading`. */
    val loadingStage: String? = null,
    val loadingElapsedS: Double? = null,
    /** The `message` of a `failed` state. */
    val message: String? = null,
)

/** In-memory model list: `GET /models` replaces it, `model.state` and `model.loading` events patch it. */
class ModelsState {
    private val _models = MutableStateFlow<List<ModelInfo>>(emptyList())
    val models: StateFlow<List<ModelInfo>> = _models.asStateFlow()

    private val _defaults = MutableStateFlow<Pair<String?, String?>>(null to null)

    /** `default_text` and `default_vision` of the last `GET /models`. */
    val defaults: StateFlow<Pair<String?, String?>> = _defaults.asStateFlow()

    fun clear() {
        _models.value = emptyList()
        _defaults.value = null to null
    }

    fun replaceAll(response: ModelsResponse) {
        _models.value = response.items.map {
            ModelInfo(
                name = it.name,
                backend = it.backend,
                vision = it.capabilities.vision,
                tools = it.capabilities.tools,
                verified = it.verified,
                state = it.stateValue,
                tuningActive = it.tuningActive,
                loadingStage = it.loading?.stage,
                loadingElapsedS = it.loading?.elapsedS,
            )
        }
        _defaults.value = response.defaultText to response.defaultVision
    }

    fun onState(event: ModelStateData) = patch(event.name) {
        val loading = event.stateValue == ModelState.LOADING
        it.copy(
            state = event.stateValue,
            message = event.message,
            loadingStage = if (loading) it.loadingStage else null,
            loadingElapsedS = if (loading) it.loadingElapsedS else null,
        )
    }

    fun onLoading(event: ModelLoadingData) = patch(event.name) {
        val loading = event.stateValue == ModelState.LOADING
        it.copy(
            state = if (event.stateValue == ModelState.UNKNOWN) it.state else event.stateValue,
            loadingStage = if (loading) event.stage else null,
            loadingElapsedS = if (loading) event.elapsedS else null,
        )
    }

    /** An event for a model the list does not know yet adds a stub; the next `GET /models` fills it in. */
    private fun patch(name: String, change: (ModelInfo) -> ModelInfo) = _models.update { list ->
        if (list.any { it.name == name }) {
            list.map { if (it.name == name) change(it) else it }
        } else {
            list + change(ModelInfo(name))
        }
    }
}

data class ActiveAlert(
    val id: String,
    val level: AlertLevel,
    val title: String,
    val body: String,
    val openedAt: String? = null,
)

/** In-memory open alerts: the monitor snapshot seeds it, `monitor.alert` and `monitor.resolved` events patch it. */
class AlertsState {
    private val _alerts = MutableStateFlow<List<ActiveAlert>>(emptyList())
    val alerts: StateFlow<List<ActiveAlert>> = _alerts.asStateFlow()

    fun replaceAll(alerts: List<AlertDto>) {
        _alerts.value = alerts.map { ActiveAlert(it.alertId, it.levelValue, it.title, it.body, it.openedAt) }
    }

    fun raise(event: AlertEventData): ActiveAlert {
        val alert = ActiveAlert(event.alertId, event.levelValue, event.title, event.body, event.openedAt)
        _alerts.update { list -> list.filterNot { it.id == alert.id } + alert }
        return alert
    }

    fun resolve(alertId: String) = _alerts.update { list -> list.filterNot { it.id == alertId } }
}
