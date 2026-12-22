package net.sisyphos.app.tools

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ArgsValidatorTest {
    private val none = ToolSpec("t.none", 1, Risk.LOW, 0, 0, defaultPolicy = Policy.AUTO) { JsonObject(emptyMap()) }
    private val typed = ToolSpec(
        "t.typed", 1, Risk.LOW, 0, 0,
        params = mapOf("n" to ParamType.INTEGER, "b" to ParamType.BOOLEAN, "s" to ParamType.STRING),
        required = setOf("n"), defaultPolicy = Policy.AUTO,
    ) { JsonObject(emptyMap()) }

    @Test
    fun anEmptyObjectFitsAParameterlessTool() {
        assertTrue(ArgsValidator.valid(none, JsonObject(emptyMap())))
        assertTrue(ArgsValidator.valid(typed, buildJsonObject { put("n", 3); put("b", true); put("s", "x") }))
    }

    @Test
    fun anExtraFieldIsRejected() {
        assertFalse(ArgsValidator.valid(none, buildJsonObject { put("x", 1) }))
        assertFalse(ArgsValidator.valid(typed, buildJsonObject { put("n", 1); put("zzz", 1) }))
    }

    @Test
    fun aWrongTypeIsRejected() {
        assertFalse(ArgsValidator.valid(typed, buildJsonObject { put("n", "1") }))
        assertFalse(ArgsValidator.valid(typed, buildJsonObject { put("n", 1); put("b", "true") }))
        assertFalse(ArgsValidator.valid(typed, buildJsonObject { put("n", 1); put("s", 5) }))
        assertFalse(ArgsValidator.valid(typed, buildJsonObject { put("n", JsonNull) }))
        assertFalse(ArgsValidator.valid(typed, buildJsonObject { put("n", 1.5) }))
        assertFalse(ArgsValidator.valid(typed, buildJsonObject { put("n", JsonObject(emptyMap())) }))
    }

    @Test
    fun aMissingRequiredFieldIsRejected() {
        assertFalse(ArgsValidator.valid(typed, buildJsonObject { put("b", true) }))
        assertFalse(ArgsValidator.valid(typed, JsonObject(mapOf("n" to JsonPrimitive(null as String?)))))
    }
}
