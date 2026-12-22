package net.sisyphos.app.voice

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn

/** The phone's microphone. The caller has asked for RECORD_AUDIO; without it Android gives an unusable recorder. */
object Microphone : SoundSource {
    private const val CHUNK = SOUND_RATE / 10

    @SuppressLint("MissingPermission")
    override fun sound(): Flow<ShortArray> = flow {
        val smallest = AudioRecord.getMinBufferSize(SOUND_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val recorder = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION, SOUND_RATE, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT, maxOf(smallest, SOUND_RATE * 2),
        )
        try {
            if (recorder.state != AudioRecord.STATE_INITIALIZED) throw IOException("no microphone")
            recorder.startRecording()
            val chunk = ShortArray(CHUNK)
            while (true) {
                val read = recorder.read(chunk, 0, CHUNK)
                if (read <= 0) throw IOException("the microphone stopped: $read")
                emit(chunk.copyOf(read))
            }
        } finally {
            recorder.release()
        }
    }.flowOn(Dispatchers.IO)
}
