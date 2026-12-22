package net.sisyphos.app.tools

/** The "Sisyphos telefonunda bir işlem yapmak istiyor" notification (spec §7); Task 10 implements it. */
interface ToolNotifier {
    fun show(proposalId: String, conversationId: String)
    fun cancel(proposalId: String)
}

object NoopToolNotifier : ToolNotifier {
    override fun show(proposalId: String, conversationId: String) = Unit
    override fun cancel(proposalId: String) = Unit
}
