package net.sisyphos.app.voice

import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DictationTest {
    private val sound = Channel<ShortArray>(Channel.UNLIMITED)
    private var open = 0
    private val sent = mutableListOf<ByteArray>()
    private val texts = mutableListOf<String>()
    private val news = mutableListOf<DictationNews>()
    private var answer: suspend () -> String = { "Merhaba. " }

    private fun TestScope.dictation() = Dictation(
        backgroundScope,
        {
            flow {
                open++
                try {
                    for (chunk in sound) emit(chunk)
                    awaitCancellation()
                } finally {
                    open--
                }
            }
        },
        { sent += it; answer() }, { texts += it }, { news += it },
    )

    private fun second(value: Short = 1000) = ShortArray(SOUND_RATE) { value }

    @Test
    fun whatWasSaidComesBackAsTextOnceAndTheMicrophoneCloses() = runTest(UnconfinedTestDispatcher()) {
        val d = dictation()
        d.start()
        assertEquals(1, open)
        sound.send(shortArrayOf(1, -2) + second())
        val listening = d.state.value as DictationState.Listening
        assertEquals(1, listening.seconds)
        d.finish()
        assertEquals(DictationState.Off, d.state.value)
        assertEquals(0, open)
        assertEquals(listOf("Merhaba."), texts)
        assertArrayEquals(byteArrayOf(1, 0, -2, -1), sent.single().copyOf(4)) // little endian, as the server reads it
        assertEquals((SOUND_RATE + 2) * 2, sent.single().size)
    }

    @Test
    fun aSlipOfTheFingerIsNotSent() = runTest(UnconfinedTestDispatcher()) {
        val d = dictation()
        d.start()
        sound.send(ShortArray(SOUND_RATE / 10))
        d.finish()
        assertEquals(listOf(DictationNews.NOTHING_HEARD), news)
        assertTrue(sent.isEmpty() && texts.isEmpty() && open == 0)
    }

    @Test
    fun silenceIsSaidAndTheDraftIsLeftAlone() = runTest(UnconfinedTestDispatcher()) {
        answer = { " " }
        val d = dictation()
        d.start()
        sound.send(second(0))
        d.finish()
        assertEquals(listOf(DictationNews.NOTHING_HEARD), news)
        assertTrue(texts.isEmpty())
    }

    @Test
    fun aRecordingThatCouldNotBeSentIsKeptForAnotherTry() = runTest(UnconfinedTestDispatcher()) {
        answer = { throw IOException("offline") }
        val d = dictation()
        d.start()
        sound.send(second())
        d.finish()
        assertEquals(DictationState.Failed, d.state.value)
        answer = { "Şimdi oldu." }
        d.retry()
        assertEquals(listOf("Şimdi oldu."), texts)
        assertArrayEquals(sent[0], sent[1])
    }

    @Test
    fun cancellingDropsTheRecordingAlsoWhileItIsWrittenDown() = runTest(UnconfinedTestDispatcher()) {
        val gate = CompletableDeferred<String>()
        answer = { gate.await() }
        val d = dictation()
        d.start()
        sound.send(second())
        d.cancel()
        assertEquals(DictationState.Off to 0, d.state.value to open)
        d.start()
        sound.send(second())
        d.finish()
        assertEquals(DictationState.Writing, d.state.value)
        d.cancel()
        gate.complete("Geç kaldı.")
        assertTrue(texts.isEmpty())
        assertEquals(DictationState.Off, d.state.value)
        assertEquals(SOUND_RATE * 2, sent.single().size) // nothing of the first recording
    }

    @Test
    fun itEndsByItselfAfterTwoMinutesAndNeverSendsMore() = runTest(UnconfinedTestDispatcher()) {
        val d = dictation()
        d.start()
        repeat(121) { if (d.state.value is DictationState.Listening) sound.send(ShortArray(SOUND_RATE + 7)) }
        assertEquals(Dictation.MAX_BYTES, sent.single().size)
        assertEquals(0, open)
    }

    @Test
    fun aMicrophoneThatDoesNotOpenIsSaid() = runTest(UnconfinedTestDispatcher()) {
        val d = Dictation(backgroundScope, { flow { throw IOException("busy") } }, { "" }, { texts += it }, { news += it })
        d.start()
        assertEquals(listOf(DictationNews.NO_MICROPHONE), news)
        assertEquals(DictationState.Off, d.state.value)
    }

    @Test
    fun loudnessRunsFromAQuietRoomToALoudVoice() {
        assertEquals(0f, Dictation.level(ShortArray(100)), 0f)
        assertEquals(0f, Dictation.level(ShortArray(100) { 30 }), 0f)
        assertEquals(1f, Dictation.level(ShortArray(100) { Short.MIN_VALUE }), 0f)
        val voice = Dictation.level(ShortArray(100) { if (it % 2 == 0) 2000 else -2000 })
        assertTrue("$voice", voice in 0.5f..0.8f)
    }
}
