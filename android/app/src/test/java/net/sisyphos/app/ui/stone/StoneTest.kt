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
    fun betweenTwoSamplesTheStoneIsOnTheDrawnLine() {
        val points = ridgePoints(listOf(0.2f, 0.8f, 0.5f, 0.9f), size, 350f, 40f, 1f)
        points.forEach { assertEquals(it.y, ridgeAt(points, it.x), 0.01f) }
        val middle = ridgeAt(points, (points[0].x + points[1].x) / 2)
        assertTrue(middle < points[0].y && middle > points[1].y)
        assertEquals("left of what is known: the first sample", points[0].y, ridgeAt(points, 0f), 0.01f)
        assertEquals("behind now", points.last().y, ridgeAt(points, 390f), 0.01f)
    }

    @Test
    fun aStoneLetGoRollsDownBouncesAndLies() {
        var stone = Roll(0.9f, 0f)
        val way = generateSequence(stone) { it.after(0.004f).also { next -> stone = next } }.takeWhile { !it.lies }.take(5_000).toList()
        assertTrue("it lies after ${way.size * 0.004f} s", way.size * 0.004f in 1f..3.5f)
        assertTrue(way.all { it.at in 0f..1.06f })
        val hit = way.indexOfFirst { it.at == 0f }
        assertTrue("it bounces, lower than it came from", way.drop(hit).maxOf { it.at } in 0.02f..0.3f)
    }

    @Test
    fun aStoneThrownUpDoesNotLeaveTheHill() {
        var stone = Roll(0.5f, 1.6f)
        repeat(200) {
            stone = stone.after(0.004f)
            assertTrue(stone.at <= 1.06f)
        }
        assertTrue("and comes back", stone.speed < 0)
    }
}
