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

    val state: StateFlow<ServerUiState> = combine(snapshot, unreachable, alerts, connection) { s, u, a, c ->
        ServerUiState(s, u, a, c)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ServerUiState())

    /** Reads once; a failure keeps the last snapshot and marks it stale. */
    suspend fun pollOnce() {
        try {
            snapshot.value = fetch()
            unreachable.value = false
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            unreachable.value = true
        }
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
