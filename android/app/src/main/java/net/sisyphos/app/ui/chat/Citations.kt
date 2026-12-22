package net.sisyphos.app.ui.chat

import net.sisyphos.app.net.api.SourceDto
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** `[n]` citations of an answer (spec §7.1 step 4) and the helpers around the source cards. */
object Citations {
    private val MARKER = Regex("""\[(\d{1,3})](?!\()""")
    internal val FENCE = Regex("""(?s)```.*?(?:```|\z)|`[^`\n]*`""")

    /** The source numbers the text cites, in order of first use, only those that exist in [sources]. */
    fun cited(text: String, sources: List<SourceDto>): List<Int> {
        val known = sources.map { it.n }.toSet()
        return plainParts(text).flatMap { MARKER.findAll(it).map { m -> m.groupValues[1].toInt() }.toList() }
            .filter { it in known }.distinct()
    }

    /**
     * Rewrites every `[n]` that names a known source with an http(s) URL into a markdown link to that URL, so a
     * tap opens the page. Markers inside code, unknown numbers and unsafe URLs stay plain text.
     */
    fun linkify(text: String, sources: List<SourceDto>): String {
        if (sources.isEmpty() || !text.contains('[')) return text
        val urls = sources.filter { isWebUrl(it.url) }.associate { it.n to it.url }
        if (urls.isEmpty()) return text
        val out = StringBuilder()
        var last = 0
        for (code in FENCE.findAll(text)) {
            out.append(replace(text.substring(last, code.range.first), urls)).append(code.value)
            last = code.range.last + 1
        }
        out.append(replace(text.substring(last), urls))
        return out.toString()
    }

    private fun replace(part: String, urls: Map<Int, String>): String = MARKER.replace(part) { m ->
        val url = urls[m.groupValues[1].toInt()]
        if (url == null) m.value else "[\\[${m.groupValues[1]}\\]](${url.replace("(", "%28").replace(")", "%29").replace(" ", "%20")})"
    }

    private val BLOCK_HTML = Regex("""(?m)^( {0,3})<(?=[A-Za-z/!?])(?!(?:https?|mailto|ftp):)""")

    /**
     * A line that starts with a tag (`<div>`, `<br>`) is a Markdown HTML block, which the renderer drops whole; an
     * answer is text, so outside code such a `<` is escaped and shows as written. Autolinks (`<https://...>`) stay.
     */
    fun literalBlockHtml(text: String): String {
        if (!text.contains('<')) return text
        val out = StringBuilder()
        var last = 0
        for (code in FENCE.findAll(text)) {
            out.append(BLOCK_HTML.replace(text.substring(last, code.range.first), ::escapeBlockStart)).append(code.value)
            last = code.range.last + 1
        }
        out.append(BLOCK_HTML.replace(text.substring(last), ::escapeBlockStart))
        return out.toString()
    }

    private fun escapeBlockStart(m: MatchResult): String = m.groupValues[1] + "\\<"

    private fun plainParts(text: String): List<String> {
        val parts = mutableListOf<String>()
        var last = 0
        for (code in FENCE.findAll(text)) {
            parts += text.substring(last, code.range.first)
            last = code.range.last + 1
        }
        parts += text.substring(last)
        return parts
    }

    /** Only web pages are opened from the app; anything else (intent:, file:, javascript:) is refused. */
    fun isWebUrl(url: String): Boolean {
        val lower = url.trim().lowercase(Locale.ROOT)
        return (lower.startsWith("https://") || lower.startsWith("http://")) && lower.length > 10
    }

    /** "14 Kas 2026" for a `published` value (a date or a timestamp), or null when it is missing or unreadable. */
    fun publishedLabel(raw: String?, zone: ZoneId = ZoneId.systemDefault()): String? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        val date = runCatching { LocalDate.parse(text.take(10)) }.getOrNull()
            ?: runCatching { Instant.parse(text).atZone(zone).toLocalDate() }.getOrNull()
            ?: return null
        return DateTimeFormatter.ofPattern("d MMM yyyy", Locale("tr")).format(date)
    }
}
