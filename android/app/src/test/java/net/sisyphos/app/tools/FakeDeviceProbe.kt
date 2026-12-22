package net.sisyphos.app.tools

/** A probe with fixed values that counts its reads, so a test can prove a tool did or did not run. */
class FakeDeviceProbe(private val battery: Int? = 80) : DeviceProbe {
    var reads = 0
    override fun batteryPercent(): Int? {
        reads++
        return battery
    }

    override fun charging() = true
    override fun network() = "wifi"
    override fun ringer() = "normal"
}
