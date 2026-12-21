package net.sisyphos.app.data

import java.util.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UlidTest {
    @Test
    fun hasTheUlidShape() {
        val id = Ulid.generate()
        assertEquals(26, id.length)
        assertTrue(id.all { it in "0123456789ABCDEFGHJKMNPQRSTVWXYZ" })
        assertTrue(id.length in 8..64) // client_msg_id limits (spec §5.2.2)
    }

    @Test
    fun timeComesFirstSoIdsSortByTime() {
        val a = Ulid.generate(1_000, Random(1))
        val b = Ulid.generate(2_000, Random(1))
        assertTrue(a < b)
        assertEquals("0000000000", Ulid.generate(0, Random(1)).substring(0, 10))
        assertEquals("01ARYZ6S41", Ulid.generate(1469918176385L, Random(1)).substring(0, 10))
    }

    @Test
    fun idsDiffer() {
        assertEquals(1000, (1..1000).map { Ulid.generate() }.toSet().size)
    }
}
