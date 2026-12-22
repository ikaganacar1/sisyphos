package net.sisyphos.app.ui.conversations

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** The words of the relative time, from string resources (`minutes` is a format with one `%d`). */
data class TimeWords(val now: String, val minutes: String, val yesterday: String)

/** The relative time of a list row ("şimdi", "4 dk", "13:58", "Dün", "Pzt", "18 Ara"). */
object TimeLabels {
    private val tr = Locale("tr")
    private val clock = DateTimeFormatter.ofPattern("HH:mm", tr)
    private val weekday = DateTimeFormatter.ofPattern("EEE", tr)
    private val dayMonth = DateTimeFormatter.ofPattern("d MMM", tr)

    fun parse(raw: String): Instant? = runCatching { Instant.parse(raw) }.getOrNull()
        ?: runCatching { java.time.OffsetDateTime.parse(raw).toInstant() }.getOrNull()

    fun row(updatedAt: String, now: Instant, zone: ZoneId, words: TimeWords): String {
        val then = parse(updatedAt) ?: return ""
        val age = Duration.between(then, now)
        if (age.isNegative || age < Duration.ofMinutes(1)) return words.now
        val day = then.atZone(zone).toLocalDate()
        val today = now.atZone(zone).toLocalDate()
        return when {
            day == today && age < Duration.ofMinutes(60) -> words.minutes.format(age.toMinutes())
            day == today -> clock.format(then.atZone(zone))
            day == today.minusDays(1) -> words.yesterday
            day.isAfter(today.minusDays(7)) -> weekday.format(then.atZone(zone))
            else -> dayMonth.format(then.atZone(zone))
        }
    }

    fun isToday(updatedAt: String, now: Instant, zone: ZoneId): Boolean {
        val then = parse(updatedAt) ?: return false
        return then.atZone(zone).toLocalDate() == LocalDate.ofInstant(now, zone)
    }

    fun clock(epochMs: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        clock.format(Instant.ofEpochMilli(epochMs).atZone(zone))

    /** The local clock time of a server timestamp, or null if it cannot be read. */
    fun clock(raw: String, zone: ZoneId = ZoneId.systemDefault()): String? =
        parse(raw)?.let { clock(it.toEpochMilli(), zone) }
}
