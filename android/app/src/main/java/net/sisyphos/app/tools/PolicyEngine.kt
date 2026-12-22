package net.sisyphos.app.tools

sealed interface Decision {
    data object Auto : Decision
    data object Ask : Decision

    /** [status] is what the gateway is told: `denied` or `unsupported`. */
    data class Deny(val status: String) : Decision
}

data class ToolSetting(val enabled: Boolean, val policy: Policy)

/**
 * The policy table of spec §11.2, top to bottom, first match wins. `forced_ask` and the phone's own taint check only
 * ever lift auto to ask; they never open a disabled or denied tool. Argument, loop and quota checks come after this
 * (ProposalCoordinator, plan P4a T18).
 */
object PolicyEngine {
    const val DENIED = "denied"
    const val UNSUPPORTED = "unsupported"

    fun decide(spec: ToolSpec?, setting: ToolSetting?, hasPermissions: Boolean, tainted: Boolean): Decision = when {
        spec == null -> Decision.Deny(UNSUPPORTED)
        setting == null || !setting.enabled || setting.policy == Policy.DENY -> Decision.Deny(DENIED)
        !hasPermissions -> Decision.Deny(UNSUPPORTED)
        spec.risk == Risk.CRITICAL -> Decision.Ask
        tainted -> Decision.Ask
        setting.policy == Policy.AUTO -> Decision.Auto
        else -> Decision.Ask
    }
}
