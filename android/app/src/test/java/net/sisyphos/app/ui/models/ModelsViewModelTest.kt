package net.sisyphos.app.ui.models

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import net.sisyphos.app.data.ModelInfo
import net.sisyphos.app.net.api.ApiException
import net.sisyphos.app.net.api.ModelState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class ModelsViewModelTest {
    private val models = MutableStateFlow(
        listOf(
            ModelInfo("b-ready", state = ModelState.READY),
            ModelInfo("a-loading", state = ModelState.LOADING, loadingStage = "Ağırlıklar", loadingElapsedS = 6.0),
            ModelInfo("c-off", state = ModelState.UNLOADED),
            ModelInfo("d-failed", state = ModelState.FAILED, message = "oom"),
            ModelInfo("e-unknown"),
        ),
    )
    private val defaults = MutableStateFlow<Pair<String?, String?>>("b-ready" to null)
    private val calls = mutableListOf<Pair<String, String>>()
    private var failure: Exception? = null
    private var inflight: Int? = 0
    private var refreshes = 0
    private var asked = 0
    private var inflightGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null

    @Before
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun vm() = ModelsViewModel(
        models, defaults,
        refresh = { refreshes++; failure?.let { throw it } },
        action = { n, a -> calls += n to a; failure?.let { throw it } },
        inflight = { asked++; inflightGate?.await(); inflight },
    )

    @Test
    fun groupsModelsByState() {
        val ui = vm().state.value
        assertEquals(listOf("a-loading"), ui.loading.map { it.name })
        assertEquals(listOf("b-ready"), ui.ready.map { it.name })
        assertEquals(listOf("c-off", "d-failed", "e-unknown"), ui.available.map { it.name })
        assertEquals("b-ready", ui.defaultText)
    }

    @Test
    fun stateEventsMoveModelsBetweenGroups() {
        val vm = vm()
        models.value = models.value.map { if (it.name == "c-off") it.copy(state = ModelState.READY) else it }
        assertEquals(listOf("b-ready", "c-off"), vm.state.value.ready.map { it.name })
    }

    @Test
    fun loadCallsActionAndClearsActing() {
        val vm = vm()
        vm.load("c-off")
        assertEquals(listOf("c-off" to "load"), calls)
        assertTrue(vm.state.value.acting.isEmpty())
        assertNull(vm.state.value.notice)
    }

    @Test
    fun unloadNeedsConfirmationAndCarriesInflight() {
        inflight = 2
        val vm = vm()
        vm.requestUnload("b-ready")
        assertTrue(calls.isEmpty())
        assertEquals(PendingUnload("b-ready", 2), vm.state.value.pendingUnload)
        vm.confirmUnload()
        assertEquals(listOf("b-ready" to "unload"), calls)
        assertNull(vm.state.value.pendingUnload)
    }

    @Test
    fun aDoubleTapOnUnloadAsksTheGatewayOnceAndLeavesNoDialogBehindAfterTheAnswer() {
        inflightGate = kotlinx.coroutines.CompletableDeferred()
        val vm = vm()
        vm.requestUnload("b-ready")
        vm.requestUnload("b-ready") // the second tap, while the gateway has not answered yet
        inflightGate!!.complete(Unit)
        assertEquals(1, asked) // one question to the gateway, one dialog
        vm.confirmUnload()
        assertEquals(listOf("b-ready" to "unload"), calls)
        assertNull(vm.state.value.pendingUnload) // not asked a second time
    }

    @Test
    fun theUnreachableNoticeGoesWhenTheConnectionIsBack() {
        failure = IOException("offline")
        val vm = vm()
        vm.refresh()
        assertEquals(ModelsNotice.NETWORK, vm.state.value.notice)
        failure = null
        vm.onConnected()
        assertNull(vm.state.value.notice)
        assertEquals(2, refreshes)
    }

    @Test
    fun dismissingUnloadDoesNothing() {
        val vm = vm()
        vm.requestUnload("b-ready")
        vm.dismissUnload()
        assertNull(vm.state.value.pendingUnload)
        assertTrue(calls.isEmpty())
    }

    @Test
    fun unknownInflightStillAsksForConfirmation() {
        inflight = null
        val vm = vm()
        vm.requestUnload("b-ready")
        assertEquals(0, vm.state.value.pendingUnload?.inflight)
    }

    @Test
    fun modelBusyIsMappedToBusyNotice() {
        failure = ApiException(409, "model_busy", "busy")
        val vm = vm()
        vm.requestUnload("b-ready")
        vm.confirmUnload()
        assertEquals(ModelsNotice.BUSY, vm.state.value.notice)
        vm.dismissNotice()
        assertNull(vm.state.value.notice)
    }

    @Test
    fun networkAndOtherFailuresGetTheirNotices() {
        failure = IOException("down")
        val vm = vm()
        vm.load("c-off")
        assertEquals(ModelsNotice.NETWORK, vm.state.value.notice)
        failure = ApiException(500, "boom", "x")
        vm.load("c-off")
        assertEquals(ModelsNotice.GENERIC, vm.state.value.notice)
    }

    @Test
    fun refreshFailureSetsNoticeAndClearsRefreshing() {
        failure = IOException("down")
        val vm = vm()
        vm.refresh()
        assertEquals(1, refreshes)
        assertEquals(ModelsNotice.NETWORK, vm.state.value.notice)
        assertFalse(vm.state.value.refreshing)
    }
}
