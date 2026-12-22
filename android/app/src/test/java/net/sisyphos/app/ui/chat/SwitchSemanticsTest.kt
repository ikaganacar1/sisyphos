package net.sisyphos.app.ui.chat

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.performClick
import net.sisyphos.app.data.db.ConversationEntity
import net.sisyphos.app.net.api.EndpointKind
import net.sisyphos.app.net.events.ConnectionState
import net.sisyphos.app.ui.components.settings.SwitchRow
import net.sisyphos.app.ui.theme.SisyphosTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Every switch is one control with a spoken name and an on/off state (screen reader: "Web, açık"). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w412dp-h900dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SwitchSemanticsTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun aSettingsRowIsOneSwitchNamedByItsTitleAndAnywhereOnItFlipsIt() {
        var on by mutableStateOf(false)
        rule.setContent {
            SisyphosTheme { SwitchRow("Arka planda bağlı kal", "Bildirimler için", on, { on = it }) }
        }
        val row = rule.onNode(isToggleable() and hasText("Arka planda bağlı kal"))
        row.assertIsOff()
        row.performClick()
        row.assertIsOn()
        assertEquals(true, on)
    }

    @Test
    fun theWebAndToolsTogglesInTheComposerAreSwitchesWithAState() {
        val backend = FakeChatBackend()
        backend.conversations.value = mapOf("c1" to ConversationEntity("c1", "Başlık", "muse-fast", "t", "t"))
        val vm = ChatViewModel(backend, "c1", prepare = { PreparedFile(ByteArray(1), "f", "image/jpeg") })
        rule.setContent {
            SisyphosTheme { ChatScreen(vm, ConnectionState.Connected(EndpointKind.LAN)) {} }
        }
        rule.waitForIdle()
        val web = rule.onNode(isToggleable() and hasText("Web"))
        val before = vm.state.value.web
        if (before) web.assertIsOn() else web.assertIsOff()
        web.performClick()
        rule.waitForIdle()
        assertEquals(!before, vm.state.value.web)
        if (before) web.assertIsOff() else web.assertIsOn()
    }
}
