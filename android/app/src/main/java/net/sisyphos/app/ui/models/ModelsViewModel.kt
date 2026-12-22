package net.sisyphos.app.ui.models

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import net.sisyphos.app.data.ModelInfo
import net.sisyphos.app.net.api.ApiException
import net.sisyphos.app.net.api.ModelState
import java.io.IOException

/** Why the last action failed; the screen maps it to a Turkish message. */
enum class ModelsNotice { BUSY, NETWORK, GENERIC }

/** An unload waiting for the owner's confirmation; [inflight] is the gateway's active request count, if known. */
data class PendingUnload(val name: String, val inflight: Int)

data class ModelsUiState(
    /** Queued, loading or unloading: models in transition. */
    val loading: List<ModelInfo> = emptyList(),
    val ready: List<ModelInfo> = emptyList(),
    /** Unloaded, failed or unknown: can be loaded. */
    val available: List<ModelInfo> = emptyList(),
    val defaultText: String? = null,
    val defaultVision: String? = null,
    val refreshing: Boolean = false,
    /** Names with an action request in flight. */
    val acting: Set<String> = emptySet(),
    val notice: ModelsNotice? = null,
    val pendingUnload: PendingUnload? = null,
) {
    val isEmpty: Boolean get() = loading.isEmpty() && ready.isEmpty() && available.isEmpty()
}

/** Splits a model list into the three screen groups, each sorted by name. */
fun groupModels(models: List<ModelInfo>): Triple<List<ModelInfo>, List<ModelInfo>, List<ModelInfo>> {
    val sorted = models.sortedBy { it.name.lowercase() }
    val loading = sorted.filter {
        it.state == ModelState.QUEUED || it.state == ModelState.LOADING || it.state == ModelState.UNLOADING
    }
    val ready = sorted.filter { it.state == ModelState.READY }
    return Triple(loading, ready, sorted - loading.toSet() - ready.toSet())
}

class ModelsViewModel(
    models: Flow<List<ModelInfo>>,
    defaults: Flow<Pair<String?, String?>>,
    private val refresh: suspend () -> Unit,
    /** `action` is `load` or `unload`. */
    private val action: suspend (name: String, action: String) -> Unit,
    /** Active gateway requests, or null when unknown; asked before an unload so the dialog can warn. */
    private val inflight: suspend () -> Int?,
) : ViewModel() {
    private data class Local(
        val refreshing: Boolean = false,
        val acting: Set<String> = emptySet(),
        val notice: ModelsNotice? = null,
        val pendingUnload: PendingUnload? = null,
    )

    private val local = MutableStateFlow(Local())

    val state: StateFlow<ModelsUiState> = combine(models, defaults, local) { list, (text, vision), l ->
        val (loading, ready, available) = groupModels(list)
        ModelsUiState(loading, ready, available, text, vision, l.refreshing, l.acting, l.notice, l.pendingUnload)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, ModelsUiState())

    fun refresh() {
        viewModelScope.launch {
            local.update { it.copy(refreshing = true) }
            try {
                refresh.invoke()
                local.update { it.copy(notice = null) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                local.update { it.copy(notice = noticeFor(e)) }
            } finally {
                local.update { it.copy(refreshing = false) }
            }
        }
    }

    fun load(name: String) = run(name, "load")

    /** Asks for confirmation first; the dialog warns when requests are running. */
    fun requestUnload(name: String) {
        val l = local.value
        // A second tap while the first is still asking, or once the unload has begun, must not open the dialog again.
        if (name in l.acting || l.pendingUnload != null || !asking.add(name)) return
        viewModelScope.launch {
            val active = try {
                inflight()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            asking.remove(name)
            if (name !in local.value.acting) local.update { it.copy(pendingUnload = PendingUnload(name, active ?: 0)) }
        }
    }

    private val asking = mutableSetOf<String>()

    /** The connection came back: read the list again, which also clears an "unreachable" notice. */
    fun onConnected() = refresh()

    fun confirmUnload() {
        val pending = local.value.pendingUnload ?: return
        local.update { it.copy(pendingUnload = null) }
        run(pending.name, "unload")
    }

    fun dismissUnload() = local.update { it.copy(pendingUnload = null) }

    fun dismissNotice() = local.update { it.copy(notice = null) }

    private fun run(name: String, verb: String) {
        if (name in local.value.acting) return
        local.update { it.copy(acting = it.acting + name, notice = null) }
        viewModelScope.launch {
            try {
                action(name, verb)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                local.update { it.copy(notice = noticeFor(e)) }
            } finally {
                local.update { it.copy(acting = it.acting - name) }
            }
        }
    }

    private fun noticeFor(e: Exception): ModelsNotice = when {
        e is ApiException && e.code == "model_busy" -> ModelsNotice.BUSY
        e is IOException -> ModelsNotice.NETWORK
        else -> ModelsNotice.GENERIC
    }
}
