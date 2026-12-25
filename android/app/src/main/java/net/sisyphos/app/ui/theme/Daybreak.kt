package net.sisyphos.app.ui.theme

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import kotlin.math.hypot
import kotlinx.coroutines.CancellationException

/**
 * The theme the owner chooses spreads over the screen from under the finger, like the light of a morning. Until it has got
 * everywhere, a picture of the page in its old colours lies on top. [content] is told whether to be dark.
 */
@Composable
internal fun Daybreak(wanted: Boolean, content: @Composable (Boolean) -> Unit) {
    val still = rememberStill()
    var dark by remember { mutableStateOf(wanted) }
    var taking by remember { mutableStateOf(false) }
    var before by remember { mutableStateOf<ImageBitmap?>(null) }
    val touch = remember { arrayOf<Offset?>(null) } // nothing that is drawn waits for it
    val layer = rememberGraphicsLayer()
    val spread = remember { Animatable(0f) }
    LaunchedEffect(wanted) {
        if (wanted == dark) return@LaunchedEffect
        try {
            if (!still && touch[0] != null) {
                taking = true
                repeat(2) { withFrameNanos {} }
                // Without a picture (nothing was drawn, or the phone has no memory for it) the theme changes at once.
                before = runCatching { layer.toImageBitmap() }.onFailure { if (it is CancellationException) throw it }.getOrNull() ?: return@LaunchedEffect
                spread.snapTo(0f)
                taking = false
                dark = wanted
                withFrameNanos {} // the page in its new colours is the heaviest frame: the light starts after it
                spread.animateTo(1f, tween(620, easing = CubicBezierEasing(0.35f, 0.05f, 0.25f, 1f)))
            }
        } finally {
            taking = false
            dark = wanted
            before = null
        }
    }
    Box(
        Modifier
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull()?.let { touch[0] = it.position }
                }
            }
            .drawWithContent {
                if (taking) {
                    layer.record { this@drawWithContent.drawContent() }
                    drawLayer(layer)
                } else {
                    drawContent()
                }
                val old = before ?: return@drawWithContent
                val from = touch[0] ?: return@drawWithContent
                val radius = hypot(maxOf(from.x, size.width - from.x), maxOf(from.y, size.height - from.y)) * spread.value
                clipPath(Path().apply { addOval(Rect(from, radius)) }, ClipOp.Difference) { drawImage(old) }
            },
        propagateMinConstraints = true,
    ) { content(dark) }
}
