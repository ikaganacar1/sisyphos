package net.sisyphos.app.tools

/** The "Sisyphos telefonunda bir işlem yapmak istiyor" notification (spec §7); Task 10 implements it. */
interface ToolNotifier {
    /** [timeoutMs] is what is left of the window: the notification goes away by itself when it has run out. */
    fun show(proposalId: String, conversationId: String, timeoutMs: Long)
    fun cancel(proposalId: String)

    /** Every open tool notification (the pairing was removed). */
    fun cancelAll()
}

object NoopToolNotifier : ToolNotifier {
    override fun show(proposalId: String, conversationId: String, timeoutMs: Long) = Unit
    override fun cancel(proposalId: String) = Unit
    override fun cancelAll() = Unit
}
