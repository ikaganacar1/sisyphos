package net.sisyphos.app.ui.chat

import android.app.Application
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performTouchInput
import net.sisyphos.app.data.db.ConversationEntity
import net.sisyphos.app.data.db.LocalStatus
import net.sisyphos.app.data.db.RunEntity
import net.sisyphos.app.net.api.EndpointKind
import net.sisyphos.app.net.events.ConnectionState
import net.sisyphos.app.ui.theme.SisyphosTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The real chat screen on Robolectric: where the text is, and what moves it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w412dp-h900dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ChatScreenScrollTest {
    @get:Rule val rule = createComposeRule()
    private val backend = FakeChatBackend()
    private val connection = ConnectionState.Connected(EndpointKind.LAN)

    @Before
    fun conversation() {
        backend.conversations.value = mapOf("c1" to ConversationEntity("c1", "Başlık", "muse-fast", "t", "t"))
    }

    private fun vm() = ChatViewModel(backend, "c1") { PreparedFile(ByteArray(1), "f", "image/jpeg") }

    private fun list() = rule.onNode(hasScrollToIndexAction())

    private fun yOf(text: String) = rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes(false)
        .firstOrNull()?.boundsInRoot?.top

    private fun dragDown(pixels: Int) = list().performTouchInput {
        down(Offset(300f, 300f))
        repeat(pixels / 60) { moveBy(Offset(0f, 60f)) }
        advanceEventTime(300)
        up()
    }

    private fun streaming(initial: Int): (String) -> Unit {
        var text = (1..initial).joinToString("\n\n") { "Paragraf-$it burada okunacak bir metin var." }
        backend.runs.value = mapOf("r1" to RunEntity("r1", "c1", "a1", "generating", "", "running"))
        fun push() {
            backend.rows.value = listOf(
                backend.message("u1", "user", "done", "soru", runId = "r1"),
                backend.message("a1", "assistant", "pending", text, runId = "r1"),
            )
        }
        push()
        return { more ->
            text += more
            push()
        }
    }

    /** The bottom edge of the message list on screen. */
    private fun bottom() = list().fetchSemanticsNode().boundsInRoot.bottom

    private fun onScreen(text: String): Boolean = yOf(text)?.let { it < bottom() } ?: false

    @Test
    fun opensAtTheEndOfTheConversation() {
        streaming(60)
        rule.setContent { SisyphosTheme { ChatScreen(vm(), connection) {} } }
        rule.waitUntil(20_000) { yOf("Paragraf-60 ") != null }
        rule.waitForIdle()
        assertTrue("the last paragraph is on screen", onScreen("Paragraf-60 "))
    }

    @Test
    fun whileFollowingTheEndStaysInViewAsTheAnswerGrows() {
        val grow = streaming(60)
        rule.setContent { SisyphosTheme { ChatScreen(vm(), connection) {} } }
        rule.waitUntil(20_000) { yOf("Paragraf-60 ") != null }
        for (i in 61..90) {
            grow("\n\nParagraf-$i burada okunacak bir metin var.")
            rule.waitUntil(20_000) { yOf("Paragraf-$i ") != null }
            rule.waitForIdle()
            assertTrue("Paragraf-$i is on screen: y=${yOf("Paragraf-$i ")} bottom=${bottom()}", onScreen("Paragraf-$i "))
        }
    }

    @Test
    fun aReaderAboveTheEndIsNotMovedByNewText() {
        val grow = streaming(60)
        rule.setContent { SisyphosTheme { ChatScreen(vm(), connection) {} } }
        rule.waitUntil(20_000) { yOf("Paragraf-60 ") != null }
        dragDown(600)
        rule.waitForIdle()
        val before = yOf("Paragraf-40 ")
        assertNotNull(before)
        for (i in 61..80) {
            grow("\n\nParagraf-$i burada okunacak bir metin var.")
            rule.waitUntil(20_000) { rule.onAllNodesWithText("Paragraf-$i ", substring = true).fetchSemanticsNodes(false).isNotEmpty() || true }
            rule.waitForIdle()
        }
        assertEquals(before, yOf("Paragraf-40 "))
    }

    @Test
    fun rotationKeepsWhereTheOwnerWasReading() {
        backend.rows.value = (1..30).map {
            backend.message("m%02d".format(it), if (it % 2 == 1) "user" else "assistant", "done",
                "Mesaj-$it " + "uzun metin ".repeat(20), runId = "r$it")
                .copy(createdAt = "2026-12-22T10:00:%02dZ".format(it))
        }
        val tester = StateRestorationTester(rule)
        tester.setContent { SisyphosTheme { ChatScreen(vm(), connection) {} } }
        rule.waitForIdle()
        dragDown(3_000) // the owner pulls the conversation down to read older messages
        rule.waitForIdle()
        val before = visible()
        assertTrue(before.toString(), "Mesaj-30" !in before)
        tester.emulateSavedInstanceStateRestore()
        rule.waitForIdle()
        val after = visible()
        // the same message is at the top; the last one may be cut differently by a pixel
        assertEquals(before.first(), after.first())
        assertTrue("$before vs $after", "Mesaj-30" !in after && (before.size - after.size) in -1..1)
    }

    private fun visible() = rule.onAllNodesWithText("Mesaj-", substring = true).fetchSemanticsNodes(false)
        .mapNotNull { it.config.getOrNull(SemanticsProperties.Text)?.first()?.text?.substringBefore(' ') }

    @Test
    fun theOwnersOwnMessageAlwaysGoesToTheEnd() {
        backend.rows.value = (1..30).map {
            backend.message("m%02d".format(it), if (it % 2 == 1) "user" else "assistant", "done",
                "Mesaj-$it " + "uzun metin ".repeat(20), runId = "r$it")
                .copy(createdAt = "2026-12-22T10:00:%02dZ".format(it))
        }
        val vm = vm()
        rule.setContent { SisyphosTheme { ChatScreen(vm, connection) {} } }
        rule.waitForIdle()
        dragDown(3_000) // reading far above
        rule.waitForIdle()
        assertTrue("Mesaj-30" !in visible())
        backend.rows.value = backend.rows.value + backend.message("k1", "user", LocalStatus.SENDING, "Benim yeni mesajım")
            .copy(createdAt = "2026-12-22T10:01:00Z")
        rule.waitForIdle()
        rule.waitUntil(20_000) { yOf("Benim yeni mesajım") != null }
        rule.waitForIdle()
        assertTrue("the new message is on screen", onScreen("Benim yeni mesajım"))
    }

    @Test
    fun aTouchAtTheEndWhileTextArrivesDoesNotEndFollowingNorTheCollector() {
        val grow = streaming(60)
        rule.setContent { SisyphosTheme { ChatScreen(vm(), connection) {} } }
        rule.waitUntil(20_000) { yOf("Paragraf-60 ") != null }
        rule.waitForIdle()
        // the finger goes down at the bottom and tries to push further (nothing to scroll), text arrives, finger up
        list().performTouchInput { down(Offset(300f, 600f)); moveBy(Offset(0f, -30f)) }
        grow("\n\nParagraf-61 burada okunacak bir metin var.")
        rule.waitForIdle()
        list().performTouchInput { up() }
        rule.waitForIdle()
        for (i in 62..80) {
            grow("\n\nParagraf-$i burada okunacak bir metin var.")
            rule.waitUntil(20_000) { yOf("Paragraf-$i ") != null }
            rule.waitForIdle()
            assertTrue("Paragraf-$i is on screen after a touch at the end", onScreen("Paragraf-$i "))
        }
    }

    @Test
    fun aFailedMessageOfTheOwnerAtTheEndDoesNotThrowARestoredReaderToTheEnd() {
        backend.rows.value = (1..30).map {
            backend.message("m%02d".format(it), if (it % 2 == 1) "user" else "assistant", "done",
                "Mesaj-$it " + "uzun metin ".repeat(20), runId = "r$it")
                .copy(createdAt = "2026-12-22T10:00:%02dZ".format(it))
        } + backend.message("k99", "user", LocalStatus.SEND_FAILED, "gitmeyen mesaj").copy(
            createdAt = "2026-12-22T10:05:00Z", errorCode = "network")
        val tester = StateRestorationTester(rule)
        tester.setContent { SisyphosTheme { ChatScreen(vm(), connection) {} } }
        rule.waitForIdle()
        dragDown(3_000)
        rule.waitForIdle()
        val before = visible()
        assertTrue(before.toString(), "Mesaj-30" !in before)
        tester.emulateSavedInstanceStateRestore()
        rule.waitForIdle()
        assertTrue("restored at the end instead of where the reader was: ${visible()}", "Mesaj-30" !in visible())
    }
}
