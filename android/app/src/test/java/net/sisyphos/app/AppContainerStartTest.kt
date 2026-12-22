package net.sisyphos.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.cancel
import net.sisyphos.app.net.tls.ChainStore
import net.sisyphos.app.net.tls.InMemoryKeyProvider
import net.sisyphos.app.net.tls.TestPki
import net.sisyphos.app.pairing.QrPayload
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** The real container on Robolectric: the start-up order of its properties, and what a wipe mark does to a pairing. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppContainerStartTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val keys = InMemoryKeyProvider()
    private val started = mutableListOf<AppContainer>()
    private val prefs get() = context.getSharedPreferences("lifecycle", Context.MODE_PRIVATE)
    private val chains get() = ChainStore(File(context.filesDir, "pki"))

    @Before
    fun clean() {
        File(context.filesDir, "pki").deleteRecursively()
    }

    @After
    fun stop() = started.forEach { it.appScope.cancel() }

    private fun start() = AppContainer(context, keys).also { started += it }

    private fun storeChain() {
        keys.create()
        val ca = TestPki.ca()
        chains.save(TestPki.device(ca, keys.publicKey()), ca.cert)
    }

    private val payload = QrPayload(
        name = "pixel", publicEndpoint = "example.org:25565", lanEndpoint = "192.0.2.10:25565",
        enroll = "example.org:25566", token = "t", caSha256 = "a".repeat(64),
    )

    @Test
    fun anInterruptedWipeDoesNotCrashAnyStartAndIsFinishedOnce() {
        storeChain()
        prefs.edit().putBoolean("wipe_pending", true).commit()

        val first = start() // used to die with a NullPointerException on the not yet built settings
        assertFalse(prefs.getBoolean("wipe_pending", true))
        assertFalse(first.isPaired) // the old pairing the wipe belongs to is gone
        start()
        assertFalse(prefs.getBoolean("wipe_pending", true))
    }

    @Test
    fun aNewPairingFinishesAWipeThatFailedBeforeSoTheNextStartKeepsIt() {
        val running = start()
        prefs.edit().putBoolean("wipe_pending", true).commit() // an unpair whose wipe threw
        storeChain()

        running.onPaired(payload)

        assertFalse(prefs.getBoolean("wipe_pending", true))
        assertTrue(start().isPaired)
    }

    @Test
    fun aPairedPhoneOffersTheSuccessPageForARestoredPairingScreen() {
        val running = start()
        assertEquals(null, running.restoredPairing()) // not paired: scan
        storeChain()
        running.onPaired(payload)
        val done = running.restoredPairing()!!
        assertEquals("pixel", done.deviceName)
        assertEquals(payload.publicEndpoint, done.publicEndpoint)
        assertEquals(payload.lanEndpoint, done.lanEndpoint)
    }

    @Test
    fun theContainerReportsTheEarliestCertificateExpiryOnceTheOwnerIsPaired() {
        val running = start()
        assertEquals(null, running.certificateExpiry.value.earliest) // not paired
        keys.create()
        val ca = TestPki.ca(notAfter = 400 * DAY)
        val device = TestPki.device(ca, keys.publicKey(), notAfter = 10 * DAY)
        chains.save(device, ca.cert)
        running.onPaired(payload)
        waitFor { running.certificateExpiry.value.deviceNotAfter != null }
        val expiry = running.certificateExpiry.value
        assertEquals(device.notAfter.time, expiry.earliest)
        assertTrue(expiry.expiresSoon) // 10 days left
        // a server leaf that ends sooner takes over
        val soon = System.currentTimeMillis() + 3 * DAY
        kotlinx.coroutines.runBlocking { running.settings.setServerCertNotAfter(soon) }
        waitFor { running.certificateExpiry.value.serverNotAfter == soon }
        assertEquals(soon, running.certificateExpiry.value.earliest)
    }

    @Test
    fun theServerLeafDateIsStoredAgainAfterAnUnpair() {
        val running = start()
        storeChain()
        running.onPaired(payload)
        val date = System.currentTimeMillis() + 90 * DAY
        running.onServerLeaf(date)
        waitFor { running.certificateExpiry.value.serverNotAfter == date }
        running.unpair()
        waitFor { !prefs.getBoolean("wipe_pending", true) }
        storeChain()
        running.onPaired(payload)
        running.onServerLeaf(date) // the same number from the new server
        waitFor { running.certificateExpiry.value.serverNotAfter == date }
    }

    private fun waitFor(block: () -> Boolean) {
        val end = System.currentTimeMillis() + 5_000
        while (!block()) {
            check(System.currentTimeMillis() < end) { "timed out" }
            Thread.sleep(10)
        }
    }

    private companion object {
        const val DAY = 86_400_000L
    }
}
