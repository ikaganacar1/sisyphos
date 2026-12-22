package net.sisyphos.app.ui.chat

import net.sisyphos.app.net.api.RunStage

/** The Turkish words of the run stages; the screens fill them from string resources, tests with literals. */
data class StageLabels(
    val queued: String,
    val loadingModel: String,
    val searching: String,
    val reading: String,
    val generating: String,
    val waitingTool: String = "",
)

/** What the phone knows about a live run: `run.status` plus the model's own loading progress. */
data class RunStatus(
    val stage: RunStage,
    val detail: String = "",
    /** The `stage` text of `model.loading` for the run's model, e.g. "KV belleği ayrılıyor". */
    val loadingStage: String? = null,
    val elapsedS: Int? = null,
) {
    /** True while nothing but the status line can be shown (no answer text yet). */
    val showsSpinner: Boolean get() = stage != RunStage.GENERATING

    fun text(labels: StageLabels): String = when (stage) {
        RunStage.QUEUED -> labels.queued + suffix()
        RunStage.LOADING_MODEL -> loadingText(labels.loadingModel)
        RunStage.SEARCHING -> serverSentence(labels.searching)
        RunStage.READING -> serverSentence(labels.reading)
        RunStage.GENERATING -> labels.generating
        RunStage.WAITING_TOOL -> serverSentence(labels.waitingTool)
        else -> ""
    }

    private fun loadingText(label: String): String {
        val percent = PERCENT.find(detail)?.let { "%" + it.groupValues[1].ifEmpty { it.groupValues[2] } }
        val parts = listOfNotNull(
            if (percent != null) "$label $percent" else label,
            loadingStage?.takeIf { it.isNotBlank() },
            elapsedS?.let { "$it sn" },
        )
        return parts.joinToString(" · ")
    }

    /**
     * Search and read stages: the gateway's own sentence ("4 sayfa okunuyor.") says more than the label, so it
     * replaces the label (without its final full stop); a bare counter follows the label; no detail, the label.
     */
    private fun serverSentence(label: String): String {
        val text = detail.trim().trimEnd('.')
        return when {
            text.isEmpty() -> label
            COUNTER.matches(text) -> "$label $text"
            else -> text
        }
    }

    /** Short counters ("3/4", "%40") follow the label; a sentence is set off with a dot. */
    private fun suffix(): String {
        val text = detail.trim()
        return when {
            text.isEmpty() -> ""
            COUNTER.matches(text) -> " $text"
            else -> " · $text"
        }
    }

    private companion object {
        val PERCENT = Regex("""%\s*(\d{1,3})|(\d{1,3})\s*%""")
        val COUNTER = Regex("""\d+\s*/\s*\d+|%\s*\d+|\d+\s*%""")
    }
}
