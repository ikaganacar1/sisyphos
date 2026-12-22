package net.sisyphos.app.ui.stone

import androidx.compose.foundation.layout.Spacer
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import android.app.Activity
import androidx.compose.runtime.DisposableEffect
import java.time.LocalTime
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.random.Random
import net.sisyphos.app.debug.DebugSeed
import net.sisyphos.app.ui.theme.stone

/** The light on the hill at one time of the day. */
internal enum class Light(
    val high: Color, val low: Color, val disc: Color, val far: Color, val middle: Color, val near: Color, val discHeight: Float,
) {
    DAWN(Color(0xFF7B8AA0), Color(0xFFEBC7AC), Color(0xFFFCEACB), Color(0xFFB0A2A8), Color(0xFF85828B), Color(0xFF5B5E63), 0.52f),
    DAY(Color(0xFFA3B9C2), Color(0xFFE2E8DF), Color(0xFFFFFDF2), Color(0xFFB2BFBB), Color(0xFF8B9A92), Color(0xFF616E65), 0.26f),
    DUSK(Color(0xFF465069), Color(0xFFDBA184), Color(0xFFF9CEA3), Color(0xFF8D7887), Color(0xFF605868), Color(0xFF41414D), 0.50f),
    NIGHT(Color(0xFF151A24), Color(0xFF344052), Color(0xFFE6E8DE), Color(0xFF323C4A), Color(0xFF28303C), Color(0xFF20262F), 0.24f);

    /** The same hill for eyes used to the dark. */
    fun dimmed(color: Color): Color = lerp(color, Color(0xFF14161B), 0.30f)

    /** Whether white signs (the clock, the battery) can be read on this sky. */
    fun carriesWhite(dark: Boolean): Boolean = dark || this != DAY

    companion object {
        fun at(hour: Int): Light = when (hour) {
            in 5..7 -> DAWN
            in 8..16 -> DAY
            in 17..20 -> DUSK
            else -> NIGHT
        }
    }
}

/**
 * While this is on screen the sky of a [Hillside] lies under the status bar: its signs take the colour that can be read on
 * that sky. Afterwards they go back to what the theme wants.
 */
@Composable
fun SkyUnderStatusBar() {
    val view = LocalView.current
    val dark = MaterialTheme.stone.dark
    val light = remember { Light.at(DebugSeed.hour ?: LocalTime.now().hour) }
    DisposableEffect(view, dark, light) {
        val window = (view.context as? Activity)?.window
        val bars = window?.let { WindowCompat.getInsetsController(it, view) }
        bars?.isAppearanceLightStatusBars = !light.carriesWhite(dark)
        onDispose { bars?.isAppearanceLightStatusBars = !dark }
    }
}

/** The slope the stone is on: x and y as fractions of the scene, rising to the right and flattening at the top. */
private fun slope(x: Float): Float = 0.95f - 0.43f * (1 - (1 - x) * (1 - x)) * 0.92f - 0.012f * sin(x * 9f)

/** A mountain line of uneven peaks; the same [seed] always gives the same mountain. */
private fun ridge(size: Size, base: Float, height: Float, seed: Int): Path = Path().apply {
    val steps = 14
    moveTo(0f, size.height)
    for (i in 0..steps) {
        val x = i / steps.toFloat()
        val noise = 0.55f * sin(seed * 1.7f + i * 1.13f) + 0.30f * sin(seed * 0.6f + i * 2.41f) + 0.15f * sin(seed + i * 4.7f)
        lineTo(x * size.width, (base - height * (0.5f + 0.5f * noise)) * size.height)
    }
    lineTo(size.width, size.height)
    close()
}

/**
 * The hill the app is named after, in the light of the hour. Its foreground is the page itself, so the scene has no edge
 * at the bottom: whatever is written below stands on the slope. [climb] (0..1) is read while drawing only.
 */
@Composable
fun Hillside(climb: () -> Float, modifier: Modifier = Modifier, hour: Int? = null, fadeTop: Boolean = false) {
    val light = remember(hour) { Light.at(hour ?: DebugSeed.hour ?: LocalTime.now().hour) }
    val ground = MaterialTheme.colorScheme.background
    val colors = MaterialTheme.stone
    Spacer(
        modifier.drawWithCache {
            fun tone(color: Color) = if (colors.dark && light != Light.NIGHT) light.dimmed(color) else color
            // Out of light paper the sky begins with its lower colour: the high one would turn grey in the fog.
            val high = if (fadeTop && !colors.dark) light.low else tone(light.high)
            val sky = Brush.verticalGradient(listOf(high, tone(light.low)), endY = size.height * 0.72f)
            val fog = Brush.verticalGradient(listOf(ground, ground.copy(alpha = 0f)), endY = size.height * 0.42f)
            val disc = Offset(size.width * 0.38f, size.height * light.discHeight)
            val far = ridge(size, 0.70f, 0.26f, seed = 3)
            val middle = ridge(size, 0.78f, 0.24f, seed = 8)
            val near = ridge(size, 0.88f, 0.22f, seed = 14)
            val front = Path().apply {
                moveTo(0f, size.height + 2)
                for (i in 0..40) lineTo(size.width * i / 40f, size.height * slope(i / 40f))
                lineTo(size.width, size.height + 2)
                close()
            }
            val chance = Random(7)
            val stars = List(34) { Offset(size.width * chance.nextFloat(), size.height * 0.5f * chance.nextFloat()) }
            val radius = size.minDimension * 0.062f
            onDrawBehind {
                drawRect(sky)
                if (fadeTop) drawRect(fog)
                if (light == Light.NIGHT) stars.forEachIndexed { i, star ->
                    drawCircle(light.disc.copy(alpha = 0.25f + 0.4f * ((i * 0.27f) % 1f)), radius * 0.045f + (i % 3) * 0.4f, star)
                }
                // The sun and the moon keep their light, also for eyes used to the dark.
                drawCircle(lerp(tone(light.disc), light.disc, 0.6f), size.minDimension * 0.075f, disc)
                drawPath(far, tone(light.far))
                drawPath(middle, tone(light.middle))
                drawPath(near, tone(light.near))
                drawPath(front, ground)
                val x = 0.13f + 0.72f * climb().coerceIn(0f, 1f)
                val here = Offset(size.width * x, size.height * slope(x))
                val ahead = Offset(size.width * (x + 0.01f), size.height * slope(x + 0.01f)) - here
                val length = hypot(ahead.x, ahead.y)
                val normal = Offset(ahead.y / length, -ahead.x / length)
                val travelled = size.width * (x - 0.13f) * (length / ahead.x)
                drawStone(here + normal * (radius * 0.94f), radius, turnAfter(travelled, radius), colors.stone, colors.stoneLight)
            }
        },
    )
}
