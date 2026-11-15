package com.eternallite.app.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

/**
 * "Online" as defined in docs/03-protocol.md: the system reports a validated internet connection,
 * debug force-offline is off, and the last backend call did not fail with a network error.
 */
class ConnectivityMonitor(
    context: Context,
    forceOffline: Flow<Boolean>,
    scope: CoroutineScope,
) : OnlineState {
    private val systemValidated = MutableStateFlow(false)
    private val backendFailed = MutableStateFlow(false)
    private val forced = forceOffline.stateIn(scope, SharingStarted.Eagerly, false)

    override val isOnline: StateFlow<Boolean> =
        combine(systemValidated, backendFailed, forced) { validated, failed, force -> validated && !failed && !force }
            .stateIn(scope, SharingStarted.Eagerly, false)

    /** The system reports validated internet and force-offline is off. The stock poll runs whenever this is true. */
    override val canTryBackend: Boolean get() = systemValidated.value && !forced.value

    /** The system reports validated internet, ignoring force-offline. Used only for diagnostics uploads. */
    val systemHasInternet: Boolean get() = systemValidated.value

    /** For the status strip: the system has internet but our backend is not answering. */
    val backendUnreachable: StateFlow<Boolean> =
        combine(systemValidated, backendFailed, forced) { validated, failed, force -> validated && failed && !force }
            .stateIn(scope, SharingStarted.Eagerly, false)

    /** A backend call failed with a network error: not online until the next success or connectivity change. */
    override fun reportBackendFailure() {
        backendFailed.value = true
    }

    override fun reportBackendOk() {
        backendFailed.value = false
    }

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            if (validated != systemValidated.value) backendFailed.value = false // connectivity changed: try again
            systemValidated.value = validated
        }

        override fun onLost(network: Network) {
            systemValidated.value = false
            backendFailed.value = false
        }
    }

    init {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        cm.registerDefaultNetworkCallback(callback)
    }
}
