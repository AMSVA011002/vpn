package com.boxvpn.tv

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import io.nekohasekai.libbox.InterfaceUpdateListener
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Tracks the real (non-VPN) network: Wi-Fi, Ethernet, mobile data. The core binds its own
 * sockets to this network and asks it for the interfaces it should route over.
 */
object Networks {

    private var cm: ConnectivityManager? = null
    private val thread = HandlerThread("boxvpn-network").apply { start() }
    private val handler = Handler(thread.looper)
    private val listeners = CopyOnWriteArraySet<InterfaceUpdateListener>()

    @Volatile
    var underlying: Network? = null
        private set

    @Volatile
    private var started = false

    fun init(context: Context) {
        if (started) return
        synchronized(this) {
            if (started) return
            started = true
        }
        val manager = context.applicationContext.getSystemService(ConnectivityManager::class.java)
        cm = manager
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        try {
            when {
                Build.VERSION.SDK_INT >= 31 -> manager.registerBestMatchingNetworkCallback(request, callback, handler)
                Build.VERSION.SDK_INT >= 28 -> manager.requestNetwork(request, callback, handler)
                else -> manager.registerDefaultNetworkCallback(callback, handler)
            }
        } catch (_: Exception) {
            // No permission or no network stack yet; listeners will simply get "no network".
        }
    }

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            underlying = network
            notifyListeners()
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            if (network == underlying || underlying == null) {
                underlying = network
                notifyListeners()
            }
        }

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            if (network == underlying) notifyListeners()
        }

        override fun onLost(network: Network) {
            if (network == underlying) {
                underlying = null
                notifyListeners()
            }
        }
    }

    fun linkProperties(network: Network? = underlying): LinkProperties? =
        network?.let { cm?.getLinkProperties(it) }

    fun capabilities(network: Network? = underlying): NetworkCapabilities? =
        network?.let { cm?.getNetworkCapabilities(it) }

    @Suppress("DEPRECATION")
    fun allNetworks(): List<Network> = cm?.allNetworks?.toList().orEmpty()

    fun addListener(listener: InterfaceUpdateListener) {
        listeners += listener
        push(listener)
    }

    fun removeListener(listener: InterfaceUpdateListener) {
        listeners -= listener
    }

    /** Short human-readable description of a network, for the in-app log. */
    fun describe(network: Network?): String {
        if (network == null) return "none"
        val lp = linkProperties(network)
        val caps = capabilities(network)
        val transport = when {
            caps == null -> "unknown"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile data"
            else -> "other"
        }
        val name = lp?.interfaceName ?: "?"
        val v4 = lp?.linkAddresses?.mapNotNull { it.address.hostAddress?.substringBefore('%') }?.filter { !it.contains(':') }?.firstOrNull()
        val validated = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        return "$transport $name${if (v4 != null) " ($v4)" else ""}${if (validated) "" else ", not validated"}"
    }

    /**
     * Resolves [host] and opens a TCP connection to [host]:[port] on the real (non-VPN) network.
     * Returns the resolved addresses and the connect time, or throws with a user-readable message
     * explaining whether DNS or the TCP path failed.
     */
    fun probeReachable(network: Network, host: String, port: Int, timeoutMs: Int = 6000): Pair<List<InetAddress>, Long> {
        val t0 = System.nanoTime()
        val addresses: List<InetAddress> = try {
            network.getAllByName(host).toList()
        } catch (e: Exception) {
            throw IllegalStateException(
                "Cannot resolve $host on the TV's network (${describe(network)}). The Wi-Fi/hotspot has no working internet — check Settings > Network.",
            )
        }
        if (addresses.isEmpty()) {
            throw IllegalStateException("$host resolved to no addresses on the TV's network.")
        }
        var lastError: Exception? = null
        for (addr in addresses) {
            val socket = Socket()
            try {
                network.bindSocket(socket)
                socket.connect(InetSocketAddress(addr, port), timeoutMs)
                return addresses to ((System.nanoTime() - t0) / 1_000_000)
            } catch (e: Exception) {
                lastError = e
            } finally {
                try {
                    socket.close()
                } catch (_: Exception) {
                }
            }
        }
        val reason = lastError?.message ?: lastError?.javaClass?.simpleName ?: "connection failed"
        throw IllegalStateException(
            "Cannot reach $host:$port from the TV's network (${describe(network)}): $reason. The Wi-Fi/hotspot has no working internet path.",
        )
    }

    private fun notifyListeners() {
        for (l in listeners) push(l)
    }

    private fun push(listener: InterfaceUpdateListener) {
        try {
            val network = underlying
            val name = linkProperties(network)?.interfaceName
            if (network == null || name.isNullOrEmpty()) {
                listener.updateDefaultInterface("", -1, false, false)
                return
            }
            // The interface may need a moment to appear after the network is announced.
            var index = -1
            for (attempt in 0 until 10) {
                index = runCatching { java.net.NetworkInterface.getByName(name)?.index ?: -1 }.getOrDefault(-1)
                if (index >= 0) break
                Thread.sleep(100)
            }
            val caps = capabilities(network)
            val expensive = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == false
            listener.updateDefaultInterface(name, index, expensive, false)
        } catch (_: Throwable) {
            // Listener went away while we were updating it.
        }
    }
}
