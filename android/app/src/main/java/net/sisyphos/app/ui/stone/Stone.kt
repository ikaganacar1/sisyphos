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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import net.sisyphos.app.ui.theme.LocalStill
import net.sisyphos.app.ui.theme.stone

/**
 * A worn stone with a few broken faces, on the unit circle. The light always comes from the upper left: which face is bright
 * depends on how far the stone has turned, and that is what makes its rolling visible.
 */
private object Faces {
    /** Points of the outline between two corners of a face, and the angle the face looks to; null: it looks at us. */
    class Face(val points: List<Offset>, val looksTo: Float?)

    private fun polar(degrees: Float, radius: Float): Offset {
        val angle = degrees * PI / 180
        return Offset((cos(angle) * radius).toFloat(), (sin(angle) * radius).toFloat())
    }

    private val corners = listOf(
        polar(-98f, 1.05f), polar(-46f, 1.02f), polar(2f, 1.08f), polar(47f, 0.99f), polar(97f, 1.04f), polar(150f, 1.01f), polar(207f, 1.06f),
    )
    private val inner = listOf(polar(-70f, 0.40f), polar(18f, 0.54f), polar(112f, 0.42f), polar(203f, 0.50f))

    /** Every corner is worn round: five points of a small curve in its place. */
    private val worn: List<List<Offset>> = corners.mapIndexed { i, corner ->
        val from = corner + (corners[(i + corners.size - 1) % corners.size] - corner) * WEAR
        val to = corner + (corners[(i + 1) % corners.size] - corner) * WEAR
        List(5) { step ->
            val t = step / 4f
            from * ((1 - t) * (1 - t)) + corner * (2 * t * (1 - t)) + to * (t * t)
        }
    }

    val outline: List<Offset> = worn.flatten()

    /** The outline from the middle of corner [from] to the middle of corner [to]. */
    private fun edge(from: Int, to: Int): List<Offset> {
        val between = generateSequence((from + 1) % corners.size) { (it + 1) % corners.size }.takeWhile { it != to }.toList()
        return worn[from].drop(2) + between.flatMap { worn[it] } + worn[to].take(3)
    }

    private fun side(from: Int, to: Int, inside: List<Offset>): Face {
        val points = edge(from, to) + inside
        val middle = points.reduce(Offset::plus) / points.size.toFloat()
        return Face(points, atan2(middle.y, middle.x))
    }

    val all: List<Face> = listOf(
        side(0, 1, listOf(inner[0])), side(1, 2, listOf(inner[1], inner[0])), side(2, 4, listOf(inner[2], inner[1])),
        side(4, 5, listOf(inner[3], inner[2])), side(5, 6, listOf(inner[3])), side(6, 0, listOf(inner[0], inner[3])), Face(inner, null),
    )

    private const val WEAR = 0.24f
}

private const val LIGHT_FROM = -2.0f // radians: from above, a little from the left, where the sun of the hill is

/** Used again for every face: drawing happens on one thread, and the display list keeps its own copy. */
private val scratch = Path()

/** The stone at [center]; [turn] in degrees. [light] is the colour of a face in full light; its alpha is the relief. */
fun DrawScope.drawStone(center: Offset, radius: Float, turn: Float, color: Color, light: Color) {
    val angle = turn * PI.toFloat() / 180f
    val c = cos(angle) * radius
    val s = sin(angle) * radius
    fun shape(points: List<Offset>): Path = scratch.apply {
        rewind()
        points.forEachIndexed { i, p ->
            val x = center.x + p.x * c - p.y * s
            val y = center.y + p.x * s + p.y * c
            if (i == 0) moveTo(x, y) else lineTo(x, y)
        }
        close()
    }
    drawPath(shape(Faces.outline), color)
    Faces.all.forEach { face ->
        val lit = face.looksTo?.let { cos(it + angle - LIGHT_FROM) } ?: 0.30f
        val tone = if (lit >= 0) light.copy(alpha = light.alpha * lit) else Color.Black.copy(alpha = light.alpha * -lit * 0.26f)
        drawPath(shape(face.points), tone)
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
    else -> ((time - 0.76f) / 0.24f).coerceAtMost(1f).let { 0.94f * (1 - it * it) } // it slips, and falls faster and faster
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
