package net.sisyphos.app.data

import java.net.SocketTimeoutException
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import net.sisyphos.app.data.db.LocalStatus
import net.sisyphos.app.net.api.ApiException
import net.sisyphos.app.net.api.SisyphosApi
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import net.sisyphos.app.data.db.RunEntity
import org.junit.Test

class RepositoriesTest {
    private val server = MockWebServer()
    private val fakes = Fakes()
    private val keys = ArrayDeque(listOf("KEY1", "KEY2", "KEY3"))
    private val pauses = mutableListOf<Long>()
    private val deleted = DeletedConversations()
    private lateinit var chat: ChatRepository
    private lateinit var convs: ConversationsRepository

    @Before
    fun setUp() {
        server.start()
        val client = OkHttpClient.Builder().callTimeout(java.time.Duration.ofSeconds(5)).build()
        val api = SisyphosApi(client) { server.url("/") }
        chat = ChatRepository(
            api, fakes.tx, fakes.conversations, fakes.messages, fakes.runs, fakes.history, fakes.drafts,
            retryDelaysMs = listOf(10, 20), pause = { pauses += it }, newKey = { keys.removeFirst() },
            now = { "2026-12-22T10:00:00Z" }, deleted = deleted,
        )
        convs = ConversationsRepository(
            api, fakes.tx, fakes.conversations, fakes.messages, fakes.runs, fakes.journal, fakes.history, fakes.drafts,
            deleted,
        )
    }

    @After
    fun tearDown() = server.shutdown()

    private fun accepted(run: String = "r1", user: String = "u1", assistant: String = "a1") = MockResponse()
        .setResponseCode(202)
        .setBody("""{"run_id":"$run","user_message_id":"$user","assistant_message_id":"$assistant"}""")

    private fun error(status: Int, code: String) =
        MockResponse().setResponseCode(status).setBody("""{"error":{"code":"$code","message":"x"}}""")

    private fun bodyOf(request: okhttp3.mockwebserver.RecordedRequest): JsonObject =
        Json.parseToJsonElement(request.body.readUtf8()) as JsonObject

    @Test
    fun theSendAnswerKeepsTheStageThatEventsAlreadyWrote() = runTest {
        fakes.runs.upsert(RunEntity("r1", "", "a1", "loading_model", "Model yükleniyor.", "running"))
        server.enqueue(accepted())
        chat.send("c1", "resim", model = "m")
        val run = fakes.runs.get("r1")!!
        assertEquals("c1", run.conversationId)
        assertEquals("loading_model", run.stage)
        assertEquals("Model yükleniyor.", run.detail)
    }

    @Test
    fun sendRetriesANetworkErrorWithTheSameKey() = runTest {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        server.enqueue(accepted())
        chat.send("c1", "merhaba", model = "qwen", web = true)

        val first = bodyOf(server.takeRequest())
        val second = bodyOf(server.takeRequest())
        assertEquals("KEY1", first["client_msg_id"]!!.jsonPrimitive.content)
        assertEquals(first, second) // the whole request is the idempotency scope
        assertEquals(listOf(10L), pauses)
        // the pending row is swapped for the server rows
        assertNull(fakes.messages.get("KEY1"))
        val user = fakes.messages.get("u1")!!
        assertEquals("merhaba", user.text)
        assertEquals("done", user.status)
        assertEquals("r1", user.runId)
        assertTrue(user.web)
        val answer = fakes.messages.get("a1")!!
        assertEquals("pending", answer.status)
        assertEquals("qwen", answer.model)
        assertEquals("a1", fakes.runs.get("r1")!!.assistantMessageId)
    }

    @Test
    fun sendGivesUpAfterTheRetriesAndKeepsTheDraftForAResendWithTheSameKey() = runTest {
        repeat(3) { server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)) }
        val id = chat.send("c1", "merhaba")
        assertEquals(3, server.requestCount)
        val failed = fakes.messages.get(id)!!
        assertEquals(LocalStatus.SEND_FAILED, failed.status)
        assertEquals(ChatRepository.NETWORK_ERROR, failed.errorCode)
        assertEquals("merhaba", failed.text)

        server.enqueue(accepted())
        chat.resend(id)
        repeat(3) { server.takeRequest() }
        assertEquals("KEY1", bodyOf(server.takeRequest())["client_msg_id"]!!.jsonPrimitive.content)
        assertNull(fakes.messages.get(id))
        assertEquals("done", fakes.messages.get("u1")!!.status)
    }

    @Test
    fun aRefusedSendIsNotRetried() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(422).setBody("""{"error":{"code":"empty_message","message":"Boş"}}"""),
        )
        val id = chat.send("c1", " ")
        assertEquals(1, server.requestCount)
        val row = fakes.messages.get(id)!!
        assertEquals(LocalStatus.SEND_FAILED, row.status)
        assertEquals("empty_message", row.errorCode)
    }

    @Test
    fun retryAfterAFailedRunIsANewMessageWithANewKey() = runTest {
        server.enqueue(accepted())
        chat.send("c1", "soru", model = "qwen")
        server.takeRequest()
        fakes.messages.upsert(fakes.messages.get("a1")!!.copy(status = "error", errorCode = "stream_interrupted"))

        server.enqueue(accepted(run = "r2", user = "u2", assistant = "a2"))
        val newId = chat.retry("a1")
        assertEquals("KEY2", newId)
        val body = bodyOf(server.takeRequest())
        assertEquals("KEY2", body["client_msg_id"]!!.jsonPrimitive.content)
        assertEquals("soru", body["text"]!!.jsonPrimitive.content)
        assertEquals("qwen", body["model"]!!.jsonPrimitive.content)
        assertNotEquals("KEY1", "KEY2")
        assertEquals("a2", fakes.runs.get("r2")!!.assistantMessageId)
    }

    @Test
    fun eventsThatOutrunThePostResponseAreNotClobbered() = runTest {
        server.enqueue(accepted())
        // the first delta already wrote the answer text before the response was processed
        fakes.messages.upsert(
            net.sisyphos.app.data.db.MessageEntity(
                "a1", "c1", "assistant", "kısmi", "pending", null, runId = "r1", createdAt = "2026-12-22T10:00:00Z",
            ),
        )
        chat.send("c1", "soru")
        assertEquals("kısmi", fakes.messages.get("a1")!!.text)
    }

    @Test
    fun refreshKeepsALongerStreamingTextAndTheFinishReason() = runTest {
        fakes.messages.upsert(
            net.sisyphos.app.data.db.MessageEntity(
                "a1", "c1", "assistant", "uzun yerel metin", "pending", null, createdAt = "2026-12-22T10:00:00Z",
            ),
        )
        server.enqueue(
            MockResponse().setBody(
                """{"conversation":{"id":"c1","title":"T","created_at":"x","updated_at":"y"},"messages":[""" +
                    """{"id":"a1","role":"assistant","text":"uzun","status":"pending",""" +
                    """"created_at":"2026-12-22T10:00:00Z"},""" +
                    """{"id":"u0","role":"user","text":"s","status":"done","created_at":"2026-12-22T09:59:00Z"}],""" +
                    """"has_more":true}""",
            ),
        )
        assertTrue(chat.refresh("c1"))
        assertEquals("uzun yerel metin", fakes.messages.get("a1")!!.text)
        assertEquals("s", fakes.messages.get("u0")!!.text)
        assertEquals("T", fakes.conversations.get("c1")!!.title)
        assertEquals("u0", fakes.messages.oldestServerId("c1"))
    }

    @Test
    fun loadOlderUsesTheOldestServerMessageAsCursorAndSkipsPendingDrafts() = runTest {
        server.enqueue(accepted())
        chat.send("c1", "bekleyen")
        fakes.messages.upsert(
            net.sisyphos.app.data.db.MessageEntity(
                "m5", "c1", "user", "x", "done", null, createdAt = "2026-12-22T09:00:00Z",
            ),
        )
        server.enqueue(MockResponse().setBody(
            """{"conversation":{"id":"c1","title":"T"},"messages":[],"has_more":false}""",
        ))
        server.takeRequest()
        assertEquals(false, chat.loadOlder("c1"))
        assertEquals("/api/v1/conversations/c1?before=m5", server.takeRequest().path)
    }

    @Test
    fun cancelIgnoresAFinishedRunButNotOtherErrors() = runTest {
        server.enqueue(error(409, "run_finished"))
        chat.cancel("r1")
        server.enqueue(error(404, "run_not_found"))
        try {
            chat.cancel("r1")
            fail("expected ApiException")
        } catch (e: ApiException) {
            assertEquals("run_not_found", e.code)
        }
    }

    @Test
    fun conversationRefreshDropsRowsTheServerNoLongerListsInsideTheWindow() = runTest {
        fun conv(id: String, updated: String) =
            net.sisyphos.app.data.db.ConversationEntity(id, id, null, "t", updated)
        fakes.conversations.upsertAll(
            listOf(conv("old", "2026-01-01"), conv("gone", "2026-12-22"), conv("keep", "2026-12-21")),
        )
        server.enqueue(
            MockResponse().setBody(
                """{"items":[{"id":"keep","title":"K","updated_at":"2026-12-21"}],"next_cursor":"CUR"}""",
            ),
        )
        convs.refresh()
        val ids = fakes.conversations.rows.value.keys
        assertEquals(setOf("old", "keep"), ids) // "old" is outside the window of the first page
        assertEquals("CUR", convs.nextCursor.value)

        server.enqueue(MockResponse().setBody("""{"items":[{"id":"older","title":"O","updated_at":"2026-01-02"}]}"""))
        convs.loadMore()
        server.takeRequest() // the refresh
        assertEquals("/api/v1/conversations?cursor=CUR", server.takeRequest().path)
        assertNull(convs.nextCursor.value)
        assertTrue("older" in fakes.conversations.rows.value)
    }

    @Test
    fun refreshKeepsConversationsWithUnsentMessages() = runTest {
        fun conv(id: String) = net.sisyphos.app.data.db.ConversationEntity(id, id, null, "t", "2026-12-22")
        fakes.conversations.upsertAll(listOf(conv("mine"), conv("failed"), conv("gone")))
        fakes.messages.upsert(
            net.sisyphos.app.data.db.MessageEntity("k1", "mine", "user", "x", LocalStatus.SENDING, null, createdAt = "t"),
        )
        fakes.messages.upsert(
            net.sisyphos.app.data.db.MessageEntity("k2", "failed", "user", "x", LocalStatus.SEND_FAILED, null, createdAt = "t"),
        )
        server.enqueue(MockResponse().setBody("""{"items":[]}"""))
        convs.refresh()
        assertEquals(setOf("mine", "failed"), fakes.conversations.rows.value.keys)
        assertTrue(fakes.messages.get("k1") != null)
    }

    @Test
    fun refreshKeepsAConversationCreatedWhileItsRequestWasInFlight() = runTest {
        // The list answer is produced before the server knows "new1"; creating it finishes before the refresh does.
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse =
                if (request.method == "GET") {
                    MockResponse().setBody("""{"items":[]}""").setBodyDelay(500, java.util.concurrent.TimeUnit.MILLISECONDS)
                } else {
                    MockResponse().setResponseCode(201).setBody(
                        """{"id":"new1","title":"t","created_at":"2026-12-22T10:00:00Z","updated_at":"2026-12-22T10:00:00Z"}""",
                    )
                }
        }
        val refresh = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).async { convs.refresh() }
        Thread.sleep(150) // the GET is on its way
        convs.create()
        refresh.await()
        assertTrue("new1" in fakes.conversations.rows.value)
        // The next refresh no longer protects it: the server lists nothing, so it goes.
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest) =
                MockResponse().setBody("""{"items":[]}""")
        }
        convs.refresh()
        assertTrue("new1" !in fakes.conversations.rows.value)
    }

    @Test
    fun deleteHidesFirstAndRestoresWhenTheServerRefuses() = runTest {
        fakes.conversations.upsert(net.sisyphos.app.data.db.ConversationEntity("c1", "T", null, "t", "u"))
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        try {
            convs.delete("c1")
            fail("expected IOException")
        } catch (_: java.io.IOException) {
        }
        assertEquals(false, fakes.conversations.get("c1")!!.deleted)

        fakes.messages.upsert(
            net.sisyphos.app.data.db.MessageEntity("m", "c1", "user", "x", "done", null, createdAt = "t"),
        )
        server.enqueue(MockResponse().setResponseCode(204))
        convs.delete("c1")
        assertNull(fakes.conversations.get("c1"))
        assertNull(fakes.messages.get("m"))
    }

    private fun journalRow(id: String, conversation: String) = net.sisyphos.app.data.db.JournalEntity(
        proposalId = id, runId = "r", conversationId = conversation, assistantMessageId = "a", tool = "device.time",
        argsJson = "{}", risk = "low", reason = "", forcedAsk = false, state = "received", receivedAt = 1,
        deadlineAt = 2, updatedAt = 1,
    )

    @Test
    fun aFirstPageWithoutMoreMarksTheHistoryComplete() = runTest {
        server.enqueue(MockResponse().setBody("""{"conversation":{"id":"c1","title":"T"},"messages":[],"has_more":false}"""))
        chat.refresh("c1")
        assertTrue(fakes.history.isComplete("c1"))
    }

    @Test
    fun aPageWithMoreDoesNotMarkTheHistoryComplete() = runTest {
        server.enqueue(MockResponse().setBody("""{"conversation":{"id":"c1","title":"T"},"messages":[],"has_more":true}"""))
        chat.refresh("c1")
        assertEquals(false, fakes.history.isComplete("c1"))
    }

    @Test
    fun reachingTheOldestPageMarksTheHistoryComplete() = runTest {
        fakes.messages.upsert(
            net.sisyphos.app.data.db.MessageEntity("m5", "c1", "user", "x", "done", null, createdAt = "2026-12-22T09:00:00Z"),
        )
        server.enqueue(MockResponse().setBody("""{"conversation":{"id":"c1","title":"T"},"messages":[],"has_more":true}"""))
        chat.refresh("c1")
        assertEquals(false, fakes.history.isComplete("c1"))
        server.enqueue(MockResponse().setBody("""{"conversation":{"id":"c1","title":"T"},"messages":[],"has_more":false}"""))
        chat.loadOlder("c1")
        assertTrue(fakes.history.isComplete("c1"))
    }

    @Test
    fun sendWithToolsKeepsTheFlagForTheRetry() = runTest {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        server.enqueue(accepted())
        chat.send("c1", "saat kaç", model = "qwen", tools = true)
        assertEquals("true", bodyOf(server.takeRequest())["tools"]!!.jsonPrimitive.content)
        assertEquals("true", bodyOf(server.takeRequest())["tools"]!!.jsonPrimitive.content) // the resend
    }

    @Test
    fun aSendWithoutToolsHasNoToolsKey() = runTest {
        server.enqueue(accepted())
        chat.send("c1", "merhaba")
        assertTrue("tools" !in bodyOf(server.takeRequest()))
    }

    @Test
    fun deleteRemovesJournalRowsAndTheMark() = runTest {
        fakes.conversations.upsert(net.sisyphos.app.data.db.ConversationEntity("c1", "T", null, "t", "u"))
        fakes.journal.insertIgnore(journalRow("p1", "c1"))
        fakes.journal.insertIgnore(journalRow("p2", "other"))
        fakes.history.insert(net.sisyphos.app.data.db.HistoryMarkEntity("c1"))
        server.enqueue(MockResponse().setResponseCode(204))
        convs.delete("c1")
        assertEquals(setOf("p2"), fakes.journal.rows.value.keys)
        assertEquals(false, fakes.history.isComplete("c1"))
    }

    @Test
    fun purgeRemovesJournalRowsAndTheMark() = runTest {
        fakes.conversations.upsert(net.sisyphos.app.data.db.ConversationEntity("gone", "T", null, "t", "2026-12-22"))
        fakes.journal.insertIgnore(journalRow("p1", "gone"))
        fakes.history.insert(net.sisyphos.app.data.db.HistoryMarkEntity("gone"))
        server.enqueue(MockResponse().setBody("""{"items":[]}"""))
        convs.refresh()
        assertTrue(fakes.journal.rows.value.isEmpty())
        assertEquals(false, fakes.history.isComplete("gone"))
    }

    @Test
    fun retryAfterARestReloadKeepsTheToolsFlag() = runTest {
        // run.error always reloads the conversation over REST; the reload must not reset the client-only flags
        server.enqueue(accepted())
        chat.send("c1", "saat kaç", tools = true, external = true)
        server.takeRequest()
        server.enqueue(
            MockResponse().setBody(
                """{"conversation":{"id":"c1","title":"T"},"messages":[""" +
                    """{"id":"u1","role":"user","text":"saat kaç","status":"done","run_id":"r1","created_at":"2026-12-22T10:00:00Z"},""" +
                    """{"id":"a1","role":"assistant","text":"","status":"error","run_id":"r1","created_at":"2026-12-22T10:00:01Z"}],""" +
                    """"has_more":false}""",
            ),
        )
        chat.refresh("c1")
        server.takeRequest()
        server.enqueue(accepted("r2", "u2", "a2"))
        chat.retry("a1")
        val body = bodyOf(server.takeRequest())
        assertEquals("true", body["tools"]!!.jsonPrimitive.content)
        assertEquals("true", body["external"]!!.jsonPrimitive.content)
    }

    @Test
    fun externalIsLeftOutOfTheRequestWhenFalse() = runTest {
        server.enqueue(accepted())
        chat.send("c1", "merhaba")
        assertTrue("external" !in bodyOf(server.takeRequest()))
    }

    @Test
    fun aListAnswerDoesNotPurgeAConversationReloadedWhileItWasInFlight() = runTest {
        fun conv(id: String, updated: String) =
            net.sisyphos.app.data.db.ConversationEntity(id, id, null, "t", updated)
        // "deep" lies beyond the first page; a send in it reloads it with a newer updated_at while the list is on its way
        fakes.conversations.upsertAll(listOf(conv("deep", "2026-01-01"), conv("top", "2026-12-21")))
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest) = MockResponse().setBody(
                """{"items":[{"id":"top","title":"K","updated_at":"2026-12-21"}],"next_cursor":"CUR"}""",
            ).setBodyDelay(500, java.util.concurrent.TimeUnit.MILLISECONDS)
        }
        val refresh = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).async { convs.refresh() }
        Thread.sleep(150)
        fakes.conversations.upsert(conv("deep", "2026-12-22T10:00:00Z"))
        refresh.await()
        assertTrue("deep" in fakes.conversations.rows.value)
    }

    @Test
    fun aMonitorSnapshotTellsTheNotifierWhichAlertsAreOpen() = runTest {
        val api = SisyphosApi(OkHttpClient(), { server.url("/") })
        val told = mutableListOf<Set<String>>()
        server.enqueue(
            MockResponse().setBody(
                """{"alerts":[{"alert_id":"a1","level":"warning","title":"t","body":"b"}],"sampled_at":"2026-12-22T10:00:00Z"}""",
            ),
        )
        MonitorRepository(api, AlertsState()) { told += it }.refresh()
        assertEquals(listOf(setOf("a1")), told)
    }

    @Test
    fun aChatScreenClearsTheOpenMarkerOnlyWhileItIsStillItsOwn() {
        chat.markOpen("A")
        chat.markOpen("B") // a new chat opened on top of A
        chat.clearOpen("A") // A's late pause must not wipe B
        assertEquals("B", chat.openConversationId)
        chat.clearOpen("B")
        assertNull(chat.openConversationId)
    }

    @Test
    fun aSnapshotBeforeTheFirstSamplingCancelsNothingAndKeepsTheAlerts() = runTest {
        val api = SisyphosApi(OkHttpClient(), { server.url("/") })
        val told = mutableListOf<Set<String>>()
        val state = AlertsState()
        server.enqueue(MockResponse().setBody("""{"alerts":[{"alert_id":"a1","level":"warning","title":"t","body":"b"}],"sampled_at":"2026-12-22T10:00:00Z"}"""))
        server.enqueue(MockResponse().setBody("""{"alerts":[]}""")) // a gateway that just restarted: not sampled yet
        val repo = MonitorRepository(api, state) { told += it }
        repo.refresh()
        repo.refresh()
        assertEquals(listOf(setOf("a1")), told) // the empty, unsampled list told the notifier nothing
    }

    // ---- a deletion that overtakes an answer under way ----

    private fun convJson(id: String) = """{"id":"$id","title":"t","created_at":"2026-12-22T10:00:00Z","updated_at":"2026-12-22T10:00:00Z"}"""

    @Test
    fun aListAnswerAfterTheDeletionDoesNotBringTheConversationBack() = runTest {
        deleted.mark("c1")
        server.enqueue(MockResponse().setBody("""{"items":[${convJson("c1")},${convJson("c2")}],"next_cursor":"x"}"""))
        convs.refresh()
        assertEquals(setOf("c2"), fakes.conversations.rows.value.keys)
        server.enqueue(MockResponse().setBody("""{"items":[${convJson("c1")},${convJson("c3")}],"next_cursor":null}"""))
        convs.loadMore()
        assertEquals(setOf("c2", "c3"), fakes.conversations.rows.value.keys)
    }

    @Test
    fun aReloadAfterTheDeletionDoesNotWriteTheMessagesBack() = runTest {
        deleted.mark("c1")
        server.enqueue(
            MockResponse().setBody(
                """{"conversation":${convJson("c1")},"messages":[{"id":"m1","role":"user","text":"s","status":"done",""" +
                    """"created_at":"2026-12-22T09:59:00Z"}],"has_more":false}""",
            ),
        )
        chat.refresh("c1")
        assertNull(fakes.conversations.get("c1"))
        assertNull(fakes.messages.get("m1"))
    }

    @Test
    fun aPostAcceptedAfterTheDeletionMovesTheTextToTheNewChatInsteadOfBringingTheConversationBack() = runTest {
        server.enqueue(accepted())
        fakes.messages.upsert(
            net.sisyphos.app.data.db.MessageEntity(
                "K9", "c1", "user", "yolda", LocalStatus.SENDING, null, createdAt = "t", clientMsgId = "K9", external = true,
            ),
        )
        deleted.mark("c1") // conversation.deleted arrived while the POST was on its way
        chat.resend("K9")
        assertNull(fakes.messages.get("K9"))
        assertNull(fakes.messages.get("u1"))
        assertNull(fakes.runs.get("r1"))
        assertEquals("yolda", fakes.drafts.get("")!!.text)
        assertTrue(fakes.drafts.get("")!!.external)
    }

    @Test
    fun aDeletionThatAlreadyMovedTheTextIsNotFollowedByASecondCopy() = runTest {
        fakes.messages.upsert(
            net.sisyphos.app.data.db.MessageEntity(
                "K9", "c1", "user", "yolda", LocalStatus.SENDING, null, createdAt = "t", clientMsgId = "K9",
            ),
        )
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            // conversation.deleted is applied by the sink while the POST waits for its answer
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                kotlinx.coroutines.runBlocking {
                    deleted.mark("c1")
                    fakes.drafts.upsert(net.sisyphos.app.data.db.DraftEntity("", "yolda", false, 1))
                    fakes.messages.deleteByConversation("c1")
                }
                return accepted()
            }
        }
        chat.resend("K9")
        assertEquals("yolda", fakes.drafts.get("")!!.text)
        assertNull(fakes.messages.get("u1"))
    }

    @Test
    fun aPostThatFailsAfterTheDeletionDoesNotBringTheRowBack() = runTest {
        fakes.messages.upsert(
            net.sisyphos.app.data.db.MessageEntity(
                "K9", "c1", "user", "yolda", LocalStatus.SENDING, null, createdAt = "t", clientMsgId = "K9",
            ),
        )
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                kotlinx.coroutines.runBlocking {
                    deleted.mark("c1")
                    fakes.messages.deleteByConversation("c1")
                }
                return error(503, "busy") // counts as "did not get through": it would even be sent again by itself
            }
        }
        chat.resend("K9")
        assertNull(fakes.messages.get("K9"))
        assertTrue(fakes.messages.resumable().isEmpty())
    }

    @Test
    fun aSendRemovesOnlyTheDraftItWasTypedIn() = runTest {
        fakes.drafts.upsert(net.sisyphos.app.data.db.DraftEntity("c1", "başka ekranda yazılan", false, 1))
        server.enqueue(accepted())
        chat.send("c1", "merhaba", draftKey = "c1", draftText = "merhaba ")
        assertEquals("başka ekranda yazılan", fakes.drafts.get("c1")!!.text)
    }

    @Test
    fun aDraftWriteNeverOverwritesWhatSomethingElseAdded() = runTest {
        val store = DraftStore(fakes.tx, fakes.drafts) { 1 }
        store.save("", "ikinci", false)
        store.append("", "geri dönen", true) // a failed send of another chat gives its text back
        val stored = store.save("", "ikinci taslak", false, expected = "ikinci")!!
        assertEquals("ikinci taslak\n\ngeri dönen", stored.text)
        assertTrue(stored.external)
        assertEquals("ikinci taslak!\n\ngeri dönen", store.save("", "ikinci taslak!\n\ngeri dönen", true, stored.text)!!.text)
        assertNull(store.save("", "", false, "ikinci taslak!\n\ngeri dönen")) // emptied by the owner, who saw all of it
        // a writer that knows nothing keeps what is there
        store.append("", "başkası", false)
        assertEquals("yeni\n\nbaşkası", store.save("", "yeni", false)!!.text)
        // and one whose expectation no longer fits keeps it too, in the draft that all new chats share
        assertEquals("üç\n\nyeni\n\nbaşkası", store.save("", "üç", false, "eski")!!.text)
    }

    @Test
    fun holdingATextLeavesWhatWasAddedBehindIt() = runTest {
        val store = DraftStore(fakes.tx, fakes.drafts) { 1 }
        store.save("", "gönderilen", false)
        store.append("", "geri dönen", false)
        store.hold("", "sending:1", "gönderilen", false)
        assertEquals("geri dönen", fakes.drafts.get("")!!.text)
        assertEquals("gönderilen", fakes.drafts.get("sending:1")!!.text)
        store.giveBack("", "gönderilen", false, "sending:1") // that send failed as well
        assertEquals("geri dönen\n\ngönderilen", fakes.drafts.get("")!!.text)
        assertNull(fakes.drafts.get("sending:1"))
        store.giveBack("c1", "metin", false, null)
        store.giveBack("c1", "metin", false, null) // still there: not twice
        assertEquals("metin", fakes.drafts.get("c1")!!.text)
    }

    @Test
    fun aTextWhoseSendDiedWithTheProcessComesBackAsTheNewChatsDraft() = runTest {
        val store = DraftStore(fakes.tx, fakes.drafts) { 50 }
        store.save("", "ilk", false)
        store.hold("", "sending:1", "ilk", true) // the send began, the process died while the conversation was created
        assertNull(fakes.drafts.get(""))
        store.recoverInFlight(before = 50) // a send of this process is not touched
        assertNull(fakes.drafts.get(""))
        store.recoverInFlight(before = 51)
        assertEquals("ilk", fakes.drafts.get("")!!.text)
        assertTrue(fakes.drafts.get("")!!.external)
        assertNull(fakes.drafts.get("sending:1"))
    }

    @Test
    fun aDraftMovesToTheNewChatWhenTheListShowsItsConversationIsGoneAndAnOwnDeleteDropsIt() = runTest {
        fakes.conversations.upsert(net.sisyphos.app.data.db.ConversationEntity("c8", "a", null, "t", "t"))
        fakes.conversations.upsert(net.sisyphos.app.data.db.ConversationEntity("c9", "b", null, "t", "t"))
        fakes.drafts.upsert(net.sisyphos.app.data.db.DraftEntity("c8", "sildiğim sohbet", false, 1))
        fakes.drafts.upsert(net.sisyphos.app.data.db.DraftEntity("c9", "yazdığım metin", true, 1))
        server.enqueue(MockResponse().setResponseCode(204))
        convs.delete("c8")
        assertNull(fakes.drafts.get("c8"))
        assertNull(fakes.drafts.get(""))
        server.enqueue(MockResponse().setBody("""{"items":[],"next_cursor":null}"""))
        convs.refresh() // c9 was deleted elsewhere while this phone was away
        assertNull(fakes.drafts.get("c9"))
        assertEquals("yazdığım metin", fakes.drafts.get("")!!.text)
        assertTrue(fakes.drafts.get("")!!.external)
    }

    @Test
    fun aSendToAConversationDeletedMeanwhileGoesToTheNewChatsDraftAndEmptiesItsOwn() = runTest {
        fakes.drafts.upsert(net.sisyphos.app.data.db.DraftEntity("c1", "merhaba", false, 1))
        deleted.mark("c1")
        chat.send("c1", "merhaba", draftKey = "c1")
        assertEquals(0, server.requestCount)
        assertNull(fakes.drafts.get("c1"))
        assertEquals("merhaba", fakes.drafts.get("")!!.text)
    }

    @Test
    fun sendRemovesTheDraftTogetherWithStoringThePendingRow() = runTest {
        fakes.drafts.upsert(net.sisyphos.app.data.db.DraftEntity("c1", "selam", false, 1))
        server.enqueue(error(400, "bad_request")) // refused: the row stays as the only home of the text
        val id = chat.send("c1", "selam", draftKey = "c1")
        assertNull(fakes.drafts.get("c1"))
        assertEquals("selam", fakes.messages.get(id)!!.text)
    }
}
