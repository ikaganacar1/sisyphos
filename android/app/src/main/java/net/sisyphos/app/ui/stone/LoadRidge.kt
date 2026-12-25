package net.sisyphos.app.ui.stone

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.Spacer
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import kotlinx.coroutines.launch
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

/**
 * The slope of the line at each point, so that it goes through every sample and never above or below its neighbours: level at
 * peaks and in valleys (monotone cubic), and level at the last one, where the stone lies.
 */
internal fun ridgeSlopes(points: List<Offset>): List<Float> {
    val steps = points.zipWithNext { a, b -> if (b.x > a.x) (b.y - a.y) / (b.x - a.x) else 0f }
    return points.indices.map { i ->
        val before = steps.getOrNull(i - 1)
        val after = steps.getOrNull(i)
        when {
            after == null -> 0f
            before == null -> after
            before * after <= 0f -> 0f
            else -> 2 * before * after / (before + after)
        }
    }
}

private val STONE = 15.dp

internal fun DrawScope.ridgePath(points: List<Offset>, close: Boolean): Path = Path().apply {
    val slopes = ridgeSlopes(points)
    // Nothing is known before the first sample: the mountain starts at the ground there.
    val foot = Offset(points.first().x - 26.dp.toPx(), size.height)
    moveTo(foot.x, foot.y)
    lineTo(points.first().x, points.first().y)
    for (i in 1 until points.size) {
        val from = points[i - 1]
        val to = points[i]
        val third = (to.x - from.x) / 3
        cubicTo(from.x + third, from.y + slopes[i - 1] * third, to.x - third, to.y - slopes[i] * third, to.x, to.y)
    }
    val end = size.width + 4.dp.toPx()
    lineTo(end, points.last().y)
    if (close) {
        lineTo(end, size.height + 4.dp.toPx())
        lineTo(foot.x, size.height + 4.dp.toPx())
        close()
    }
}

/** The height of the line through [points] at [x], on the same curve as it is drawn. */
internal fun ridgeAt(points: List<Offset>, x: Float): Float {
    val next = points.indexOfFirst { it.x >= x }
    if (next <= 0) return if (next == 0) points.first().y else points.last().y
    val (a, b) = points[next - 1] to points[next]
    val slopes = ridgeSlopes(points)
    val wide = b.x - a.x
    val t = (x - a.x) / wide
    val u = 1 - t
    return (1 + 2 * t) * u * u * a.y + t * u * u * wide * slopes[next - 1] + t * t * (3 - 2 * t) * b.y - t * t * u * wide * slopes[next]
}

/**
 * The load of the graphics cards over the last minutes as two mountains: the [front] one in lichen, the [back] one in
 * stone. The stone stands where "now" is. Samples are 0..1, newest last; a new one lets the land pass under the stone.
 *
 * Under a finger the stone rolls over the land to that moment, and [reading] says what was measured there: how many samples
 * ago, and the load of the two cards. It rolls back when the finger goes.
 */
@Composable
fun LoadRidge(
    front: List<Float>, back: List<Float>, serial: Int, description: String, modifier: Modifier = Modifier,
    reading: (ago: Int, front: Float, back: Float?) -> String = { _, _, _ -> "" },
) {
    val still = LocalStill.current
    val moved = remember { Animatable(1f) }
    LaunchedEffect(serial) {
        if (serial > 0 && !still) {
            moved.snapTo(0f)
            moved.animateTo(1f, Motion.settle())
        }
    }
    val scope = rememberCoroutineScope()
    val ago = remember { Animatable(0f) } // in samples, where the stone is
    var asked by remember { mutableStateOf<Int?>(null) } // the sample under the finger
    val samples by rememberUpdatedState(front.size)
    fun roll(to: Int?) {
        if (to == asked) return
        asked = to
        scope.launch { if (still) ago.snapTo((to ?: 0).toFloat()) else ago.animateTo((to ?: 0).toFloat(), if (to == null) spring(0.8f, 90f) else spring(0.86f, 260f)) }
    }
    val read = asked?.let { at -> front.getOrNull(front.size - 1 - at)?.let { reading(at, it, back.getOrNull(back.size - 1 - at)) } }
    val scheme = MaterialTheme.colorScheme
    val colors = MaterialTheme.stone
    val measurer = rememberTextMeasurer()
    val label = MaterialTheme.typography.labelSmall.merge(TextStyle(color = scheme.onSurfaceVariant))
    Spacer(
        modifier.semantics { contentDescription = description }.pointerInput(Unit) {
            val now = size.width - STONE.toPx() * 2.6f
            fun sample(x: Float) = ((now - x) / (now / (RIDGE_SAMPLES - 1))).roundToInt().coerceIn(0, (samples - 1).coerceAtLeast(0))
            awaitEachGesture {
                val down = awaitFirstDown()
                // Up and down scrolls the page; a finger that rests or goes sideways reads the land.
                val begun = withTimeoutOrNull(130) { awaitHorizontalTouchSlopOrCancellation(down.id) { change, _ -> change.consume() } ?: Unit }
                if (begun == Unit) return@awaitEachGesture
                roll(sample((begun as? PointerInputChange ?: down).position.x))
                drag(down.id) { change ->
                    change.consume()
                    roll(sample(change.position.x))
                }
                roll(null)
            }
        }.drawBehind {
            val radius = STONE.toPx()
            val top = radius * 2 + 6.dp.toPx()
            val now = size.width - radius * 2.6f
            fun level(value: Float) = size.height - (size.height - top) * (0.06f + 0.94f * value)
            listOf(1f, 0.5f).forEach { drawLine(colors.hairline, Offset(0f, level(it)), Offset(size.width, level(it)), 1.dp.toPx()) }
            // Above the line, where the land never reaches.
            if (read == null) {
                val full = measurer.measure("%100", label)
                drawText(full, topLeft = Offset(20.dp.toPx(), level(1f) - full.size.height - 2.dp.toPx()))
            }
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
                val x = now - ago.value * now / (RIDGE_SAMPLES - 1)
                val here = Offset(x, ridgeAt(before, x))
                read?.let {
                    drawLine(colors.muted.copy(alpha = 0.5f), here, Offset(x, size.height), 1.dp.toPx())
                    val words = measurer.measure(it, label.copy(color = scheme.onSurface))
                    // Above the land, over the stone; beside it when the stone is on a summit.
                    val beside = here.y - radius * 2.1f < words.size.height
                    val left = if (beside && x > size.width / 2) x - radius * 1.4f - words.size.width else if (beside) x + radius * 1.4f else x - words.size.width / 2
                    drawText(words, topLeft = Offset(left.coerceIn(16.dp.toPx(), size.width - words.size.width - 16.dp.toPx()), 0f))
                }
                val turn = (serial + moved.value) * 16f + turnAfter(x - now, radius)
                drawStone(here - Offset(0f, radius * 0.95f), radius, turn, colors.stone, colors.stoneLight)
            }
        },
    )
}
