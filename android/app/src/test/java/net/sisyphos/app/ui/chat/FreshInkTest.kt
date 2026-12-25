package net.sisyphos.app.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FreshInkTest {
    private val ms = 1_000_000L

    @Test
    fun eachPieceDriesByItself() {
        var ink = Ink().grown(10).dried(100 * ms)
        ink = ink.grown(25).dried(400 * ms)
        assertEquals(listOf(Stroke(0, 100 * ms), Stroke(10, 400 * ms)), ink.strokes)
        ink = ink.dried(1_050 * ms)
        assertEquals("the first piece is dry", listOf(Stroke(10, 400 * ms)), ink.strokes)
        assertTrue(ink.dried(1_400 * ms).strokes.isEmpty())
        assertEquals(25, ink.length)
    }

    @Test
    fun aTextThatGetsShorterForgetsWhatIsGone() {
        val ink = Ink().grown(10).grown(12).grown(9)
        assertEquals(9, ink.length)
        assertEquals("what is left goes on drying", listOf(Stroke(0)), ink.strokes)
        assertEquals("and the same length is no news", ink, ink.grown(9))
    }

    @Test
    fun wordsKeepTheirSpacesAndLeaveNothingOut() {
        val text = "Bir iki  üç."
        assertEquals(listOf("Bir ", "iki  ", "üç."), words(text, 0, text.length).map { text.substring(it) })
        assertEquals("a piece can begin in a word", listOf("r ", "ik"), words(text, 2, 6).map { text.substring(it) })
        assertTrue(words(text, 4, 4).isEmpty())
    }
}
