package net.sisyphos.app.ui.chat

import android.app.Application
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import net.sisyphos.app.data.db.MessageEntity
import net.sisyphos.app.net.api.FindingDto
import net.sisyphos.app.net.api.GpuDto
import net.sisyphos.app.net.api.HealthDto
import net.sisyphos.app.net.api.UnseenDto
import net.sisyphos.app.net.tls.CertificateExpiry
import net.sisyphos.app.net.api.MonitorSnapshot
import net.sisyphos.app.ui.server.HealthUi
import net.sisyphos.app.ui.server.ServerContent
import net.sisyphos.app.ui.server.ServerUiState
import net.sisyphos.app.ui.theme.SisyphosTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** What the doctor found stands beside the answer, apart from it, and never looks better than it is. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w412dp-h1600dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HealthCardTest {
    @get:Rule val rule = createComposeRule()

    private fun finding(level: String, title: String) = FindingDto(title, level, title, "kanıt $title", "öneri $title")
    private val report = HealthDto(
        "2026-12-22 21:04:00", listOf(finding("info", "Güncelleme"), finding("warning", "Wi-Fi"), finding("critical", "Disk")),
        listOf(UnseenDto("saat", "süre yetmedi")), listOf("ağ"),
    )
    private val opened = mutableListOf<HealthDto>()

    private fun show(health: HealthDto?, text: String = "Cevap\n\n```bash\nrm x\n```") {
        val message = MessageEntity("a", "c", "assistant", text, "done", null, createdAt = "t")
        val item = ChatItem.Assistant(message, emptyList(), health, live = null, runId = "r", failed = false, cancelled = false, truncated = false)
        val labels = StageLabels("a", "b", "c", "d", "e", waitingTool = "f")
        rule.setContent { SisyphosTheme { AssistantBlock(item, labels, {}, {}, {}, {}, {}, onShowHealth = { opened += it }) } }
        rule.waitForIdle()
    }

    private fun top(text: String) = rule.onNodeWithText(text, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.top

    @Test
    fun theWorstComesFirstAndATapShowsTheWholeReport() {
        show(report)
        assert(top("Disk") < top("Wi-Fi"))
        rule.onNodeWithText("1 bilgi", useUnmergedTree = true).assertExists()
        rule.onNodeWithText("1 yere bakılamadı", useUnmergedTree = true).assertExists()
        rule.onNodeWithText("Sunucu raporu, 21:04").assertHasClickAction().performClick()
        assertEquals(listOf(report), opened)
        rule.onNodeWithText("Modelin baktıkları: ağ").assertExists()
        rule.onNodeWithText("Komut çalıştırmadan önce", substring = true).assertExists()
    }

    @Test
    fun aCommandInSuchAnAnswerIsNotOneTapAway() {
        show(report)
        rule.onNodeWithText("rm x").assertExists()
        rule.onNodeWithContentDescription("Kodu kopyala").assertDoesNotExist()
    }

    @Test
    fun inEveryOtherAnswerTheCodeCanBeCopied() {
        show(null)
        rule.onNodeWithContentDescription("Kodu kopyala").assertExists()
        rule.onNodeWithText("Komut çalıştırmadan önce", substring = true).assertDoesNotExist()
    }

    @Test
    fun withoutADoctorNothingLooksFine() {
        show(HealthDto(error = "Doktor servisi çalışmıyor."))
        rule.onNodeWithText("Sunucuya bakılamadı").assertExists()
        rule.onNodeWithText("Doktor servisi çalışmıyor.").assertExists()
        rule.onNodeWithText("sorun yok", substring = true).assertDoesNotExist()
    }

    private val asked = mutableListOf<String>()

    private fun server(health: HealthUi, routerOnline: Boolean = true) {
        val ui = ServerUiState(snapshot = MonitorSnapshot(routerOnline = routerOnline), health = health)
        rule.setContent { SisyphosTheme { ServerContent(ui, 0L, CertificateExpiry(null, null, 0L), onAsk = { asked += it }) } }
        rule.waitForIdle()
    }

    @Test
    fun whyIsOfferedForWhatNeedsALookAndNamesIt() {
        server(HealthUi(report))
        rule.onAllNodesWithText("Neden?").fetchSemanticsNodes().let { assertEquals("critical and warning, not the note", 2, it.size) }
        rule.onAllNodesWithText("Neden?")[0].performClick()
        assertEquals(listOf("“Disk”: bu neden oluyor ve ne yapmalıyım?"), asked)
        rule.onNodeWithText("saat: süre yetmedi").assertExists()
    }

    @Test
    fun withoutTheRouterTheReportStaysAndNobodyIsSentToAModelThatCannotAnswer() {
        server(HealthUi(report), routerOnline = false)
        rule.onNodeWithText("kanıt Disk").assertExists()
        rule.onNodeWithText("Neden?").assertDoesNotExist()
    }

    @Test
    fun anOlderGatewayShowsNoSection() {
        server(HealthUi(offered = false))
        rule.onNodeWithContentDescription("Yeniden ölç").assertDoesNotExist()
    }

    @Test
    fun theLeftEdgeOfTheLoadIsAFixedTimeAgoAlsoWithFewSamples() {
        val card = GpuDto(0, "RTX", 44.0, 1.0, 2.0, 3.0, 26.0)
        val ui = ServerUiState(snapshot = MonitorSnapshot(gpus = listOf(card)), load = mapOf(0 to List(12) { 0.03f }), samples = 1, sampleSeconds = 10.0)
        rule.setContent { SisyphosTheme { ServerContent(ui, 0L, CertificateExpiry(null, null, 0L)) } }
        rule.onNodeWithText("6 dk önce").assertExists()
    }
}
