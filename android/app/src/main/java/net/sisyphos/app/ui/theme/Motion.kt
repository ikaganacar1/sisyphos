package net.sisyphos.app.ui.theme

import android.provider.Settings
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntOffset

/**
 * How things move. Places and shapes move on springs, so a new touch takes over from where they are; colour and opacity
 * never overshoot. With Android's "remove animations" nothing travels, only short fades remain ([LocalStill]).
 */
object Motion {
    /** Small things: a pressed button, a switch. */
    fun <T> quick(): FiniteAnimationSpec<T> = spring(dampingRatio = 0.82f, stiffness = 900f)

    /** A card opening, rows making room, the stone rolling to another tab. */
    fun <T> settle(): FiniteAnimationSpec<T> = spring(dampingRatio = 0.86f, stiffness = 380f)

    val slide: FiniteAnimationSpec<IntOffset> =
        spring(dampingRatio = 0.9f, stiffness = 420f, visibilityThreshold = IntOffset.VisibilityThreshold)

    fun <T> fade(): FiniteAnimationSpec<T> = tween(180, easing = Ease)
    fun <T> slowFade(): FiniteAnimationSpec<T> = tween(320, easing = Ease)

    /** One page goes before the next one comes, so that their words never lie on each other. */
    fun <T> leave(): FiniteAnimationSpec<T> = tween(80, easing = LinearEasing)
    fun <T> arrive(): FiniteAnimationSpec<T> = tween(240, delayMillis = 70, easing = Ease)

    val Ease = CubicBezierEasing(0.22f, 1f, 0.36f, 1f)
}

/** True when the owner turned animations off in Android's settings. */
val LocalStill = staticCompositionLocalOf { false }

@Composable
internal fun rememberStill(): Boolean {
    val context = LocalContext.current
    return remember(context) {
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    }
}
