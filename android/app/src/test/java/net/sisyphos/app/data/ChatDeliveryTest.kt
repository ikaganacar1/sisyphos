package net.sisyphos.app.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import net.sisyphos.app.data.db.LocalStatus
import net.sisyphos.app.data.db.MessageEntity
import net.sisyphos.app.data.db.RunEntity
import net.sisyphos.app.net.api.SisyphosApi
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/** Findings 2, 3, 9 and the run cleanup of a REST snapshot, with a real MockWebServer like [RepositoriesTest]. */
class ChatDeliveryTest {
    private val server = MockWebServer()
    private val fakes = Fakes()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var api: SisyphosApi

    @Before
    fun setUp() {
        server.start()
        val client = OkHttpClient.Builder().callTimeout(java.time.Duration.ofSeconds(5)).build()
        api = SisyphosApi(client) { server.url("/") }
    }

    @After
    fun tearDown() {
        scope.cancel()
        server.shutdown()
    }

    private var connected = false

    private fun chat(inScope: CoroutineScope? = null, keys: ArrayDeque<String> = ArrayDeque(listOf("K1", "K2"))) =
        ChatRepository(
            api, fakes.tx, fakes.conversations, fakes.messages, fakes.runs, fakes.history, fakes.drafts,
            retryDelaysMs = listOf(10), pause = {}, newKey = { keys.removeFirst() },
            now = { "2026-12-22T10:00:00.000Z" }, scope = inScope, connected = { connected }, retryLaterMs = 100,
        )

    private fun accepted() = MockResponse().setResponseCode(202)
        .setBody("""{"run_id":"r1","user_message_id":"u1","assistant_message_id":"a1"}""")

    private fun sendingRow(key: String = "K1", web: Boolean = false) = MessageEntity(
        id = key, conversationId = "c1", role = "user", text = "soru", status = LocalStatus.SENDING, model = null,
        createdAt = "2026-12-22T10:00:00.000Z", clientMsgId = key, web = web,
    )

    private fun eventually(block: suspend () -> Boolean) = runBlocking {
        withTimeout(5_000) {
            while (!block()) delay(10)
        }
    }

    // ---- 2: resume and single flight ----

    @Test
    fun resumePendingDeliversWhatARestartLeftInSendingInTheSessionScope() {
        fakes.messages.rows.value = mapOf("K1" to sendingRow())
        server.enqueue(accepted())
        runBlocking { chat(scope).resumePending() }
        eventually { fakes.messages.rows.value["u1"] != null }
        assertEquals("done", fakes.messages.rows.value["u1"]!!.status)
        assertEquals(null, fakes.messages.rows.value["K1"])
        assertEquals("a1", fakes.runs.rows.value["r1"]!!.assistantMessageId)
    }

    @Test
    fun resumeAlsoRetriesANetworkFailureButNeverAServerRefusal() {
        // Measured live: the offline banner promises "Mesajlar bağlanınca gönderilir", but a message whose retries
        // ran out offline stayed "Gönderilemedi" after the connection came back.
        fakes.messages.rows.value = mapOf(
            "K1" to sendingRow().copy(status = LocalStatus.SEND_FAILED, errorCode = ChatRepository.NETWORK_ERROR),
            "K2" to sendingRow().copy(id = "K2", clientMsgId = "K2", status = LocalStatus.SEND_FAILED,
                errorCode = "conversation_busy"),
        )
        server.enqueue(accepted())
        runBlocking { chat(scope).resumePending() }
        eventually { fakes.messages.rows.value["u1"] != null }
        Thread.sleep(100)
        assertEquals(1, server.requestCount)
        assertEquals(LocalStatus.SEND_FAILED, fakes.messages.rows.value["K2"]!!.status)
    }

    @Test
    fun aResumeAndAResendOfTheSameKeyPostOnlyOnce() {
        fakes.messages.rows.value = mapOf("K1" to sendingRow())
        server.enqueue(accepted().setBodyDelay(300, TimeUnit.MILLISECONDS))
        server.enqueue(accepted()) // would be a duplicate POST
        val repo = chat(scope)
        runBlocking {
            repo.resumePending()
            repo.resend("K1")
            repo.resumePending()
        }
        eventually { fakes.messages.rows.value["u1"] != null }
        Thread.sleep(200)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun sendReturnsAtOnceAndDeliversOutsideTheCaller() {
        server.enqueue(accepted().setBodyDelay(200, TimeUnit.MILLISECONDS))
        val key = runBlocking { chat(scope).send("c1", "merhaba") }
        assertEquals("K1", key)
        assertEquals(LocalStatus.SENDING, fakes.messages.rows.value["K1"]!!.status) // the POST is still on its way
        eventually { fakes.messages.rows.value["u1"] != null }
    }

    // ---- 9: retry keeps the web choice ----

    @Test
    fun retryKeepsTheWebChoiceOfTheQuestionEvenWithoutSources() = runTest {
        fakes.messages.rows.value = mapOf(
            "u1" to sendingRow("u1", web = true).copy(status = "done", clientMsgId = null, runId = "r1"),
            "a1" to MessageEntity(
                "a1", "c1", "assistant", "", "error", "m", runId = "r1", createdAt = "2026-12-22T10:00:01.000Z",
            ),
        )
        server.enqueue(accepted())
        chat().retry("a1")
        assertTrue(server.takeRequest().body.readUtf8().contains("\"web\":true"))
    }

    // ---- 3: events that outran the 202 ----

    private fun detail(answerStatus: String, text: String) =
        """{"conversation":{"id":"c1","title":"T","created_at":"x","updated_at":"y"},"messages":[""" +
            """{"id":"a1","role":"assistant","text":"$text","status":"$answerStatus","run_id":"r1",""" +
            """"sources":[{"n":1,"title":"t","url":"https://x/","domain":"x"}],"created_at":"2026-12-22T10:00:01.000Z"}],""" +
            """"has_more":false}"""

    @Test
    fun aRunThatEndedBeforeThe202GetsItsFinalAnswerFromRest() = runTest {
        fakes.runs.upsert(RunEntity("r1", "", "a1", "done", "", "done")) // shadow written by run.done
        server.enqueue(accepted())
        server.enqueue(MockResponse().setBody("""{"id":"r1","state":"done","stage":"done","text_so_far":"tam cevap"}"""))
        server.enqueue(MockResponse().setBody(detail("done", "tam cevap")))
        chat().send("c1", "soru")
        assertEquals("POST", server.takeRequest().method)
        assertEquals("/api/v1/runs/r1", server.takeRequest().path)
        assertEquals("/api/v1/conversations/c1", server.takeRequest().path)
        val answer = fakes.messages.get("a1")!!
        assertEquals("done", answer.status)
        assertEquals("tam cevap", answer.text)
        assertEquals(1, decodeSources(answer.sourcesJson).size)
    }

    @Test
    fun aTerminalShadowNeverLeavesAPendingAnswerEvenWhenRestFails() = runTest {
        fakes.runs.upsert(RunEntity("r1", "", "a1", "error", "", "error"))
        server.enqueue(accepted())
        server.enqueue(MockResponse().setResponseCode(500))
        server.enqueue(MockResponse().setResponseCode(500))
        chat().send("c1", "soru")
        assertEquals("error", fakes.messages.get("a1")!!.status)
        assertEquals("u1", fakes.messages.get("u1")!!.id) // the send itself still succeeded, no second POST
        assertEquals(3, server.requestCount)
    }

    @Test
    fun aRunStillRunningAfterTheEarlyEventsGetsItsTextSoFar() = runTest {
        fakes.runs.upsert(RunEntity("r1", "", "a1", "generating", "", "running"))
        server.enqueue(accepted())
        server.enqueue(
            MockResponse().setBody(
                """{"id":"r1","state":"running","stage":"generating","text_so_far":"ilk kısım",""" +
                    """"sources":[{"n":1,"title":"t","url":"https://x/","domain":"x"}]}""",
            ),
        )
        chat().send("c1", "soru")
        val answer = fakes.messages.get("a1")!!
        assertEquals("pending", answer.status)
        assertEquals("ilk kısım", answer.text)
        assertEquals(1, decodeSources(answer.sourcesJson).size)
        assertEquals(2, server.requestCount) // no conversation reload while the run is not over
    }

    // ---- stale runs after a missed terminal event ----

    @Test
    fun theQuestionsDoneStatusDoesNotFinishTheRunningRun() = runTest {
        fakes.runs.upsert(RunEntity("r1", "c1", "a1", "loading_model", "Model yükleniyor.", "running"))
        server.enqueue(
            MockResponse().setBody(
                """{"conversation":{"id":"c1","title":"T","created_at":"x","updated_at":"y"},"messages":[""" +
                    """{"id":"u1","role":"user","text":"soru","status":"done","run_id":"r1","created_at":"2026-12-22T10:00:00.000Z"},""" +
                    """{"id":"a1","role":"assistant","text":"","status":"pending","run_id":"r1","created_at":"2026-12-22T10:00:00.001Z"}],""" +
                    """"has_more":false}""",
            ),
        )
        chat().refresh("c1")
        val run = fakes.runs.get("r1")!!
        assertEquals("running", run.state)
        assertEquals("loading_model", run.stage)
    }

    @Test
    fun aRestSnapshotWithAFinishedAnswerFinishesItsRunRow() = runTest {
        fakes.runs.upsert(RunEntity("r1", "c1", "a1", "generating", "", "running"))
        server.enqueue(MockResponse().setBody(detail("done", "bitti")))
        chat().refresh("c1")
        assertEquals("done", fakes.runs.get("r1")!!.state)
        assertEquals("done", fakes.runs.get("r1")!!.stage)
        assertFalse(fakes.runs.active().any())
        assertNotNull(fakes.messages.get("a1"))
    }

    // ---- order of queued messages ----

    private fun queued(id: String, conversation: String, at: String) = sendingRow(id).copy(
        conversationId = conversation, text = "text-$id", createdAt = at,
    )

    private fun postedTexts(count: Int): List<String> =
        List(count) { server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8() }

    @Test
    fun queuedMessagesOfOneConversationGoOutOneAtATimeOldestFirst() {
        fakes.messages.rows.value = mapOf(
            "K1" to queued("K1", "c1", "2026-12-22T10:00:00.000Z"),
            "K2" to queued("K2", "c1", "2026-12-22T10:00:00.001Z"),
        )
        // the first answer is slow: with parallel sends the second POST would overtake it
        server.enqueue(accepted().setBodyDelay(300, TimeUnit.MILLISECONDS))
        server.enqueue(MockResponse().setResponseCode(202)
            .setBody("""{"run_id":"r2","user_message_id":"u2","assistant_message_id":"a2"}"""))
        runBlocking { chat(scope).resumePending() }
        val bodies = postedTexts(2)
        assertTrue(bodies[0], bodies[0].contains("text-K1"))
        assertTrue(bodies[1], bodies[1].contains("text-K2"))
        eventually { fakes.messages.rows.value["u2"] != null }
    }

    @Test
    fun aMessageThatFailedOnTheNetworkHoldsBackOnlyTheLaterOnesOfItsConversation() {
        fakes.messages.rows.value = mapOf(
            "K1" to queued("K1", "c1", "2026-12-22T10:00:00.000Z"),
            "K2" to queued("K2", "c1", "2026-12-22T10:00:00.001Z"),
            "K3" to queued("K3", "c2", "2026-12-22T10:00:00.002Z"),
        )
        // conversation c1 has no network: its POSTs fail with an IOException before they leave the phone
        api = SisyphosApi(
            OkHttpClient.Builder().addInterceptor { chain ->
                if (chain.request().url.encodedPath.contains("/c1/")) throw java.io.IOException("offline")
                chain.proceed(chain.request())
            }.build(),
        ) { server.url("/") }
        server.enqueue(MockResponse().setResponseCode(202)
            .setBody("""{"run_id":"r3","user_message_id":"u3","assistant_message_id":"a3"}"""))
        runBlocking { chat(scope).resumePending() }
        eventually { fakes.messages.rows.value["u3"] != null && fakes.messages.rows.value["K1"]!!.status == LocalStatus.SEND_FAILED }
        Thread.sleep(100)
        assertEquals(LocalStatus.SENDING, fakes.messages.rows.value["K2"]!!.status) // never posted past K1
        assertEquals(1, server.requestCount) // only K3 reached the server
    }

    @Test
    fun aQueueThatFailedWhileTheEventConnectionStayedUpIsTriedAgain() {
        fakes.messages.rows.value = mapOf("K1" to sendingRow())
        connected = true
        repeat(2) { server.enqueue(MockResponse().setResponseCode(502)) } // the first try and its one quick retry
        server.enqueue(accepted())
        runBlocking { chat(scope).resumePending() }
        eventually { fakes.messages.rows.value["u1"] != null } // nothing reconnected, and it still arrived
        assertEquals(3, server.requestCount)
    }

    @Test
    fun withoutAnEventConnectionTheQueueWaitsForTheReconnect() {
        fakes.messages.rows.value = mapOf("K1" to sendingRow())
        repeat(2) { server.enqueue(MockResponse().setResponseCode(502)) }
        server.enqueue(accepted())
        runBlocking { chat(scope).resumePending() }
        eventually { fakes.messages.rows.value["K1"]?.status == LocalStatus.SEND_FAILED }
        Thread.sleep(500)
        assertEquals(2, server.requestCount) // no polling into a dead network
    }

    @Test
    fun aRefusedMessageDoesNotHoldBackTheNextOne() {
        fakes.messages.rows.value = mapOf(
            "K1" to queued("K1", "c1", "2026-12-22T10:00:00.000Z"),
            "K2" to queued("K2", "c1", "2026-12-22T10:00:00.001Z"),
        )
        server.enqueue(MockResponse().setResponseCode(409).setBody("""{"error":{"code":"conversation_busy","message":"Meşgul"}}"""))
        server.enqueue(MockResponse().setResponseCode(202)
            .setBody("""{"run_id":"r2","user_message_id":"u2","assistant_message_id":"a2"}"""))
        runBlocking { chat(scope).resumePending() }
        eventually { fakes.messages.rows.value["u2"] != null }
        assertEquals(LocalStatus.SEND_FAILED, fakes.messages.rows.value["K1"]!!.status)
    }

    // ---- the owner takes back a message the server did not accept ----

    @Test
    fun discardDropsAMessageThatFailedOrWaitsButNotAnAcceptedOneAndSaysWhatItDid() {
        fakes.messages.rows.value = mapOf(
            "F" to sendingRow("F").copy(status = LocalStatus.SEND_FAILED, errorCode = "model_not_found"),
            "S" to sendingRow("S"),
            "u1" to sendingRow("u1").copy(status = "done", clientMsgId = null),
        )
        val results = runBlocking {
            listOf(chat().discard("F"), chat().discard("S"), chat().discard("u1"), chat().discard("missing"))
        }
        assertEquals(listOf(true, true, false, false), results)
        assertEquals(setOf("u1"), fakes.messages.rows.value.keys)
    }

    private fun networkFailed(id: String, at: String) = queued(id, "c1", at).copy(
        status = LocalStatus.SEND_FAILED, errorCode = ChatRepository.NETWORK_ERROR,
    )

    private fun acceptedAs(n: Int) = MockResponse().setResponseCode(202)
        .setBody("""{"run_id":"r$n","user_message_id":"u$n","assistant_message_id":"a$n"}""")

    @Test
    fun aResendOfTheFailedMessageGoesOnWithTheOnesWaitingBehindIt() {
        fakes.messages.rows.value = mapOf(
            "K1" to networkFailed("K1", "2026-12-22T10:00:00.000Z"),
            "K2" to queued("K2", "c1", "2026-12-22T10:00:00.001Z"),
        )
        server.enqueue(acceptedAs(1))
        server.enqueue(acceptedAs(2))
        runBlocking { chat(scope).resend("K1") }
        eventually { fakes.messages.rows.value["u1"] != null && fakes.messages.rows.value["u2"] != null }
        assertEquals(2, server.requestCount)
    }

    @Test
    fun discardingTheFailedMessageReleasesTheOnesWaitingBehindIt() {
        fakes.messages.rows.value = mapOf(
            "K1" to networkFailed("K1", "2026-12-22T10:00:00.000Z"),
            "K2" to queued("K2", "c1", "2026-12-22T10:00:00.001Z"),
        )
        server.enqueue(acceptedAs(2))
        assertTrue(runBlocking { chat(scope).discard("K1") })
        eventually { fakes.messages.rows.value["u2"] != null }
        assertEquals(null, fakes.messages.rows.value["K1"])
    }

    @Test
    fun aWaitingMessageCanBeDiscardedWhileTheFailedOneStays() {
        fakes.messages.rows.value = mapOf(
            "K1" to networkFailed("K1", "2026-12-22T10:00:00.000Z"),
            "K2" to queued("K2", "c1", "2026-12-22T10:00:00.001Z"),
        )
        assertTrue(runBlocking { chat().discard("K2") })
        assertEquals(setOf("K1"), fakes.messages.rows.value.keys)
    }

    @Test
    fun aGatewayThatCannotAnswerRightNowCountsAsNoNetworkAndKeepsItsText() {
        for (status in listOf(429, 502, 503, 504)) {
            fakes.messages.rows.value = mapOf(
                "K1" to queued("K1", "c1", "2026-12-22T10:00:00.000Z"),
                "K2" to queued("K2", "c1", "2026-12-22T10:00:00.001Z"),
            )
            val before = server.requestCount
            server.enqueue(MockResponse().setResponseCode(status).setBody("<html>Bad Gateway</html>"))
            server.enqueue(MockResponse().setResponseCode(status).setBody("<html>Bad Gateway</html>"))
            runBlocking { chat().resumePending() }
            eventually { fakes.messages.rows.value["K1"]!!.status == LocalStatus.SEND_FAILED }
            val failed = fakes.messages.rows.value["K1"]!!
            assertEquals("$status", ChatRepository.NETWORK_ERROR, failed.errorCode)
            assertEquals("HTTP $status", failed.errorMessage) // the server's own text stays for the screen
            assertEquals(LocalStatus.SENDING, fakes.messages.rows.value["K2"]!!.status) // nothing posted past it
            assertEquals(2, server.requestCount - before) // one retry, as for a network error, no storm
        }
    }

    @Test
    fun aRealRefusalIsStillFinal() {
        fakes.messages.rows.value = mapOf("K1" to queued("K1", "c1", "2026-12-22T10:00:00.000Z"))
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"code":"bad_request","message":"x"}}"""))
        runBlocking { chat().resumePending() }
        assertEquals("bad_request", fakes.messages.rows.value["K1"]!!.errorCode)
        assertEquals(1, server.requestCount)
    }
}
