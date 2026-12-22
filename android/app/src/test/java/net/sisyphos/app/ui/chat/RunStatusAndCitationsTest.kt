package net.sisyphos.app.ui.chat

import java.time.ZoneId
import net.sisyphos.app.net.api.RunStage
import net.sisyphos.app.net.api.SourceDto
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import com.mikepenz.markdown.annotator.DefaultAnnotatorSettings
import com.mikepenz.markdown.annotator.buildMarkdownAnnotatedString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RunStatusAndCitationsTest {
    private val labels = StageLabels("Sırada", "Model yükleniyor", "Web'de aranıyor", "Sayfalar okunuyor", "Yazıyor", "Telefon aracı bekleniyor")

    @Test
    fun stagesMapToTheirWords() {
        assertEquals("Sırada", RunStatus(RunStage.QUEUED).text(labels))
        assertEquals("Web'de aranıyor", RunStatus(RunStage.SEARCHING).text(labels))
        assertEquals("Sayfalar okunuyor", RunStatus(RunStage.READING).text(labels))
        assertEquals("Yazıyor", RunStatus(RunStage.GENERATING).text(labels))
    }

    @Test
    fun theGatewaysSearchAndReadSentencesReplaceTheLabel() {
        // measured live: the gateway sends "Web'de aranıyor." for searching, which doubled up with the label
        assertEquals("Web'de aranıyor", RunStatus(RunStage.SEARCHING, "Web'de aranıyor.").text(labels))
        assertEquals("4 sayfa okunuyor", RunStatus(RunStage.READING, "4 sayfa okunuyor.").text(labels))
        assertEquals(
            "1/4 sayfa okunamadı; arama özeti kullanıldı",
            RunStatus(RunStage.READING, "1/4 sayfa okunamadı; arama özeti kullanıldı.").text(labels),
        )
    }

    @Test
    fun counterDetailFollowsTheLabelAndASentenceIsSetOff() {
        assertEquals("Sayfalar okunuyor 3/4", RunStatus(RunStage.READING, "3/4").text(labels))
        assertEquals(
            "Sırada · Fotoğraf için qwen3.8-27b kullanılacak.",
            RunStatus(RunStage.QUEUED, "Fotoğraf için qwen3.8-27b kullanılacak.").text(labels),
        )
    }

    @Test
    fun loadingShowsPercentStageAndElapsed() {
        assertEquals("Model yükleniyor", RunStatus(RunStage.LOADING_MODEL, "Model yükleniyor.").text(labels))
        assertEquals("Model yükleniyor %40", RunStatus(RunStage.LOADING_MODEL, "40%").text(labels))
        assertEquals(
            "Model yükleniyor · KV belleği ayrılıyor · 42 sn",
            RunStatus(RunStage.LOADING_MODEL, "", "KV belleği ayrılıyor", 42).text(labels),
        )
    }

    @Test
    fun onlyGeneratingHidesTheSpinner() {
        assertFalse(RunStatus(RunStage.GENERATING).showsSpinner)
        assertTrue(RunStatus(RunStage.READING).showsSpinner)
    }

    private val sources = listOf(
        SourceDto(1, "A", "https://a.example/x", "a.example"),
        SourceDto(2, "B", "http://b.example/y(z)", "b.example"),
        SourceDto(3, "C", "javascript:alert(1)", ""),
    )

    /** What the renderer makes of [markdown]: the visible text and the urls of its links. */
    private fun rendered(markdown: String): Pair<String, List<String>> {
        val text = markdown.buildMarkdownAnnotatedString(
            TextStyle(),
            DefaultAnnotatorSettings(
                linkTextSpanStyle = TextLinkStyles(), codeSpanStyle = SpanStyle(), annotator = LiteralHtmlAnnotator,
            ),
        )
        val urls = text.getLinkAnnotations(0, text.length).map { (it.item as LinkAnnotation.Url).url }
        return text.text to urls
    }

    @Test
    fun citationsBecomeLinksToTheirSources() {
        val (text, urls) = rendered(Citations.linkify("Önce [1] sonra [2][1].", sources))
        assertEquals("Önce [1] sonra [2][1].", text)
        assertEquals(listOf("https://a.example/x", "http://b.example/y%28z%29", "https://a.example/x"), urls)
    }

    @Test
    fun aSourceUrlWithParenthesesStaysOneLink() {
        // Wikipedia style: the first version escaped only ")" and the text showed the raw Markdown
        val wiki = listOf(SourceDto(1, "T", "https://tr.wikipedia.org/wiki/Ankara_(il)", "tr.wikipedia.org"))
        val (text, urls) = rendered(Citations.linkify("Nüfus 5,8 milyon [1].", wiki))
        assertEquals("Nüfus 5,8 milyon [1].", text)
        assertEquals(listOf("https://tr.wikipedia.org/wiki/Ankara_%28il%29"), urls)
    }

    @Test
    fun aLineThatStartsWithATagShowsAsWrittenButCodeAndAutolinksAreLeftAlone() {
        val (text, _) = rendered(Citations.literalBlockHtml("<div>blok</div>\n\nsonra"))
        assertTrue(text, text == "<div>blok</div>")
        val code = "```\n<div>x</div>\n```\n<https://a.example>"
        assertEquals(code, Citations.literalBlockHtml(code))
        assertEquals("a<br>b", Citations.literalBlockHtml("a<br>b"))
    }

    @Test
    fun unknownUnsafeAndCodeCitationsStayText() {
        val text = "Bilinmeyen [9], güvensiz [3], kod `a[1]` ve\n```\nx[2]\n```\nson [1]"
        val out = Citations.linkify(text, sources)
        assertTrue(out.contains("[9]"))
        assertTrue(out.contains("güvensiz [3]"))
        assertTrue(out.contains("`a[1]`"))
        assertTrue(out.contains("x[2]"))
        assertTrue(out.endsWith("son [\\[1\\]](https://a.example/x)"))
    }

    @Test
    fun existingMarkdownLinksAreLeftAlone() {
        assertEquals("[1](https://x.example)", Citations.linkify("[1](https://x.example)", sources))
    }

    @Test
    fun citedListsKnownNumbersOnceInOrder() {
        assertEquals(listOf(2, 1), Citations.cited("a [2] b [1] c [2] d [7] `[3]`", sources))
    }

    @Test
    fun onlyWebUrlsOpen() {
        assertTrue(Citations.isWebUrl("https://a.example"))
        assertFalse(Citations.isWebUrl("intent://x"))
        assertFalse(Citations.isWebUrl("file:///etc/passwd"))
        assertFalse(Citations.isWebUrl("javascript:alert(1)"))
        for (scheme in listOf("tel:+900000", "sms:123?body=x", "intent://x#Intent;end", "market://details?id=x",
            "content://x/1", "sisyphos://pair", "mailto:a@b.c", "ftp://h/f", "data:text/html,x", "https:", "http://", "")) {
            assertFalse(scheme, Citations.isWebUrl(scheme))
        }
        assertTrue(Citations.isWebUrl("  HTTPS://A.example/x?y=1 "))
    }

    @Test
    fun theLinkHandlerOpensWebUrlsOnly() {
        val opened = mutableListOf<String>()
        val handler = WebOnlyUriHandler { opened += it; true }
        handler.openUri("tel:+900000")
        handler.openUri("intent://x#Intent;end")
        handler.openUri("https://a.example/p")
        handler.openUri("http://b.example")
        assertEquals(listOf("https://a.example/p", "http://b.example"), opened)
    }

    @Test
    fun publishedDatesAreFormattedInTurkish() {
        assertEquals("14 Kas 2026", Citations.publishedLabel("2026-11-14"))
        assertEquals("9 Ara 2026", Citations.publishedLabel("2026-12-09T10:00:00Z", ZoneId.of("UTC")))
        assertNull(Citations.publishedLabel(null))
        assertNull(Citations.publishedLabel("dün"))
    }

    @Test
    fun waitingToolShowsTheServerSentence() {
        assertEquals(
            "Telefonda onay bekleniyor",
            RunStatus(RunStage.WAITING_TOOL, "Telefonda onay bekleniyor.").text(labels),
        )
        assertEquals("Telefon aracı bekleniyor", RunStatus(RunStage.WAITING_TOOL).text(labels))
    }
}
