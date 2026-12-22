package net.sisyphos.app.pairing

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.sisyphos.app.net.tls.KeyProvider
import java.security.cert.X509Certificate
import kotlin.coroutines.coroutineContext

sealed interface PairingState {
    /** Camera is looking for a QR; [notice] explains the last rejected code. */
    data class Scanning(val notice: String? = null) : PairingState

    /** The key exists and its summary is on screen; nothing has been sent yet. */
    data class Confirm(val payload: QrPayload, val keySummary: String) : PairingState

    /** The request is out; the owner approves in the terminal. */
    data class Enrolling(val payload: QrPayload, val keySummary: String) : PairingState

    data class Done(
        val deviceName: String,
        val keySummary: String,
        val validUntilMillis: Long,
        val publicEndpoint: String,
        val lanEndpoint: String,
    ) : PairingState

    data class Failed(val message: String) : PairingState
}

/**
 * Pairing flow (spec §4.2). The device key is created when a valid QR is read, so its summary can be compared
 * with the terminal before anything is sent. Blocking work (key store, enrollment) runs on [io]. Leaving the
 * screen cancels an enrollment in flight and drops a key that did not lead to a pairing.
 */
class PairingViewModel(
    private val keys: KeyProvider,
    private val enroller: Enroller,
    private val saveChain: (device: X509Certificate, ca: X509Certificate) -> Unit,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    /** Persists the endpoints of the QR once the chain is stored (the connection layer reads them). */
    private val saveEndpoints: (QrPayload) -> Unit = {},
    /**
     * The finished pairing when this phone is paired already: a screen restored after a process death on the
     * success page would otherwise scan again, and "Geri" there would delete the valid key.
     */
    restore: () -> PairingState.Done? = { null },
) : ViewModel() {
    private val _state = MutableStateFlow<PairingState>(restore() ?: PairingState.Scanning())
    val state: StateFlow<PairingState> = _state.asStateFlow()

    private var job: Job? = null

    /** True from the moment the chain is being stored: from then on the pairing is finished, never undone. */
    @Volatile
    private var saving = false

    /** A scanned QR text. Ignored unless the screen is waiting for one. */
    fun onScanned(text: String) {
        // A running job means a key is being created for an earlier frame of the same code.
        if (_state.value !is PairingState.Scanning || job?.isActive == true) return
        val payload = try {
            QrPayload.parse(text)
        } catch (e: QrPayloadException) {
            _state.value = PairingState.Scanning(e.message)
            return
        }
        job = viewModelScope.launch {
            try {
                val summary = withContext(io) {
                    keys.delete() // never reuse the key of an earlier, unfinished attempt
                    keys.create()
                    keySummary(keys.publicKey())
                }
                _state.value = PairingState.Confirm(payload, summary)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fail("Cihaz anahtarı oluşturulamadı.")
            }
        }
    }

    /** "Eşleştir": sends the CSR and waits for the owner's approval. */
    fun confirm() {
        val current = _state.value as? PairingState.Confirm ?: return
        _state.value = PairingState.Enrolling(current.payload, current.keySummary)
        job = viewModelScope.launch {
            try {
                val chain = withContext(io) { enroller.enroll(current.payload, keys) }
                saving = true
                // Not cancellable: leaving the screen now must not stop between the chain and the endpoints.
                withContext(io + NonCancellable) {
                    saveChain(chain[0], chain[1])
                    saveEndpoints(current.payload)
                }
                _state.value = PairingState.Done(
                    deviceName = current.payload.name,
                    keySummary = current.keySummary,
                    validUntilMillis = chain[0].notAfter.time,
                    publicEndpoint = current.payload.publicEndpoint,
                    lanEndpoint = current.payload.lanEndpoint,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: EnrollException) {
                coroutineContext.ensureActive() // a cancelled request surfaces as a network error: not a failure
                fail(e.message ?: GENERIC_ERROR)
            } catch (e: Exception) {
                coroutineContext.ensureActive()
                saving = false // storing failed: nothing is paired, the key goes with the failure
                fail(GENERIC_ERROR)
            }
        }
    }

    /** Back / "İptal" before pairing finished: stops the request, drops the key, scans again. */
    fun cancel() {
        if (_state.value is PairingState.Done || saving) return
        stopWork()
        dropKey()
        _state.value = PairingState.Scanning()
    }

    /** "Tekrar tara" after a failure. */
    fun retry() = cancel()

    private fun fail(message: String) {
        dropKey()
        _state.value = PairingState.Failed(message)
    }

    private fun stopWork() {
        job?.cancel() // first, so the aborted call below is seen as a cancellation, not as a failure
        job = null
        enroller.cancel()
    }

    private fun dropKey() {
        try {
            keys.delete()
        } catch (_: Exception) {
            // The key is recreated before the next attempt anyway.
        }
    }

    override fun onCleared() {
        if (_state.value !is PairingState.Done && !saving) {
            stopWork()
            dropKey()
        }
    }

    class Factory(
        private val keys: KeyProvider,
        private val enroller: Enroller,
        private val saveChain: (X509Certificate, X509Certificate) -> Unit,
        private val saveEndpoints: (QrPayload) -> Unit = {},
        private val restore: () -> PairingState.Done? = { null },
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            PairingViewModel(keys, enroller, saveChain, saveEndpoints = saveEndpoints, restore = restore) as T
    }

    private companion object {
        const val GENERIC_ERROR = "Eşleştirme tamamlanamadı."
    }
}
