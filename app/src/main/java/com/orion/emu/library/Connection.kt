package com.orion.emu.library

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** How the phone stands with the internet. [UNPROVEN] is a network Android has not found the internet behind. */
enum class Link { NONE, UNPROVEN, ONLINE }

/** Watches the phone's default network, once for the whole app. */
object Connection {
    private var watched: MutableStateFlow<Link>? = null

    @Synchronized
    fun watch(context: Context): StateFlow<Link> {
        watched?.let { return it }
        val manager = context.applicationContext.getSystemService(ConnectivityManager::class.java)
        val state = MutableStateFlow(read(manager.activeNetwork?.let(manager::getNetworkCapabilities)))
        runCatching {
            manager.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                    state.value = read(capabilities)
                }

                override fun onLost(network: Network) {
                    state.value = Link.NONE
                }
            })
        }
        watched = state
        return state
    }

    /** False only when there is no network to try at all. */
    fun possible(context: Context): Boolean = watch(context).value != Link.NONE

    private fun read(capabilities: NetworkCapabilities?): Link = when {
        capabilities == null || !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) -> Link.NONE
        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) -> Link.ONLINE
        else -> Link.UNPROVEN
    }
}
