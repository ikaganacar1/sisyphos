package net.sisyphos.app.ui.chat

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import net.sisyphos.app.data.db.ConversationEntity
import net.sisyphos.app.net.api.EndpointKind
import net.sisyphos.app.net.events.ConnectionState
import net.sisyphos.app.ui.theme.SisyphosTheme
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** What the composer tells the view model about where text came from. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w412dp-h900dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ComposerPasteTest {
    @get:Rule val rule = createComposeRule()
    private val backend = FakeChatBackend()
    private lateinit var vm: ChatViewModel

    @Before
    fun screen() {
        backend.conversations.value = mapOf("c1" to ConversationEntity("c1", "Başlık", "muse-fast", "t", "t"))
        vm = ChatViewModel(backend, "c1", prepare = { PreparedFile(ByteArray(1), "f", "image/jpeg") })
        rule.setContent { SisyphosTheme { ChatScreen(vm, ConnectionState.Connected(EndpointKind.LAN)) {} } }
        rule.waitForIdle()
    }

    private fun clip(text: String) {
        val cm = ApplicationProvider.getApplicationContext<Context>().getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newPlainText("t", text))
    }

    @Test
    fun aShortPasteFromTheClipboardIsMarkedExternalButTypingIsNot() {
        rule.onNode(hasSetTextAction()).performTextInput("elle yazılan kısa bir şey")
        vm.send()
        rule.waitForIdle()
        assertEquals(listOf(false), backend.sentExternal)
        backend.rows.value = emptyList()
        clip("kısa")
        rule.onNode(hasSetTextAction()).performSemanticsAction(SemanticsActions.PasteText)
        rule.waitForIdle()
        vm.send()
        rule.waitForIdle()
        assertEquals(listOf(false, true), backend.sentExternal)
    }
}
