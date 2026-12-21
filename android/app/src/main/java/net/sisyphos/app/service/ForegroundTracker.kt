package net.sisyphos.app.service

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Whether any activity of the app is visible, from `ProcessLifecycleOwner` (A13). Tests call [set]. */
class ForegroundTracker {
    private val _state = MutableStateFlow(false)
    val state: StateFlow<Boolean> = _state.asStateFlow()
    val isForeground: Boolean get() = _state.value

    fun set(foreground: Boolean) {
        _state.value = foreground
    }

    /** Hooks the process lifecycle; call once from `Application.onCreate` (main thread). */
    fun install() {
        ProcessLifecycleOwner.get().lifecycle.addObserver(
            LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_START -> set(true)
                    Lifecycle.Event.ON_STOP -> set(false)
                    else -> Unit
                }
            },
        )
    }
}

/**
 * The connection service runs while the owner wants a permanent connection ("Sürekli bağlı") and otherwise
 * only while the app is on screen (A13). It never runs unpaired or after the server revoked the device.
 */
fun shouldRunService(paired: Boolean, needsPairing: Boolean, keepConnected: Boolean, foreground: Boolean): Boolean =
    paired && !needsPairing && (keepConnected || foreground)
