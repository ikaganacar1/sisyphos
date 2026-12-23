package net.sisyphos.app.ui.components

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class NowTest {
    @get:Rule val rule = createComposeRule()

    private val screen = object : LifecycleOwner {
        val registry = LifecycleRegistry.createUnsafe(this)
        override val lifecycle: Lifecycle get() = registry
    }

    @Test
    fun theTimeGoesOnWhileTheScreenIsSeenAndIsReadAgainWhenItComesBack() {
        var clock = 0L
        var reads = 0
        lateinit var now: State<Long>
        screen.registry.currentState = Lifecycle.State.RESUMED
        rule.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides screen) {
                now = rememberNow(1_000) { reads++; clock }
            }
        }
        clock = 5
        rule.mainClock.advanceTimeBy(1_100)
        rule.runOnIdle { assertEquals(5L, now.value) }

        rule.runOnIdle { screen.registry.currentState = Lifecycle.State.CREATED }
        clock = 3_600_000
        val before = reads
        rule.mainClock.advanceTimeBy(10_000)
        rule.runOnIdle { assertEquals("nobody looks", before, reads) }

        rule.runOnIdle { screen.registry.currentState = Lifecycle.State.STARTED }
        rule.mainClock.advanceTimeBy(100)
        rule.runOnIdle { assertEquals(3_600_000L, now.value) }
    }
}
