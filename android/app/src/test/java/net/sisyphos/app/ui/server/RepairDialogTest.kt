package net.sisyphos.app.ui.server

import android.app.Application
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import net.sisyphos.app.net.api.EndpointKind
import net.sisyphos.app.net.api.FindingDto
import net.sisyphos.app.net.api.HealthDto
import net.sisyphos.app.net.api.RepairDto
import net.sisyphos.app.net.events.ConnectionState
import net.sisyphos.app.net.tls.CertificateExpiry
import net.sisyphos.app.ui.theme.SisyphosTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Nothing is repaired without two taps: one on the finding, one on the dialog that says what it costs. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w412dp-h900dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RepairDialogTest {
    @get:Rule val rule = createComposeRule()
    private val sent = mutableListOf<String>()
    private val backup = FindingDto("backup", "warning", "Yedek alınamadı", "Disk yok.", "Diske bak.", RepairDto("Şimdi yedek al", "Yeni bir yedek alınır."))
    private val wifi = FindingDto("net", "warning", "Wi-Fi kartı kapalı", "Kapalı.", "Yeniden başlat.")

    private fun show(health: HealthUi = HealthUi(HealthDto(at = "2026-12-23 01:00:00", findings = listOf(backup, wifi))), online: Boolean = true) {
        val connection = if (online) ConnectionState.Connected(EndpointKind.LAN) else ConnectionState.Offline(0)
        rule.setContent {
            SisyphosTheme { ServerContent(ServerUiState(connection = connection, health = health), 0, CertificateExpiry(null, null, 0), onRepair = { sent += it.id }) }
        }
        rule.waitForIdle()
    }

    private val button = hasText("Onar") and hasClickAction()

    @Test
    fun theDialogSaysWhatWillHappenAndOnlyItsYesRepairs() {
        show()
        rule.onAllNodes(button).assertCountEquals(1) // the finding without a remedy has none
        rule.onNode(button).performClick()
        rule.onNodeWithText("Şimdi yedek al").assertIsDisplayed()
        rule.onNodeWithText("Yeni bir yedek alınır.").assertIsDisplayed()
        assertTrue(sent.isEmpty())
        rule.onNodeWithText("Vazgeç").performClick()
        rule.onNodeWithText("Yeni bir yedek alınır.").assertDoesNotExist()
        assertTrue(sent.isEmpty())
        rule.onNode(button).performClick()
        rule.onAllNodes(button).onLast().performClick()
        rule.waitForIdle()
        assertEquals(listOf("backup"), sent)
        rule.onNodeWithText("Yeni bir yedek alınır.").assertDoesNotExist()
    }

    @Test
    fun whileOneRunsNoOtherIsOffered() {
        show(HealthUi(HealthDto(findings = listOf(backup, backup.copy(id = "panel_down", title = "Panel cevap vermiyor"))), repairing = "backup"))
        rule.onNodeWithText("Onarılıyor").assertIsDisplayed()
        rule.onAllNodes(button).assertCountEquals(0)
    }

    @Test
    fun withoutAConnectionNothingIsOffered() {
        show(online = false)
        rule.onAllNodes(button).assertCountEquals(0)
    }

    @Test
    fun theOutcomeIsSaid() {
        show(HealthUi(HealthDto(), outcome = RepairOutcome(RepairOutcome.Kind.STILL, "Yedek alınamadı")))
        rule.onAllNodesWithText("Onarım çalıştı, ama sorun sürüyor: Yedek alınamadı").assertCountEquals(1)
    }
}
