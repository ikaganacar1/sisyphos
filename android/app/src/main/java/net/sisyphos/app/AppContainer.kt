package net.sisyphos.app

import android.content.Context
import net.sisyphos.app.net.tls.AndroidKeyStoreProvider
import net.sisyphos.app.net.tls.ChainStore
import net.sisyphos.app.net.tls.KeyProvider
import java.io.File

/**
 * Manual DI container. Holds what pairing needs for now (device key, certificate chain); later tasks add the
 * API client, database, settings and events client.
 */
class AppContainer(context: Context) {
    val keyProvider: KeyProvider = AndroidKeyStoreProvider()
    val chainStore = ChainStore(File(context.filesDir, "pki"))

    /** True when both the device key and the issued chain are in place. */
    val isPaired: Boolean
        get() = chainStore.isPaired() && keyProvider.exists()

    /** Forgets the pairing: deletes the chain first (so `isPaired` flips at once), then the key. */
    fun unpair() {
        chainStore.clear()
        keyProvider.delete()
    }
}
