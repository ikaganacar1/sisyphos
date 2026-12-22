package net.sisyphos.app.ui.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import net.sisyphos.app.R
import net.sisyphos.app.ui.components.ButtonKind
import net.sisyphos.app.ui.components.StoneButton
import net.sisyphos.app.ui.stone.ClimbingStone
import net.sisyphos.app.ui.stone.drawStone
import net.sisyphos.app.ui.stone.ridgePath
import net.sisyphos.app.ui.stone.ridgePoints
import net.sisyphos.app.ui.theme.MetricStyle
import net.sisyphos.app.ui.theme.stone
import net.sisyphos.app.voice.DictationState

class MicControls(
    val state: DictationState,
    val start: () -> Unit,
    val finish: () -> Unit,
    val cancel: () -> Unit,
    val retry: () -> Unit,
)

/** Takes the composer's place while someone speaks and until the words are there. The draft waits behind it. */
@Composable
fun MicPanel(mic: MicControls) {
    val haptics = LocalHapticFeedback.current
    val state = mic.state
    Column(Modifier.fillMaxWidth()) {
        if (state is DictationState.Listening) VoiceRidge(state, Modifier.fillMaxWidth().height(72.dp).padding(top = 8.dp))
        Row(
            Modifier.fillMaxWidth().padding(start = 6.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
            Arrangement.spacedBy(8.dp), Alignment.CenterVertically,
        ) {
            IconButton(onClick = mic.cancel, modifier = Modifier.size(48.dp)) {
                Icon(Icons.Outlined.Close, stringResource(R.string.mic_cancel), Modifier.size(24.dp), MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (state == DictationState.Writing) ClimbingStone(height = 22.dp)
            Text(
                stringResource(
                    when (state) {
                        DictationState.Writing -> R.string.mic_writing
                        DictationState.Failed -> R.string.mic_failed
                        else -> R.string.mic_listening
                    },
                ),
                Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface,
            )
            if (state is DictationState.Listening) {
                Text("%d:%02d".format(state.seconds / 60, state.seconds % 60), style = MetricStyle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                val done = stringResource(R.string.mic_finish)
                Surface(
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.ContextClick)
                        mic.finish()
                    },
                    modifier = Modifier.size(48.dp).semantics { contentDescription = done },
                    shape = RoundedCornerShape(24.dp), color = MaterialTheme.colorScheme.primary,
                ) { Icon(Icons.Outlined.Check, null, Modifier.padding(12.dp)) }
            }
            if (state == DictationState.Failed) StoneButton(stringResource(R.string.chat_retry), mic.retry, kind = ButtonKind.QUIET)
        }
    }
}

/** What is being said, as land under the stone: loud is a hill, a pause is a valley. */
@Composable
private fun VoiceRidge(state: DictationState.Listening, modifier: Modifier) {
    val scheme = MaterialTheme.colorScheme
    val colors = MaterialTheme.stone
    Spacer(
        modifier.drawBehind {
            val radius = 9.dp.toPx()
            val points = ridgePoints(state.levels, size, now = size.width - radius * 2.4f, top = radius * 2 + 4.dp.toPx(), moved = 1f)
            if (points.isEmpty()) return@drawBehind
            drawPath(ridgePath(points, close = true), scheme.primaryContainer.copy(alpha = 0.80f))
            drawPath(ridgePath(points, close = false), scheme.primary, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round))
            drawStone(points.last().copy(y = points.last().y - radius * 0.95f), radius, state.count * 16f, colors.stone, colors.stoneLight)
        },
    )
}
