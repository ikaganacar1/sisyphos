package net.sisyphos.app.tools

import net.sisyphos.app.net.events.ToolProposalData
import net.sisyphos.app.net.events.ToolResolvedData

/** What the event sink hands to the tool side (implemented by ProposalCoordinator). */
interface ToolEvents {
    /** Inside the event's transaction: remember the proposal once. False for a replay. */
    suspend fun record(data: ToolProposalData, eventTs: String, conversationId: String): Boolean

    /** Inside the event's transaction: the gateway's final word. */
    suspend fun recordResolved(data: ToolResolvedData)

    /** Inside the sync.reset transaction: events were skipped, so no history can be called complete (T19). */
    suspend fun onSyncReset()

    /** After the sync.reset commit: proposals skipped by the cursor jump must be fetched again (plan P4a B3). */
    fun afterSyncReset() = Unit

    /**
     * Inside the transaction of a `conversation.deleted` event: drops the conversation's journal rows. The returned
     * action runs after the commit and cancels the notifications of those proposals.
     */
    suspend fun onConversationDeleted(conversationId: String): () -> Unit = {}

    /** After the commit. */
    fun process(proposalId: String)
    fun resolved(proposalId: String)
    fun onConnected()
}

object NoopToolEvents : ToolEvents {
    override suspend fun record(data: ToolProposalData, eventTs: String, conversationId: String) = false
    override suspend fun recordResolved(data: ToolResolvedData) = Unit
    override suspend fun onSyncReset() = Unit
    override fun process(proposalId: String) = Unit
    override fun resolved(proposalId: String) = Unit
    override fun onConnected() = Unit
}
