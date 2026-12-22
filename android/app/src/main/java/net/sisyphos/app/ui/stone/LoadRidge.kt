package net.sisyphos.app.ui.stone

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.layout.Spacer
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import net.sisyphos.app.ui.theme.LocalStill
import net.sisyphos.app.ui.theme.Motion
import net.sisyphos.app.ui.theme.stone

/** How many samples the drawing has room for. */
const val RIDGE_SAMPLES = 36

/** Where the samples of one card lie: the newest at [now], each older one a step to the left. [moved] 0..1 is how far the
 * newest one has arrived; until then the whole line is still a little to the right of its place. */
internal fun ridgePoints(samples: List<Float>, size: Size, now: Float, top: Float, moved: Float): List<Offset> {
    if (samples.isEmpty()) return emptyList()
    val step = now / (RIDGE_SAMPLES - 1)
    fun height(value: Float) = size.height - (size.height - top) * (0.06f + 0.94f * value.coerceIn(0f, 1f))
    val older = samples.dropLast(1)
    val points = older.mapIndexed { i, value -> Offset(now - (older.size - i) * step + (1 - moved) * step, height(value)) }
    val before = older.lastOrNull() ?: 0f
    return points + Offset(now, height(before + (samples.last() - before) * moved))
}

private fun DrawScope.ridgePath(points: List<Offset>, close: Boolean): Path = Path().apply {
    val first = points.first()
    // Nothing is known before the first sample: the mountain starts at the ground there.
    val foot = Offset(first.x - 26.dp.toPx(), size.height)
    moveTo(foot.x, foot.y)
    var last = foot
    points.forEach { point ->
        val middle = Offset((last.x + point.x) / 2, (last.y + point.y) / 2)
        if (last == foot) lineTo(middle.x, middle.y) else quadraticTo(last.x, last.y, middle.x, middle.y)
        last = point
    }
    lineTo(last.x, last.y)
    lineTo(size.width + 4.dp.toPx(), last.y)
    if (close) {
        lineTo(size.width + 4.dp.toPx(), size.height + 4.dp.toPx())
        lineTo(foot.x, size.height + 4.dp.toPx())
        close()
    }
}

/**
 * The load of the graphics cards over the last minutes as two mountains: the [front] one in lichen, the [back] one in
 * stone. The stone stands where "now" is. Samples are 0..1, newest last; a new one lets the land pass under the stone.
 */
@Composable
fun LoadRidge(front: List<Float>, back: List<Float>, serial: Int, description: String, modifier: Modifier = Modifier) {
    val still = LocalStill.current
    val moved = remember { Animatable(1f) }
    LaunchedEffect(serial) {
        if (serial > 0 && !still) {
            moved.snapTo(0f)
            moved.animateTo(1f, Motion.settle())
        }
    }
    val scheme = MaterialTheme.colorScheme
    val colors = MaterialTheme.stone
    val measurer = rememberTextMeasurer()
    val label = MaterialTheme.typography.labelSmall.merge(TextStyle(color = scheme.onSurfaceVariant))
    Spacer(
        modifier.semantics { contentDescription = description }.drawBehind {
            val radius = 15.dp.toPx()
            val top = radius * 2 + 6.dp.toPx()
            val now = size.width - radius * 2.6f
            fun level(value: Float) = size.height - (size.height - top) * (0.06f + 0.94f * value)
            listOf(1f, 0.5f).forEach { drawLine(colors.hairline, Offset(0f, level(it)), Offset(size.width, level(it)), 1.dp.toPx()) }
            val line = Stroke(2.dp.toPx(), cap = StrokeCap.Round)
            val behind = ridgePoints(back, size, now, top, moved.value)
            if (behind.isNotEmpty()) {
                drawPath(ridgePath(behind, close = true), scheme.surfaceContainerHigh)
                drawPath(ridgePath(behind, close = false), colors.stone, style = line)
            }
            val before = ridgePoints(front, size, now, top, moved.value)
            if (before.isNotEmpty()) {
                drawPath(ridgePath(before, close = true), scheme.primaryContainer.copy(alpha = 0.80f))
                drawPath(ridgePath(before, close = false), scheme.primary, style = line)
                listOf(1f to "%100", 0.5f to "%50").forEach { (value, text) -> drawText(measurer, text, Offset(20.dp.toPx(), level(value) + 3.dp.toPx()), label) }
                val here = before.last()
                val turn = (serial + moved.value) * 16f
                drawStone(here - Offset(0f, radius * 0.95f), radius, turn, colors.stone, colors.stoneLight)
            }
        },
    )
}
