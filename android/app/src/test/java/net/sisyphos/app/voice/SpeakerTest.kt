package net.sisyphos.app.voice

import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.advanceTimeBy
import net.sisyphos.app.net.api.Speech
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Plays nothing: every sound ends when the test says so. */
class FakePlayer : SoundPlayer {
    val played = mutableListOf<String>()
    var open = false
    var free = true
    var gate: CompletableDeferred<Unit>? = null
    var lose: () -> Unit = {}

    override fun open(onLost: () -> Unit): Boolean {
        lose = onLost
        open = free
        return free
    }

    override suspend fun play(sound: ByteArray) {
        played += sound.decodeToString()
        gate?.await()
    }

    override fun close() {
        open = false
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class SpeakerTest {
    private val player = FakePlayer()
    private val asked = mutableListOf<Pair<String, Int>>()
    private var failures = 0
    private var fetch: suspend (String, Int) -> Speech = { id, n -> if (n < 3) Speech.Sound("$id$n".encodeToByteArray()) else Speech.End }

    private fun TestScope.speaker() = Speaker(backgroundScope, { id, n -> asked += id to n; fetch(id, n) }, player, { failures++ })

    @Test
    fun readsEveryPieceInOrderAndThenGivesTheSoundBack() = runTest(UnconfinedTestDispatcher()) {
        val s = speaker()
        s.read("m")
        assertEquals(listOf("m0", "m1", "m2"), player.played)
        assertNull(s.reading.value)
        assertFalse(player.open)
        assertEquals(0, failures)
    }

    @Test
    fun fetchesAheadButNotTheWholeAnswer() = runTest(UnconfinedTestDispatcher()) {
        fetch = { id, n -> Speech.Sound("$id$n".encodeToByteArray()) }
        player.gate = CompletableDeferred()
        val s = speaker()
        s.read("m")
        assertEquals("m", s.reading.value)
        assertEquals(listOf("m0"), player.played)
        assertTrue("${asked.size}", asked.size in 2..3)
        s.stop()
        assertNull(s.reading.value)
        assertFalse(player.open)
    }

    @Test
    fun aSentenceThatIsNotWrittenYetIsAskedForAgain() = runTest(UnconfinedTestDispatcher()) {
        var tries = 0
        fetch = { _, n -> if (n == 1) Speech.End else if (tries++ < 2) Speech.Later else Speech.Sound("bir".encodeToByteArray()) }
        val s = speaker()
        s.read("m")
        assertEquals("m", s.reading.value)
        advanceTimeBy(1_000)
        assertEquals(listOf("bir"), player.played)
        assertEquals(listOf("m" to 0, "m" to 0, "m" to 0, "m" to 1), asked)
        assertNull(s.reading.value)
    }

    @Test
    fun anotherAnswerTakesOverAndALateEndOfTheFirstDoesNotStopIt() = runTest(UnconfinedTestDispatcher()) {
        val first = CompletableDeferred<Unit>()
        player.gate = first
        val s = speaker()
        s.read("a")
        player.gate = CompletableDeferred()
        s.read("b")
        first.complete(Unit)
        assertEquals("b", s.reading.value)
        assertTrue(player.open)
        assertEquals(listOf("a0", "b0"), player.played)
    }

    @Test
    fun aCallOrAFailureEndsTheReading() = runTest(UnconfinedTestDispatcher()) {
        player.gate = CompletableDeferred()
        val s = speaker()
        s.read("m")
        player.lose()
        assertNull(s.reading.value)
        assertEquals(0, failures)
        player.gate = null
        fetch = { _, _ -> throw IOException("offline") }
        s.read("m")
        assertNull(s.reading.value)
        assertFalse(player.open)
        assertEquals(1, failures)
    }

    @Test
    fun duringACallNothingIsRead() = runTest(UnconfinedTestDispatcher()) {
        player.free = false
        val s = speaker()
        s.read("m")
        assertNull(s.reading.value)
        assertTrue(asked.isEmpty())
        assertEquals(1, failures)
    }
}
