package net.sisyphos.app.net.events

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import net.sisyphos.app.net.api.ApiException
import net.sisyphos.app.net.api.Endpoint
import net.sisyphos.app.net.api.EndpointKind
import net.sisyphos.app.net.api.EndpointSelector
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

sealed interface ConnectionState {
    data object Connecting : ConnectionState
    data class Connected(val endpoint: EndpointKind) : ConnectionState

    /** No connection; [lastSeen] is the epoch millisecond of the last sign of life, or null if never. */
    data class Offline(val lastSeen: Long?) : ConnectionState

    /** The server rejected this device (4401, 4403 or a revoked REST call); the owner must pair again. */
    data object NeedsPairing : ConnectionState
}

/**
 * Tells the client that a network became available. Registered only while the client runs ([EventsClient.start]
 * to [EventsClient.stop]); the Android implementation is [net.sisyphos.app.service.ConnectivityWatcher].
 */
interface NetworkWatcher {
    fun register(onAvailable: () -> Unit)
    fun unregister()
}

/**
 * The one WebSocket to `/api/v1/events` (A9, spec §5.2). [start] runs a loop that connects, sends
 * `hello{last_seq}`, hands every event to the [EventSink] in order and reconnects with [Backoff] when the
 * connection ends. 4401 and 4403 end the loop in [ConnectionState.NeedsPairing]; 4408 reconnects at once.
 */
class EventsClient(
    private val factory: WebSocket.Factory,
    private val selector: EndpointSelector,
    private val sink: EventSink,
    /**
     * `latest_seq` of `GET /hello` read from the given endpoint, used on the first run when Room holds no
     * `last_seq`. It is asked of the endpoint being tried, not of the selector's current one, so a first run with
     * the public address down still reaches the LAN one.
     */
    private val latestSeq: suspend (Endpoint) -> Long,
    private val appVersion: String,
    private val scope: CoroutineScope,
    private val backoff: Backoff = Backoff(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val stableAfterMs: Long = 30_000,
    private val log: (String) -> Unit = {},
    /** Runs before each connect attempt; the app waits here until the stored endpoints are loaded. */
    private val beforeConnect: suspend () -> Unit = {},
    /** True when the stored device certificate has expired: every handshake would fail, only re-pairing helps. */
    private val certificateExpired: () -> Boolean = { false },
    /** The tools this phone offers, announced in `hello.tools` (plan P4a T3). Empty: the P3 frame. */
    private val tools: suspend () -> JsonArray = { JsonArray(emptyList()) },
    /** Wakes a sleeping reconnect loop when a network comes up; null: only [start] wakes it. */
    private val network: NetworkWatcher? = null,
    /** A network callback wakes the loop at most this often, so a flapping network cannot cause a reconnect storm. */
    private val networkWakeCooldownMs: Long = 5_000,
) {
    private val _expired = MutableStateFlow(false)

    /** True while [ConnectionState.NeedsPairing] is caused by an expired device certificate, not a revocation. */
    val expired: StateFlow<Boolean> = _expired.asStateFlow()

    private val _state = MutableStateFlow<ConnectionState>(ConnectionState.Offline(null))
    val state: StateFlow<ConnectionState> = _state.asStateFlow()

    @Volatile
    private var job: Job? = null

    @Volatile
    private var needsPairing = false

    @Volatile
    private var lastSeen: Long? = null

    /** Wakes the backoff sleep of [loop]; conflated, and only ever sent while the loop sleeps. */
    private val wake = Channel<Unit>(Channel.CONFLATED)

    @Volatile
    private var sleeping = false

    @Volatile
    private var lastNetworkWake = Long.MIN_VALUE / 2

    /** A network came up while an attempt (or a connection) was running, so possibly on the network before it. */
    @Volatile
    private var networkChanged = false

    @Volatile
    private var sessionSignals: Channel<Signal>? = null

    /** The offered tools changed (plan P4a T3): close the socket so the next hello announces them. */
    fun refreshHello() {
        sessionSignals?.trySend(Signal.Restart)
    }

    /**
     * Starts the connection loop; when it already runs and sleeps before the next attempt, it is woken with a
     * fresh backoff. Does nothing when the device must pair again.
     */
    @Synchronized
    fun start() {
        if (needsPairing) return
        if (job?.isActive == true) {
            retryNow()
            return
        }
        backoff.reset()
        set(ConnectionState.Connecting)
        job = scope.launch { loop() }
        network?.register(::onNetworkAvailable)
    }

    /** Ends the sleep before the next attempt, if the loop is in it; the backoff starts over. */
    fun retryNow(): Boolean {
        if (!sleeping) return false
        wake.trySend(Unit)
        return true
    }

    private fun onNetworkAvailable() {
        val now = clock()
        if (now - lastNetworkWake < networkWakeCooldownMs) return
        // Not asleep: remember it. The running attempt may be stuck on the old network, and after its failure the
        // loop would otherwise sleep up to 72 s with a working network.
        if (retryNow()) lastNetworkWake = now else networkChanged = true
    }

    /** Closes the connection and stops reconnecting. A pending [ConnectionState.NeedsPairing] is kept. */
    @Synchronized
    fun stop() {
        job?.cancel()
        job = null
        network?.unregister()
        set(ConnectionState.Offline(lastSeen))
    }

    /** A REST call answered 401 or `device_revoked`: stop and ask the owner to pair again. */
    @Synchronized
    fun markNeedsPairing() {
        needsPairing = true
        _state.value = ConnectionState.NeedsPairing
        job?.cancel()
        job = null
        network?.unregister()
    }

    /** Called after a new pairing (or an unpairing): the next [start] connects again. */
    @Synchronized
    fun acknowledgePairing() {
        job?.cancel()
        job = null
        network?.unregister()
        needsPairing = false
        lastSeen = null
        _expired.value = false
        _state.value = ConnectionState.Offline(null)
    }

    private fun set(next: ConnectionState) {
        _state.update { if (needsPairing) it else next }
    }

    private suspend fun loop() {
        while (true) {
            networkChanged = false
            val outcome = try {
                connectOnce()
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiException) {
                if (e.isUnauthorized || e.isDeviceRevoked) Outcome.NeedsPairing else Outcome.Retry
            } catch (e: Exception) {
                log("events: ${e::class.simpleName}: ${e.message}")
                Outcome.Retry
            }
            when (outcome) {
                Outcome.NeedsPairing -> {
                    markNeedsPairing()
                    return
                }
                Outcome.Now -> set(ConnectionState.Connecting)
                Outcome.Retry -> {
                    set(ConnectionState.Offline(lastSeen))
                    sleepBeforeRetry()
                }
            }
        }
    }

    /** The backoff sleep; a wake-up ([retryNow]) cuts it short and starts the backoff over. */
    private suspend fun sleepBeforeRetry() {
        val now = clock()
        if (networkChanged && now - lastNetworkWake >= networkWakeCooldownMs) {
            lastNetworkWake = now
            backoff.reset()
            return
        }
        val delayMs = backoff.next()
        wake.tryReceive() // a stale wake-up from before this sleep must not end it
        sleeping = true
        try {
            if (withTimeoutOrNull(delayMs) { wake.receive() } != null) backoff.reset()
        } finally {
            sleeping = false
        }
    }

    private enum class Outcome { Retry, Now, NeedsPairing }

    private suspend fun connectOnce(): Outcome {
        beforeConnect()
        if (certificateExpired()) {
            _expired.value = true
            return Outcome.NeedsPairing
        }
        if (!selector.isConfigured) return Outcome.NeedsPairing // paired, but no endpoints stored: pair again
        var seq: Long? = sink.lastSeq() // null: never synced (0 is a real cursor)
        for (endpoint in selector.candidates()) {
            if (seq == null) {
                // First run: read the server's present from this very endpoint (same fallback rules as the socket).
                val latest = try {
                    latestSeq(endpoint)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: IOException) {
                    log("events: ${endpoint.kind} hello failed: $e")
                    if (EndpointSelector.shouldTryNext(e)) continue
                    return Outcome.Retry
                }
                selector.markSuccess(endpoint.kind) // REST follows the endpoint that answered
                sink.reset(latest) // a first run starts from the server's present; the lists load over REST
                seq = latest
            }
            val signals = Channel<Signal>(Channel.UNLIMITED)
            val socket = factory.newWebSocket(request(endpoint), Listener(signals))
            try {
                val first = signals.receive()
                if (first is Signal.Failure) {
                    log("events: ${endpoint.kind} failed: ${first.error}")
                    if (EndpointSelector.shouldTryNext(first.error)) continue
                    return Outcome.Retry
                }
                return session(endpoint, socket, signals, seq)
            } finally {
                socket.cancel()
            }
        }
        return Outcome.Retry
    }

    private suspend fun session(endpoint: Endpoint, socket: WebSocket, signals: Channel<Signal>, seq: Long): Outcome {
        val connectedAt = clock()
        lastSeen = connectedAt
        sessionSignals = signals
        selector.markSuccess(endpoint.kind)
        socket.send(helloFrame(seq, tools()))
        set(ConnectionState.Connected(endpoint.kind))
        try {
            sink.onConnected()
            for (signal in signals) {
                when (signal) {
                    is Signal.Message -> {
                        lastSeen = clock()
                        if (!dispatch(signal.text)) return Outcome.Retry
                    }
                    is Signal.Closing -> {
                        socket.close(1000, null)
                        return closeOutcome(signal.code)
                    }
                    is Signal.Closed -> return closeOutcome(signal.code)
                    is Signal.Failure -> return Outcome.Retry
                    Signal.Opened -> Unit
                    Signal.Restart -> {
                        socket.close(1000, "hello")
                        return Outcome.Now
                    }
                }
            }
            return Outcome.Retry
        } finally {
            if (sessionSignals === signals) sessionSignals = null
            lastSeen = clock()
            if (clock() - connectedAt >= stableAfterMs) backoff.reset()
        }
    }

    private fun closeOutcome(code: Int): Outcome = when (code) {
        4401, 4403 -> Outcome.NeedsPairing
        4408 -> Outcome.Now
        else -> Outcome.Retry
    }

    /** Hands one frame to the sink; false when the sink failed and the connection has to be rebuilt. */
    private suspend fun dispatch(text: String): Boolean {
        val envelope = try {
            EventEnvelope.parse(text)
        } catch (e: SerializationException) {
            log("events: unreadable frame skipped")
            return true
        }
        val event = envelope.decode()
        try {
            when (event) {
                is ServerEvent.SyncReset -> sink.reset(event.data.latestSeq)
                is ServerEvent.Unknown -> {
                    // Every unknown type is skipped but still advances last_seq through the sink.
                    log("events: ignoring ${event.type}")
                    sink.apply(envelope, event)
                }
                else -> sink.apply(envelope, event)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("events: sink failed on seq ${envelope.seq}: ${e.message}")
            return false // last_seq did not advance; the reconnect replays this event
        }
        return true
    }

    private fun request(endpoint: Endpoint): Request = Request.Builder()
        .url(endpoint.url.newBuilder().addPathSegment("api").addPathSegment("v1").addPathSegment("events").build())
        .build()

    private fun helloFrame(lastSeq: Long, tools: JsonArray): String {
        val offered = if (tools.isEmpty()) "" else ""","tools":$tools"""
        return """{"type":"hello","data":{"last_seq":$lastSeq,"app_version":${quote(appVersion)}$offered}}"""
    }

    private fun quote(value: String): String =
        "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    private sealed interface Signal {
        data object Opened : Signal
        data object Restart : Signal
        data class Message(val text: String) : Signal
        data class Closing(val code: Int, val reason: String) : Signal
        data class Closed(val code: Int) : Signal
        data class Failure(val error: Throwable) : Signal
    }

    private class Listener(private val signals: Channel<Signal>) : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            signals.trySend(Signal.Opened)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            signals.trySend(Signal.Message(text))
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            signals.trySend(Signal.Closing(code, reason))
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            signals.trySend(Signal.Closed(code))
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            signals.trySend(Signal.Failure(t))
        }
    }
}
