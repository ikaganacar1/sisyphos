package net.sisyphos.app.tools

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/** Per tool: on/off (off by default) and the policy (plan P4a T23). Stored in the app's preferences DataStore. */
class ToolSettings(private val store: DataStore<Preferences>, private val registry: ToolRegistry) {
    val all: Flow<Map<String, ToolSetting>> = store.data.map { prefs ->
        registry.all.associate { spec -> spec.name to read(prefs, spec) }
    }

    suspend fun snapshot(): Map<String, ToolSetting> = all.first()

    suspend fun setEnabled(name: String, enabled: Boolean) {
        val spec = registry.get(name) ?: return
        store.edit { it[enabledKey(spec.name)] = enabled }
    }

    /** A critical tool never runs without asking (spec §5): AUTO is refused for it. */
    suspend fun setPolicy(name: String, policy: Policy) {
        val spec = registry.get(name) ?: return
        require(!(spec.risk == Risk.CRITICAL && policy == Policy.AUTO)) { "a critical tool cannot run automatically" }
        store.edit { it[policyKey(spec.name)] = policy.wire }
    }

    private fun read(prefs: Preferences, spec: ToolSpec): ToolSetting {
        val stored = Policy.parse(prefs[policyKey(spec.name)]) ?: spec.defaultPolicy
        val policy = if (spec.risk == Risk.CRITICAL && stored == Policy.AUTO) Policy.ASK else stored
        return ToolSetting(enabled = prefs[enabledKey(spec.name)] ?: false, policy = policy)
    }

    companion object {
        fun enabledKey(name: String) = booleanPreferencesKey("tool.$name.enabled")
        fun policyKey(name: String) = stringPreferencesKey("tool.$name.policy")
    }
}
