package net.sisyphos.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** One share from another app, numbered so that only the chat screen opened for it can take it. */
data class PendingShare(val serial: Long, val content: SharedContent)

/**
 * The hand-off between the share target and the new-chat screen opened for it. Each share gets a serial that goes
 * into that screen's route; [take] gives the content only to the screen with the same serial. An older new-chat
 * screen still on the back stack (or on top, while the navigation is in flight) can therefore never take it.
 */
class ShareInbox(firstSerial: Long = java.security.SecureRandom().nextLong() ushr 2) {
    private val _pending = MutableStateFlow<PendingShare?>(null)
    val pending: StateFlow<PendingShare?> = _pending.asStateFlow()
    // Random start: a route restored after a process death still carries a serial of the old process, and a counter
    // that began at 0 in every process would give the next share the same number.
    private var next = firstSerial

    @Synchronized
    fun offer(content: SharedContent): PendingShare = PendingShare(next++, content).also { _pending.value = it }

    /** The content of share [serial] if it is still waiting, exactly once; null for any other serial. */
    fun take(serial: Long): SharedContent? {
        while (true) {
            val current = _pending.value ?: return null
            if (current.serial != serial) return null
            if (_pending.compareAndSet(current, null)) return current.content
        }
    }
}
