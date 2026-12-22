package net.sisyphos.app.ui.chat

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import net.sisyphos.app.data.db.ConversationEntity
import net.sisyphos.app.net.api.EndpointKind
import net.sisyphos.app.net.events.ConnectionState
import net.sisyphos.app.ui.theme.SisyphosTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Long answers with real Markdown parsing, in the real chat screen. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w412dp-h900dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ChatScreenLongAnswersTest {
    @get:Rule val rule = createComposeRule()
    private val backend = FakeChatBackend()
    private val connection = ConnectionState.Connected(EndpointKind.LAN)

    @Before
    fun conversation() {
        backend.conversations.value = mapOf("c1" to ConversationEntity("c1", "Başlık", "muse-fast", "t", "t"))
    }

    private fun vm() = ChatViewModel(backend, "c1") { PreparedFile(ByteArray(1), "f", "image/jpeg") }
    private fun list() = rule.onNode(hasScrollToIndexAction())

    /** An answer of about [chars] characters in numbered paragraphs, with some Markdown in them. */
    private fun answer(tag: String, chars: Int): String = buildString {
        var i = 0
        while (length < chars) {
            i++
            append("$tag-P$i: Madde **$i** için `kod$i` açıklaması ve biraz uzunca bir metin parçası daha, ")
            append("satır kaydığında okunan yerin değişmediğini göstermek için.\n\n")
        }
    }

    private fun turns(count: Int, chars: Int) {
        backend.rows.value = (1..count).flatMap { n ->
            listOf(
                backend.message("u$n", "user", "done", "SORU-$n", runId = "r$n").copy(createdAt = "2026-12-22T10:%02d:00Z".format(n)),
                backend.message("a$n", "assistant", "done", answer("T$n", chars), runId = "r$n")
                    .copy(createdAt = "2026-12-22T10:%02d:30Z".format(n)),
            )
        }
    }

    /** A hard flick: the finger runs down the screen in 120 ms and lets go (the chat moves to older messages). */
    private fun swipeDownTowardsOlder() = list().performTouchInput {
        down(Offset(300f, 100f))
        repeat(6) { moveBy(Offset(0f, 120f), delayMillis = 20) }
        up()
    }

    /** The top of every numbered paragraph that is fully inside the message list. */
    private fun tops(): Map<String, Float> {
        val area = list().fetchSemanticsNode().boundsInRoot
        return rule.onAllNodesWithText("-P", substring = true).fetchSemanticsNodes(false).mapNotNull { n ->
            val t = n.config.getOrNull(SemanticsProperties.Text)?.joinToString { it.text } ?: return@mapNotNull null
            val b = n.boundsInRoot
            if (!t.substringBefore(":").contains("-P") || b.top < area.top || b.bottom > area.bottom) return@mapNotNull null
            t.substringBefore(":") to b.top
        }.toMap()
    }

    @Test
    fun aFastFlingUpThroughLongAnswersNeverMovesTheTextAnItemAtATime() {
        turns(8, 25_000)
        rule.setContent { SisyphosTheme { ChatScreen(vm(), connection) {} } }
        rule.waitForIdle()
        rule.mainClock.autoAdvance = false
        var worst = 0f
        var before = tops()
        repeat(3) { fling ->
            swipeDownTowardsOlder()
            for (it0 in 0 until 90) {
                val t0 = System.nanoTime()
                rule.mainClock.advanceTimeByFrame()
                val now = tops()
                // an anchor that was on screen last frame and still is: it may move by the fling's speed only
                // Scrolling moves every paragraph alike; an item that grows or shrinks moves those below it by more.
                val deltas = now.mapNotNull { (k, y) -> before[k]?.let { y - it } }
                if (deltas.size >= 2) {
                    val spread = deltas.max() - deltas.min()
                    worst = maxOf(worst, spread)
                }
                before = now
                val left = 16 - (System.nanoTime() - t0) / 1_000_000
                if (left > 0) Thread.sleep(left)
            }
        }
        assertTrue("paragraphs on screen shifted against each other by $worst px in one frame", worst < 300f)
    }

    private val labels = StageLabels("a", "b", "c", "d", "e", waitingTool = "f")

    private fun block(done: Boolean, chars: Int): ChatItem.Assistant {
        val m = backend.message("a1", "assistant", if (done) "done" else "pending", answer("T1", chars), runId = "r1")
        return ChatItem.Assistant(m, emptyList(), live = null, runId = "r1", failed = false, cancelled = false, truncated = false)
    }

    @Test
    fun aFinishedAnswerHasItsTextAndHeightInTheFirstFrame() {
        rule.mainClock.autoAdvance = false
        val item = block(true, 25_000)
        rule.setContent { SisyphosTheme { AssistantBlock(item, labels, {}, {}, {}, {}, {}) } }
        rule.mainClock.advanceTimeByFrame()
        val texts = rule.onAllNodesWithText("-P", substring = true).fetchSemanticsNodes(false)
            .mapNotNull { it.config.getOrNull(SemanticsProperties.Text)?.joinToString { t -> t.text } }
        rule.mainClock.autoAdvance = true
        assertTrue("no text in the first frame (height 0, then a jump)", texts.isNotEmpty())
        assertEquals("the first frame shows unparsed text (its height changes when it is parsed)", 0, texts.count { "**" in it })
    }

    private fun firstParagraph(): Int? = tops().minByOrNull { it.value }?.key?.substringAfter("-P")?.toIntOrNull()

    /** [widthDp] changes between the two screens: a rotation. The same width is a process death. */
    private fun readingAnAnswerSurvives(widthAfter: Int) {
        backend.rows.value = listOf(
            backend.message("u1", "user", "done", "SORU-1", runId = "r1").copy(createdAt = "2026-12-22T10:01:00Z"),
            backend.message("a1", "assistant", "done", answer("T1", 25_000), runId = "r1").copy(createdAt = "2026-12-22T10:01:30Z"),
            backend.message("u2", "user", "done", "SORU-2", runId = "r2").copy(createdAt = "2026-12-22T10:02:00Z"),
            backend.message("a2", "assistant", "done", "kısa cevap", runId = "r2").copy(createdAt = "2026-12-22T10:02:30Z"),
        )
        // a plain variable: the old screen does not recompose with it, only the restored one reads the new width
        var width = 412
        val tester = StateRestorationTester(rule)
        tester.setContent { SisyphosTheme { Box(androidx.compose.ui.Modifier.width(width.dp)) { ChatScreen(vm(), connection) {} } } }
        rule.waitForIdle()
        // read up to the middle of the long answer
        var guard = 0
        while ((firstParagraph() ?: 0) > 110 || firstParagraph() == null) {
            list().performTouchInput {
                down(Offset(200f, 100f))
                repeat(5) { moveBy(Offset(0f, 200f)) }
                advanceEventTime(300)
                up()
            }
            rule.waitForIdle()
            check(++guard < 60) { "never reached the middle of the answer" }
        }
        val before = firstParagraph()!!
        width = widthAfter
        tester.emulateSavedInstanceStateRestore()
        rule.waitForIdle()
        val after = firstParagraph()
        assertTrue("the answer was at P$before, after the restore the screen shows P$after", after != null && kotlin.math.abs(after - before) <= 4)
    }

    @Test
    fun aLongAnswerKeepsItsReadingPlaceOnRotation() = readingAnAnswerSurvives(widthAfter = 260)

    @Test
    fun aLongAnswerKeepsItsReadingPlaceAfterProcessDeath() = readingAnAnswerSurvives(widthAfter = 412)
}
