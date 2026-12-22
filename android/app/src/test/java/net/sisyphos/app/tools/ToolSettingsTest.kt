package net.sisyphos.app.tools

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ToolSettingsTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val critical =
        ToolSpec("test.critical", 1, Risk.CRITICAL, 0, 0, defaultPolicy = Policy.ASK) { JsonObject(emptyMap()) }
    private val low = ToolSpec("test.low", 1, Risk.LOW, 0, 0, defaultPolicy = Policy.AUTO) { JsonObject(emptyMap()) }
    private val registry = ToolRegistry(listOf(low, critical))

    private fun kotlinx.coroutines.test.TestScope.store() =
        PreferenceDataStoreFactory.create(scope = backgroundScope) { tmp.newFile("t.preferences_pb") }

    @Test
    fun everyToolIsOffByDefaultWithItsDefaultPolicy() = runTest {
        val all = ToolSettings(store(), registry).snapshot()
        assertEquals(ToolSetting(false, Policy.AUTO), all["test.low"])
        assertEquals(ToolSetting(false, Policy.ASK), all["test.critical"])
    }

    @Test
    fun enabledAndPolicyRoundTrip() = runTest {
        val settings = ToolSettings(store(), registry)
        settings.setEnabled("test.low", true)
        settings.setPolicy("test.low", Policy.DENY)
        assertEquals(ToolSetting(true, Policy.DENY), settings.snapshot()["test.low"])
        settings.setPolicy("test.low", Policy.ASK)
        assertEquals(ToolSetting(true, Policy.ASK), settings.snapshot()["test.low"])
    }

    @Test
    fun criticalRefusesAuto() = runTest {
        val store = store()
        val settings = ToolSettings(store, registry)
        assertThrows(IllegalArgumentException::class.java) {
            kotlinx.coroutines.runBlocking { settings.setPolicy("test.critical", Policy.AUTO) }
        }
        store.edit { it[ToolSettings.policyKey("test.critical")] = "auto" }
        assertEquals(Policy.ASK, settings.snapshot()["test.critical"]!!.policy)
    }

    @Test
    fun anUnknownStoredPolicyFallsBackToTheDefault() = runTest {
        val store = store()
        val settings = ToolSettings(store, registry)
        store.edit { it[ToolSettings.policyKey("test.low")] = "bogus" }
        assertEquals(Policy.AUTO, settings.snapshot()["test.low"]!!.policy)
    }

    @Test
    fun unknownToolNamesAreIgnored() = runTest {
        val settings = ToolSettings(store(), registry)
        settings.setEnabled("nope", true)
        settings.setPolicy("nope", Policy.ASK)
        val all = settings.snapshot()
        assertEquals(setOf("test.low", "test.critical"), all.keys)
        assertFalse(all.values.any { it.enabled })
        assertTrue("nope" !in all)
    }
}
