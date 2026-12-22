package net.sisyphos.app.ui.chat

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.geometry.Offset
import kotlin.math.roundToInt

/** A place in a text that means the same at every width: the block (paragraph, list, code) and how far into it. */
data class TextPlace(val block: Int, val within: Float)

/** Where the blocks of one answer lie. Written while they are laid out, read when a reading place is saved or found again. */
class BlockPlaces {
    private var tops = IntArray(0)
    private var heights = IntArray(0)
    internal var item: LayoutCoordinates? = null
    internal var text: LayoutCoordinates? = null

    internal fun record(tops: IntArray, heights: IntArray) {
        this.tops = tops
        this.heights = heights
    }

    /** From the top of the message to the top of its text; null while it is not on screen. */
    private fun textTop(): Int? {
        val outer = item?.takeIf { it.isAttached } ?: return null
        val inner = text?.takeIf { it.isAttached } ?: return null
        return outer.localPositionOf(inner, Offset.Zero).y.roundToInt()
    }

    /** What stands [y] pixels below the top of the message; null above its text. */
    fun at(y: Int): TextPlace? {
        val inText = y - (textTop() ?: return null)
        // Blocks without a height (the line ends between paragraphs) are no place to be at.
        val block = tops.indices.lastOrNull { tops[it] <= inText && heights[it] > 0 } ?: return null
        return TextPlace(block, ((inText - tops[block]).toFloat() / heights[block]).coerceIn(0f, 1f))
    }

    /** How far below the top of the message [place] is now; null when this text has no such block. */
    fun yOf(place: TextPlace): Int? {
        val top = textTop() ?: return null
        val start = tops.getOrNull(place.block) ?: return null
        return top + start + (place.within * heights[place.block]).roundToInt()
    }
}

/** The blocks of an answer below each other, as a Column would put them, noted down in [places]. */
@Composable
internal fun PlacedBlocks(places: BlockPlaces, modifier: Modifier, blocks: @Composable () -> Unit) {
    Layout(blocks, modifier.onPlaced { places.text = it }) { measurables, constraints ->
        val placed = measurables.map { it.measure(constraints.copy(minWidth = 0, minHeight = 0)) }
        val heights = IntArray(placed.size) { placed[it].height }
        val tops = IntArray(placed.size)
        for (i in 1 until placed.size) tops[i] = tops[i - 1] + heights[i - 1]
        places.record(tops, heights)
        val width = maxOf(constraints.minWidth, placed.maxOfOrNull { it.width } ?: 0)
        layout(width, maxOf(constraints.minHeight, heights.sum())) { placed.forEachIndexed { i, block -> block.placeRelative(0, tops[i]) } }
    }
}

/** The place being read, as it is saved with the screen. [part] is the fallback: the fraction of the message's height. */
data class ReadingPlace(val key: String, val part: Float, val text: TextPlace?) {
    fun save(): String = "$part|${text?.block ?: ""}|${text?.within ?: ""}|$key"

    companion object {
        fun parse(saved: String): ReadingPlace? {
            val fields = saved.split("|", limit = 4)
            if (fields.size != 4) return null
            val block = fields[1].toIntOrNull()
            val within = fields[2].toFloatOrNull()
            return ReadingPlace(fields[3], fields[0].toFloatOrNull() ?: 0f, if (block != null && within != null) TextPlace(block, within) else null)
        }
    }
}
