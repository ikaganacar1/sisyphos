package net.sisyphos.app.ui.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.TextStyle
import net.sisyphos.app.ui.theme.LocalStill
import net.sisyphos.app.ui.theme.Motion

/** A number that is being measured: only the digits that changed roll, up when it grows and down when it falls. */
@Composable
fun RollingNumber(value: Int, style: TextStyle, color: Color, modifier: Modifier = Modifier, prefix: String = "", suffix: String = "") {
    val still = LocalStill.current
    val spoken = "$prefix$value$suffix"
    Row(modifier.clearAndSetSemantics { contentDescription = spoken }) {
        if (prefix.isNotEmpty()) Text(prefix, style = style, color = color)
        AnimatedDigits(value, still, style, color)
        if (suffix.isNotEmpty()) Text(suffix, style = style, color = color)
    }
}

@Composable
private fun AnimatedDigits(value: Int, still: Boolean, style: TextStyle, color: Color) {
    val digits = value.toString()
    digits.forEachIndexed { index, _ ->
        // Counted from the right: the ones stay the ones when a digit is added in front.
        val place = digits.length - 1 - index
        androidx.compose.runtime.key(place) {
            AnimatedContent(
                targetState = value to digits[index], label = "digit",
                contentKey = { it.second },
                transitionSpec = {
                    val up = if (targetState.first >= initialState.first) 1 else -1
                    val travel = { full: Int -> if (still) 0 else up * full / 2 }
                    (slideInVertically(Motion.slide, travel) + fadeIn(Motion.fade())) togetherWith
                        (slideOutVertically(Motion.slide) { -travel(it) } + fadeOut(Motion.fade())) using SizeTransform(clip = false)
                },
            ) { (_, digit) -> Text(digit.toString(), style = style, color = color) }
        }
    }
}
