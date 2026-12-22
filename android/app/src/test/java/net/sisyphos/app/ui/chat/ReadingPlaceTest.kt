package net.sisyphos.app.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReadingPlaceTest {
    @Test
    fun aPlaceComesBackAsItWasSaved() {
        val inText = ReadingPlace("m|1", 0.25f, TextPlace(12, 0.5f))
        assertEquals(inText, ReadingPlace.parse(inText.save()))
        val aboveTheText = ReadingPlace("m2", 0f, null)
        assertEquals(aboveTheText, ReadingPlace.parse(aboveTheText.save()))
    }

    @Test
    fun whatAnOlderVersionSavedIsIgnored() = assertNull(ReadingPlace.parse("m1|0.4"))
}
