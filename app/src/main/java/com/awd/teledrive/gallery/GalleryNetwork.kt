package com.awd.teledrive.gallery

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/** The network transfers would use right now (the phone's default network). */
@Singleton
class GalleryNetwork @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    private val cm by lazy { context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager }

    fun current(): GalleryPolicy.NetworkState = try {
        val net = cm.activeNetwork
        val caps = net?.let { cm.getNetworkCapabilities(it) }
        if (caps == null || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
            GalleryPolicy.NetworkState(connected = false, wifi = false, ethernet = false, cellular = false)
        } else {
            GalleryPolicy.NetworkState(
                connected = true,
                wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
                ethernet = caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET),
                // With a VPN, Android adds the transport of the network underneath. A network that
                // reports neither Wi-Fi nor Ethernet never counts as Wi-Fi.
                cellular = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
            )
        }
    } catch (_: Exception) {
        GalleryPolicy.NetworkState(connected = false, wifi = false, ethernet = false, cellular = false)
    }

    fun decide(wifiOnly: Boolean): GalleryPolicy.NetworkDecision = GalleryPolicy.decide(wifiOnly, current())
}
