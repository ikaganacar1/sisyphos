package net.sisyphos.app.ui.server

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import net.sisyphos.app.ui.stone.RIDGE_SAMPLES
import net.sisyphos.app.data.ActiveAlert
import net.sisyphos.app.net.api.MonitorSnapshot
import net.sisyphos.app.net.events.ConnectionState
import java.time.Instant

data class ServerUiState(
    /** Null until the first successful read. */
    val snapshot: MonitorSnapshot? = null,
    /** The last poll failed; [snapshot] (if any) is then stale. */
    val unreachable: Boolean = false,
    val alerts: List<ActiveAlert> = emptyList(),
    val connection: ConnectionState = ConnectionState.Connecting,
    /** The load (0..1) of each graphics card in the samples this screen has seen, newest last. */
    val load: Map<Int, List<Float>> = emptyMap(),
    /** Counts the samples in [load]. */
    val samples: Int = 0,
    val sampleSeconds: Double = 5.0,
) {
    /** The gateway reported no sample yet (`sampled_at` is null). */
    val sampleUnknown: Boolean get() = snapshot != null && snapshot.sampledAt == null
}

/** Whole seconds since [sampledAt] (ISO-8601), or null when it is missing or unparsable; never negative. */
fun sampleAgeSeconds(sampledAt: String?, nowMs: Long): Long? {
    val sampled = sampledAt?.let { runCatching { Instant.parse(it) }.getOrNull() } ?: return null
    return ((nowMs - sampled.toEpochMilli()) / 1000).coerceAtLeast(0)
}

/** Whole seconds since the epoch millisecond [lastSeenMs], or null when never seen; never negative. */
fun lastSeenAgeSeconds(lastSeenMs: Long?, nowMs: Long): Long? =
    lastSeenMs?.let { ((nowMs - it) / 1000).coerceAtLeast(0) }

class ServerViewModel(
    private val fetch: suspend () -> MonitorSnapshot,
    alerts: Flow<List<ActiveAlert>>,
    connection: Flow<ConnectionState>,
    private val pollMs: Long = POLL_MS,
) : ViewModel() {
    private val snapshot = MutableStateFlow<MonitorSnapshot?>(null)
    private val unreachable = MutableStateFlow(false)

    private data class Past(val load: Map<Int, List<Float>> = emptyMap(), val samples: Int = 0, val seconds: Double = 5.0)

    private val past = MutableStateFlow(Past())

    val state: StateFlow<ServerUiState> = combine(snapshot, unreachable, alerts, connection, past) { s, u, a, c, p ->
        ServerUiState(s, u, a, c, p.load, p.samples, p.seconds)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ServerUiState())

    /** Reads once; a failure keeps the last snapshot and marks it stale. */
    suspend fun pollOnce() {
        try {
            val fresh = fetch()
            if (fresh.sampledAt != null && fresh.sampledAt != snapshot.value?.sampledAt) remember(fresh)
            snapshot.value = fresh
            unreachable.value = false
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            unreachable.value = true
        }
    }

    /** The gateway's own history when it sends one; otherwise what this screen has seen itself. */
    private fun remember(fresh: MonitorSnapshot) = past.update { old ->
        val sent = fresh.load?.gpus.orEmpty().associate { card ->
            card.index to card.utilPct.takeLast(RIDGE_SAMPLES).map { (it / 100).toFloat().coerceIn(0f, 1f) }
        }.filterValues { it.isNotEmpty() }
        if (sent.isNotEmpty()) return@update Past(sent, old.samples + 1, fresh.load?.everyS ?: 10.0)
        val load = fresh.gpus.mapNotNull { gpu ->
            val now = gpu.utilPct?.let { (it / 100).toFloat().coerceIn(0f, 1f) } ?: return@mapNotNull null
            gpu.index to (old.load[gpu.index].orEmpty() + now).takeLast(RIDGE_SAMPLES)
        }.toMap()
        Past(load, old.samples + 1, pollMs / 1000.0)
    }

    /** Polls every [pollMs] until cancelled; the screen runs it only while visible. */
    suspend fun poll(): Nothing {
        while (true) {
            pollOnce()
            delay(pollMs)
        }
    }

    companion object {
        const val POLL_MS = 5_000L
    }
}
