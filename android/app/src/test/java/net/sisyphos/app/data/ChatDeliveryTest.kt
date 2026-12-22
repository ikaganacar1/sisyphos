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

    private fun chat(inScope: CoroutineScope? = null, keys: ArrayDeque<String> = ArrayDeque(listOf("K1", "K2"))) =
        ChatRepository(
            api, fakes.tx, fakes.conversations, fakes.messages, fakes.runs, fakes.history,
            retryDelaysMs = listOf(10), pause = {}, newKey = { keys.removeFirst() },
            now = { "2026-12-22T10:00:00.000Z" }, scope = inScope,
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
}
