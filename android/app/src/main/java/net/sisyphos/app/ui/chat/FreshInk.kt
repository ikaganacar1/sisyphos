package net.sisyphos.app.ui.chat

import androidx.compose.animation.core.withInfiniteAnimationFrameNanos
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.drawText
import com.mikepenz.markdown.annotator.annotatorSettings
import com.mikepenz.markdown.annotator.buildMarkdownAnnotatedString
import com.mikepenz.markdown.compose.components.MarkdownComponentModel
import com.mikepenz.markdown.compose.elements.MarkdownText
import net.sisyphos.app.ui.theme.Motion

/** Words that arrived together: where they begin and when they were first drawn (0: not yet). */
internal data class Stroke(val from: Int, val at: Long = 0)

/** Which part of a growing text is still wet. The newest [Stroke] is the last one. */
internal data class Ink(val length: Int = 0, val strokes: List<Stroke> = emptyList()) {
    /** The text is now [next] letters long. It can also shrink a little, when "**" turns out to be a bold word. */
    fun grown(next: Int): Ink = when {
        next == length -> this
        next > length -> Ink(next, strokes + Stroke(length))
        else -> Ink(next, strokes.filter { it.from < next })
    }

    /** At [now] (nanoseconds): new strokes begin to dry, and those that are dry are forgotten. */
    fun dried(now: Long): Ink = copy(
        strokes = strokes.map { if (it.at == 0L) it.copy(at = now) else it }.filter { now - it.at < DRY_MS * 1_000_000 },
    )

    companion object {
        const val DRY_MS = 900L

        /** The words of one stroke come one after the other for as long as the next stroke takes to arrive. */
        const val FLOW_MS = 250f
        const val APPEAR_MS = 180f
    }
}

/**
 * A paragraph that is being written: its new words come out one after the other in the colour of the accent and dry into ink.
 * Only the drawing changes from frame to frame; the text is laid out once for every piece that arrives. What was there when
 * the page was opened ([wet] false at first) is dry.
 */
@Composable
internal fun FreshParagraph(model: MarkdownComponentModel, wet: () -> Boolean) {
    val style = model.typography.paragraph
    val settings = annotatorSettings()
    // Without the style's own colour as a span, unlike the library's paragraph: a span would win over the colour of the fresh ink.
    val text = buildAnnotatedString { buildMarkdownAnnotatedString(model.content, model.node, settings) }
    var ink by remember { mutableStateOf(if (wet()) Ink() else Ink(text.length)) }
    var now by remember { mutableLongStateOf(0L) }
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    LaunchedEffect(text.length) {
        ink = ink.grown(text.length)
        while (ink.strokes.isNotEmpty()) {
            withInfiniteAnimationFrameNanos {
                now = it
                ink = ink.dried(it)
            }
        }
    }
    val paper = MaterialTheme.colorScheme.background
    val accent = MaterialTheme.colorScheme.primary
    MarkdownText(
        content = text, node = model.node, style = style, sourceContent = model.content, onTextLayout = { result, _ -> layout = result },
        modifier = Modifier.drawWithContent {
            drawContent()
            val seen = layout ?: return@drawWithContent
            // Letters that are laid out already but not yet known to the ink: they wait.
            val fresh = if (seen.layoutInput.text.length > ink.length) ink.grown(seen.layoutInput.text.length) else ink
            drawInk(fresh, seen, now, paper, accent)
        },
    )
}

private fun ContentDrawScope.drawInk(ink: Ink, layout: TextLayoutResult, now: Long, paper: Color, accent: Color) {
    val letters = layout.layoutInput.text.text
    ink.strokes.forEachIndexed { i, stroke ->
        val end = minOf(ink.strokes.getOrNull(i + 1)?.from ?: ink.length, letters.length)
        if (stroke.from >= end) return@forEachIndexed
        val age = if (stroke.at == 0L) 0f else (now - stroke.at) / 1_000_000f
        val dry = ((age - Ink.FLOW_MS) / (Ink.DRY_MS - Ink.FLOW_MS)).coerceIn(0f, 1f)
        clipPath(layout.getPathForRange(stroke.from, end)) { drawText(layout, color = accent, alpha = 1 - dry) }
        if (age > Ink.FLOW_MS + Ink.APPEAR_MS) return@forEachIndexed
        words(letters, stroke.from, end).let { words ->
            words.forEachIndexed { k, word ->
                val shown = Motion.Ease.transform(((age - Ink.FLOW_MS * k / words.size) / Ink.APPEAR_MS).coerceIn(0f, 1f))
                // Without the space after it, which reaches to the end of the line where the text wraps.
                val last = (word.last downTo word.first).firstOrNull { !letters[it].isWhitespace() } ?: return@forEachIndexed
                if (shown < 1f) drawPath(layout.getPathForRange(word.first, last + 1), paper, alpha = 1 - shown)
            }
        }
    }
}

/** The words of [text] between two places, each with the space after it. */
internal fun words(text: String, from: Int, until: Int): List<IntRange> = buildList {
    var start = from
    for (i in from + 1 until until) if (!text[i].isWhitespace() && text[i - 1].isWhitespace()) {
        add(start until i)
        start = i
    }
    if (start < until) add(start until until)
}
