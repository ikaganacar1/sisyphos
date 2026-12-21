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
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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

    private class FakeSink(var last: Long = 0, var failOnSeq: Long? = null) : EventSink {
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

        override suspend fun reset(latestSeq: Long) {
            resets += latestSeq
            last = latestSeq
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
        latest: suspend () -> Long = { 0 },
    ) = EventsClient(http, selector, sink, latest, "0.1.0", scope, backoff)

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
            ws.send(envelope(10, "tool.proposal"))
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
        val sink = FakeSink(last = 0)
        client(server, sink, latest = { 4242 }).start()
        val hello = Json.parseToJsonElement(script.hellos.poll(5, TimeUnit.SECONDS)!!).jsonObject
        assertEquals("4242", hello["data"]!!.jsonObject["last_seq"]!!.jsonPrimitive.content)
        assertEquals(listOf(4242L), sink.resets)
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
        val sink = FakeSink(last = 0)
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
}
