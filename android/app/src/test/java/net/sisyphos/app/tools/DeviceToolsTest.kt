package net.sisyphos.app.tools

import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test

class DeviceToolsTest {
    private class FakeProbe(val pct: Int?, val chg: Boolean?) : DeviceProbe {
        override fun batteryPercent() = pct
        override fun charging() = chg
        override fun network() = "wifi"
        override fun ringer() = "silent"
    }

    @Test
    fun deviceStatusReadsTheProbe() = runTest {
        val out = deviceStatus(FakeProbe(80, true)).executor.execute(JsonObject(emptyMap()))
        assertEquals("""{"battery_percent":80,"charging":true,"network":"wifi","ringer":"silent"}""", out.toString())
    }

    @Test
    fun anUnknownBatteryIsNull() = runTest {
        val out = deviceStatus(FakeProbe(null, null)).executor.execute(JsonObject(emptyMap()))
        assertEquals(JsonNull, out["battery_percent"])
        assertEquals(JsonNull, out["charging"])
    }

    @Test
    fun deviceTimeUsesZoneAndClock() = runTest {
        val spec = deviceTime({ Instant.parse("2026-12-22T11:05:00Z") }, { ZoneId.of("Europe/Istanbul") })
        val out = spec.executor.execute(JsonObject(emptyMap()))
        assertEquals("Europe/Istanbul", out["time_zone"]!!.jsonPrimitive.content)
        assertEquals("+03:00", out["utc_offset"]!!.jsonPrimitive.content)
        assertEquals("2026-12-22T14:05:00", out["local_time"]!!.jsonPrimitive.content)
        assertEquals("Salı", out["weekday"]!!.jsonPrimitive.content)
    }
}
