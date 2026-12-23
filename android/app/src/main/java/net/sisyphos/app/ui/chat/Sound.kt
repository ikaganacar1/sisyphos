package net.sisyphos.app.ui.chat

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleStartEffect
import net.sisyphos.app.R
import net.sisyphos.app.voice.VoiceNews

class Sound(val mic: MicControls, val aloud: ReadAloud)

/** Ties the voice to a chat screen: the permission, the news, and silence when the screen goes. Null without a voice. */
@Composable
fun rememberSound(voice: VoiceViewModel, connected: Boolean, onSpoken: (String) -> Unit, say: (String) -> Unit): Sound? {
    val available by voice.available.collectAsState()
    val listening by voice.listening.collectAsState()
    val reading by voice.reading.collectAsState()
    val tell by rememberUpdatedState(say)
    val texts = mapOf(
        VoiceNews.NOTHING_HEARD to stringResource(R.string.voice_nothing_heard),
        VoiceNews.NO_MICROPHONE to stringResource(R.string.voice_no_microphone),
        VoiceNews.CANNOT_READ to stringResource(R.string.voice_cannot_read),
    )
    val refused = stringResource(R.string.voice_no_permission)
    LaunchedEffect(voice, connected) { if (connected) voice.refresh() }
    LaunchedEffect(voice) { voice.spoken.collect { onSpoken(it) } }
    LaunchedEffect(voice) { voice.news.collect { tell(texts.getValue(it)) } }
    val activity = LocalActivity.current
    LifecycleStartEffect(voice) {
        onStopOrDispose { if (activity?.isChangingConfigurations != true) voice.screenLeft() }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) voice.listen() else tell(refused)
    }
    if (!available) return null
    val context = LocalContext.current
    return Sound(
        MicControls(
            listening,
            start = {
                val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                if (granted) voice.listen() else permission.launch(Manifest.permission.RECORD_AUDIO)
            },
            finish = voice::finish, cancel = voice::cancel, retry = voice::retry,
        ),
        ReadAloud(reading, voice::read, voice::stopReading),
    )
}
