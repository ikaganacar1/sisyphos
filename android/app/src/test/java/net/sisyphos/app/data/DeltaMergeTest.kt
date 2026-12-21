package net.sisyphos.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DeltaMergeTest {
    // U+1F600 is one code point but two UTF-16 units.
    private val smile = "\uD83D\uDE00"

    private fun merged(local: String, offset: Int, piece: String) =
        (DeltaMerge.merge(local, offset, piece) as MergeResult.Merged).text

    @Test
    fun appendsWhenOffsetEqualsLength() {
        assertEquals("hello world", merged("hello", 5, " world"))
        assertEquals("abc", merged("", 0, "abc"))
    }

    @Test
    fun lengthCountsCodePointsNotUtf16Units() {
        assertEquals(3, DeltaMerge.length("a${smile}b"))
        assertEquals(4, "a${smile}b".length)
        assertEquals("a${smile}bc", merged("a${smile}b", 3, "c"))
    }

    @Test
    fun offsetInCodePointsAppendsAfterAstralCharacters() {
        // Two emoji: 4 UTF-16 units, 2 code points. A UTF-16 based merge would see offset 2 as an overlap.
        assertEquals("$smile${smile}x", merged("$smile$smile", 2, "x"))
    }

    @Test
    fun skipsOverlapInCodePoints() {
        assertEquals("a${smile}bcd", merged("a${smile}b", 1, "${smile}bcd"))
        assertEquals("a${smile}b${smile}", merged("a${smile}b", 2, "b$smile"))
    }

    @Test
    fun fullyOverlappingPieceChangesNothing() {
        assertEquals("a${smile}b", merged("a${smile}b", 0, "a${smile}b"))
        assertEquals("a${smile}b", merged("a${smile}b", 1, smile))
    }

    @Test
    fun overlapIsNotSplitInsideASurrogatePair() {
        // overlap of 1 code point removes the whole emoji, not half of it
        assertEquals("${smile}z", merged(smile, 0, "${smile}z"))
    }

    @Test
    fun offsetPastTheLocalTextNeedsResync() {
        assertTrue(DeltaMerge.merge("ab", 3, "c") is MergeResult.NeedsResync)
        // offset 4 would equal the UTF-16 length of two emoji but the code point length is 2
        assertTrue(DeltaMerge.merge("$smile$smile", 3, "c") is MergeResult.NeedsResync)
        assertTrue(DeltaMerge.merge("a", -1, "c") is MergeResult.NeedsResync)
    }
}
