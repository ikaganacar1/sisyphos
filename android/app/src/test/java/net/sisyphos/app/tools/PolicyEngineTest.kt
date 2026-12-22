package net.sisyphos.app.tools

import java.time.Instant
import java.time.ZoneOffset
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Test

class PolicyEngineTest {
    private val low = deviceTime({ Instant.EPOCH }, { ZoneOffset.UTC })
    private val critical =
        ToolSpec("test.critical", 1, Risk.CRITICAL, 0, 0, defaultPolicy = Policy.ASK) { JsonObject(emptyMap()) }
    private val on = ToolSetting(enabled = true, policy = Policy.AUTO)

    @Test
    fun theTableFirstMatchWins() {
        data class Case(
            val spec: ToolSpec?, val setting: ToolSetting?, val permitted: Boolean, val tainted: Boolean,
            val expected: Decision,
        )
        val cases = listOf(
            Case(null, on, true, false, Decision.Deny("unsupported")),
            Case(low, null, true, false, Decision.Deny("denied")),
            Case(low, on.copy(enabled = false), true, false, Decision.Deny("denied")),
            Case(low, on.copy(policy = Policy.DENY), true, true, Decision.Deny("denied")), // taint never opens deny
            Case(low, on, false, false, Decision.Deny("unsupported")),
            Case(critical, on, true, false, Decision.Ask), // a stored AUTO cannot reach a critical tool
            Case(low, on, true, true, Decision.Ask),
            Case(low, on, true, false, Decision.Auto),
            Case(low, on.copy(policy = Policy.ASK), true, false, Decision.Ask),
        )
        for (c in cases) {
            assertEquals(c.toString(), c.expected, PolicyEngine.decide(c.spec, c.setting, c.permitted, c.tainted))
        }
    }
}
