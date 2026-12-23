package net.sisyphos.app.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.produceState
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay

/** The time in ms, read again every [everyMs] and as soon as the screen is back; it stands still while nobody looks. */
@Composable
internal fun rememberNow(everyMs: Long, clock: () -> Long = System::currentTimeMillis): State<Long> {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    return produceState(clock(), lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                value = clock()
                delay(everyMs)
            }
        }
    }
}
