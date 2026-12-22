package net.sisyphos.app.ui.conversations

import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TimeLabelsTest {
    private val zone = ZoneId.of("Europe/Istanbul")
    private val words = TimeWords("şimdi", "%d dk", "Dün")
    private val now = Instant.parse("2026-12-22T11:00:00Z") // 14:00 local, a Tuesday

    private fun label(then: String) = TimeLabels.row(then, now, zone, words)

    @Test
    fun recentAndSameDayTimes() {
        assertEquals("şimdi", label("2026-12-22T10:59:30Z"))
        assertEquals("4 dk", label("2026-12-22T10:56:00Z"))
        assertEquals("11:20", label("2026-12-22T08:20:00Z"))
    }

    @Test
    fun olderDays() {
        assertEquals("Dün", label("2026-12-21T09:00:00Z"))
        assertEquals("Paz", label("2026-12-20T09:00:00Z"))
        assertEquals("12 Ara", label("2026-12-12T09:00:00Z"))
    }

    @Test
    fun todayDetectionAndBadInput() {
        assertTrue(TimeLabels.isToday("2026-12-22T09:00:00Z", now, zone))
        assertFalse(TimeLabels.isToday("2026-12-21T09:00:00Z", now, zone))
        assertEquals("", label("not a time"))
    }

    @Test
    fun aServerTimestampIsShownOnTheLocalClock() {
        assertEquals("14:05", TimeLabels.clock("2026-12-22T11:05:09Z", zone)) // UTC+3
        assertEquals("14:05", TimeLabels.clock("2026-12-22T11:05:09.123456+00:00", zone))
        assertEquals(null, TimeLabels.clock("dün akşam", zone))
    }
}
