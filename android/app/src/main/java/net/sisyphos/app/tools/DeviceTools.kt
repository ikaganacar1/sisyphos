package net.sisyphos.app.tools

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import net.sisyphos.app.R

/** What device.status reads. [AndroidDeviceProbe] wraps BatteryManager, ConnectivityManager and AudioManager. */
interface DeviceProbe {
    fun batteryPercent(): Int?
    fun charging(): Boolean?

    /** wifi | cellular | ethernet | vpn | other | none */
    fun network(): String

    /** normal | vibrate | silent | unknown */
    fun ringer(): String
}

private val LOCAL_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")

fun deviceStatus(probe: DeviceProbe) = ToolSpec(
    name = "device.status", version = 1, risk = Risk.LOW,
    titleRes = R.string.tool_device_status_title, descriptionRes = R.string.tool_device_status_desc,
    defaultPolicy = Policy.AUTO,
) { _ ->
    buildJsonObject {
        put("battery_percent", probe.batteryPercent())
        put("charging", probe.charging())
        put("network", probe.network())
        put("ringer", probe.ringer())
    }
}

fun deviceTime(clock: () -> Instant = Instant::now, zone: () -> ZoneId = ZoneId::systemDefault) = ToolSpec(
    name = "device.time", version = 1, risk = Risk.LOW,
    titleRes = R.string.tool_device_time_title, descriptionRes = R.string.tool_device_time_desc,
    defaultPolicy = Policy.AUTO,
) { _ ->
    val id = zone()
    val now = clock().atZone(id)
    buildJsonObject {
        put("time_zone", id.id)
        put("utc_offset", now.offset.id)
        put("local_time", LOCAL_TIME.format(now))
        put("weekday", now.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.forLanguageTag("tr")))
    }
}
