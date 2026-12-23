package net.sisyphos.app.ui.models

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import net.sisyphos.app.net.api.EndpointKind
import net.sisyphos.app.net.events.ConnectionState
import net.sisyphos.app.ui.theme.SisyphosTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w412dp-h900dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ModelsNoticeTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun aNoticeThatIsReadCanBeClosed() {
        var closed = 0
        rule.setContent {
            SisyphosTheme {
                ModelsContent(ModelsUiState(notice = ModelsNotice.BUSY), ConnectionState.Connected(EndpointKind.LAN), {}, {}, {}, {}, { closed++ })
            }
        }
        rule.onNodeWithContentDescription("Uyarıyı kapat").assertIsDisplayed().performClick()
        assertEquals(1, closed)
    }
}
