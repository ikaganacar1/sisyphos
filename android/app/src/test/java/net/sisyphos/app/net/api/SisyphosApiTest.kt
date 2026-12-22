package net.sisyphos.app.net.api

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class SisyphosApiTest {
    private lateinit var server: MockWebServer
    private lateinit var api: SisyphosApi

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
        api = SisyphosApi(OkHttpClient()) { server.url("/") }
    }

    @After
    fun tearDown() = server.shutdown()

    private fun reply(code: Int, body: String = "") {
        server.enqueue(MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body))
    }

    private fun taken(): RecordedRequest = server.takeRequest(2, TimeUnit.SECONDS)!!

    @Test
    fun helloParsesAndUsesPath() = runBlocking {
        reply(200, """{"server":"sisyphos-gateway","version":"0.1.0","protocol":1,"device":"phone",
            "server_time":"2026-12-22T10:00:00Z","latest_seq":42}""")
        val hello = api.hello()
        assertEquals(42L, hello.latestSeq)
        assertEquals("phone", hello.device)
        assertEquals(1, hello.protocol)
        val request = taken()
        assertEquals("GET", request.method)
        assertEquals("/api/v1/hello", request.path)
    }

    @Test
    fun conversationsPageWithAndWithoutCursor() = runBlocking {
        val body = """{"items":[{"id":"01C1","title":"Merhaba","model":null,"created_at":"2026-12-22T09:00:00Z",
            "updated_at":"2026-12-22T09:30:00Z"}],"next_cursor":"abc"}"""
        reply(200, body)
        reply(200, """{"items":[],"next_cursor":null}""")
        val first = api.conversations()
        assertEquals("abc", first.nextCursor)
        assertNull(first.items[0].model)
        assertEquals("/api/v1/conversations", taken().path)
        assertNull(api.conversations("a b&c").nextCursor)
        assertEquals("/api/v1/conversations?cursor=a%20b%26c", taken().path)
    }

    @Test
    fun createConversationSendsOnlyGivenFields() = runBlocking {
        reply(201, """{"id":"01C2","title":"Yeni sohbet","model":"model-a","created_at":"t","updated_at":"t"}""")
        val created = api.createConversation(model = "model-a")
        assertEquals("01C2", created.id)
        val request = taken()
        assertEquals("POST", request.method)
        assertEquals("/api/v1/conversations", request.path)
        assertEquals("""{"model":"model-a"}""", request.body.readUtf8())
        assertTrue(request.getHeader("Content-Type")!!.startsWith("application/json"))
    }

    @Test
    fun conversationDetailParsesMessagesWithErrorSourcesAndAttachments() = runBlocking {
        reply(200, """{"conversation":{"id":"01C1","title":"T","model":"model-a","created_at":"a","updated_at":"b"},
          "messages":[
            {"id":"M1","role":"user","text":"selam","text_length":5,"model":"model-a","status":"done",
             "sources":[],"attachments":["U1"],"created_at":"a","run_id":"R1","error":null},
            {"id":"M2","role":"assistant","text":"kısmi","text_length":5,"model":"model-a","status":"error",
             "sources":[{"n":1,"title":"Başlık","url":"https://example.org/a","domain":"example.org",
               "published":null,"read_status":"snippet"}],"attachments":[],"created_at":"b","run_id":"R1",
             "error":{"code":"stream_interrupted","message":"Model akışı yarıda kesildi."}}],
          "has_more":true}""")
        val detail = api.conversation("01C1", before = "M9")
        assertTrue(detail.hasMore)
        assertEquals(listOf("U1"), detail.messages[0].attachments)
        assertNull(detail.messages[0].error)
        val failed = detail.messages[1]
        assertEquals(MessageStatus.ERROR, failed.statusValue)
        assertEquals("stream_interrupted", failed.error!!.code)
        assertEquals(ReadStatus.SNIPPET, failed.sources[0].readStatusValue)
        assertNull(failed.sources[0].published)
        assertEquals("/api/v1/conversations/01C1?before=M9", taken().path)
    }

    @Test
    fun patchAndDelete() = runBlocking {
        reply(200, """{"id":"01C1","title":"Yeni ad","model":null,"created_at":"a","updated_at":"b"}""")
        reply(204)
        assertEquals("Yeni ad", api.patchConversation("01C1", title = "Yeni ad").title)
        val patch = taken()
        assertEquals("PATCH", patch.method)
        assertEquals("/api/v1/conversations/01C1", patch.path)
        assertEquals("""{"title":"Yeni ad"}""", patch.body.readUtf8())
        api.deleteConversation("01C1")
        val delete = taken()
        assertEquals("DELETE", delete.method)
        assertEquals("/api/v1/conversations/01C1", delete.path)
    }

    @Test
    fun postMessageBodyAndResponse() = runBlocking {
        reply(202, """{"run_id":"R1","user_message_id":"M1","assistant_message_id":"M2"}""")
        val response = api.postMessage(
            "01C1",
            PostMessageRequest("client-key-0001", "Merhaba", model = null, web = true, attachments = listOf("U1")),
        )
        assertEquals("M2", response.assistantMessageId)
        val request = taken()
        assertEquals("POST", request.method)
        assertEquals("/api/v1/conversations/01C1/messages", request.path)
        assertEquals(
            """{"client_msg_id":"client-key-0001","text":"Merhaba","web":true,"attachments":["U1"]}""",
            request.body.readUtf8(),
        )
    }

    @Test
    fun runParsesAndCancelRun() = runBlocking {
        reply(200, """{"id":"R1","conversation_id":"01C1","user_message_id":"M1","assistant_message_id":"M2",
            "model":"model-a","state":"running","stage":"generating","text_so_far":"Mer","text_length":3,
            "finish_reason":null,"sources":[],"error":null}""")
        reply(200, """{"ok":true}""")
        val run = api.run("R1")
        assertEquals(RunState.RUNNING, run.stateValue)
        assertEquals(RunStage.GENERATING, run.stageValue)
        assertNull(run.finishReason)
        assertEquals("/api/v1/runs/R1", taken().path)
        api.cancelRun("R1")
        val cancel = taken()
        assertEquals("POST", cancel.method)
        assertEquals("/api/v1/runs/R1/cancel", cancel.path)
    }

    @Test
    fun uploadIsMultipartWithFilePart() = runBlocking {
        reply(201, """{"upload_id":"U1","kind":"image","pages":null,"chars":null}""")
        val result = api.upload(byteArrayOf(1, 2, 3), "foto.jpg", "image/jpeg")
        assertEquals("U1", result.uploadId)
        assertNull(result.pages)
        val request = taken()
        assertEquals("POST", request.method)
        assertEquals("/api/v1/uploads", request.path)
        assertTrue(request.getHeader("Content-Type")!!.startsWith("multipart/form-data"))
        val body = request.body.readUtf8()
        assertTrue(body, body.contains("""name="file"; filename="foto.jpg""""))
        assertTrue(body, body.contains("Content-Type: image/jpeg"))
    }

    @Test
    fun modelsParseAndActions() = runBlocking {
        reply(200, """{"items":[
            {"name":"model-a","backend":"llama.cpp","capabilities":{"text":true,"vision":false},"verified":false,
             "state":"ready","tuning_active":false,"loading":null},
            {"name":"model-b","backend":"llama.cpp","capabilities":{"text":true,"vision":true},"verified":true,
             "state":"loading","tuning_active":true,"loading":{"stage":"Model yükleniyor","elapsed_s":12.5}}],
            "default_text":"model-a","default_vision":"model-b"}""")
        reply(202, """{"accepted":true}""")
        reply(202, """{"accepted":true}""")
        val models = api.models()
        assertEquals("model-b", models.defaultVision)
        assertEquals(ModelState.READY, models.items[0].stateValue)
        assertEquals(12.5, models.items[1].loading!!.elapsedS, 0.0)
        assertTrue(models.items[1].capabilities.vision)
        assertEquals("/api/v1/models", taken().path)
        api.modelAction("model-a", "load")
        api.modelAction("org/model:7b", "unload")
        assertEquals("/api/v1/models/model-a/load", taken().path)
        val second = taken()
        assertEquals("POST", second.method)
        assertEquals("/api/v1/models/org%2Fmodel:7b/unload", second.path)
    }

    @Test
    fun monitorSnapshotParsesNullsAndAlerts() = runBlocking {
        reply(200, """{"gpus":[{"index":0,"name":"GPU 0","temp_c":61.0,"mem_used_mib":1024.0,
            "mem_total_mib":24576.0,"util_pct":null,"power_w":120.5}],
            "running":[{"model":"model-a","state":"ready"}],"gateway_inflight":1,"router_online":true,
            "alerts":[{"alert_id":"A1","rule":"gpu_hot","subject":"0","level":"warning","title":"GPU sıcak",
            "body":"85 derece","opened_at":"t","resolved_at":null}],
            "disk_free_bytes":123456789012,"sampled_at":"2026-12-22T10:00:00Z"}""")
        val snapshot = api.monitorSnapshot()
        assertNull(snapshot.gpus[0].utilPct)
        assertEquals(24576.0, snapshot.gpus[0].memTotalMib!!, 0.0)
        assertEquals(ModelState.READY, snapshot.running[0].stateValue)
        assertEquals(AlertLevel.WARNING, snapshot.alerts[0].levelValue)
        assertEquals(123456789012L, snapshot.diskFreeBytes)
        assertEquals("/api/v1/monitor/snapshot", taken().path)
    }

    @Test
    fun snapshotBeforeFirstSamplingHasNullTime() = runBlocking {
        reply(200, """{"gpus":[],"running":[],"gateway_inflight":0,"router_online":false,"alerts":[],
            "disk_free_bytes":null,"sampled_at":null}""")
        val snapshot = api.monitorSnapshot()
        assertNull(snapshot.sampledAt)
        assertNull(snapshot.diskFreeBytes)
    }

    @Test
    fun unknownEnumValuesMapToUnknownAndUnknownKeysAreIgnored() = runBlocking {
        reply(200, """{"id":"R1","conversation_id":"c","user_message_id":"u","assistant_message_id":"a",
            "model":"m","state":"paused","stage":"thinking_harder","text_so_far":"","text_length":0,
            "finish_reason":"tool_calls","sources":[{"n":1,"title":"t","url":"u","domain":"d","read_status":"partial",
            "extra":1}],"error":null,"brand_new_field":{"x":[1,2]}}""")
        val run = api.run("R1")
        assertEquals(RunState.UNKNOWN, run.stateValue)
        assertEquals(RunStage.UNKNOWN, run.stageValue)
        assertEquals(ReadStatus.UNKNOWN, run.sources[0].readStatusValue)
        assertEquals(MessageStatus.UNKNOWN, MessageStatus.parse("weird"))
        assertEquals(ModelState.UNKNOWN, ModelState.parse("hibernating"))
        assertEquals(ModelState.UNKNOWN, ModelState.parse(null))
        assertEquals(AlertLevel.UNKNOWN, AlertLevel.parse("catastrophic"))
        assertEquals(RunStage.DONE, RunStage.parse("done"))
        assertTrue(RunStage.CANCELLED.isTerminal)
        assertFalse(RunStage.GENERATING.isTerminal)
    }

    @Test
    fun errorEnvelopeBecomesApiException() = runBlocking {
        reply(409, """{"error":{"code":"run_finished","message":"Bu cevap zaten tamamlandı."}}""")
        try {
            api.cancelRun("R1")
            fail("expected ApiException")
        } catch (e: ApiException) {
            assertEquals(409, e.status)
            assertEquals("run_finished", e.code)
            assertEquals("Bu cevap zaten tamamlandı.", e.message)
        }
    }

    @Test
    fun missingOrInvalidEnvelopeIsHttpError() = runBlocking {
        reply(502, "<html>bad gateway</html>")
        reply(500, "")
        reply(404, """{"detail":"Not Found"}""")
        for (status in listOf(502, 500, 404)) {
            try {
                api.hello()
                fail("expected ApiException")
            } catch (e: ApiException) {
                assertEquals(status, e.status)
                assertEquals("http_error", e.code)
            }
        }
    }

    @Test
    fun unauthorizedAndRevokedAreRecognised() = runBlocking {
        reply(401, """{"error":{"code":"unauthorized","message":"Kimlik doğrulanamadı."}}""")
        reply(403, """{"error":{"code":"device_revoked","message":"Cihaz iptal edildi."}}""")
        val first = runCatching { api.hello() }.exceptionOrNull() as ApiException
        assertTrue(first.isUnauthorized)
        val second = runCatching { api.hello() }.exceptionOrNull() as ApiException
        assertTrue(second.isDeviceRevoked)
    }

    @Test
    fun malformedSuccessBodyIsBadResponse() = runBlocking {
        reply(200, "not json")
        val e = runCatching { api.hello() }.exceptionOrNull() as ApiException
        assertEquals("bad_response", e.code)
        assertEquals(200, e.status)
    }

    @Test
    fun deleteWithEmptyBodyWorks() = runBlocking {
        reply(204)
        api.deleteConversation("01C1")
        assertEquals(1, server.requestCount)
    }

    @Test
    fun baseIsEvaluatedPerRequest() = runBlocking {
        val second = MockWebServer().apply { start() }
        try {
            var current = server.url("/")
            val switching = SisyphosApi(OkHttpClient()) { current }
            reply(200, """{"latest_seq":1}""")
            second.enqueue(MockResponse().setBody("""{"latest_seq":2}"""))
            assertEquals(1L, switching.hello().latestSeq)
            current = second.url("/")
            assertEquals(2L, switching.hello().latestSeq)
        } finally {
            second.shutdown()
        }
    }

    @Test
    fun transportFailureIsIOException() = runBlocking {
        server.shutdown()
        val e = runCatching { api.hello() }.exceptionOrNull()
        assertTrue(e is IOException)
    }

    @Test
    fun cancellingTheCoroutineCancelsTheCall() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"latest_seq":1}""").setHeadersDelay(2, TimeUnit.SECONDS))
        val client = OkHttpClient()
        val job = async(start = CoroutineStart.UNDISPATCHED) { SisyphosApi(client) { server.url("/") }.hello() }
        taken()
        assertEquals(1, client.dispatcher.runningCallsCount())
        job.cancel()
        withTimeout(5000) { job.join() }
        assertTrue(job.isCancelled)
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1000)
        while (client.dispatcher.runningCallsCount() > 0 && System.nanoTime() < deadline) Thread.sleep(10)
        assertEquals(0, client.dispatcher.runningCallsCount())
    }

    @Test
    fun postToolResultSendsPathAndBody() = runBlocking {
        reply(200, """{"accepted":true}""")
        val result = kotlinx.serialization.json.buildJsonObject {
            put("battery_percent", kotlinx.serialization.json.JsonPrimitive(80))
        }
        assertTrue(api.postToolResult("R1", ToolResultRequest("P1", "ok", result)).accepted)
        val request = taken()
        assertEquals("POST", request.method)
        assertEquals("/api/v1/runs/R1/tool-results", request.path)
        assertEquals("""{"proposal_id":"P1","status":"ok","result":{"battery_percent":80}}""", request.body.readUtf8())
    }

    @Test
    fun postToolResultWithoutResultOmitsIt() = runBlocking {
        reply(200, """{"accepted":true}""")
        api.postToolResult("R1", ToolResultRequest("P1", "denied"))
        assertEquals("""{"proposal_id":"P1","status":"denied"}""", taken().body.readUtf8())
    }

    @Test
    fun aProposalExpiredAnswerIsAnApiException() = runBlocking {
        reply(409, """{"error":{"code":"proposal_expired","message":"Süre doldu."}}""")
        try {
            api.postToolResult("R1", ToolResultRequest("P1", "ok"))
            fail("expected ApiException")
        } catch (e: ApiException) {
            assertEquals("proposal_expired", e.code)
        }
    }

    @Test
    fun aMessageWithoutToolsIsTheP3Body() {
        assertEquals(
            """{"client_msg_id":"k","text":"x","web":false,"attachments":[]}""",
            ApiJson.encodeToString(PostMessageRequest.serializer(), PostMessageRequest("k", "x")),
        )
    }

    @Test
    fun aMessageWithToolsSendsTrue() {
        val body = ApiJson.encodeToString(PostMessageRequest.serializer(), PostMessageRequest("k", "x", tools = true))
        assertTrue(body, body.endsWith(""","tools":true}"""))
    }

    @Test
    fun runDtoReadsPendingProposals() = runBlocking {
        reply(200, """{"id":"R1","state":"running","stage":"waiting_tool","pending_proposals":[
            {"proposal_id":"P1","run_id":"R1","tool":"device.time","args":{},"risk":"low"}]}""")
        val run = api.run("R1")
        assertEquals(RunStage.WAITING_TOOL, run.stageValue)
        assertEquals(listOf("P1"), run.pendingProposals.map { it.proposalId })
        assertEquals("device.time", run.pendingProposals[0].tool)
        assertNull(run.pendingProposals[0].serverTime)
    }

    @Test
    fun aPendingProposalCarriesTheGatewaysServerTime() = runBlocking {
        reply(200, """{"id":"R1","state":"running","pending_proposals":[
            {"proposal_id":"P1","run_id":"R1","tool":"device.time","expires_at":"2026-12-22T10:00:30.000Z",
             "server_time":"2026-12-22T10:00:05.000Z"}]}""")
        assertEquals("2026-12-22T10:00:05.000Z", api.run("R1").pendingProposals[0].serverTime)
    }

    @Test
    fun modelsReadTheToolsCapability() = runBlocking {
        reply(200, """{"items":[
            {"name":"a","capabilities":{"text":true,"vision":false,"tools":true}},
            {"name":"b","capabilities":{"text":true,"vision":false}}]}""")
        val models = api.models()
        assertTrue(models.items[0].capabilities.tools)
        assertFalse(models.items[1].capabilities.tools)
    }

    @Test
    fun soundGoesOutAsItIsAndComesBackAsText() = runBlocking {
        reply(200, """{"text":"Merhaba."}""")
        assertEquals("Merhaba.", api.transcribe(byteArrayOf(1, 0, 2, 0)))
        val request = taken()
        assertEquals("POST /api/v1/speech/transcriptions", "${request.method} ${request.path}")
        assertEquals(listOf<Byte>(1, 0, 2, 0), request.body.readByteArray().toList())
    }

    @Test
    fun anAnswerIsReadPieceByPiece() = runBlocking {
        server.enqueue(MockResponse().setHeader("Content-Type", "audio/ogg").setBody("OggS"))
        reply(202)
        server.enqueue(MockResponse().setResponseCode(204))
        assertEquals("OggS", (api.speech("m1", 0, "ahenk") as Speech.Sound).bytes.decodeToString())
        assertEquals("/api/v1/messages/m1/speech/0?voice=ahenk", taken().path)
        assertEquals(Speech.Later, api.speech("m1", 1, "ahenk"))
        assertEquals(Speech.End, api.speech("m1", 2, "ahenk"))
        reply(503, """{"error":{"code":"speech_unavailable","message":"Ses servisi çalışmıyor."}}""")
        try {
            api.speech("m1", 0, "ahenk")
            fail("expected an ApiException")
        } catch (e: ApiException) {
            assertEquals("speech_unavailable", e.code)
        }
    }

    @Test
    fun onlyTheVoiceWaitsLong() = runBlocking {
        val quick = OkHttpClient.Builder().readTimeout(200, TimeUnit.MILLISECONDS).build()
        val both = SisyphosApi(quick, patient = OkHttpClient()) { server.url("/") }
        server.enqueue(MockResponse().setHeadersDelay(500, TimeUnit.MILLISECONDS).setResponseCode(204))
        assertEquals(Speech.End, both.speech("m1", 0, "ahenk"))
    }
}
