package net.sisyphos.app.ui.theme

import android.app.Application
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DaybreakTest {
    @get:Rule val rule = createComposeRule()

    /** Also when no picture of the old page can be taken, as here, where nothing is drawn on a screen. */
    @Test
    fun theChosenThemeAlwaysArrives() {
        var dark by mutableStateOf(false)
        rule.setContent { Daybreak(dark) { Text(if (it) "koyu" else "açık", Modifier.fillMaxSize()) } }
        rule.onNodeWithText("açık").assertExists()
        rule.runOnIdle { dark = true }
        rule.onNodeWithText("koyu").assertExists()
        rule.onRoot().performTouchInput {
            down(Offset(10f, 10f))
            up()
        }
        rule.runOnIdle { dark = false }
        rule.onNodeWithText("açık").assertExists()
        rule.runOnIdle { dark = true }
        rule.runOnIdle { dark = false }
        rule.onNodeWithText("açık").assertExists()
    }
}
