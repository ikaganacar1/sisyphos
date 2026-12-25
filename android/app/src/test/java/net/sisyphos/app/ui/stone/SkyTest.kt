package net.sisyphos.app.ui.stone

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import java.io.File
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SkyTest {
    private fun at(time: String) = Instant.parse(time).toEpochMilli()

    @Test
    fun theSunStandsWhereItDoesOverIstanbul() {
        assertEquals("a winter noon", 25.6, sunAt(at("2026-12-21T10:03:00Z")).first, 0.6)
        assertEquals("a summer noon", 72.4, sunAt(at("2026-06-21T10:06:00Z")).first, 0.6)
        assertEquals("sunset on 25 December, 17:40", 0.0, sunAt(at("2026-12-25T14:40:00Z")).first, 1.2)
        assertTrue("before noon the hours are negative", sunAt(at("2026-12-25T06:00:00Z")).second < 0)
    }

    @Test
    fun theMoonHasItsPhase() {
        assertEquals("full on 24 December 2026", 0.5, moonPhase(at("2026-12-24T01:28:00Z")), 0.03)
        assertEquals("new on 12 August 2026", 1.0, moonPhase(at("2026-08-12T17:37:00Z")).let { if (it < 0.5) it + 1 else it }, 0.03)
        val night = skyAt(at("2026-12-24T21:00:00Z"))
        assertTrue("a full moon is up at midnight", night.moon.shown > 0.9f && night.moon.y < 0.3f && night.sun.shown == 0f)
    }

    @Test
    fun theLightGoesOverWithoutAJump() {
        fun parts(sky: Sky) = listOf(sky.high, sky.low, sky.far, sky.middle, sky.near).flatMap { listOf(it.red, it.green, it.blue) } + sky.dark
        val day = (0..1440).map { parts(skyAt(at("2026-12-25T00:00:00Z") + it * 60_000L)) }
        val jump = day.zipWithNext { a, b -> a.zip(b) { x, y -> kotlin.math.abs(x - y) }.max() }.max()
        assertTrue("$jump in a minute", jump < 0.03f)
    }

    @Test
    fun theClockCanBeReadOnEverySky() {
        fun contrast(a: Double, b: Double) = (maxOf(a, b) + 0.05) / (minOf(a, b) + 0.05)
        for (month in 1..12) for (hour in 0..23) for (dark in listOf(true, false)) {
            val sky = skyAt(at("2026-%02d-15T%02d:20:00Z".format(month, hour)))
            val sign = if (sky.carriesWhite(dark)) 1.0 else 0.0
            assertTrue("$month $hour $dark", contrast(sky.tone(sky.high, dark).luminance().toDouble(), sign) >= 3.0)
        }
    }

    /** The panel draws the same hill: a colour changed on one side only would make two worlds of them. */
    @Test
    fun thePanelHasTheSameColours() {
        val scene = File("../../admin/scene.js").readText()
        fun colours(name: String) = Regex("""$name: \[([^\]]+)]""").find(scene)!!.groupValues[1].split(", ").map { Color(("ff" + it.trim('"', '#')).toLong(16)) }
        fun close(a: Color, b: Color) = maxOf(kotlin.math.abs(a.red - b.red), kotlin.math.abs(a.green - b.green), kotlin.math.abs(a.blue - b.blue)) < 0.004f
        fun same(name: String, sky: Sky) {
            val drawn = listOf(sky.high, sky.low, sky.disc, sky.far, sky.middle, sky.near)
            assertTrue(name, drawn.zip(colours(name)).all { (a, b) -> close(a, b) })
        }
        same("day", skyOf(40.0, 0.0, 0.0))
        same("night", skyOf(-40.0, 0.0, 0.0))
        same("dawn", skyOf(1.0, -80.0, 0.0))
        same("dusk", skyOf(1.0, 80.0, 0.0))
    }
}
