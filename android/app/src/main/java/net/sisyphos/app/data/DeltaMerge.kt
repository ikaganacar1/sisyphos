package net.sisyphos.app.data

sealed interface MergeResult {
    data class Merged(val text: String) : MergeResult

    /** `offset` is past the local text: something was missed and the run has to be read over REST. */
    data object NeedsResync : MergeResult
}

/** Spec §5.2.1 and A10: the merge works in Unicode code points, never in UTF-16 units. */
object DeltaMerge {
    fun length(text: String): Int = text.codePointCount(0, text.length)

    fun merge(local: String, offset: Int, piece: String): MergeResult {
        if (offset < 0) return MergeResult.NeedsResync
        val localLength = length(local)
        return when {
            offset > localLength -> MergeResult.NeedsResync
            offset == localLength -> MergeResult.Merged(local + piece)
            else -> {
                val overlap = localLength - offset
                if (overlap >= length(piece)) {
                    MergeResult.Merged(local)
                } else {
                    MergeResult.Merged(local + piece.substring(piece.offsetByCodePoints(0, overlap)))
                }
            }
        }
    }
}
