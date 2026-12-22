package net.sisyphos.app.net.events

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import net.sisyphos.app.net.api.Endpoint
import net.sisyphos.app.net.api.EndpointKind
import net.sisyphos.app.net.api.EndpointSelector
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class EventsClientTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val servers = mutableListOf<MockWebServer>()
    private val http = OkHttpClient.Builder().build()

    @Before
    fun setUp() = Unit

    @After
    fun tearDown() {
        scope.cancel()
        servers.forEach { runCatching { it.shutdown() } }
        http.dispatcher.executorService.shutdown()
    }

    private fun server(): MockWebServer = MockWebServer().also { it.start(); servers += it }

    private fun selectorFor(public: MockWebServer, lan: MockWebServer = public) =
        EndpointSelector(scheme = "http").also {
            it.configure("127.0.0.1:${public.port}", "127.0.0.1:${lan.port}", null)
        }

    private fun envelope(seq: Long, type: String, data: String = "{}") =
        """{"seq":$seq,"ts":"2026-12-22T10:00:00Z","type":"$type","data":$data}"""

    private fun delta(seq: Long, offset: Int, text: String) = envelope(
        seq, "run.delta", """{"run_id":"r","assistant_message_id":"m","offset":$offset,"text":"$text"}""",
    )

    private class FakeSink(var last: Long? = 0, var failOnSeq: Long? = null) : EventSink {
        val applied = CopyOnWriteArrayList<Long>()
        val resets = CopyOnWriteArrayList<Long>()
        override suspend fun lastSeq() = last
        override suspend fun apply(envelope: EventEnvelope, event: ServerEvent) {
            if (envelope.seq == failOnSeq) {
                failOnSeq = null
                error("resync failed")
            }
            applied += envelope.seq
            last = envelope.seq
        }

        var connected = 0
        override suspend fun reset(latestSeq: Long) {
            resets += latestSeq
            last = latestSeq
        }

        override suspend fun onConnected() {
            connected++
        }
    }

    /** A server script: records the hello frames and runs [onHello] with the socket. */
    private class Script(val onHello: (WebSocket, Int) -> Unit) : WebSocketListener() {
        val hellos = LinkedBlockingQueue<String>()
        private var count = 0
        override fun onMessage(webSocket: WebSocket, text: String) {
            hellos.add(text)
            onHello(webSocket, count++)
        }

        override fun onOpen(webSocket: WebSocket, response: Response) = Unit
    }

    private fun client(
        server: MockWebServer,
        sink: EventSink,
        backoff: Backoff = Backoff(baseMs = 20, maxMs = 40),
        selector: EndpointSelector = selectorFor(server),
        latest: suspend (Endpoint) -> Long = { 0 },
        tools: suspend () -> JsonArray = { JsonArray(emptyList()) },
        network: NetworkWatcher? = null,
        cooldownMs: Long = 5_000,
    ) = EventsClient(
        http, selector, sink, latest, "0.1.0", scope, backoff, tools = tools, network = network,
        networkWakeCooldownMs = cooldownMs,
    )

    private class FakeWatcher : NetworkWatcher {
        var registered = 0
        var unregistered = 0
        var callback: (() -> Unit)? = null
        override fun register(onAvailable: () -> Unit) {
            registered++
            callback = onAvailable
        }

        override fun unregister() {
            unregistered++
            callback = null
        }
    }

    /** A port nothing listens on, so that connection attempts are refused until a server takes it over. */
    private fun refusing(): MockWebServer = server().also { it.shutdown() }

    private fun <T> eventually(timeoutMs: Long = 5000, block: () -> T?): T = runBlocking {
        withTimeout(timeoutMs) {
            while (true) {
                block()?.let { return@withTimeout it }
                kotlinx.coroutines.delay(10)
            }
            @Suppress("UNREACHABLE_CODE")
            error("unreachable")
        }
    }

    @Test
    fun firstFrameIsAValidHelloAndEventsArriveInOrder() {
        val server = server()
        val script = Script { ws, _ ->
            ws.send(envelope(8, "conversation.updated", """{"conversation_id":"c"}"""))
            ws.send(delta(9, 0, "Merhaba"))
            ws.send(envelope(10, "tool.proposal")) // an undecodable tool.proposal is skipped but counted
            ws.send(delta(11, 7, " dünya"))
        }
        server.enqueue(MockResponse().withWebSocketUpgrade(script))
        val sink = FakeSink(last = 7)
        val client = client(server, sink)
        client.start()

        val hello = Json.parseToJsonElement(script.hellos.poll(5, TimeUnit.SECONDS)!!).jsonObject
        assertEquals("hello", hello["type"]!!.jsonPrimitive.content)
        val data = hello["data"]!!.jsonObject
        assertEquals("7", data["last_seq"]!!.jsonPrimitive.content)
        assertEquals("0.1.0", data["app_version"]!!.jsonPrimitive.content)
        eventually { sink.applied.size.takeIf { it == 4 } }
        assertEquals(listOf(8L, 9L, 10L, 11L), sink.applied) // order kept, tool.proposal ignored but counted
        assertEquals(11L, sink.last)
        assertEquals(ConnectionState.Connected(EndpointKind.PUBLIC), client.state.value)
        assertEquals("/api/v1/events", server.takeRequest().path)
    }

    @Test
    fun firstRunAsksHelloForTheStartingSeq() {
        val server = server()
        val script = Script { _, _ -> }
        server.enqueue(MockResponse().withWebSocketUpgrade(script))
        val sink = FakeSink(last = null)
        client(server, sink, latest = { 4242 }).start()
        val hello = Json.parseToJsonElement(script.hellos.poll(5, TimeUnit.SECONDS)!!).jsonObject
        assertEquals("4242", hello["data"]!!.jsonObject["last_seq"]!!.jsonPrimitive.content)
        assertEquals(listOf(4242L), sink.resets)
    }

    @Test
    fun aRealCursorOfZeroIsNotAFirstRun() {
        val server = server()
        val script = Script { _, _ -> }
        server.enqueue(MockResponse().withWebSocketUpgrade(script))
        val sink = FakeSink(last = 0)
        var asked = 0
        client(server, sink, latest = { asked++; 99 }).start()
        val hello = Json.parseToJsonElement(script.hellos.poll(5, TimeUnit.SECONDS)!!).jsonObject
        assertEquals("0", hello["data"]!!.jsonObject["last_seq"]!!.jsonPrimitive.content)
        assertEquals(0, asked)
        assertTrue(sink.resets.isEmpty())
        eventually { sink.connected.takeIf { it == 1 } }
    }

    @Test
    fun firstRunFallsBackToTheLanEndpointForHelloAndSocket() {
        val dead = server().also { it.shutdown() } // the public address refuses connections
        val lan = server()
        val script = Script { _, _ -> }
        lan.enqueue(MockResponse().withWebSocketUpgrade(script))
        val tried = CopyOnWriteArrayList<EndpointKind>()
        val sink = FakeSink(last = null)
        val selector = selectorFor(dead, lan)
        client(dead, sink, selector = selector, latest = { endpoint ->
            tried += endpoint.kind
            // the hello of the dead public address fails like a refused connection would
            if (endpoint.kind == EndpointKind.PUBLIC) throw java.net.ConnectException("refused")
            77
        }).start()
        val hello = Json.parseToJsonElement(script.hellos.poll(5, TimeUnit.SECONDS)!!).jsonObject
        assertEquals("77", hello["data"]!!.jsonObject["last_seq"]!!.jsonPrimitive.content)
        assertEquals(listOf(EndpointKind.PUBLIC, EndpointKind.LAN), tried.toList())
        assertEquals(listOf(77L), sink.resets)
        assertEquals(EndpointKind.LAN, selector.candidates().first().kind) // REST follows the winner
    }

    @Test
    fun aTlsErrorOnTheFirstHelloDoesNotTryTheOtherEndpoint() {
        val a = server()
        val b = server()
        val tried = CopyOnWriteArrayList<EndpointKind>()
        client(a, FakeSink(last = null), selector = selectorFor(a, b), latest = { endpoint ->
            tried += endpoint.kind
            throw javax.net.ssl.SSLHandshakeException("bad certificate")
        }).start()
        eventually { tried.takeIf { it.isNotEmpty() } }
        Thread.sleep(150)
        assertTrue(tried.all { it == EndpointKind.PUBLIC }) // never the LAN address: TLS is not loosened
    }

    @Test
    fun droppedConnectionReconnectsWithTheNewLastSeq() {
        val server = server()
        val first = Script { ws, _ ->
            ws.send(envelope(1, "conversation.updated", """{"conversation_id":"c"}"""))
            ws.send(envelope(2, "conversation.updated", """{"conversation_id":"c"}"""))
            Thread.sleep(100)
            ws.cancel() // an abrupt drop, no close frame
        }
        val second = Script { ws, _ -> ws.send(envelope(3, "conversation.updated", """{"conversation_id":"c"}""")) }
        server.enqueue(MockResponse().withWebSocketUpgrade(first))
        server.enqueue(MockResponse().withWebSocketUpgrade(second))
        val sink = FakeSink(last = null)
        val client = client(server, sink, latest = { 0 })
        client.start()

        first.hellos.poll(5, TimeUnit.SECONDS)
        val hello2 = Json.parseToJsonElement(second.hellos.poll(5, TimeUnit.SECONDS)!!).jsonObject
        assertEquals("2", hello2["data"]!!.jsonObject["last_seq"]!!.jsonPrimitive.content)
        eventually { sink.applied.contains(3L).takeIf { it } }
        assertEquals(listOf(1L, 2L, 3L), sink.applied)
    }

    @Test
    fun close4403StopsReconnectingAndNeedsPairing() {
        val server = server()
        val script = Script { ws, _ -> ws.close(4403, "device_revoked") }
        server.enqueue(MockResponse().withWebSocketUpgrade(script))
        server.enqueue(MockResponse().withWebSocketUpgrade(script))
        val client = client(server, FakeSink(last = 1))
        client.start()
        runBlocking { withTimeout(5000) { client.state.first { it is ConnectionState.NeedsPairing } } }
        Thread.sleep(300) // several backoff periods
        assertEquals(1, server.requestCount)
        assertEquals(ConnectionState.NeedsPairing, client.state.value)
        client.start() // refused until the pairing is acknowledged
        Thread.sleep(150)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun anExpiredCertificateNeedsPairingWithoutConnecting() {
        val server = server()
        server.enqueue(MockResponse().withWebSocketUpgrade(Script { _, _ -> }))
        val client = EventsClient(
            http, selectorFor(server), FakeSink(last = 1), { 0 }, "0.1.0", scope,
            Backoff(baseMs = 20, maxMs = 40), certificateExpired = { true },
        )
        client.start()
        runBlocking { withTimeout(5000) { client.state.first { it is ConnectionState.NeedsPairing } } }
        assertTrue(client.expired.value)
        assertEquals(0, server.requestCount)
        client.acknowledgePairing()
        assertFalse(client.expired.value)
    }

    @Test
    fun close4401IsTheSameAsRevoked() {
        val server = server()
        server.enqueue(MockResponse().withWebSocketUpgrade(Script { ws, _ -> ws.close(4401, "unauthorized") }))
        val client = client(server, FakeSink(last = 1))
        client.start()
        runBlocking { withTimeout(5000) { client.state.first { it is ConnectionState.NeedsPairing } } }
    }

    @Test
    fun close4408ReconnectsAtOnce() {
        val server = server()
        val first = Script { ws, _ -> ws.close(4408, "overflow") }
        val second = Script { _, _ -> }
        server.enqueue(MockResponse().withWebSocketUpgrade(first))
        server.enqueue(MockResponse().withWebSocketUpgrade(second))
        val slow = Backoff(baseMs = 30_000, maxMs = 60_000)
        client(server, FakeSink(last = 3), backoff = slow).start()
        assertNotNull(first.hellos.poll(5, TimeUnit.SECONDS))
        assertNotNull(second.hellos.poll(5, TimeUnit.SECONDS)) // far sooner than the 30 s backoff
    }

    @Test
    fun aFailingSinkRebuildsTheConnectionAndReplays() {
        val server = server()
        val first = Script { ws, _ -> ws.send(envelope(6, "conversation.updated", """{"conversation_id":"c"}""")) }
        val second = Script { ws, _ -> ws.send(envelope(6, "conversation.updated", """{"conversation_id":"c"}""")) }
        server.enqueue(MockResponse().withWebSocketUpgrade(first))
        server.enqueue(MockResponse().withWebSocketUpgrade(second))
        val sink = FakeSink(last = 5, failOnSeq = 6)
        client(server, sink).start()
        assertNotNull(second.hellos.poll(5, TimeUnit.SECONDS))
        eventually { sink.applied.takeIf { it.isNotEmpty() } }
        assertEquals(listOf(6L), sink.applied)
    }

    @Test
    fun syncResetGoesToTheSinkAndGarbageIsSkipped() {
        val server = server()
        val script = Script { ws, _ ->
            ws.send("not json")
            ws.send(envelope(50, "sync.reset", """{"latest_seq":50}"""))
            ws.send(envelope(51, "run.status", """{"run_id":"r","assistant_message_id":"m","stage":"searching"}"""))
        }
        server.enqueue(MockResponse().withWebSocketUpgrade(script))
        val sink = FakeSink(last = 1)
        client(server, sink).start()
        eventually { sink.applied.takeIf { it.isNotEmpty() } }
        assertEquals(listOf(50L), sink.resets)
        assertEquals(listOf(51L), sink.applied)
    }

    @Test
    fun anUnreachableFirstEndpointFallsBackToTheOther() {
        val dead = server().also { it.shutdown() }
        val live = server()
        val script = Script { _, _ -> }
        live.enqueue(MockResponse().withWebSocketUpgrade(script))
        val winners = mutableListOf<EndpointKind>()
        val selector = EndpointSelector(scheme = "http", onWinner = { winners += it })
        selector.configure("127.0.0.1:${dead.port}", "127.0.0.1:${live.port}", null)
        val client = client(live, FakeSink(last = 1), selector = selector)
        client.start()
        assertNotNull(script.hellos.poll(5, TimeUnit.SECONDS))
        eventually { (client.state.value as? ConnectionState.Connected) }
        assertEquals(ConnectionState.Connected(EndpointKind.LAN), client.state.value)
        assertEquals(listOf(EndpointKind.LAN), winners)
        assertEquals(live.port, selector.current().port) // REST follows the winner
    }

    @Test
    fun stopClosesAndReportsOfflineWithLastSeen() {
        val server = server()
        val script = Script { _, _ -> }
        server.enqueue(MockResponse().withWebSocketUpgrade(script))
        val client = client(server, FakeSink(last = 1))
        client.start()
        assertNotNull(script.hellos.poll(5, TimeUnit.SECONDS))
        eventually { (client.state.value as? ConnectionState.Connected) }
        client.stop()
        val state = client.state.value as ConnectionState.Offline
        assertTrue(state.lastSeen != null)
    }

    @Test
    fun markNeedsPairingStopsTheLoop() {
        val server = server()
        val script = Script { _, _ -> }
        server.enqueue(MockResponse().withWebSocketUpgrade(script))
        val client = client(server, FakeSink(last = 1))
        client.start()
        assertNotNull(script.hellos.poll(5, TimeUnit.SECONDS))
        client.markNeedsPairing()
        assertEquals(ConnectionState.NeedsPairing, client.state.value)
        client.stop()
        assertEquals(ConnectionState.NeedsPairing, client.state.value)
        client.acknowledgePairing()
        assertEquals(ConnectionState.Offline(null), client.state.value)
    }

    @Test
    fun helloWithoutToolsIsTheP3Frame() {
        val server = server()
        val script = Script { _, _ -> }
        server.enqueue(MockResponse().withWebSocketUpgrade(script))
        client(server, FakeSink(last = 0)).start()
        assertEquals(
            """{"type":"hello","data":{"last_seq":0,"app_version":"0.1.0"}}""",
            script.hellos.poll(5, TimeUnit.SECONDS),
        )
    }

    @Test
    fun helloCarriesTheOfferedTools() {
        val server = server()
        val script = Script { _, _ -> }
        server.enqueue(MockResponse().withWebSocketUpgrade(script))
        val offer = Json.parseToJsonElement("""[{"name":"device.status","version":1,"decision":"auto"}]""")
            as JsonArray
        client(server, FakeSink(last = 0), tools = { offer }).start()
        val hello = Json.parseToJsonElement(script.hellos.poll(5, TimeUnit.SECONDS)!!).jsonObject
        assertEquals(offer, hello["data"]!!.jsonObject["tools"])
    }

    @Test
    fun refreshHelloReconnectsWithTheNewOffer() {
        val server = server()
        val first = Script { _, _ -> }
        val second = Script { _, _ -> }
        server.enqueue(MockResponse().withWebSocketUpgrade(first))
        server.enqueue(MockResponse().withWebSocketUpgrade(second))
        val none = JsonArray(emptyList())
        val offer = Json.parseToJsonElement("""[{"name":"device.time","version":1,"decision":"ask"}]""") as JsonArray
        val current = java.util.concurrent.atomic.AtomicReference(none)
        val client = client(server, FakeSink(last = 0), tools = { current.get() })
        client.start()
        assertNotNull(first.hellos.poll(5, TimeUnit.SECONDS))
        eventually { (client.state.value as? ConnectionState.Connected) }
        current.set(offer)
        client.refreshHello()
        val hello = Json.parseToJsonElement(second.hellos.poll(5, TimeUnit.SECONDS)!!).jsonObject
        assertEquals(offer, hello["data"]!!.jsonObject["tools"])
        eventually { (client.state.value as? ConnectionState.Connected) }
    }

    private val slow = Backoff(baseMs = 60_000, maxMs = 60_000, jitter = 0.0)

    @Test
    fun startWakesASleepingLoopAndTheBackoffStartsOver() {
        val dead = refusing()
        val sink = FakeSink(last = 0)
        val selector = selectorFor(dead)
        val client = client(dead, sink, backoff = slow, selector = selector)
        client.start()
        eventually { (client.state.value as? ConnectionState.Offline) }
        // the same address now has a server; without a wake-up the loop would sleep for a minute
        val live = MockWebServer().also { servers += it }
        live.start(dead.port)
        live.enqueue(MockResponse().withWebSocketUpgrade(Script { _, _ -> }))
        client.start()
        eventually(3000) { client.state.value.takeIf { it is ConnectionState.Connected } }
    }

    @Test
    fun aNetworkCallbackWakesTheLoopOnlyWhileItRuns() {
        val dead = refusing()
        val watcher = FakeWatcher()
        val client = client(dead, FakeSink(last = 0), backoff = slow, network = watcher)
        assertEquals(0, watcher.registered)
        client.start()
        assertEquals(1, watcher.registered)
        eventually { (client.state.value as? ConnectionState.Offline) }
        val live = MockWebServer().also { servers += it }
        live.start(dead.port)
        live.enqueue(MockResponse().withWebSocketUpgrade(Script { _, _ -> }))
        watcher.callback!!.invoke()
        eventually(3000) { client.state.value.takeIf { it is ConnectionState.Connected } }
        client.stop()
        assertEquals(1, watcher.unregistered)
    }

    @Test
    fun aNetworkThatComesUpDuringAnAttemptIsTriedRightAfterItFails() {
        val watcher = FakeWatcher()
        val attempts = java.util.concurrent.atomic.AtomicInteger()
        val stuck = kotlinx.coroutines.CompletableDeferred<Unit>()
        val client = EventsClient(
            http, selectorFor(refusing()), FakeSink(last = 0), { 0 }, "0.1.0", scope, slow, network = watcher,
            networkWakeCooldownMs = 60_000, beforeConnect = { if (attempts.incrementAndGet() == 1) stuck.await() },
        )
        client.start()
        eventually { attempts.get().takeIf { it == 1 } }
        watcher.callback!!.invoke() // the first attempt still hangs on the old network
        stuck.complete(Unit)
        eventually(3000) { attempts.get().takeIf { it == 2 } } // not after the minute of backoff
        Thread.sleep(300)
        assertEquals(2, attempts.get()) // and only once
    }

    @Test
    fun aFlappingNetworkWakesTheLoopOncePerCooldown() {
        val dead = refusing()
        val watcher = FakeWatcher()
        val attempts = java.util.concurrent.atomic.AtomicInteger()
        val sink = FakeSink(last = 0)
        val selector = selectorFor(dead)
        val client = EventsClient(
            http, selector, sink, { 0 }, "0.1.0", scope, slow, network = watcher, networkWakeCooldownMs = 60_000,
            beforeConnect = { attempts.incrementAndGet() },
        )
        client.start()
        eventually { attempts.get().takeIf { it == 1 } }
        eventually { (client.state.value as? ConnectionState.Offline) }
        val callback = watcher.callback!!
        repeat(10) { callback(); Thread.sleep(30) }
        eventually { attempts.get().takeIf { it >= 2 } }
        Thread.sleep(300)
        assertEquals(2, attempts.get()) // one wake-up got through, nine were absorbed by the cooldown
    }
}
