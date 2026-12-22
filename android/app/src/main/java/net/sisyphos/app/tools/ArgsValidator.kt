package net.sisyphos.app.tools

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull

object ArgsValidator {
    /** Only the spec's parameters, each of its type, and every required one (spec §11.7). */
    fun valid(spec: ToolSpec, args: JsonObject): Boolean {
        if (!args.keys.all { it in spec.params } || !spec.required.all { it in args }) return false
        return args.all { (key, value) -> matches(spec.params.getValue(key), value) }
    }

    private fun matches(type: ParamType, value: JsonElement): Boolean {
        val primitive = value as? JsonPrimitive ?: return false
        if (primitive is JsonNull) return false
        return when (type) {
            ParamType.STRING -> primitive.isString
            ParamType.INTEGER -> !primitive.isString && primitive.longOrNull != null
            ParamType.BOOLEAN -> !primitive.isString && primitive.booleanOrNull != null
        }
    }
}
