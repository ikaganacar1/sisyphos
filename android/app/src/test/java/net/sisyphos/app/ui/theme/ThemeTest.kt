package net.sisyphos.app.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ThemeTest {
    @Test
    fun anUnknownChoiceFollowsTheSystem() {
        ThemeChoice.entries.forEach { assertEquals(it, ThemeChoice.parse(it.key)) }
        assertEquals(ThemeChoice.SYSTEM, ThemeChoice.parse(null))
        assertEquals(ThemeChoice.SYSTEM, ThemeChoice.parse("sepia"))
    }

    private fun part(c: Float) = if (c <= 0.03928f) c / 12.92 else Math.pow((c + 0.055) / 1.055, 2.4)
    private fun light(c: Color) = 0.2126 * part(c.red) + 0.7152 * part(c.green) + 0.0722 * part(c.blue)
    private fun contrast(text: Color, ground: Color): Double {
        val a = light(text.compositeOver(ground))
        val b = light(ground)
        return (maxOf(a, b) + 0.05) / (minOf(a, b) + 0.05)
    }

    /** Every pair of text and ground the screens use, in both themes: WCAG AA for small text. */
    @Test
    fun allWordsCanBeRead() {
        fun pairs(s: ColorScheme, x: StoneColors) = listOf(
            "text" to (s.onBackground to s.background), "text on a group" to (s.onSurface to s.surfaceContainer),
            "second text" to (s.onSurfaceVariant to s.background), "second text on a group" to (s.onSurfaceVariant to s.surfaceContainer),
            "meta" to (x.muted to s.background), "meta on a group" to (x.muted to s.surfaceContainer), "meta in the bar" to (x.muted to s.surfaceContainerLow),
            "meta on code" to (x.muted to x.code), "code" to (x.codeText to x.code), "inline code" to (s.onBackground to s.surfaceContainerHigh),
            "at work" to (x.working to s.background), "at work on a group" to (x.working to s.surfaceContainer),
            "error" to (s.error to s.background), "error on a group" to (s.error to s.surfaceContainer),
            "link" to (s.primary to s.background), "link on a group" to (s.primary to s.surfaceContainer),
            "main button" to (s.onPrimary to s.primary), "stop button" to (s.onTertiary to s.tertiary),
            "chosen" to (s.onPrimaryContainer to s.primaryContainer), "chosen, second line" to (s.onPrimaryContainer.copy(alpha = 0.78f) to s.primaryContainer),
            "warning" to (s.onTertiaryContainer to s.tertiaryContainer), "trouble" to (s.onErrorContainer to s.errorContainer),
        )
        val weak = (pairs(NightStone, NightColors).map { "night " + it.first to it.second } + pairs(DayStone, DayColors).map { "day " + it.first to it.second })
            .map { (name, pair) -> name to contrast(pair.first, pair.second) }.filter { it.second < 4.5 }
        assertTrue(weak.toString(), weak.isEmpty())
    }
}
