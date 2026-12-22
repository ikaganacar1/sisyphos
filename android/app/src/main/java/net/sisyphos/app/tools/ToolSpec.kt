package net.sisyphos.app.tools

import androidx.annotation.StringRes
import kotlinx.serialization.json.JsonObject

enum class Risk(val wire: String) { LOW("low"), SENSITIVE("sensitive"), CRITICAL("critical") }

enum class Policy(val wire: String) {
    AUTO("auto"), ASK("ask"), DENY("deny");

    companion object {
        fun parse(raw: String?): Policy? = entries.firstOrNull { it.wire == raw }
    }
}

enum class ParamType { STRING, INTEGER, BOOLEAN }

fun interface ToolExecutor {
    /** Runs on Dispatchers.IO under a 10 s limit (spec §7); a SecurityException means a missing permission. */
    suspend fun execute(args: JsonObject): JsonObject
}

/**
 * One phone tool. The risk class is fixed here and the server's `risk` is never trusted (spec §4). Arguments are the
 * names in [params] and nothing else (spec §11.7).
 */
class ToolSpec(
    val name: String,
    val version: Int,
    val risk: Risk,
    @StringRes val titleRes: Int,
    @StringRes val descriptionRes: Int,
    val params: Map<String, ParamType> = emptyMap(),
    val required: Set<String> = emptySet(),
    val permissions: List<String> = emptyList(),
    /** Results carry outside text (SMS, notifications ...): the conversation counts as tainted afterwards (§11.1). */
    val untrusted: Boolean = false,
    val defaultPolicy: Policy,
    val executor: ToolExecutor,
)
