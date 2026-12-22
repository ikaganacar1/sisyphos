package net.sisyphos.app.pairing

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import net.sisyphos.app.net.tls.InMemoryKeyProvider
import net.sisyphos.app.net.tls.KeyProvider
import net.sisyphos.app.net.tls.TestPki
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.security.cert.X509Certificate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
class PairingViewModelTest {
    private val dispatcher = UnconfinedTestDispatcher()
    private val ca = TestPki.ca()
    private val keys = InMemoryKeyProvider()
    private var saved: Pair<X509Certificate, X509Certificate>? = null

    private val qr = """{"v":1,"name":"pixel","public":"203.0.113.7:25565","lan":"192.168.1.5:25565",""" +
        """"enroll":"192.168.1.5:25567","token":"tok","ca_sha256":"${"ab".repeat(32)}"}"""

    /** Succeeds with a chain for the key, fails with [failure], or blocks until cancelled when [block] is set. */
    private class FakeEnroller(private val ca: TestPki.Ca) : Enroller {
        var failure: Exception? = null
        var block: CountDownLatch? = null
        var cancelled = false
        var calls = 0

        override fun enroll(payload: QrPayload, keys: KeyProvider): List<X509Certificate> {
            calls++
            block?.await()
            if (cancelled) throw EnrollException(EnrollException.Reason.NETWORK, "iptal")
            failure?.let { throw it }
            return listOf(TestPki.device(ca, keys.publicKey(), payload.name), ca.cert)
        }

        override fun cancel() {
            cancelled = true
            block?.countDown()
        }
    }

    private val enroller = FakeEnroller(ca)

    private fun viewModel() =
        PairingViewModel(keys, enroller, { device, authority -> saved = device to authority }, dispatcher)

    @Before
    fun setUp() = Dispatchers.setMain(dispatcher)

    @After
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun `valid qr creates the key and shows its summary`() {
        val vm = viewModel()
        vm.onScanned(qr)
        val state = vm.state.value as PairingState.Confirm
        assertEquals("pixel", state.payload.name)
        assertEquals(keySummary(keys.publicKey()), state.keySummary)
        assertTrue(keys.exists())
        assertEquals(0, enroller.calls)
    }

    @Test
    fun `invalid qr keeps scanning with a notice and creates no key`() {
        val vm = viewModel()
        vm.onScanned("hello")
        val state = vm.state.value as PairingState.Scanning
        assertNotNull(state.notice)
        assertFalse(keys.exists())
        vm.onScanned(qr)
        assertTrue(vm.state.value is PairingState.Confirm)
    }

    @Test
    fun `confirm enrolls, saves the chain and ends in Done`() {
        val vm = viewModel()
        vm.onScanned(qr)
        vm.confirm()
        val done = vm.state.value as PairingState.Done
        assertEquals("pixel", done.deviceName)
        assertEquals(1, enroller.calls)
        assertEquals(ca.cert, saved!!.second)
        assertTrue(keys.exists())
    }

    @Test
    fun `enrollment failure shows the message and deletes the key`() {
        enroller.failure = EnrollException(EnrollException.Reason.REFUSED, "Sunucu reddetti.")
        val vm = viewModel()
        vm.onScanned(qr)
        vm.confirm()
        assertEquals(PairingState.Failed("Sunucu reddetti."), vm.state.value)
        assertFalse(keys.exists())
        assertEquals(null, saved)
    }

    @Test
    fun `unexpected failure gets a generic message`() {
        enroller.failure = IllegalStateException("boom")
        val vm = viewModel()
        vm.onScanned(qr)
        vm.confirm()
        assertTrue(vm.state.value is PairingState.Failed)
        assertFalse(keys.exists())
    }

    @Test
    fun `retry after a failure scans again with a fresh key`() {
        enroller.failure = EnrollException(EnrollException.Reason.EXPIRED, "Süre doldu.")
        val vm = viewModel()
        vm.onScanned(qr)
        val first = keys.publicKey()
        vm.confirm()
        vm.retry()
        assertEquals(PairingState.Scanning(), vm.state.value)
        enroller.failure = null
        vm.onScanned(qr)
        assertTrue(vm.state.value is PairingState.Confirm)
        assertFalse(first == keys.publicKey())
    }

    @Test
    fun `back from confirm drops the key and scans again`() {
        val vm = viewModel()
        vm.onScanned(qr)
        vm.cancel()
        assertEquals(PairingState.Scanning(), vm.state.value)
        assertFalse(keys.exists())
    }

    @Test
    fun `cancel while enrolling cancels the request and returns to scanning`() {
        enroller.block = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        try {
            // A real second thread for the blocking call, as Dispatchers.IO is in the app.
            val vm = PairingViewModel(keys, enroller, { d, a -> saved = d to a }, executor.asCoroutineDispatcher())
            vm.onScanned(qr)
            while (vm.state.value !is PairingState.Confirm) Thread.sleep(5)
            vm.confirm()
            assertTrue(vm.state.value is PairingState.Enrolling)
            while (enroller.calls == 0) Thread.sleep(5)
            vm.cancel()
            executor.shutdown()
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
            assertTrue(enroller.cancelled)
            assertEquals(PairingState.Scanning(), vm.state.value)
            assertFalse(keys.exists())
            assertEquals(null, saved)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `scans are ignored outside the scanning state`() {
        val vm = viewModel()
        vm.onScanned(qr)
        val confirm = vm.state.value
        vm.onScanned(qr)
        assertEquals(confirm, vm.state.value)
    }

    /** A view model whose chain store blocks until [release] counts down, on a real second thread. */
    private fun savingSlowly(executor: java.util.concurrent.ExecutorService, entered: CountDownLatch, release: CountDownLatch) =
        PairingViewModel(
            keys, enroller,
            { d, a ->
                entered.countDown()
                release.await()
                saved = d to a
            },
            executor.asCoroutineDispatcher(),
        )

    @Test
    fun `cancel while the chain is being stored is ignored and the pairing completes`() {
        val executor = Executors.newSingleThreadExecutor()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            val vm = savingSlowly(executor, entered, release)
            vm.onScanned(qr)
            while (vm.state.value !is PairingState.Confirm) Thread.sleep(5)
            vm.confirm()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            vm.cancel() // "Geri" at the worst moment
            assertTrue(keys.exists())
            assertTrue(vm.state.value is PairingState.Enrolling)
            release.countDown()
            while (vm.state.value !is PairingState.Done) Thread.sleep(5)
            assertNotNull(saved)
            assertTrue(keys.exists())
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `leaving the screen while the chain is being stored keeps the key`() {
        val executor = Executors.newSingleThreadExecutor()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            val store = androidx.lifecycle.ViewModelStore()
            val vm = savingSlowly(executor, entered, release)
            store.put("pairing", vm)
            vm.onScanned(qr)
            while (vm.state.value !is PairingState.Confirm) Thread.sleep(5)
            vm.confirm()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            store.clear() // onCleared
            release.countDown()
            executor.shutdown()
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
            assertNotNull(saved) // the chain was stored completely
            assertTrue(keys.exists()) // and its key was not dropped
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `a screen restored on the success page shows it and back does not delete the key`() {
        keys.create()
        val done = PairingState.Done("pixel", "ab12 cd34 ef56 7890", 1_000L, "203.0.113.7:25565", "192.168.1.5:25565")
        val vm = PairingViewModel(keys, enroller, { _, _ -> }, dispatcher, restore = { done })
        assertEquals(done, vm.state.value)
        vm.cancel()
        assertEquals(done, vm.state.value)
        assertTrue(keys.exists())
    }
}
