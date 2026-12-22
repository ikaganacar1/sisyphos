package net.sisyphos.app.ui.chat

import android.app.Application
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import net.sisyphos.app.data.db.LocalStatus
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
class UserBubbleTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun aMessageWaitingForTheConnectionCanBeDeleted() {
        val discarded = mutableListOf<String>()
        val message = FakeChatBackend().message("k2", "user", LocalStatus.SENDING, "bekleyen")
        rule.setContent {
            SisyphosTheme {
                UserBubble(ChatItem.User(message, UserDelivery.WAITING, 0), onResend = {}, onEdit = {}, onDiscard = { discarded += it })
            }
        }
        rule.onNodeWithText("Bağlantı bekleniyor", substring = true).assertExists()
        rule.onNodeWithText("Sil").performClick()
        assertEquals(listOf("k2"), discarded)
    }
}
