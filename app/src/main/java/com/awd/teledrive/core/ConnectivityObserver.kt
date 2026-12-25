package com.awd.teledrive.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ConnectivityObserver @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    private val connectivityManager =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    fun isCurrentlyOnline(): Boolean {
        val activeNetwork = connectivityManager.activeNetwork ?: return false
        val caps = connectivityManager.getNetworkCapabilities(activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun reportNetworkDiagnostics(online: Boolean) {
        runCatching {
            if (!online) {
                CrashLog.recordNetworkState(
                    com.awd.teledrive.core.diagnostics.NetworkTransportEnum.OFFLINE,
                    false
                )
                return
            }
            val active = connectivityManager.activeNetwork
            val caps = connectivityManager.getNetworkCapabilities(active)
            val transport = when {
                caps == null -> com.awd.teledrive.core.diagnostics.NetworkTransportEnum.UNKNOWN
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> com.awd.teledrive.core.diagnostics.NetworkTransportEnum.WIFI
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> com.awd.teledrive.core.diagnostics.NetworkTransportEnum.MOBILE
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> com.awd.teledrive.core.diagnostics.NetworkTransportEnum.ETHERNET
                else -> com.awd.teledrive.core.diagnostics.NetworkTransportEnum.OTHER
            }
            val metered = caps?.let { !it.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) }
                ?: connectivityManager.isActiveNetworkMetered
            CrashLog.recordNetworkState(transport, metered)
        }
    }

    val status: Flow<Status> = callbackFlow {
        val lock = Any()
        val availableNetworks = LinkedHashSet<Network>()

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                super.onAvailable(network)
                synchronized(lock) { availableNetworks.add(network) }
                reportNetworkDiagnostics(true)
                launch { send(Status.Available) }
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                super.onCapabilitiesChanged(network, networkCapabilities)
                reportNetworkDiagnostics(true)
            }

            override fun onLosing(network: Network, maxMsToLive: Int) {
                super.onLosing(network, maxMsToLive)
                val stillHasOther = synchronized(lock) {
                    availableNetworks.any { it != network }
                }
                if (!stillHasOther) {
                    launch { send(Status.Losing) }
                }
            }

            override fun onLost(network: Network) {
                super.onLost(network)
                val anyLeft = synchronized(lock) {
                    availableNetworks.remove(network)
                    availableNetworks.isNotEmpty()
                }
                val online = anyLeft || isCurrentlyOnline()
                reportNetworkDiagnostics(online)
                launch { send(if (online) Status.Available else Status.Lost) }
            }

            override fun onUnavailable() {
                super.onUnavailable()
                val anyLeft = synchronized(lock) { availableNetworks.isNotEmpty() }
                if (!anyLeft && !isCurrentlyOnline()) {
                    reportNetworkDiagnostics(false)
                    launch { send(Status.Unavailable) }
                }
            }
        }

        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        connectivityManager.registerNetworkCallback(request, callback)

        // Initial state
        val activeNetwork = connectivityManager.activeNetwork
        val caps = connectivityManager.getNetworkCapabilities(activeNetwork)
        if (activeNetwork != null && caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true) {
            synchronized(lock) { availableNetworks.add(activeNetwork) }
            reportNetworkDiagnostics(true)
            send(Status.Available)
        } else {
            reportNetworkDiagnostics(false)
            send(Status.Unavailable)
        }

        awaitClose {
            connectivityManager.unregisterNetworkCallback(callback)
        }
    }.distinctUntilChanged()

    enum class Status {
        Available, Unavailable, Losing, Lost
    }
}
