package net.sisyphos.app.tools

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ResultBoundsTest {
    private fun big(text: String) = buildJsonObject { put("v", text) }
    private fun bytes(s: String) = s.toByteArray(Charsets.UTF_8).size

    @Test
    fun aSmallResultIsUnchanged() {
        val small = big("hello")
        assertEquals(small, ResultBounds.bound(small))
    }

    @Test
    fun anOversizedResultBecomesAnEnvelopeUnderTheLimit() {
        val input = big("ğüş€".repeat(5000))
        val out = ResultBounds.bound(input).jsonObject
        assertTrue(bytes(out.toString()) <= 16384)
        assertTrue(out["truncated"]!!.jsonPrimitive.boolean)
        assertTrue(input.toString().startsWith(out["partial"]!!.jsonPrimitive.content))
    }

    @Test
    fun theCutNeverSplitsASurrogatePair() {
        val out = ResultBounds.bound(big("😀".repeat(9000))).jsonObject
        val partial = out["partial"]!!.jsonPrimitive.content
        assertTrue(partial.isNotEmpty())
        assertFalse(Character.isHighSurrogate(partial.last()))
        assertTrue(bytes(out.toString()) <= 16384)
    }

    @Test
    fun theEnvelopeParsesBack() {
        val out = ResultBounds.bound(big("x".repeat(40000)))
        val parsed = Json.parseToJsonElement(out.toString())
        assertEquals(out, parsed)
        assertEquals(setOf("truncated", "partial"), (parsed as JsonObject).keys)
        assertTrue(parsed["partial"] is JsonPrimitive)
    }
}
