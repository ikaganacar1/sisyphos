package net.sisyphos.app.ui.stone

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.State
import androidx.compose.runtime.produceState
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.PI
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlinx.coroutines.delay
import net.sisyphos.app.debug.DebugSeed

/*
 * The real sky over the server's home: sun, moon and its phase, and the light on the land that follows from them. Nothing is
 * asked of anybody, it is all counted. The panel draws the same scene (admin/scene.js); the two share their numbers, so
 * change them together.
 */

/** The sun or the moon: its place as fractions of the picture (y from the top) and how much of it shows. */
@Immutable
internal data class Disc(val x: Float, val y: Float, val shown: Float)

/** Everything the drawing needs to know about one moment. [height] of the sun in degrees, [phase] 0 new, 0.5 full. */
@Immutable
internal data class Sky(
    val high: Color, val low: Color, val disc: Color, val far: Color, val middle: Color, val near: Color,
    val sun: Disc, val moon: Disc, val dark: Float, val phase: Float, val height: Float,
) {
    /** The same colour for eyes used to the dark: in the dark theme the day is not as bright. */
    fun tone(color: Color, darkTheme: Boolean): Color = if (darkTheme) lerp(color, Color(0xFF14161B), 0.26f * (1 - dark)) else color

    /** Whether white signs (the clock, the battery) can be read on this sky. */
    fun carriesWhite(darkTheme: Boolean): Boolean = tone(high, darkTheme).luminance() < 0.30f

    /** The brighter one of the two lights. */
    val light: Disc get() = if (sun.shown > 0.3f) sun else moon
}

private const val LATITUDE = 41.0
private const val LONGITUDE = 29.0
private const val RAD = PI / 180

/** High sky, low sky, the disc's light, then the land from far to near. */
private val dawn = listOf(0xFF6F82A3, 0xFFF0C3A0, 0xFFFFE9C4, 0xFFB39FA8, 0xFF83808F, 0xFF565A63).map { Color(it) }
private val day = listOf(0xFF8FB2C6, 0xFFE2E9E0, 0xFFFFFDF2, 0xFFB0C0BF, 0xFF869891, 0xFF5C6B62).map { Color(it) }
private val dusk = listOf(0xFF3F4A6B, 0xFFE39A76, 0xFFFFCB9A, 0xFF8F7489, 0xFF5F5469, 0xFF3D3D4B).map { Color(it) }
private val night = listOf(0xFF0D121D, 0xFF2F3D54, 0xFFE6E8DE, 0xFF2C3747, 0xFF222B38, 0xFF191F29).map { Color(it) }

private fun ease(from: Double, to: Double, value: Double): Double = ((value - from) / (to - from)).coerceIn(0.0, 1.0).let { it * it * (3 - 2 * it) }

/** Plain numbers between two sRGB colours, as the panel mixes them. */
private fun mix(a: Color, b: Color, t: Double): Color =
    Color((a.red + (b.red - a.red) * t).toFloat(), (a.green + (b.green - a.green) * t).toFloat(), (a.blue + (b.blue - a.blue) * t).toFloat())

/** Height of the sun in degrees and its hour angle (0 at noon, negative before it), good to about half a degree. */
internal fun sunAt(ms: Long): Pair<Double, Double> {
    val days = ms / 86_400_000.0 + 2_440_587.5 - 2_451_545
    val mean = (357.529 + 0.98560028 * days) * RAD
    val long = (280.459 + 0.98564736 * days + 1.915 * sin(mean) + 0.02 * sin(2 * mean)) * RAD
    val tilt = 23.439 * RAD
    val declination = asin(sin(tilt) * sin(long))
    val ascension = atan2(cos(tilt) * sin(long), cos(long))
    val sidereal = (18.697374558 + 24.06570982441908 * days) * 15 * RAD + LONGITUDE * RAD
    val angle = atan2(sin(sidereal - ascension), cos(sidereal - ascension))
    val height = asin(sin(LATITUDE * RAD) * sin(declination) + cos(LATITUDE * RAD) * cos(declination) * cos(angle))
    return height / RAD to angle / RAD
}

/** 0 new, 0.5 full, 1 new again: counted from the new moon of 6 January 2000. */
internal fun moonPhase(ms: Long): Double = ((ms / 86_400_000.0 - 10_962.76) / 29.530588853).mod(1.0)

internal fun skyAt(ms: Long): Sky = sunAt(ms).let { (height, angle) -> skyOf(height, angle, moonPhase(ms)) }

/** The sky for a sun at [height] and [angle] degrees and a moon of [phase]. */
internal fun skyOf(height: Double, angle: Double, phase: Double): Sky {
    val low = if (angle < 0) dawn else dusk
    val bright = ease(3.0, 16.0, height)
    val dark = 1 - ease(-13.0, -1.5, height)
    val (high, under, disc, far, middle, near) = low.mapIndexed { i, colour -> mix(mix(colour, day[i], bright), night[i], dark) }.let(::Six)
    val moonAngle = (angle - phase * 360 + 540).mod(360.0) - 180 // the full moon is highest at midnight
    fun x(hours: Double) = (0.5 + 0.30 * (hours / 80).coerceIn(-1.3, 1.3)).toFloat()
    fun y(up: Double) = (0.60 - 0.42 * up).toFloat()
    val moonUp = cos(moonAngle * RAD * 0.92)
    return Sky(
        high, under, disc, far, middle, near,
        sun = Disc(x(angle), y(sin((height * 2).coerceAtLeast(-20.0) * RAD) * 1.15), ease(-9.0, -4.0, height).toFloat()),
        moon = Disc(x(moonAngle), y(moonUp), (ease(0.25, 0.75, dark) * ease(-0.05, 0.25, moonUp)).toFloat()),
        dark = dark.toFloat(), phase = phase.toFloat(), height = height.toFloat(),
    )
}

private class Six(private val list: List<Color>) {
    operator fun component1() = list[0]
    operator fun component2() = list[1]
    operator fun component3() = list[2]
    operator fun component4() = list[3]
    operator fun component5() = list[4]
    operator fun component6() = list[5]
}

/** Now; in a debug build the hour that was asked for. */
private fun moment(): Long = DebugSeed.hour?.let { LocalDate.now().atTime(it, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli() }
    ?: System.currentTimeMillis()

/** The sky of now, taken again every minute while it is on screen. */
@Composable
internal fun rememberSky(): State<Sky> = produceState(skyAt(moment())) {
    while (true) {
        delay(60_000)
        value = skyAt(moment())
    }
}
