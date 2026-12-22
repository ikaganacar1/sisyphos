package net.sisyphos.app.ui.chat

import android.app.Application
import android.content.ClipboardManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import net.sisyphos.app.ui.theme.SisyphosTheme
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w412dp-h900dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AnswerMarkdownTest {
    @get:Rule val rule = createComposeRule()

    private fun body(chars: Int): String = buildString {
        append("BASLANGIC paragraf.\n\n")
        var i = 0
        while (length < chars) {
            i++
            append("Madde **$i** için `kod$i` açıklaması ve biraz uzunca bir metin parçası daha.\n\n- liste $i\n- liste ${i}b\n\n")
        }
    }

    private fun shown(sub: String) = rule.onAllNodesWithText(sub, substring = true).fetchSemanticsNodes(false).size

    @Test
    fun theShownAnswerStaysOnScreenWhileTheNextOneIsParsed() {
        var text by mutableStateOf(body(20_000))
        rule.setContent { SisyphosTheme { AnswerMarkdown(text) } }
        rule.waitUntil(10_000) { shown("liste") > 0 }
        rule.mainClock.autoAdvance = false
        var blank = 0
        repeat(12) { delta ->
            text += "ek$delta "
            repeat(6) {
                val t0 = System.nanoTime()
                rule.mainClock.advanceTimeByFrame()
                if (shown("liste") == 0) blank++
                val left = 16 - (System.nanoTime() - t0) / 1_000_000
                if (left > 0) Thread.sleep(left)
            }
        }
        assertEquals("frames without the answer", 0, blank)
    }

    private fun texts() = rule.onAllNodesWithText("", substring = true).fetchSemanticsNodes(false)
        .mapNotNull { it.config.getOrNull(SemanticsProperties.Text)?.joinToString { t -> t.text } }

    @Test
    fun htmlLikeTextShowsAsWrittenInsideAndOutsideCode() {
        val md = "Dönüş List<String> olmalı.\n\nSatır 1<br>Satır 2\n\n`List<String>` kodda\n\n" +
            "```kotlin\nval a: List<String> = x<br>y\n```\n\n<div>blok</div>\n\nSon"
        rule.setContent { SisyphosTheme { AnswerMarkdown(Citations.literalBlockHtml(md)) } }
        rule.waitUntil(10_000) { shown("Son") > 0 }
        val all = texts().joinToString("\n")
        assertTrue(all, "Dönüş List<String> olmalı." in all)
        assertTrue(all, "Satır 1<br>Satır 2" in all)
        assertTrue(all, "List<String>  kodda" in all || "List<String> kodda" in all)
        assertTrue(all, "val a: List<String> = x<br>y" in all)
        assertTrue(all, "<div>blok</div>" in all)
    }

    @Test
    fun aStreamingAnswerIsParsedAtMostOncePerWindowAndTheLastTextAlwaysArrives() {
        var text by mutableStateOf("a")
        var active by mutableStateOf(true)
        val seen = mutableListOf<String>()
        rule.mainClock.autoAdvance = false
        rule.setContent {
            val value = rememberThrottled(text, active, windowMs = 250)
            seen += value
        }
        rule.mainClock.advanceTimeByFrame()
        repeat(10) { n -> // ten deltas, 100 ms apart
            text = "a$n"
            rule.mainClock.advanceTimeBy(100)
        }
        rule.mainClock.advanceTimeBy(1000)
        rule.mainClock.advanceTimeByFrame()
        rule.mainClock.advanceTimeByFrame()
        assertEquals(seen.toString(), "a9", seen.last())
        assertTrue("distinct texts shown: ${seen.distinct()}", seen.distinct().size <= 6)
        rule.runOnUiThread {
            active = false
            text = "end"
        }
        rule.mainClock.autoAdvance = true
        rule.waitForIdle()
        assertEquals(seen.toString(), "end", seen.last()) // no waiting once the answer is complete
    }

    @Test
    fun aCodeBlockIsCopiedAsItWasWritten() {
        rule.setContent { SisyphosTheme { AnswerMarkdown("Şunu çalıştırın:\n\n```bash\nserve \\\n  --size 2\n```\n", immediate = true) } }
        rule.waitUntil(10_000) { shown("--size 2") > 0 }
        assertEquals("the language is named", 1, shown("bash"))
        rule.onNodeWithContentDescription("Kodu kopyala").performClick()
        rule.waitForIdle()
        val app = ApplicationProvider.getApplicationContext<Application>()
        val clip = app.getSystemService(ClipboardManager::class.java).primaryClip!!
        assertEquals("serve \\\n  --size 2", clip.getItemAt(0).text.toString().trimEnd())
    }
}
