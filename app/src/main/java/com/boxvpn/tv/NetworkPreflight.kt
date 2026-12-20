package com.boxvpn.tv

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities

/**
 * Checks that the TV's own (non-VPN) network can actually reach the proxy server before the
 * tunnel is started.
 *
 * Without this, a TV sitting on a hotspot that Android itself marks as "No internet" happily
 * shows a green "Connected" and a traffic total of a few dozen bytes, because the core is up
 * but not a single packet can leave the device. The failure is silent and looks like the app
 * is broken, so we test the path up front and explain it in plain words instead.
 */
object NetworkPreflight {

    /**
     * Returns null when the server looks reachable, otherwise a user-readable problem string
     * (which also lands in [TunnelState.error] and the in-app log).
     */
    fun check(context: Context, profile: VlessProfile): String? {
        val net = pickNetwork(context)
        if (net == null) {
            return "This TV has no working network connection. Connect it to Wi-Fi (or Ethernet) with internet access, then press Connect again."
        }
        val caps = Networks.capabilities(net)
        val validated = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        val hasInternet = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        try {
            val (addrs, ms) = Networks.probeReachable(net, profile.host, profile.port)
            // Reachable from here; the server host resolved and accepted a TCP connection.
            return null
        } catch (e: Exception) {
            val detail = e.message ?: e.javaClass.simpleName
            return if (hasInternet && !validated) {
                "The TV's Wi-Fi/hotspot has no internet: Android marks it \"No internet\" " +
                    "(${Networks.describe(net)}), so the VPN server cannot be reached. " +
                    "Fix the Wi-Fi/hotspot connection (open a browser on the TV) and press Connect again. ($detail)"
            } else {
                "Cannot reach the VPN server from the TV's network: $detail"
            }
        }
    }

    /**
     * Picks the network to test on: the one the core will bind to, else the system's active
     * non-VPN network, else any connected non-VPN network with internet capability.
     */
    private fun pickNetwork(context: Context): Network? {
        Networks.underlying?.let { return it }
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        try {
            cm.activeNetwork?.let { n ->
                val caps = cm.getNetworkCapabilities(n)
                if (caps != null && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return n
            }
        } catch (_: Exception) {
        }
        for (n in Networks.allNetworks()) {
            val caps = Networks.capabilities(n) ?: continue
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue
            return n
        }
        return null
    }
}
