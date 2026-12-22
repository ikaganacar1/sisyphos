package net.sisyphos.app.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaDataSource
import android.media.MediaPlayer
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine

/** Plays from memory: what is read aloud is never written to the phone's storage. */
class PhoneSpeaker(context: Context) : SoundPlayer {
    private val manager = context.getSystemService(AudioManager::class.java)
    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    private var focus: AudioFocusRequest? = null

    override fun open(onLost: () -> Unit): Boolean {
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT).setAudioAttributes(attributes)
            .setOnAudioFocusChangeListener { if (it < 0) onLost() }.build()
        focus = request
        return manager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    override suspend fun play(sound: ByteArray) {
        val player = MediaPlayer()
        try {
            suspendCancellableCoroutine { done ->
                player.setAudioAttributes(attributes)
                player.setOnCompletionListener { if (done.isActive) done.resume(Unit) }
                player.setOnErrorListener { _, what, extra ->
                    if (done.isActive) done.resumeWithException(IOException("player: $what $extra"))
                    true
                }
                player.setOnPreparedListener { it.start() }
                player.setDataSource(Bytes(sound))
                player.prepareAsync()
            }
        } finally {
            player.release()
        }
    }

    override fun close() {
        focus?.let(manager::abandonAudioFocusRequest)
        focus = null
    }

    private class Bytes(private val bytes: ByteArray) : MediaDataSource() {
        override fun getSize(): Long = bytes.size.toLong()
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (position >= bytes.size) return -1
            val count = minOf(size, bytes.size - position.toInt())
            bytes.copyInto(buffer, offset, position.toInt(), position.toInt() + count)
            return count
        }

        override fun close() = Unit
    }
}
