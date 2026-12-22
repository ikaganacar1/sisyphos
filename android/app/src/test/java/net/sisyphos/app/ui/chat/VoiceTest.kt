package net.sisyphos.app.ui.chat

import android.Manifest
import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import java.io.IOException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import net.sisyphos.app.data.db.ConversationEntity
import net.sisyphos.app.net.api.EndpointKind
import net.sisyphos.app.net.api.Speech
import net.sisyphos.app.net.events.ConnectionState
import net.sisyphos.app.ui.theme.SisyphosTheme
import net.sisyphos.app.voice.DictationState
import net.sisyphos.app.voice.FakePlayer
import net.sisyphos.app.voice.SOUND_RATE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Speaking and listening on the chat screen: tap, speak, tap, the words stand in the field, the answer is read. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w412dp-h900dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class VoiceTest {
    @get:Rule val rule = createComposeRule()
    private val chat = FakeChatBackend()
    private val player = FakePlayer()
    private val known = MutableStateFlow(false)
    private val reads = MutableStateFlow(true)
    private var offers: suspend () -> Boolean = { true }
    private var hears: suspend () -> String = { "ikinci kısım" }
    private val asked = mutableListOf<String>()
    private lateinit var vm: ChatViewModel
    private lateinit var voice: VoiceViewModel

    @Before
    fun setUp() {
        shadowOf(ApplicationProvider.getApplicationContext<Application>()).grantPermissions(Manifest.permission.RECORD_AUDIO)
        chat.conversations.value = mapOf("c1" to ConversationEntity("c1", "Başlık", "muse-fast", "t", "t"))
    }

    private fun show(connection: ConnectionState = ConnectionState.Connected(EndpointKind.LAN)) {
        vm = ChatViewModel(chat, "c1", prepare = { PreparedFile(ByteArray(1), "f", "image/jpeg") })
        voice = VoiceViewModel(
            VoiceBackend(
                known, { offers() }, { hears() },
                { id, piece, with -> asked += "$id/$piece/$with"; if (piece == 0) Speech.Sound("ses".encodeToByteArray()) else Speech.End },
                MutableStateFlow("antalia"), reads,
                { flow { emit(ShortArray(SOUND_RATE) { 900 }); awaitCancellation() } }, player,
            ),
        )
        rule.setContent { SisyphosTheme { ChatScreen(vm, connection, voice) {} } }
        rule.waitForIdle()
    }

    private fun tap(label: String) {
        rule.onNodeWithContentDescription(label).performClick()
        rule.waitForIdle()
    }

    @Test
    fun whatWasSaidJoinsTheDraftAndIsNotSent() {
        chat.rows.value = listOf(chat.message("a1", "assistant", "done", "Eski cevap."))
        show()
        vm.setDraft("ilk kısım")
        rule.waitForIdle()
        tap("Konuşarak yaz")
        rule.onNodeWithText("Dinliyorum").assertIsDisplayed()
        rule.onNodeWithText("0:01").assertIsDisplayed()
        tap("Bitir ve yazıya çevir")
        rule.onNodeWithText("ilk kısım ikinci kısım").assertIsDisplayed()
        assertTrue(chat.calls.none { it.startsWith("send") })
        vm.send()
        rule.waitForIdle()
        assertEquals(listOf(false), chat.sentExternal) // the owner's own words, however long
        chat.rows.value += chat.message("a2", "assistant", "pending")
        rule.waitForIdle()
        assertEquals(listOf("a2/0/antalia", "a2/1/antalia"), asked)
        chat.rows.value += chat.message("a3", "assistant", "pending")
        rule.waitForIdle()
        assertEquals(2, asked.size) // only the answer to the spoken question
    }

    @Test
    fun anAnswerToATypedQuestionIsNotReadByItself() {
        show()
        tap("Konuşarak yaz")
        tap("Bitir ve yazıya çevir")
        vm.setDraft("")
        vm.setDraft("yazdım")
        vm.send()
        chat.rows.value = listOf(chat.message("a1", "assistant", "pending"))
        rule.waitForIdle()
        assertTrue(asked.isEmpty())
    }

    @Test
    fun theOwnerCanSwitchTheReadingOffAndStillAskForIt() {
        reads.value = false
        show()
        tap("Konuşarak yaz")
        tap("Bitir ve yazıya çevir")
        vm.send()
        chat.rows.value = listOf(chat.message("a1", "assistant", "done", "Cevap."))
        rule.waitForIdle()
        assertTrue(asked.isEmpty())
        player.gate = kotlinx.coroutines.CompletableDeferred()
        tap("Sesli oku")
        assertEquals("a1", voice.reading.value)
        tap("Okumayı durdur")
        assertNull(voice.reading.value)
        assertTrue(!player.open)
    }

    @Test
    fun speakingSilencesTheReadingAndLeavingTheScreenEndsBoth() {
        chat.rows.value = listOf(chat.message("a1", "assistant", "done", "Cevap."))
        player.gate = kotlinx.coroutines.CompletableDeferred()
        show()
        tap("Sesli oku")
        tap("Konuşarak yaz")
        assertNull(voice.reading.value)
        voice.screenLeft()
        rule.waitForIdle()
        assertEquals(DictationState.Off, voice.listening.value)
        rule.onNodeWithText("ikinci kısım").assertIsDisplayed() // what was said is not lost
    }

    @Test
    fun aRecordingThatCouldNotBeSentIsTriedAgain() {
        hears = { throw IOException("offline") }
        show()
        tap("Konuşarak yaz")
        tap("Bitir ve yazıya çevir")
        rule.onNodeWithText("Kayıt yazıya çevrilemedi.").assertIsDisplayed()
        hears = { "oldu" }
        rule.onNodeWithText("Yeniden dene").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("oldu").assertIsDisplayed()
    }

    @Test
    fun withoutAVoiceOnTheServerThereIsNoMicrophone() {
        offers = { false }
        chat.rows.value = listOf(chat.message("a1", "assistant", "done", "Cevap."))
        show()
        rule.onNodeWithContentDescription("Konuşarak yaz").assertDoesNotExist()
        rule.onNodeWithContentDescription("Sesli oku").assertDoesNotExist()
        rule.onNodeWithContentDescription("Kopyala").assertExists()
    }

    @Test
    fun offlineWhatWasKnownStays() {
        known.value = true
        offers = { throw IOException("offline") }
        show()
        rule.onNodeWithContentDescription("Konuşarak yaz").assertIsDisplayed()
    }
}
