package net.sisyphos.app.voice

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import net.sisyphos.app.net.api.Speech

interface SoundPlayer {
    /** Takes the phone's sound for a reading; false when something more important has it (a call). */
    fun open(onLost: () -> Unit): Boolean

    /** Returns when the sound has been played. */
    suspend fun play(sound: ByteArray)
    fun close()
}

/** Reads one answer aloud, piece after piece; the next piece is fetched while one is played. */
class Speaker(
    private val scope: CoroutineScope,
    private val fetch: suspend (messageId: String, piece: Int) -> Speech,
    private val player: SoundPlayer,
    private val onFailed: () -> Unit,
) {
    private val _reading = MutableStateFlow<String?>(null)

    /** The message that is being read, from the tap until the last word. */
    val reading: StateFlow<String?> = _reading.asStateFlow()
    private var job: Job? = null

    fun read(messageId: String) {
        stop()
        if (!player.open(onLost = ::stop)) return onFailed()
        _reading.value = messageId
        job = scope.launch {
            try {
                coroutineScope {
                    val ready = Channel<ByteArray>(1)
                    launch {
                        var piece = 0
                        while (true) when (val answer = fetch(messageId, piece)) {
                            is Speech.Sound -> {
                                ready.send(answer.bytes)
                                piece++
                            }
                            Speech.Later -> delay(LATER_MS)
                            Speech.End -> break
                        }
                        ready.close()
                    }
                    for (sound in ready) player.play(sound)
                }
                stop()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                stop()
                onFailed()
            }
        }
    }

    fun stop() {
        if (_reading.value == null) return
        _reading.value = null
        job?.cancel()
        player.close()
    }

    private companion object {
        /** The server has already waited for the sentence; this only keeps a broken one from being asked in a loop. */
        const val LATER_MS = 200L
    }
}
