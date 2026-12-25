package net.sisyphos.app.ui.stone

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import kotlin.math.abs
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** A stone let go on the slope: where it is (0 the foot, 1 the top) and its speed in slopes a second. */
internal data class Roll(val at: Float, val speed: Float) {
    /** A short step later. */
    fun after(seconds: Float): Roll {
        val faster = speed - GRAVITY * seconds
        val next = at + faster * seconds
        return when {
            next <= 0f -> if (-faster * BOUNCE < 0.12f) Roll(0f, 0f) else Roll(0f, -faster * BOUNCE)
            next >= EDGE -> Roll(EDGE, minOf(0f, faster) * 0.3f)
            else -> Roll(next, faster)
        }
    }

    /** It has come to rest at the foot. */
    val lies: Boolean get() = at == 0f && speed == 0f

    private companion object {
        const val GRAVITY = 1.7f
        const val BOUNCE = 0.28f
        const val EDGE = 1.06f
    }
}

/** What flew up where the stone hit the ground. */
internal class Dust(val at: Float, val force: Float, val seed: Int) {
    val age = Animatable(0f)
}

internal const val DUST_S = 0.75f

/**
 * The stone of a [Hillside] that can also be taken by hand. The page moves it with [climb]; while it is [taken] the page has
 * to wait, and afterwards it goes on from where the stone lies.
 */
@Stable
internal class StoneToy(start: Float) {
    val climb = Animatable(start)
    var taken by mutableStateOf(false)
        private set
    var dust by mutableStateOf<Dust?>(null)
        private set
    private var hands = 0

    fun take() {
        hands++
        taken = true
    }

    suspend fun hold(at: Float) {
        climb.snapTo(at.coerceIn(0f, 1.04f))
    }

    /** Lets go: it rolls to the foot, bounces a little and lies there for a moment. */
    suspend fun roll(speed: Float, onHit: () -> Unit) = coroutineScope {
        val mine = hands
        try {
            var stone = Roll(climb.value, speed.coerceIn(-2.2f, 1.6f))
            var last = 0L
            while (!stone.lies) {
                withFrameNanos { now ->
                    var left = if (last == 0L) 0f else ((now - last) / 1e9f).coerceAtMost(0.05f)
                    last = now
                    while (left > 0f && !stone.lies) {
                        val before = stone
                        stone = stone.after(minOf(left, 0.004f))
                        left -= 0.004f
                        if (stone.at == 0f && before.speed < -0.3f) {
                            val hit = Dust(0f, abs(before.speed).coerceAtMost(1.6f) / 1.6f, now.toInt())
                            dust = hit
                            launch { hit.age.animateTo(1f, tween((DUST_S * 1000).toInt(), easing = LinearEasing)) }
                            onHit()
                        }
                    }
                }
                climb.snapTo(stone.at)
            }
            delay(420)
        } finally {
            if (mine == hands) taken = false // not when it was taken again on its way
        }
    }
}

@Composable
internal fun rememberStoneToy(start: Float): StoneToy = remember { StoneToy(start) }
