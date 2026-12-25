package net.sisyphos.app.ui.stone

import android.app.Application
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import net.sisyphos.app.ui.theme.SisyphosTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** What a finger can do on the hill and on the load of the server. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w412dp-h900dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HillsideTest {
    @get:Rule val rule = createComposeRule()
    private lateinit var toy: StoneToy
    private val scene get() = rule.onNodeWithTag("scene")
    private fun frames(n: Int) = repeat(n) { rule.mainClock.advanceTimeByFrame() }

    private fun show(content: @Composable (Modifier) -> Unit) {
        rule.mainClock.autoAdvance = false
        rule.setContent { SisyphosTheme { content(Modifier.fillMaxWidth().height(184.dp).testTag("scene")) } }
        frames(3)
    }

    private fun hill() = show {
        toy = rememberStoneToy(1f)
        Hillside({ toy.climb.value }, it, toy = toy)
    }

    @Test
    fun theStoneFollowsTheFingerRollsDownAndIsGivenBack() {
        hill()
        scene.performTouchInput { down(OnSlope(Size(width.toFloat(), height.toFloat()), 1f).middle) }
        repeat(10) {
            scene.performTouchInput { moveBy(Offset(-30f, 0f)) }
            frames(1)
        }
        assertTrue(toy.taken)
        val held = toy.climb.value
        assertTrue("$held", held in 0.3f..0.7f)
        scene.performTouchInput { up() }
        frames(30)
        assertTrue("it rolls: ${toy.climb.value}", toy.taken && toy.climb.value < held)
        frames(300)
        assertFalse("the page may move it again", toy.taken)
        assertEquals(0f, toy.climb.value, 0.02f)
    }

    @Test
    fun aFingerOnTheSkyLeavesTheStoneAlone() {
        hill()
        scene.performTouchInput {
            down(Offset(width * 0.2f, height * 0.2f))
            moveBy(Offset(40f, 60f))
            up()
        }
        frames(10)
        assertFalse(toy.taken)
        assertEquals(1f, toy.climb.value, 0f)
    }

    @Test
    fun aRestingFingerReadsTheLoadAndAScrollingOneDoesNot() {
        val read = mutableListOf<Int>()
        show { LoadRidge(List(36) { 0.5f }, List(36) { 0.2f }, 1, "yük", it) { ago, _, _ -> "$ago".also { read += ago } } }
        scene.performTouchInput {
            down(center)
            moveBy(Offset(0f, 80f))
            up()
        }
        frames(20)
        assertTrue("$read", read.isEmpty())
        scene.performTouchInput { down(center) }
        frames(20)
        val middle = read.last()
        assertTrue("$middle", middle in 14..20)
        scene.performTouchInput { moveTo(Offset(0f, 50f)) }
        frames(5)
        assertEquals("the oldest sample is at the left edge", 35, read.last())
    }
}
