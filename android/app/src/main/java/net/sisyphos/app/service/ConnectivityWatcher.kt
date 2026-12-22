package net.sisyphos.app.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import net.sisyphos.app.net.events.NetworkWatcher

/** [NetworkWatcher] on the default-network callback: fires when the default network becomes available. */
class ConnectivityWatcher(context: Context) : NetworkWatcher {
    private val manager = context.applicationContext.getSystemService(ConnectivityManager::class.java)
    private var callback: ConnectivityManager.NetworkCallback? = null

    @Synchronized
    override fun register(onAvailable: () -> Unit) {
        if (callback != null) return
        val next = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = onAvailable()
        }
        // A refusal (too many callbacks, missing permission) only costs the early reconnect, never the connection.
        if (runCatching { manager.registerDefaultNetworkCallback(next) }.isSuccess) callback = next
    }

    @Synchronized
    override fun unregister() {
        val current = callback ?: return
        callback = null
        runCatching { manager.unregisterNetworkCallback(current) }
    }
}
