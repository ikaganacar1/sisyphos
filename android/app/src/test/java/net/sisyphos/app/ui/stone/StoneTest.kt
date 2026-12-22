package net.sisyphos.app.ui.stone

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StoneTest {
    @Test
    fun theStoneClimbsSlipsAndNeverJumps() {
        val at = (0..1000).map { climbAt(it / 1000f) }
        assertEquals(0f, at.first(), 0f)
        assertEquals("the loop starts again where it ended", 0f, at.last(), 0.001f)
        assertTrue(at.all { it in 0f..1f })
        assertTrue("a jump", at.zipWithNext { a, b -> abs(b - a) }.max() < 0.02f)
        assertTrue("it climbs longer than it falls", at.indexOf(at.max()) > 600)
    }

    @Test
    fun oneTurnIsOneCircumference() = assertEquals(360f, turnAfter((2 * Math.PI * 10).toFloat(), 10f), 0.01f)

    private val size = Size(400f, 200f)

    @Test
    fun theNewestSampleIsAtNowAndTheOlderOnesOneStepApart() {
        val points = ridgePoints(listOf(0f, 0.5f, 1f), size, now = 350f, top = 40f, moved = 1f)
        assertEquals(350f, points.last().x, 0f)
        assertEquals(40f, points.last().y, 0.01f)
        assertEquals(10f, points[2].x - points[1].x, 0.01f)
        assertEquals(10f, points[1].x - points[0].x, 0.01f)
        assertTrue("zero load is still a line above the ground", points[0].y < size.height)
        assertTrue(ridgePoints(emptyList(), size, 350f, 40f, 1f).isEmpty())
    }

    @Test
    fun aNewSampleStartsWhereTheLandWas() {
        val before = ridgePoints(listOf(0.2f, 0.8f), size, 350f, 40f, moved = 1f)
        val after = ridgePoints(listOf(0.2f, 0.8f, 0.4f), size, 350f, 40f, moved = 0f)
        assertEquals(before[0], after[0])
        assertEquals(before[1], after[1])
        assertEquals("and the stone's height with it", before.last().y, after.last().y, 0.01f)
    }

    @Test
    fun samplesOutOfRangeStayInTheDrawing() {
        val points = ridgePoints(listOf(-1f, 7f), size, 350f, 40f, 1f)
        assertTrue(points.all { it.y in 40f..200f })
    }

    @Test
    fun theLineNeverGoesBeyondItsSamples() {
        val points = listOf(Offset(0f, 100f), Offset(10f, 20f), Offset(20f, 20f), Offset(30f, 90f), Offset(40f, 95f))
        val slopes = ridgeSlopes(points)
        assertEquals("level on the plateau", 0f, slopes[1], 0f)
        assertEquals(0f, slopes[2], 0f)
        assertEquals("level under the stone", 0f, slopes.last(), 0f)
        for (i in 1 until points.size) {
            val a = points[i - 1]
            val b = points[i]
            val third = (b.x - a.x) / 3
            val pull = listOf(a.y, a.y + slopes[i - 1] * third, b.y - slopes[i] * third, b.y)
            for (step in 0..20) {
                val t = step / 20f
                val u = 1 - t
                val y = u * u * u * pull[0] + 3 * u * u * t * pull[1] + 3 * u * t * t * pull[2] + t * t * t * pull[3]
                assertTrue("$y between ${a.y} and ${b.y}", y >= minOf(a.y, b.y) - 0.01f && y <= maxOf(a.y, b.y) + 0.01f)
            }
        }
    }

    @Test
    fun everyHourHasItsLightAndTheClockCanBeReadOnIt() {
        assertEquals(Light.DAWN, Light.at(6))
        assertEquals(Light.DAY, Light.at(12))
        assertEquals(Light.DUSK, Light.at(19))
        assertEquals(Light.NIGHT, Light.at(23))
        assertEquals(Light.NIGHT, Light.at(0))
        fun part(c: Float) = if (c <= 0.03928f) c / 12.92 else Math.pow((c + 0.055) / 1.055, 2.4)
        fun luminance(c: androidx.compose.ui.graphics.Color) = 0.2126 * part(c.red) + 0.7152 * part(c.green) + 0.0722 * part(c.blue)
        for (light in Light.entries) {
            val sky = luminance(light.high)
            val sign = if (light.carriesWhite(dark = false)) 1.0 else 0.0
            val contrast = (maxOf(sky, sign) + 0.05) / (minOf(sky, sign) + 0.05)
            assertTrue("$light: $contrast", contrast >= 3.0)
        }
    }
}
