package net.sisyphos.app.ui.stone

import android.app.Activity
import android.graphics.RuntimeShader
import androidx.compose.animation.core.withInfiniteAnimationFrameNanos
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.FloatState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import net.sisyphos.app.ui.theme.LocalStill
import net.sisyphos.app.ui.theme.StoneColors
import net.sisyphos.app.ui.theme.stone

/**
 * While this is on screen the sky of a [Hillside] lies under the status bar: its signs take the colour that can be read on
 * that sky. Afterwards they go back to what the theme wants.
 */
@Composable
internal fun SkyUnderStatusBar(sky: Sky = rememberSky().value) {
    val view = LocalView.current
    val dark = MaterialTheme.stone.dark
    val white = sky.carriesWhite(dark)
    DisposableEffect(view, dark, white) {
        val window = (view.context as? Activity)?.window
        val bars = window?.let { WindowCompat.getInsetsController(it, view) }
        bars?.isAppearanceLightStatusBars = !white
        onDispose { bars?.isAppearanceLightStatusBars = !dark }
    }
}

private const val FOOT = 0.13f
private const val WAY = 0.72f

/** The slope the stone is on: x and y as fractions of the scene, rising to the right and flattening at the top. */
private fun slope(x: Float): Float = 0.95f - 0.43f * (1 - (1 - x) * (1 - x)) * 0.92f - 0.012f * sin(x * 9f)

/** The stone [climb] (0..1) up the slope of a scene of [size]: its middle, where it touches the ground, and how far it has turned. */
internal class OnSlope(size: Size, climb: Float) {
    val radius = size.minDimension * 0.062f
    val touches: Offset
    val middle: Offset
    val turn: Float
    val steep: Float

    init {
        val x = FOOT + WAY * climb.coerceIn(0f, 1.06f)
        touches = Offset(size.width * x, size.height * slope(x))
        val ahead = Offset(size.width * (x + 0.01f), size.height * slope(x + 0.01f)) - touches
        val length = hypot(ahead.x, ahead.y)
        middle = touches + Offset(ahead.y / length, -ahead.x / length) * (radius * 0.94f)
        turn = turnAfter(size.width * (x - FOOT) * (length / ahead.x), radius)
        steep = atan2(ahead.y, ahead.x) * 180f / PI.toFloat()
    }
}

/**
 * The clouds move and the stars twinkle for a while after the hill is opened or touched, and as long as the server works;
 * then the sky comes to rest, so that a page left open costs nothing.
 */
@Composable
private fun rememberDrift(working: Boolean, touched: Int): FloatState {
    val still = LocalStill.current
    val time = remember { mutableFloatStateOf((System.currentTimeMillis() / 1000 % 3600).toFloat()) }
    var seen by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { seen++ }
    LaunchedEffect(working, touched, seen, still) {
        if (still) return@LaunchedEffect
        var left = if (working) Float.POSITIVE_INFINITY else AWAKE_S
        var last = 0L
        var now = time.floatValue
        while (left > 0) {
            withInfiniteAnimationFrameNanos { frame ->
                val passed = if (last == 0L) 0f else ((frame - last) / 1e9f)
                if (last != 0L && passed < 0.030f) return@withInfiniteAnimationFrameNanos // thirty pictures a second are plenty for clouds
                last = frame
                left -= passed.coerceAtMost(0.1f)
                now += passed.coerceAtMost(0.1f) * min(1f, left / 3f).coerceAtLeast(0f)
                time.floatValue = now
            }
        }
    }
    return time
}

private const val AWAKE_S = 16f

/**
 * The hill the app is named after, under the sky of now. Its foreground is the page itself, so the scene has no edge at the
 * bottom: whatever is written below stands on the slope. [climb] (0..1) and [sunk] (how much of the scene is scrolled away:
 * the far things follow more slowly) are read while drawing only. With a [toy] the stone can be taken and pushed.
 */
@Composable
internal fun Hillside(
    climb: () -> Float,
    modifier: Modifier = Modifier,
    sky: () -> Sky = rememberSky().let { { it.value } },
    fadeTop: Boolean = false,
    working: Boolean = false,
    sunk: () -> Float = { 0f },
    toy: StoneToy? = null,
) {
    val ground = MaterialTheme.colorScheme.background
    val colors = MaterialTheme.stone
    var touched by remember { mutableIntStateOf(0) }
    val time = rememberDrift(working, touched)
    val shader = remember { RuntimeShader(LAND) }
    val brush = remember(shader) { ShaderBrush(shader) }
    Box(modifier.clipToBounds().then(if (toy != null) Modifier.pushes(toy, climb) { touched++ } else Modifier)) {
        // The land keeps its picture while only the stone moves.
        Spacer(
            Modifier.matchParentSize().graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawBehind {
                shader.light(sky(), colors, ground, fadeTop)
                shader.setFloatUniform("size", size.width, size.height)
                shader.setFloatUniform("time", time.floatValue)
                shader.setFloatUniform("sink", sunk())
                drawRect(brush)
            },
        )
        Spacer(
            Modifier.matchParentSize().drawBehind {
                val stone = OnSlope(size, climb())
                toy?.dust?.let { drawDust(it, OnSlope(size, it.at).touches, colors) }
                drawOnSlope(stone, sky(), colors)
            },
        )
    }
}

private fun DrawScope.drawOnSlope(stone: OnSlope, sky: Sky, colors: StoneColors) {
    val light = Offset(sky.light.x * size.width, sky.light.y * size.height) - stone.middle
    val from = atan2(light.y, light.x)
    val length = hypot(light.x, light.y).coerceAtLeast(1f)
    rotate(stone.steep, stone.touches) {
        val wide = Size(stone.radius * 2.1f, stone.radius * 0.32f)
        val away = stone.touches - Offset(light.x / length * stone.radius * 0.5f + wide.width / 2, wide.height * 0.4f)
        drawOval(Color.Black.copy(alpha = if (colors.dark) 0.30f else 0.13f), away, wide)
    }
    drawStone(stone.middle, stone.radius, stone.turn, colors.stone, lerp(colors.stoneLight, sky.disc, 0.35f), from)
}

private fun DrawScope.drawDust(dust: Dust, from: Offset, colors: StoneColors) {
    val t = dust.age.value * DUST_S
    val chance = Random(dust.seed)
    repeat((26 * dust.force).toInt().coerceIn(4, 30)) {
        val way = Offset((chance.nextFloat() - 0.5f) * 96.dp.toPx(), -chance.nextFloat() * 74.dp.toPx()) * dust.force
        val at = from + way * t + Offset(0f, 130.dp.toPx() * t * t)
        drawCircle(colors.stone.copy(alpha = (1 - dust.age.value) * 0.7f), (0.8f + chance.nextFloat() * 1.8f).dp.toPx(), at.copy(y = min(at.y, size.height * slope(at.x / size.width))))
    }
}

/** The stone can be taken with a finger; let go, it rolls down, and whoever moves it pushes it up again. */
@Composable
private fun Modifier.pushes(toy: StoneToy, climb: () -> Float, onTouch: () -> Unit): Modifier {
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    val still = LocalStill.current
    val place by rememberUpdatedState(climb)
    val touch by rememberUpdatedState(onTouch)
    return pointerInput(toy, still) {
        if (still) return@pointerInput
        var rolling: Job? = null
        awaitEachGesture {
            val down = awaitFirstDown()
            touch()
            val from = place()
            val stone = OnSlope(size.toSize(), from)
            if ((down.position - stone.middle).getDistance() > maxOf(28.dp.toPx(), stone.radius * 1.4f)) return@awaitEachGesture
            down.consume()
            rolling?.cancel()
            toy.take()
            scope.launch { toy.hold(from) }
            val apart = down.position.x - stone.touches.x
            val speed = VelocityTracker()
            drag(down.id) { change ->
                change.consume()
                speed.addPosition(change.uptimeMillis, change.position)
                scope.launch { toy.hold(((change.position.x - apart) / size.width - FOOT) / WAY) }
            }
            rolling = scope.launch {
                toy.roll(speed.calculateVelocity().x / size.width / WAY) { haptics.performHapticFeedback(HapticFeedbackType.SegmentTick) }
            }
        }
    }
}

private fun RuntimeShader.light(sky: Sky, colors: StoneColors, ground: Color, fadeTop: Boolean) {
    fun set(name: String, color: Color) = setFloatUniform(name, color.red, color.green, color.blue)
    // Out of light paper the sky begins with its lower colour: the high one would turn grey in the fog.
    set("high", if (fadeTop && !colors.dark) sky.low else sky.tone(sky.high, colors.dark))
    set("low", sky.tone(sky.low, colors.dark))
    set("disc", sky.disc) // the sun and the moon keep their light, also for eyes used to the dark
    set("far", sky.tone(sky.far, colors.dark))
    set("middle", sky.tone(sky.middle, colors.dark))
    set("near", sky.tone(sky.near, colors.dark))
    set("ground", ground)
    setFloatUniform("sun", sky.sun.x, sky.sun.y, sky.sun.shown)
    setFloatUniform("moon", sky.moon.x, sky.moon.y, sky.moon.shown)
    setFloatUniform("dark", sky.dark)
    setFloatUniform("phase", sky.phase)
    setFloatUniform("fog", if (fadeTop) 1f else 0f)
}

/** The land and the sky, drawn by the graphics chip: the hill of admin/scene.js in Android's shading language. */
private const val LAND = """
uniform float2 size;
uniform float time;
uniform float dark;
uniform float phase;
uniform float sink;
uniform float fog;
uniform float3 high;
uniform float3 low;
uniform float3 disc;
uniform float3 far;
uniform float3 middle;
uniform float3 near;
uniform float3 ground;
uniform float3 sun;
uniform float3 moon;

float hash(float n) { return fract(sin(n * 127.1) * 43758.5453); }
float hash2(float2 p) { return fract(sin(dot(p, float2(127.1, 311.7))) * 43758.5453); }
float noise(float2 p) {
  float2 i = floor(p);
  float2 f = fract(p);
  f = f * f * (3.0 - 2.0 * f);
  return mix(mix(hash2(i), hash2(i + float2(1, 0)), f.x), mix(hash2(i + float2(0, 1)), hash2(i + float2(1, 1)), f.x), f.y);
}
float cloud(float2 p) { return noise(p) * .55 + noise(p * 2.1 + 7.0) * .28 + noise(p * 4.3 + 3.0) * .17; }
float crag(float x) { float i = floor(x); return mix(hash(i), hash(i + 1.0), x - i); }
float ridge(float x, float seed) { return crag(x + seed) * .60 + crag(x * 2.37 + seed * 3.1) * .27 + crag(x * 5.3 + seed * 7.7) * .13; }

float3 range(float3 c, float3 rock, float x, float y, float base, float tall, float scale, float seed, float foot, float part, float3 mist, float edge) {
  float at = x * scale;
  y += sink * part;
  float crest = base + tall * ridge(at, seed);
  float down = max(crest - y, 0.0);
  if (crest - y < -edge) return c;
  float on = at + down * scale * .42;
  float lean = clamp((ridge(on - .03, seed) - ridge(on + .03, seed)) * 9.0, -1.0, 1.0);
  float light = sun.z > .01 ? sun.x : moon.x;
  float facing = lean * clamp((light * size.x / size.y - x) * 3.0, -1.0, 1.0);
  float3 lit = rock + disc * clamp(facing, 0.0, 1.0) * mix(.17, .07, dark) * exp(-down * 3.2);
  lit *= 1.0 - clamp(-facing, 0.0, 1.0) * .20;
  lit += disc * mix(.20, .10, dark) * exp(-down * 90.0) * clamp(facing + .35, 0.0, 1.0);
  float drift = cloud(float2(x * 1.6 - time * .012 * (1.0 + seed * .1), y * 5.0 + seed));
  float veil = (1.0 - smoothstep(foot - .10, foot + .20 + drift * .16, y)) * .80;
  return mix(c, mix(lit, mist, veil), smoothstep(-edge, edge, crest - y));
}

half4 main(float2 place) {
  float2 q = float2(place.x / size.x, 1.0 - place.y / size.y);
  float wide = size.x / size.y;
  float x = q.x * wide;
  float y = q.y;
  float edge = 1.2 / size.y;
  float3 c = mix(low, high, pow(smoothstep(.22, 1.0, y), .85));
  float2 here = float2(x, y);
  float2 s = float2(sun.x * wide, 1.0 - sun.y - sink * .7);
  float2 m = float2(moon.x * wide, 1.0 - moon.y - sink * .7);
  float ds = distance(here, s);
  float dm = distance(here, m);
  float r = .066;

  float2 grid = float2(place.x, size.y - place.y) / size.y * 46.0;
  float2 cell = floor(grid);
  float star = hash2(cell);
  if (star > .90) {
    float2 off = (float2(hash2(cell + 3.0), hash2(cell + 9.0)) - .5) * .7;
    float twinkle = .62 + .38 * sin(time * (.6 + 1.8 * hash2(cell + 5.0)) + star * 90.0);
    c += disc * (1.0 - smoothstep(0.0, .10 * (star - .82) * 6.0, length(fract(grid) - .5 - off))) * twinkle * dark * smoothstep(.35, .75, y) * .85;
  }
  c += disc * (exp(-ds * 3.2) * .30 + exp(-ds * 11.0) * .30) * sun.z * mix(1.0, .5, dark);
  c += disc * (exp(-dm * 4.0) * .10 + exp(-dm * 13.0) * .13) * moon.z;
  float veil = cloud(float2(x * 1.1 - time * .008, y * 5.5)) * cloud(float2(x * 2.6 + time * .005, y * 11.0 + 4.0));
  float strips = smoothstep(.26, .52, veil) * (1.0 - smoothstep(.55, .98, y));
  c = mix(c, mix(low, disc, .35 + .35 * exp(-ds * 2.5) * sun.z), strips * mix(.42, .14, dark));
  c = mix(c, mix(disc, float3(1), .35), (1.0 - smoothstep(r - edge * 1.5, r + edge * 1.5, ds)) * sun.z);
  if (dm < r * 1.1) {
    float2 o = (here - m) / (r * .86);
    float turn = cos(phase * 6.2831853);
    float limb = sqrt(max(0.0, 1.0 - o.y * o.y));
    float side = phase < .5 ? o.x : -o.x;
    float bright = smoothstep(-.06, .06, side - turn * limb);
    float seas = 1.0 - .16 * smoothstep(.42, .66, noise(o * 1.6 + float2(4.3, 8.6)) * .7 + noise(o * 4.1 + 2.7) * .3);
    c = mix(c, disc * mix(.16, seas, bright) + high * (1.0 - bright) * .8, (1.0 - smoothstep(1.0 - edge * 9.0, 1.0 + edge * 9.0, length(o))) * moon.z);
  }

  float3 mist = mix(low, disc, .10);
  c = range(c, far, x, y, .30, .30, 1.9, 3.0, .20, .45, mist, edge);
  c = range(c, mix(far, middle, .6), x, y, .22, .30, 2.4, 11.0, .12, .32, mist, edge);
  c = range(c, middle, x, y, .14, .30, 2.9, 23.0, .05, .20, mist, edge);
  c = range(c, near, x, y, .04, .30, 3.6, 41.0, -.08, .10, mist, edge);
  float hill = .05 + .3956 * (1.0 - (1.0 - q.x) * (1.0 - q.x)) + .012 * sin(q.x * 9.0);
  c = mix(c, ground, fog * smoothstep(.58, 1.0, y));
  c += (hash2(place) - .5) / 200.0;
  c = mix(c, ground, smoothstep(-edge, edge, hill - y));
  return half4(half3(clamp(c, 0.0, 1.0)), 1.0);
}
"""
