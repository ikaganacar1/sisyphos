package net.sisyphos.app.ui.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.sisyphos.app.R
import net.sisyphos.app.net.api.EndpointKind
import net.sisyphos.app.net.events.ConnectionState
import net.sisyphos.app.ui.conversations.TimeLabels

@Composable
fun StatusDot(color: Color, size: Dp = 8.dp, modifier: Modifier = Modifier) {
    Spacer(modifier.size(size).background(color, CircleShape))
}

/** A 14 dp amber spinner for "something is happening" lines. */
@Composable
fun MiniSpinner(modifier: Modifier = Modifier, size: Dp = 14.dp) {
    CircularProgressIndicator(
        modifier = modifier.size(size),
        strokeWidth = 2.dp,
        color = MaterialTheme.colorScheme.primary,
        trackColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.25f),
    )
}

/** The pill from the mockups: a dot and a short label on a raised surface. */
@Composable
fun PillChip(
    label: String,
    dot: Color?,
    modifier: Modifier = Modifier,
    border: Color = Tones.ChipBorder,
    container: Color = MaterialTheme.colorScheme.surface,
) {
    Surface(
        modifier = modifier.height(32.dp),
        shape = RoundedCornerShape(16.dp),
        color = container,
        border = BorderStroke(1.dp, border),
    ) {
        Row(
            Modifier.padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (dot != null) StatusDot(dot)
            Text(
                label,
                style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.sp),
                color = MaterialTheme.colorScheme.onBackground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 180.dp),
            )
        }
    }
}


/** The connection state as the pill of the list header (mockup 2): general / LAN / none. */
@Composable
fun ConnectionChip(state: ConnectionState, modifier: Modifier = Modifier) {
    val text = connectionText(state)
    val ok = state is ConnectionState.Connected
    val connecting = state is ConnectionState.Connecting
    PillChip(
        label = text,
        dot = if (connecting) MaterialTheme.colorScheme.primary else if (ok) Tones.Green else Tones.Red,
        border = if (ok || connecting) Tones.ChipBorder else Tones.RedBorder,
        modifier = modifier,
    )
}

@Composable
fun connectionText(state: ConnectionState): String = when (state) {
    is ConnectionState.Connected ->
        stringResource(if (state.endpoint == EndpointKind.LAN) R.string.conn_lan else R.string.conn_public)
    ConnectionState.Connecting -> stringResource(R.string.conn_connecting)
    ConnectionState.NeedsPairing -> stringResource(R.string.conn_needs_pairing)
    is ConnectionState.Offline -> state.lastSeen?.let { stringResource(R.string.conn_offline_since,
        TimeLabels.clock(it)) }
        ?: stringResource(R.string.conn_offline)
}

/** The strip under the chat header while the phone is not connected. */
@Composable
fun ConnectionBanner(state: ConnectionState, modifier: Modifier = Modifier) {
    if (state is ConnectionState.Connected) return
    Surface(modifier = modifier.fillMaxWidth(), color = Tones.RedSurface) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (state is ConnectionState.Connecting) MiniSpinner() else StatusDot(Tones.Red, 7.dp)
            Text(
                connectionText(state) +
                    if (state is ConnectionState.Offline) " · " + stringResource(R.string.conn_banner_hint) else "",
                style = MaterialTheme.typography.bodySmall,
                color = Tones.SoftText,
            )
        }
    }
}

/** The blinking amber block after streaming text, drawn as a separate element. */
@Composable
fun blinkAlpha(): Float {
    val transition = rememberInfiniteTransition(label = "blink")
    val alpha by transition.animateFloat(
        initialValue = 1f,
        targetValue = 0f,
        animationSpec = infiniteRepeatable(tween(500, easing = LinearEasing), RepeatMode.Reverse),
        label = "blink-alpha",
    )
    return alpha
}

fun Modifier.blinking(alpha: Float): Modifier = this.alpha(alpha)
