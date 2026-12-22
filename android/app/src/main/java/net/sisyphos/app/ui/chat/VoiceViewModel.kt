package net.sisyphos.app.ui.chat

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import net.sisyphos.app.net.api.Speech
import net.sisyphos.app.voice.Dictation
import net.sisyphos.app.voice.DictationNews
import net.sisyphos.app.voice.DictationState
import net.sisyphos.app.voice.SoundPlayer
import net.sisyphos.app.voice.SoundSource
import net.sisyphos.app.voice.Speaker

/** What the voice needs from the app; a test gives its own. */
class VoiceBackend(
    /** Whether the server can speak, as far as the app knows; kept for the life of the process. */
    val available: MutableStateFlow<Boolean>,
    val ask: suspend () -> Boolean,
    val transcribe: suspend (ByteArray) -> String,
    val speech: suspend (messageId: String, piece: Int, voice: String) -> Speech,
    val voice: Flow<String>,
    /** "Sesle sorduğumda cevabı oku". */
    val readsAnswers: Flow<Boolean>,
    val microphone: SoundSource,
    val player: SoundPlayer,
)

enum class VoiceNews { NOTHING_HEARD, NO_MICROPHONE, CANNOT_READ }

/** The microphone and the reading voice of one chat screen. One of them at a time: the phone would hear itself. */
class VoiceViewModel(private val backend: VoiceBackend) : ViewModel() {
    private val texts = Channel<String>(Channel.BUFFERED)
    private val messages = Channel<VoiceNews>(Channel.BUFFERED)

    /** What was said, for the composer. */
    val spoken: Flow<String> = texts.receiveAsFlow()
    val news: Flow<VoiceNews> = messages.receiveAsFlow()
    val available: StateFlow<Boolean> = backend.available

    private val speaker = Speaker(
        viewModelScope, { id, piece -> backend.speech(id, piece, backend.voice.first()) }, backend.player,
        onFailed = { messages.trySend(VoiceNews.CANNOT_READ) },
    )
    private val dictation = Dictation(
        viewModelScope, backend.microphone, backend.transcribe, onText = { texts.trySend(it) },
        onNews = { messages.trySend(if (it == DictationNews.NOTHING_HEARD) VoiceNews.NOTHING_HEARD else VoiceNews.NO_MICROPHONE) },
    )
    val listening: StateFlow<DictationState> = dictation.state
    val reading: StateFlow<String?> = speaker.reading

    /** Asked at every connection: the server may have got its voice since. */
    fun refresh() {
        viewModelScope.launch {
            try {
                backend.available.value = backend.ask()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Offline: what was known stays.
            }
        }
    }

    fun listen() {
        speaker.stop()
        dictation.start()
    }

    fun finish() = dictation.finish()
    fun retry() = dictation.retry()
    fun cancel() = dictation.cancel()

    fun read(messageId: String) {
        if (dictation.state.value == DictationState.Off) speaker.read(messageId)
    }

    /** The answer to a question that was asked aloud. */
    fun readAnswer(messageId: String) {
        viewModelScope.launch { if (backend.readsAnswers.first()) read(messageId) }
    }

    fun stopReading() = speaker.stop()

    /** The screen is gone: nothing listens or speaks behind it. A recording that is being written down goes on. */
    fun screenLeft() {
        speaker.stop()
        dictation.finish()
    }

    override fun onCleared() {
        speaker.stop()
        dictation.cancel()
    }
}
