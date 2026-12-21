package net.sisyphos.app.net.events

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BackoffTest {
    @Test
    fun doublesFromOneSecondToTheCapWithoutJitter() {
        val backoff = Backoff(random = { 0.5 })
        val delays = List(9) { backoff.next() }
        assertEquals(listOf(1000L, 2000, 4000, 8000, 16000, 32000, 60000, 60000, 60000), delays)
    }

    @Test
    fun jitterStaysWithinTwentyPercent() {
        val low = Backoff(random = { 0.0 })
        val high = Backoff(random = { 1.0 })
        repeat(12) {
            val l = low.next()
            val h = high.next()
            assertTrue(l <= h)
        }
        assertEquals(48_000L, low.next())
        assertEquals(72_000L, high.next())
        val first = Backoff(random = { 0.0 }).next()
        assertEquals(800L, first)
        assertEquals(1200L, Backoff(random = { 1.0 }).next())
    }

    @Test
    fun resetStartsOver() {
        val backoff = Backoff(random = { 0.5 })
        repeat(4) { backoff.next() }
        backoff.reset()
        assertEquals(1000L, backoff.next())
    }

    @Test
    fun defaultRandomStaysInBounds() {
        val backoff = Backoff()
        repeat(20) {
            val d = backoff.next()
            assertTrue(d in 800..72_000)
        }
    }
}
