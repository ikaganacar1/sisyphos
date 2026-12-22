package net.sisyphos.app.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import net.sisyphos.app.R
import net.sisyphos.app.net.api.EndpointKind
import net.sisyphos.app.net.events.ConnectionState
import net.sisyphos.app.ui.conversations.TimeLabels
import net.sisyphos.app.ui.stone.ClimbingStone
import net.sisyphos.app.ui.theme.LocalStill
import net.sisyphos.app.ui.theme.Motion
import net.sisyphos.app.ui.theme.stone

/** A pressed thing gives way a little and comes back on a spring. */
@Composable
fun Modifier.sinks(source: InteractionSource, depth: Float = 0.97f): Modifier {
    val pressed by source.collectIsPressedAsState()
    val scale = animateFloatAsState(if (pressed && !LocalStill.current) depth else 1f, Motion.quick(), label = "sink")
    return graphicsLayer {
        scaleX = scale.value
        scaleY = scale.value
    }
}

enum class ButtonKind { MAIN, QUIET, DANGER }

/** The one button of the app: the main action of a screen is MAIN, everything beside it QUIET. */
@Composable
fun StoneButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    kind: ButtonKind = ButtonKind.MAIN,
    icon: ImageVector? = null,
    enabled: Boolean = true,
) {
    val source = remember { MutableInteractionSource() }
    val scheme = MaterialTheme.colorScheme
    val (container, content) = when (kind) {
        ButtonKind.MAIN -> scheme.primary to scheme.onPrimary
        ButtonKind.QUIET -> scheme.surfaceContainerHigh to scheme.onSurface
        ButtonKind.DANGER -> scheme.errorContainer to scheme.onErrorContainer
    }
    Button(
        onClick = onClick,
        modifier = modifier.heightIn(min = 48.dp).sinks(source),
        enabled = enabled,
        shape = MaterialTheme.shapes.medium,
        colors = ButtonDefaults.buttonColors(containerColor = container, contentColor = content),
        contentPadding = PaddingValues(start = if (icon == null) 20.dp else 16.dp, end = 20.dp, top = 12.dp, bottom = 12.dp),
        interactionSource = source,
    ) {
        if (icon != null) {
            Icon(icon, null, Modifier.size(20.dp))
            Spacer(Modifier.size(8.dp))
        }
        Text(text, textAlign = TextAlign.Center)
    }
}

/** A heading above a group; the screen reader can jump from one to the next. */
@Composable
fun GroupTitle(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        modifier = modifier.padding(start = 4.dp, bottom = 8.dp).semantics { heading() },
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.stone.muted,
    )
}

class GroupScope internal constructor() {
    internal val rows = mutableListOf<@Composable () -> Unit>()

    fun row(content: @Composable () -> Unit) {
        rows += content
    }
}

internal fun groupShape(index: Int, count: Int, outer: Dp = 22.dp, inner: Dp = 6.dp): Shape {
    val top = if (index == 0) outer else inner
    val bottom = if (index == count - 1) outer else inner
    return RoundedCornerShape(top, top, bottom, bottom)
}

/** Rows that belong together read as one object: a hair apart, round only on the outside. */
@Composable
fun Group(
    modifier: Modifier = Modifier,
    title: String? = null,
    color: Color = MaterialTheme.colorScheme.surfaceContainer,
    build: GroupScope.() -> Unit,
) {
    val rows = GroupScope().apply(build).rows
    Column(modifier.fillMaxWidth()) {
        if (title != null) GroupTitle(title)
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            rows.forEachIndexed { index, row ->
                Surface(Modifier.fillMaxWidth(), groupShape(index, rows.size), color) { row() }
            }
        }
    }
}

/** The usual content of a group's row: words on the left, one thing on the right. */
@Composable
fun LabelRow(
    title: String,
    modifier: Modifier = Modifier,
    detail: String? = null,
    trailing: @Composable () -> Unit = {},
) {
    Beside(trailing, modifier.heightIn(min = 60.dp).padding(horizontal = 16.dp, vertical = 12.dp), gap = 16.dp, stacks = false) {
        LabelText(title, detail)
    }
}

/** A [LabelRow] whose right side is a button: wide enough to go below the words when they are very large. */
@Composable
fun ActionRow(title: String, modifier: Modifier = Modifier, detail: String? = null, action: @Composable () -> Unit) {
    Beside(action, modifier.heightIn(min = 60.dp).padding(horizontal = 16.dp, vertical = 12.dp), gap = 16.dp) { LabelText(title, detail) }
}

@Composable
private fun LabelText(title: String, detail: String?) {
    Text(title, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
    if (detail != null) Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.stone.muted)
}

/** Words with [side] to their right. With very large letters it goes below them, so that no word is broken in two. */
@Composable
fun Beside(
    side: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    gap: Dp = 12.dp,
    stacks: Boolean = true,
    words: @Composable ColumnScope.() -> Unit,
) {
    if (stacks && LocalDensity.current.fontScale >= LARGE_TEXT) {
        Column(modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp), content = words)
            side()
        }
    } else {
        Row(modifier.fillMaxWidth(), Arrangement.spacedBy(gap), Alignment.CenterVertically) {
            Column(Modifier.weight(1f), Arrangement.spacedBy(2.dp), content = words)
            side()
        }
    }
}

private const val LARGE_TEXT = 1.5f

/** One of a few: the chosen one lies on a plate that slides over when another is picked. */
@Composable
fun <T> Choices(
    options: List<Pair<T, String>>,
    selected: T,
    onPick: (T) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val index = options.indexOfFirst { it.first == selected }.coerceAtLeast(0)
    val at = animateFloatAsState(index.toFloat(), Motion.settle(), label = "choice")
    val plate = MaterialTheme.colorScheme.primaryContainer.copy(alpha = if (enabled) 1f else 0.4f)
    Row(
        modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.medium)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .padding(4.dp)
            .drawBehind {
                val cell = size.width / options.size
                drawRoundRect(plate, Offset(cell * at.value, 0f), Size(cell, size.height), CornerRadius(12.dp.toPx()))
            }
            .selectableGroup(),
    ) {
        options.forEach { (value, label) ->
            val chosen = value == selected
            val color by animateColorAsState(
                if (chosen) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.stone.muted,
                Motion.fade(), label = "choice-text",
            )
            Box(
                Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .selectable(chosen, enabled = enabled, role = Role.RadioButton) { onPick(value) }
                    .padding(horizontal = 6.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    label, style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.Center,
                    color = if (enabled) color else color.copy(alpha = 0.5f),
                )
            }
        }
    }
}

@Composable
fun StatusDot(color: Color, modifier: Modifier = Modifier, size: Dp = 8.dp) {
    Spacer(modifier.size(size).background(color, CircleShape))
}

@Composable
fun connectionText(state: ConnectionState): String = when (state) {
    is ConnectionState.Connected ->
        stringResource(if (state.endpoint == EndpointKind.LAN) R.string.conn_lan else R.string.conn_public)
    ConnectionState.Connecting -> stringResource(R.string.conn_connecting)
    ConnectionState.NeedsPairing -> stringResource(R.string.conn_needs_pairing)
    is ConnectionState.Offline -> state.lastSeen?.let { stringResource(R.string.conn_offline_since, TimeLabels.clock(it)) }
        ?: stringResource(R.string.conn_offline)
}

/** How the phone reaches the server, as one quiet line under a title. */
@Composable
fun ConnectionLine(state: ConnectionState, modifier: Modifier = Modifier) {
    Row(modifier, Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
        val color by animateColorAsState(
            when (state) {
                is ConnectionState.Connected -> MaterialTheme.colorScheme.primary
                ConnectionState.Connecting -> MaterialTheme.stone.working
                else -> MaterialTheme.colorScheme.error
            },
            Motion.slowFade(), label = "link",
        )
        if (state is ConnectionState.Connecting) ClimbingStone(height = 14.dp) else StatusDot(color)
        Text(
            connectionText(state), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.stone.muted,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
    }
}

/** The strip under the chat header while the phone is not connected; it folds away when the connection is back. */
@Composable
fun ConnectionBanner(state: ConnectionState, modifier: Modifier = Modifier) {
    AnimatedVisibility(
        state !is ConnectionState.Connected, modifier,
        enter = expandVertically(Motion.settle()) + fadeIn(Motion.fade()),
        exit = shrinkVertically(Motion.settle()) + fadeOut(Motion.fade()),
    ) {
        val offline = state !is ConnectionState.Connecting
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 6.dp)
                .background(
                    if (offline) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                    MaterialTheme.shapes.small,
                )
                .padding(horizontal = 12.dp, vertical = 10.dp),
            Arrangement.spacedBy(10.dp), Alignment.CenterVertically,
        ) {
            if (offline) StatusDot(MaterialTheme.colorScheme.error) else ClimbingStone(height = 16.dp)
            val hint = if (state is ConnectionState.Offline) ". " + stringResource(R.string.conn_banner_hint) else ""
            Text(
                connectionText(state) + hint, style = MaterialTheme.typography.bodySmall,
                color = if (offline) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

/** Short news at the bottom of a screen. */
@Composable
fun News(state: SnackbarHostState, modifier: Modifier = Modifier) {
    SnackbarHost(state, modifier) { Snackbar(it, shape = MaterialTheme.shapes.medium) }
}
