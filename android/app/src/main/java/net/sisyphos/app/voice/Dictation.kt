package net.sisyphos.app.voice

import java.io.ByteArrayOutputStream
import kotlin.math.log10
import kotlin.math.sqrt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

const val SOUND_RATE = 16_000

/** 16 kHz mono 16-bit sound; collecting it opens the microphone, cancelling closes it. */
fun interface SoundSource {
    fun sound(): Flow<ShortArray>
}

sealed interface DictationState {
    data object Off : DictationState

    /** [levels] is the loudness (0..1) of the last chunks, newest last; [count] says how many there have been. */
    data class Listening(val levels: List<Float> = emptyList(), val count: Int = 0, val seconds: Int = 0) : DictationState
    data object Writing : DictationState

    /** The recording is still in memory: it can be sent once more. */
    data object Failed : DictationState
}

/** What the owner is told about the voice; the last one is about reading aloud. */
enum class VoiceNews { NOTHING_HEARD, NO_MICROPHONE, CANNOT_READ }

/** Tap, speak, tap: the recording stays in memory and goes to the server's recogniser; the text comes back once. */
class Dictation(
    private val scope: CoroutineScope,
    private val source: SoundSource,
    private val transcribe: suspend (ByteArray) -> String,
    private val onText: (String) -> Unit,
    private val onNews: (VoiceNews) -> Unit,
) {
    private val _state = MutableStateFlow<DictationState>(DictationState.Off)
    val state: StateFlow<DictationState> = _state.asStateFlow()
    private var job: Job? = null
    private val pcm = ByteArrayOutputStream()

    fun start() {
        if (_state.value is DictationState.Listening || _state.value == DictationState.Writing) return
        pcm.reset()
        _state.value = DictationState.Listening()
        job = scope.launch {
            try {
                source.sound().collect(::add)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _state.value = DictationState.Off
                onNews(VoiceNews.NO_MICROPHONE)
            }
        }
    }

    private fun add(chunk: ShortArray) {
        val listening = _state.value as? DictationState.Listening ?: return
        val room = (MAX_BYTES - pcm.size()) / 2
        for (i in 0 until minOf(chunk.size, room)) {
            pcm.write(chunk[i].toInt())
            pcm.write(chunk[i].toInt() shr 8)
        }
        _state.value = DictationState.Listening(
            (listening.levels + level(chunk)).takeLast(LEVELS), listening.count + 1, pcm.size() / (2 * SOUND_RATE),
        )
        if (pcm.size() >= MAX_BYTES) finish()
    }

    /** The second tap, or two minutes have passed. */
    fun finish() {
        if (_state.value !is DictationState.Listening) return
        job?.cancel()
        if (pcm.size() < MIN_BYTES) {
            _state.value = DictationState.Off
            onNews(VoiceNews.NOTHING_HEARD)
        } else {
            send()
        }
    }

    fun retry() {
        if (_state.value == DictationState.Failed) send()
    }

    private fun send() {
        _state.value = DictationState.Writing
        job = scope.launch {
            val text = try {
                transcribe(pcm.toByteArray())
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _state.value = DictationState.Failed
                return@launch
            }
            pcm.reset()
            _state.value = DictationState.Off
            if (text.isBlank()) onNews(VoiceNews.NOTHING_HEARD) else onText(text.trim())
        }
    }

    /** Drops the recording. */
    fun cancel() {
        job?.cancel()
        pcm.reset()
        _state.value = DictationState.Off
    }

    companion object {
        const val LEVELS = 36
        const val MAX_BYTES = 120 * SOUND_RATE * 2 // the server takes two minutes
        const val MIN_BYTES = SOUND_RATE * 2 * 3 / 10 // shorter than 0.3 s is a slip of the finger

        /** Loudness as the ear takes it: -55 dB (a quiet room) is 0, -10 dB is 1. */
        internal fun level(chunk: ShortArray): Float {
            if (chunk.isEmpty()) return 0f
            val rms = sqrt(chunk.sumOf { it.toDouble() * it } / chunk.size) / Short.MAX_VALUE
            return if (rms <= 0) 0f else ((20 * log10(rms) + 55) / 45).toFloat().coerceIn(0f, 1f)
        }
    }
}
