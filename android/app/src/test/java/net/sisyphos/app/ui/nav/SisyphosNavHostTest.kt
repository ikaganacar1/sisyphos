package net.sisyphos.app.ui.nav

import android.app.Application
import android.content.Context
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import net.sisyphos.app.AppContainer
import net.sisyphos.app.data.db.ConversationEntity
import net.sisyphos.app.net.tls.ChainStore
import net.sisyphos.app.net.tls.InMemoryKeyProvider
import net.sisyphos.app.net.tls.TestPki
import net.sisyphos.app.ui.theme.SisyphosTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** The real navigation graph on the real container (Room on Robolectric; no server is reachable, which is fine). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w412dp-h900dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SisyphosNavHostTest {
    @get:Rule val rule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val keys = InMemoryKeyProvider()
    private lateinit var container: AppContainer

    @Before
    fun start() {
        File(context.filesDir, "pki").deleteRecursively()
        keys.create()
        val ca = TestPki.ca()
        ChainStore(File(context.filesDir, "pki")).save(TestPki.device(ca, keys.publicKey()), ca.cert)
        container = AppContainer(context, keys)
        runBlocking {
            for (id in listOf("A", "B")) {
                container.db.conversations().upsert(ConversationEntity(id, "Sohbet $id", "muse-fast", "t", "t"))
            }
        }
        rule.setContent { SisyphosTheme { SisyphosNavHost(container, null) } }
        rule.waitForIdle()
    }

    @After
    fun stop() {
        container.appScope.cancel()
    }

    private fun open(id: String) {
        container.requestOpenConversation(id)
        rule.waitUntil(20_000) { rule.onAllNodesWithText("Sohbet $id").fetchSemanticsNodes().size == 1 }
        rule.waitForIdle()
    }

    private fun typed(): String =
        rule.onNode(hasSetTextAction()).fetchSemanticsNode().config[SemanticsProperties.EditableText].text

    @Test
    fun aDraftTypedInOneChatNeverAppearsInAnotherAndIsBackWhenReturning() {
        open("A")
        rule.onNode(hasSetTextAction()).performTextInput("A icin gizli taslak")
        open("B") // a notification for another chat while this one is open
        assertEquals("", typed())
        rule.onNodeWithContentDescription("Gönder").assertIsNotEnabled()
        open("A")
        assertEquals("A icin gizli taslak", typed())
    }

    @Test
    fun aQuickDoubleTapOnBackLeavesTheChatListNotABlankScreen() {
        open("A")
        rule.mainClock.autoAdvance = false
        val back = rule.onNodeWithContentDescription("Sohbetlere dön")
        back.performClick()
        back.performClick() // the second tap lands while the first pop is still animating
        rule.mainClock.autoAdvance = true
        rule.waitForIdle()
        // the list, with its bottom bar, is what is left
        rule.onNodeWithText("Ayarlar").assertExists()
        rule.onNodeWithText("Sohbet A").assertExists()
    }

    @Test
    fun theBackArrowPopsExactlyOneChatAndADoubleTapDoesNotEmptyTheStack() {
        open("A")
        rule.onNode(hasSetTextAction()).performTextInput("A icin taslak")
        // something shared from another app opens a fresh chat over it
        container.offerShare(net.sisyphos.app.SharedContent.Text("paylaşılan metin"))
        rule.waitUntil(20_000) { typed() == "paylaşılan metin" }
        rule.waitForIdle()
        rule.mainClock.autoAdvance = false
        val back = rule.onNodeWithContentDescription("Sohbetlere dön")
        back.performClick()
        back.performClick()
        rule.mainClock.autoAdvance = true
        rule.waitForIdle()
        // one entry went: chat A is on screen again with its text, not the chat list
        assertEquals("A icin taslak", typed())
    }
}
