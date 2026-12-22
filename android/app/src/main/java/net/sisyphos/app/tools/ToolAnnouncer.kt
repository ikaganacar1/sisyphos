package net.sisyphos.app.tools

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

object ToolAnnouncer {
    /** `hello.tools` (plan P4a T3): enabled, permitted tools that are not denied, and how the phone decides each. */
    fun announcement(
        registry: ToolRegistry,
        settings: Map<String, ToolSetting>,
        permitted: (ToolSpec) -> Boolean,
    ): JsonArray = buildJsonArray {
        for (spec in registry.all) {
            val setting = settings[spec.name] ?: continue
            if (!setting.enabled || setting.policy == Policy.DENY || !permitted(spec)) continue
            val decision = if (spec.risk == Risk.CRITICAL || setting.policy == Policy.ASK) "ask" else "auto"
            add(buildJsonObject {
                put("name", spec.name)
                put("version", spec.version)
                put("decision", decision)
            })
        }
    }

    /** Every later change of the announcement; each one makes the event socket say hello again. */
    fun changes(
        settings: Flow<Map<String, ToolSetting>>,
        registry: ToolRegistry,
        permitted: (ToolSpec) -> Boolean,
    ): Flow<JsonArray> = settings.map { announcement(registry, it, permitted) }.distinctUntilChanged().drop(1)
}
