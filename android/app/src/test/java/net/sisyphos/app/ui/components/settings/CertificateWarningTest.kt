package net.sisyphos.app.ui.components.settings

import android.app.Application
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onAllNodesWithText
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.TimeUnit
import net.sisyphos.app.net.tls.CertificateExpiry
import net.sisyphos.app.ui.theme.SisyphosTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w412dp-h900dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CertificateWarningTest {
    @get:Rule val rule = createComposeRule()
    private val now = Instant.parse("2026-12-22T11:00:00Z").toEpochMilli()
    private val zone = ZoneId.of("Europe/Istanbul")
    private fun days(n: Long) = now + TimeUnit.DAYS.toMillis(n)

    private fun show(expiry: CertificateExpiry) =
        rule.setContent { SisyphosTheme { CertificateWarning(expiry, zone) } }

    @Test
    fun nothingShowsWhileBothCertificatesAreFarOff() {
        show(CertificateExpiry(days(400), days(300), now))
        assertEquals(0, rule.onAllNodesWithText("Sertifika", substring = true).fetchSemanticsNodes().size)
    }

    @Test
    fun aDeviceCertificateEndingSoonSaysWhenAndToPairAgain() {
        show(CertificateExpiry(days(10), days(300), now))
        rule.onNodeWithText("Sertifika süresi doluyor").assertExists()
        rule.onNodeWithText("Bu telefonun sertifikası 1 Ocak 2027 tarihinde bitiyor. Telefonu yeniden eşleştirin.").assertExists()
        assertEquals(0, rule.onAllNodesWithText("renew-server", substring = true).fetchSemanticsNodes().size)
    }

    @Test
    fun anExpiredServerCertificateNamesTheCommand() {
        show(CertificateExpiry(days(400), days(-2), now))
        rule.onNodeWithText("Sertifika süresi doldu").assertExists()
        rule.onNodeWithText("sudo sisyphos-pair renew-server", substring = true).assertExists()
    }
}
