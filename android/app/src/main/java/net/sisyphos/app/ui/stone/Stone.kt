package net.sisyphos.app.ui.stone

import androidx.compose.animation.core.InfiniteRepeatableSpec
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import net.sisyphos.app.ui.theme.LocalStill
import net.sisyphos.app.ui.theme.stone

/** One uneven outline on the unit circle and two faces that catch the light, so that its turning can be seen. */
private object Outline {
    private val radii = floatArrayOf(1.00f, 0.92f, 1.01f, 0.90f, 0.97f, 1.03f, 0.91f, 0.96f)

    private fun corner(index: Int, scale: Float = 1f): Offset {
        val angle = 2 * PI * index / radii.size - PI / 2
        val radius = radii[(index % radii.size + radii.size) % radii.size] * scale
        return Offset((cos(angle) * radius).toFloat(), (sin(angle) * radius).toFloat())
    }

    /** A closed line through the corners, rounded as a worn stone is: each corner is only the pull of a curve. */
    private fun worn(corners: List<Offset>): Path = Path().apply {
        fun middle(a: Offset, b: Offset) = Offset((a.x + b.x) / 2, (a.y + b.y) / 2)
        val start = middle(corners.last(), corners.first())
        moveTo(start.x, start.y)
        corners.forEachIndexed { i, corner ->
            val end = middle(corner, corners[(i + 1) % corners.size])
            quadraticTo(corner.x, corner.y, end.x, end.y)
        }
        close()
    }

    val body: Path = worn(List(radii.size) { corner(it, 1.07f) })
    val face: Path = worn(listOf(corner(6, 0.86f), corner(7, 0.90f), corner(0, 0.88f), corner(1, 0.62f), Offset(-0.12f, -0.10f)))
    val chip: Path = worn(listOf(corner(3, 0.80f), corner(4, 0.84f), Offset(0.20f, 0.34f)))
}

/** The stone at [center]; [turn] in degrees. */
fun DrawScope.drawStone(center: Offset, radius: Float, turn: Float, color: Color, light: Color) {
    withTransform({
        translate(center.x, center.y)
        rotate(turn, Offset.Zero)
        scale(radius, radius, Offset.Zero)
    }) {
        drawPath(Outline.body, color)
        drawPath(Outline.face, light)
        drawPath(Outline.chip, light.copy(alpha = light.alpha * 0.45f))
    }
}

/** How far a stone of [radius] has turned after rolling [distance]. */
fun turnAfter(distance: Float, radius: Float): Float = (distance / (2 * PI.toFloat() * radius)) * 360f

/** Up slowly, a moment near the top, then back down: work whose end nobody knows. Null stands for "do not move". */
@Composable
private fun rememberClimb(still: Boolean): State<Float> {
    if (still) return remember { mutableFloatStateOf(0.62f) }
    val spec: InfiniteRepeatableSpec<Float> = infiniteRepeatable(tween(PERIOD_MS, easing = LinearEasing), RepeatMode.Restart)
    return rememberInfiniteTransition(label = "climb").animateFloat(0f, 1f, spec, label = "climb-time")
}

private const val PERIOD_MS = 2600

/** Where on the slope the stone is at [time] (both 0..1). */
internal fun climbAt(time: Float): Float = when {
    time < 0.70f -> (time / 0.70f).let { 0.94f * (1 - (1 - it) * (1 - it)) } // slower the higher it gets
    time < 0.76f -> 0.94f
    else -> ((time - 0.76f) / 0.24f).let { 0.94f * (1 - it * it) } // it slips, and falls faster and faster
}

/** "Something is happening": a stone on its way up a small slope. Always next to words that say what. */
@Composable
fun ClimbingStone(modifier: Modifier = Modifier, height: Dp = 18.dp, color: Color = MaterialTheme.stone.working) {
    val still = LocalStill.current
    val time by rememberClimb(still)
    val slope = MaterialTheme.stone.hairline.copy(alpha = 0.30f)
    Canvas(modifier.size(height * 1.7f, height)) {
        val radius = size.height * 0.24f
        val from = Offset(radius * 1.1f, size.height - radius * 0.2f)
        val to = Offset(size.width - radius * 0.6f, size.height * 0.52f)
        drawLine(slope, from.copy(x = 0f), to.copy(x = size.width), strokeWidth = 1.5.dp.toPx(), cap = StrokeCap.Round)
        val at = if (still) time else climbAt(time)
        val run = to - from
        val length = hypot(run.x, run.y)
        val normal = Offset(run.y / length, -run.x / length) * (radius + 0.75.dp.toPx())
        drawStone(from + run * at + normal, radius, turnAfter(length * at, radius), color, Color.White.copy(alpha = 0.28f))
    }
}

/** The angle of a line in degrees. */
internal fun angleOf(run: Offset): Float = atan2(run.y, run.x) * 180f / PI.toFloat()
