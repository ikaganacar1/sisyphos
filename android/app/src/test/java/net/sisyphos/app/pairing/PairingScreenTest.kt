package net.sisyphos.app.pairing

import android.app.Application
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import kotlinx.coroutines.Dispatchers
import net.sisyphos.app.net.tls.InMemoryKeyProvider
import net.sisyphos.app.net.tls.KeyProvider
import net.sisyphos.app.ui.theme.SisyphosTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.security.cert.X509Certificate

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w412dp-h900dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PairingScreenTest {
    @get:Rule val rule = createComposeRule()
    private val qr = """{"v":1,"name":"pixel","public":"203.0.113.7:25565","lan":"192.0.2.5:25565",""" +
        """"enroll":"192.0.2.5:25567","token":"tok","ca_sha256":"${"ab".repeat(32)}"}"""

    private val enroller = object : Enroller {
        override fun enroll(payload: QrPayload, keys: KeyProvider): List<X509Certificate> =
            throw IllegalStateException()

        override fun cancel() {}
    }

    /** No camera permission in the test, so a scanner shows as its permission page: one page is one scanner. */
    private fun scanners() = rule.onAllNodesWithText("Kameraya izin ver").fetchSemanticsNodes(false).size

    @Test
    fun goingBackToScanningNeverComposesTwoScanners() {
        val vm = PairingViewModel(InMemoryKeyProvider(), enroller, { _, _ -> }, Dispatchers.Unconfined)
        rule.setContent { SisyphosTheme { PairingScreen(vm, null) {} } }
        rule.waitForIdle()
        assertEquals(1, scanners())
        rule.runOnIdle { vm.onScanned(qr) }
        rule.waitForIdle()
        assertEquals(0, scanners())

        rule.mainClock.autoAdvance = false
        rule.runOnUiThread { vm.cancel() } // "Geri"
        val seen = (1..30).map {
            rule.mainClock.advanceTimeByFrame()
            scanners()
        }
        assertTrue("scanners per frame: $seen", seen.all { it <= 1 })
        rule.mainClock.autoAdvance = true
        rule.waitForIdle()
        assertEquals(1, scanners())
    }
}
