package net.sisyphos.app.tools

class ToolRegistry(val all: List<ToolSpec>) {
    private val byName = all.associateBy { it.name }

    fun get(name: String): ToolSpec? = byName[name]

    companion object {
        fun default(probe: DeviceProbe): ToolRegistry = ToolRegistry(listOf(deviceStatus(probe), deviceTime()))
    }
}
