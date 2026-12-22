package net.sisyphos.app.net.events

import net.sisyphos.app.net.api.AlertLevel
import net.sisyphos.app.net.api.FindingLevel
import net.sisyphos.app.net.api.ModelState
import net.sisyphos.app.net.api.ReadStatus
import net.sisyphos.app.net.api.RunStage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EventEnvelopeTest {
    private fun decode(type: String, data: String, seq: Long = 7): ServerEvent =
        EventEnvelope.parse("""{"seq":$seq,"ts":"2026-12-22T10:00:00Z","type":"$type","data":$data}""").decode()

    @Test
    fun envelopeFields() {
        val envelope = EventEnvelope.parse("""{"seq":123,"ts":"t","type":"x.y","data":{"a":1}}""")
        assertEquals(123L, envelope.seq)
        assertEquals("x.y", envelope.type)
        assertEquals(1, envelope.data.size)
    }

    @Test
    fun runStatus() {
        val event = decode("run.status", """{"run_id":"R1","assistant_message_id":"M2","stage":"searching",
            "detail":"Web aranıyor"}""") as ServerEvent.RunStatus
        assertEquals(RunStage.SEARCHING, event.data.stageValue)
        assertEquals("Web aranıyor", event.data.detail)
    }

    @Test
    fun runSources() {
        val event = decode("run.sources", """{"run_id":"R1","assistant_message_id":"M2","sources":[
            {"n":1,"title":"T","url":"https://example.org","domain":"example.org","published":"2026-12-01",
             "read_status":"full"}]}""") as ServerEvent.RunSources
        assertEquals(ReadStatus.FULL, event.data.sources[0].readStatusValue)
        assertEquals("2026-12-01", event.data.sources[0].published)
    }

    @Test
    fun runDeltaKeepsEmojiAndOffset() {
        val event = decode("run.delta", """{"run_id":"R1","assistant_message_id":"M2","offset":12,
            "text":"a\uD83D\uDE00b"}""") as ServerEvent.RunDelta
        assertEquals(12, event.data.offset)
        assertEquals("a\uD83D\uDE00b", event.data.text)
    }

    @Test
    fun runDoneWithAndWithoutUsage() {
        val full = decode("run.done", """{"run_id":"R1","assistant_message_id":"M2",
            "usage":{"prompt_tokens":5,"completion_tokens":7},"finish_reason":"length"}""") as ServerEvent.RunDone
        assertEquals("length", full.data.finishReason)
        assertTrue(full.data.usage != null)
        val bare = decode("run.done", """{"run_id":"R1","assistant_message_id":"M2","usage":null,
            "finish_reason":null}""") as ServerEvent.RunDone
        assertNull(bare.data.finishReason)
        assertNull(bare.data.usage)
    }

    @Test
    fun runError() {
        val event = decode("run.error", """{"run_id":"R1","assistant_message_id":"M2","code":"cancelled",
            "message":"İptal edildi."}""") as ServerEvent.RunError
        assertEquals("cancelled", event.data.code)
    }

    @Test
    fun modelStateAndLoading() {
        val state = decode(
            "model.state", """{"name":"model-a","state":"failed","message":"Model işlemi tamamlanamadı."}""",
        ) as ServerEvent.ModelState
        assertEquals(ModelState.FAILED, state.data.stateValue)
        assertEquals("Model işlemi tamamlanamadı.", state.data.message)
        val odd = decode("model.state", """{"name":"model-a","state":"sleeping"}""") as ServerEvent.ModelState
        assertEquals(ModelState.UNKNOWN, odd.data.stateValue)
        assertNull(odd.data.message)
        val loading = decode("model.loading", """{"name":"model-a","state":"loading","stage":"Yükleniyor",
            "elapsed_s":3}""") as ServerEvent.ModelLoading
        assertEquals(3.0, loading.data.elapsedS, 0.0)
    }

    @Test
    fun monitorAlertAndResolved() {
        val alert = decode("monitor.alert", """{"alert_id":"A1","level":"critical","title":"GPU sıcak","body":"b",
            "rule":"gpu_hot","subject":"0","opened_at":"t","resolved_at":null}""") as ServerEvent.MonitorAlert
        assertEquals(AlertLevel.CRITICAL, alert.data.levelValue)
        val resolved = decode("monitor.resolved", """{"alert_id":"A1","level":"critical","title":"x","body":"b",
            "resolved_at":"t2"}""") as ServerEvent.MonitorResolved
        assertEquals("t2", resolved.data.resolvedAt)
    }

    @Test
    fun conversationUpdatedAndSyncReset() {
        val updated = decode("conversation.updated", """{"conversation_id":"C1"}""") as ServerEvent.ConversationUpdated
        assertEquals("C1", updated.data.conversationId)
        val reset = decode("sync.reset", """{"latest_seq":9000000000}""") as ServerEvent.SyncReset
        assertEquals(9_000_000_000L, reset.data.latestSeq)
    }

    @Test
    fun unknownTypeAndMalformedDataBecomeUnknown() {
        assertEquals(ServerEvent.Unknown("tool.proposal"), decode("tool.proposal", """{"proposal_id":"P1"}"""))
        assertEquals(ServerEvent.Unknown("run.delta"), decode("run.delta", """{"run_id":"R1"}"""))
    }

    @Test
    fun unknownKeysAreIgnored() {
        val event = decode("conversation.updated", """{"conversation_id":"C1","new_thing":[1]}""")
        assertTrue(event is ServerEvent.ConversationUpdated)
    }

    @Test
    fun decodesAToolProposal() {
        val event = decode(
            "tool.proposal",
            """{"proposal_id":"P1","run_id":"R1","conversation_id":"C1","assistant_message_id":"A1",
            "tool":"device.status","args":{},"risk":"low","reason":"x","expires_at":"2026-12-22T10:00:30.000Z",
            "forced_ask":true}""",
        ) as ServerEvent.ToolProposal
        with(event.data) {
            assertEquals("P1", proposalId)
            assertEquals("R1", runId)
            assertEquals("C1", conversationId)
            assertEquals("A1", assistantMessageId)
            assertEquals("device.status", tool)
            assertTrue(args.isEmpty())
            assertEquals("low", risk)
            assertEquals("x", reason)
            assertEquals("2026-12-22T10:00:30.000Z", expiresAt)
            assertTrue(forcedAsk)
        }
    }

    @Test
    fun decodesAToolResolved() {
        val event = decode("tool.resolved", """{"proposal_id":"P1","run_id":"R1","status":"cancelled"}""")
        event as ServerEvent.ToolResolved
        assertEquals("P1", event.data.proposalId)
        assertEquals("R1", event.data.runId)
        assertEquals("cancelled", event.data.status)
    }

    @Test
    fun aProposalWithNonObjectArgsIsUnknown() {
        val event = decode("tool.proposal", """{"proposal_id":"P1","run_id":"R1","tool":"device.status","args":[1]}""")
        assertEquals(ServerEvent.Unknown("tool.proposal"), event)
    }

    @Test
    fun anOtherToolTypeStaysUnknown() {
        assertEquals(ServerEvent.Unknown("tool.other"), decode("tool.other", "{}"))
    }

    @Test
    fun conversationDeletedDecodes() {
        val event = decode("conversation.deleted", """{"conversation_id":"C1"}""") as ServerEvent.ConversationDeleted
        assertEquals("C1", event.data.conversationId)
    }

    @Test
    fun theDoctorsReportIsRead() {
        val event = decode("run.health", """{"run_id":"R1","assistant_message_id":"M2","health":{"at":"2026-12-22 21:04:00",
            "findings":[{"id":"f","severity":"warning","title":"T","evidence":"E","advice":"A"},{"severity":"new-word","title":"U"}],
            "unknown":[{"name":"saat","reason":"süre yetmedi"}],"checks":["ağ"],"error":null}}""") as ServerEvent.RunHealth
        val health = event.data.health
        assertEquals(listOf(FindingLevel.WARNING, FindingLevel.INFO), health.findings.map { it.level })
        assertEquals("saat", health.unknown.single().name)
        assertEquals(listOf("ağ"), health.checks)
        assertEquals(null, health.error)
    }
}
