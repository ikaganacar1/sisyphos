package net.sisyphos.app.ui.chat

import android.app.Application
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import net.sisyphos.app.data.db.MessageEntity
import net.sisyphos.app.data.db.LocalStatus
import net.sisyphos.app.ui.theme.SisyphosTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What a message that did not go offers. A photo cannot be edited, so without "Yeniden gönder" it would be lost. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class FailedSendTest {
    @get:Rule val rule = createComposeRule()

    private fun show(code: String, reason: String?) = rule.setContent {
        val row = MessageEntity(
            id = "k", conversationId = "c", role = "user", text = "Bu ne?", status = LocalStatus.SEND_FAILED, model = null,
            attachmentsJson = "[\"u1\"]", createdAt = "t", errorCode = code, errorMessage = reason,
        )
        SisyphosTheme { UserBubble(ChatItem.User(row, UserDelivery.FAILED, attachmentCount = 1), {}) }
    }

    @Test
    fun aServerThatWasRestartingCanBeTriedAgain() {
        show("http_error", "Sisyphos şu an yanıt vermiyor.")
        rule.onNodeWithText("Yeniden gönder").assertExists()
        rule.onNodeWithText("Sisyphos şu an yanıt vermiyor.").assertExists()
    }

    @Test
    fun onlyAMessageTheNetworkKeptBackSaysThatItGoesByItself() {
        show("network", null)
        rule.onNodeWithText("Sunucuya ulaşılamadı. Bağlantı gelince kendiliğinden gönderilir.").assertExists()
        rule.onNodeWithText("Yeniden gönder").assertExists()
    }

    @Test
    fun aFinalRefusalIsNotOfferedAgain() {
        show("upload_not_found", "Ek bulunamadı.")
        rule.onNodeWithText("Yeniden gönder").assertDoesNotExist()
        rule.onNodeWithText("Ek bulunamadı.").assertExists()
    }
}
