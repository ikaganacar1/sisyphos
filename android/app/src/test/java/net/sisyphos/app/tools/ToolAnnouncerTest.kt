package net.sisyphos.app.tools

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test

class ToolAnnouncerTest {
    private fun spec(name: String, risk: Risk, policy: Policy) =
        ToolSpec(name, 2, risk, 0, 0, defaultPolicy = policy) { JsonObject(emptyMap()) }

    private val a = spec("t.a", Risk.LOW, Policy.AUTO)
    private val b = spec("t.b", Risk.LOW, Policy.AUTO)
    private val c = spec("t.c", Risk.LOW, Policy.AUTO)
    private val crit = spec("t.crit", Risk.CRITICAL, Policy.ASK)
    private val registry = ToolRegistry(listOf(a, b, c, crit))

    private fun names(arr: JsonArray) = arr.map { it.jsonObject["name"]!!.jsonPrimitive.content }

    @Test
    fun announcesOnlyEnabledPermittedToolsThatAreNotDenied() {
        val settings = mapOf(
            "t.a" to ToolSetting(true, Policy.AUTO),
            "t.b" to ToolSetting(false, Policy.AUTO),
            "t.c" to ToolSetting(true, Policy.DENY),
            "t.crit" to ToolSetting(true, Policy.ASK),
        )
        assertEquals(listOf("t.a", "t.crit"), names(ToolAnnouncer.announcement(registry, settings) { true }))
        assertEquals(listOf("t.crit"), names(ToolAnnouncer.announcement(registry, settings) { it !== a }))
    }

    @Test
    fun askPolicyAndCriticalToolsAnnounceAsk() {
        val settings = mapOf(
            "t.a" to ToolSetting(true, Policy.AUTO),
            "t.b" to ToolSetting(true, Policy.ASK),
            "t.crit" to ToolSetting(true, Policy.AUTO), // even a stored AUTO announces ask
        )
        val out = ToolAnnouncer.announcement(registry, settings) { true }
        val decisions = out.associate {
            it.jsonObject["name"]!!.jsonPrimitive.content to it.jsonObject["decision"]!!.jsonPrimitive.content
        }
        assertEquals(mapOf("t.a" to "auto", "t.b" to "ask", "t.crit" to "ask"), decisions)
        assertEquals("2", out[0].jsonObject["version"]!!.jsonPrimitive.content)
    }

    @Test
    fun nothingEnabledAnnouncesAnEmptyArray() {
        val settings = registry.all.associate { it.name to ToolSetting(false, Policy.AUTO) }
        assertEquals(JsonArray(emptyList()), ToolAnnouncer.announcement(registry, settings) { true })
    }

    @Test
    fun changesSkipTheFirstValueAndRepeats() = runTest(UnconfinedTestDispatcher()) {
        val off = registry.all.associate { it.name to ToolSetting(false, Policy.AUTO) }
        val flow = MutableStateFlow(off)
        val collected = mutableListOf<List<String>>()
        val job2 = launch { ToolAnnouncer.changes(flow, registry) { true }.collect { collected += names(it) } }
        flow.value = off.toMutableMap().apply { put("t.a", ToolSetting(true, Policy.AUTO)) }
        flow.value = off.toMutableMap().apply { put("t.a", ToolSetting(true, Policy.AUTO)) } // same value
        flow.value = off.toMutableMap().apply { put("t.a", ToolSetting(true, Policy.ASK)) }
        job2.cancel()
        assertEquals(listOf(listOf("t.a"), listOf("t.a")), collected)
    }
}
