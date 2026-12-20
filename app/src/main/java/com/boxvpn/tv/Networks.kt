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

    /**
     * Networks the VPN should declare as its underlying networks: the tracked non-VPN network
     * first (the one the core's sockets are bound to), then any other connected non-VPN network
     * (e.g. Wi-Fi + Ethernet on a TV box). Without this, Android treats the VPN as having no
     * internet capability and apps like YouTube refuse to load.
     */
    fun underlyingNetworksForVpn(): List<Network> {
        val result = ArrayList<Network>()
        underlying?.let { result += it }
        val active = activeNetwork
        if (active != null && active !in result) result += active
        for (n in allNetworks()) {
            if (n in result) continue
            val caps = capabilities(n) ?: continue
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue
            result += n
        }
        return result
    }

    /** The system's current default network, unless it is the VPN itself. */
    private val activeNetwork: Network?
        get() = try {
            cm?.activeNetwork?.takeIf { capabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) != true }
        } catch (_: Throwable) {
            null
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

    private fun notifyListeners() {
        for (l in listeners) push(l)
        try {
            BoxVpnService.instance?.refreshUnderlyingNetworks()
        } catch (_: Throwable) {
        }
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
