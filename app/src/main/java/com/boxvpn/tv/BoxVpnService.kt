package com.boxvpn.tv

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.IpPrefix
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import io.nekohasekai.libbox.RoutePrefix
import io.nekohasekai.libbox.RoutePrefixIterator
import io.nekohasekai.libbox.StringIterator
import io.nekohasekai.libbox.TunOptions
import java.net.InetAddress

/**
 * The Android VPN interface. The sing-box core opens the tun through [openTun] (called by
 * [Platform]); this class owns the [ParcelFileDescriptor] and the foreground notification.
 */
class BoxVpnService : VpnService() {

    private var tunFd: ParcelFileDescriptor? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_DISCONNECT) {
            Tunnel.stop()
            return START_NOT_STICKY
        }
        // Must happen within a few seconds of startForegroundService().
        startForegroundCompat(buildNotification("Starting…"))
        if (intent?.action == VpnService.SERVICE_INTERFACE) {
            // Started by the system because of "Always-on VPN": connect the saved profile.
            Tunnel.startSaved(this)
        }
        synchronized(readyWaiters) {
            readyWaiters.forEach { it.countDown() }
            readyWaiters.clear()
        }
        return START_NOT_STICKY
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    fun updateNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        try {
            nm.notify(NOTIFICATION_ID, buildNotification(text))
        } catch (_: Exception) {
            // Notification permission missing on API 33+: the tunnel itself is unaffected.
        }
    }

    private fun buildNotification(text: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "VPN status", NotificationManager.IMPORTANCE_LOW).apply {
                    setShowBadge(false)
                },
            )
        }
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stop = PendingIntent.getService(
            this,
            1,
            Intent(this, BoxVpnService::class.java).setAction(ACTION_DISCONNECT),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentTitle("BoxVPN")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setShowWhen(false)
            .addAction(Notification.Action.Builder(null, "Disconnect", stop).build())
            .build()
    }

    /**
     * Called by the core (through [Platform.openTun]): builds the Android VPN interface from
     * the tun options sing-box computed and hands back the file descriptor.
     */
    fun openTun(options: TunOptions): Int {
        if (prepare(this) != null) {
            throw IllegalStateException("VPN permission is not granted. Open BoxVPN and press Connect again.")
        }
        val builder = Builder()
            .setSession("BoxVPN")
            .setMtu(options.mtu.let { if (it <= 0) 1400 else it })
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
        }

        val v4 = options.inet4Address.toList()
        val v6 = options.inet6Address.toList()
        for (prefix in v4) builder.addAddress(prefix.address(), prefix.prefix())
        for (prefix in v6) builder.addAddress(prefix.address(), prefix.prefix())

        if (options.autoRoute) {
            val dnsMode = options.dnsMode?.value
            if (dnsMode != "disabled") {
                val dns = options.dnsServerAddress
                while (dns.hasNext()) builder.addDnsServer(dns.next())
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val routes4 = options.inet4RouteAddress.toList()
                if (routes4.isNotEmpty()) {
                    for (p in routes4) builder.addRoute(p.toIpPrefix())
                } else if (v4.isNotEmpty()) {
                    builder.addRoute("0.0.0.0", 0)
                }
                val routes6 = options.inet6RouteAddress.toList()
                if (routes6.isNotEmpty()) {
                    for (p in routes6) builder.addRoute(p.toIpPrefix())
                } else if (v6.isNotEmpty()) {
                    builder.addRoute("::", 0)
                }
                for (p in options.inet4RouteExcludeAddress.toList()) builder.excludeRoute(p.toIpPrefix())
                for (p in options.inet6RouteExcludeAddress.toList()) builder.excludeRoute(p.toIpPrefix())
            } else {
                for (p in options.inet4RouteRange.toList()) builder.addRoute(p.address(), p.prefix())
                for (p in options.inet6RouteRange.toList()) builder.addRoute(p.address(), p.prefix())
            }

            val include = options.includePackage
            if (include.hasNext()) {
                while (include.hasNext()) addPackage(include.next()) { builder.addAllowedApplication(it) }
            } else {
                val exclude = options.excludePackage
                while (exclude.hasNext()) addPackage(exclude.next()) { builder.addDisallowedApplication(it) }
            }
        }

        val pfd = builder.establish() ?: throw IllegalStateException("Android refused to create the VPN interface")
        tunFd?.close()
        tunFd = pfd

        // Tell the system which real network carries the tunnel's traffic. This is what makes
        // Android report the VPN as validated with internet access; apps such as YouTube and
        // Play Services refuse to start requests without those capabilities.
        try {
            val nets = Networks.underlyingNetworksForVpn()
            if (nets.isNotEmpty()) setUnderlyingNetworks(nets.toTypedArray())
        } catch (_: Exception) {
        }
        return pfd.fd
    }

    private fun RoutePrefix.toIpPrefix(): IpPrefix = IpPrefix(InetAddress.getByName(address()), prefix())

    /** An app that is not installed (or not visible) is simply skipped. */
    private inline fun addPackage(name: String, add: (String) -> Unit) {
        try {
            add(name)
        } catch (_: PackageManager.NameNotFoundException) {
        } catch (_: IllegalArgumentException) {
        }
    }

    fun closeTun() {
        try {
            tunFd?.close()
        } catch (_: Exception) {
        }
        tunFd = null
    }

    /** The tunnel is fully stopped: drop the notification and the service. */
    fun shutdown() {
        closeTun()
        if (Build.VERSION.SDK_INT >= 24) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
        if (instance === this) instance = null
    }

    /** Called when the real network changes while the tunnel is up. */
    fun refreshUnderlyingNetworks() {
        if (tunFd == null) return
        try {
            val nets = Networks.underlyingNetworksForVpn()
            if (nets.isNotEmpty()) setUnderlyingNetworks(nets.toTypedArray())
        } catch (_: Exception) {
        }
    }

    override fun onRevoke() {
        // Another VPN app took over, or the user turned BoxVPN off in Android settings.
        Tunnel.onRevoked()
        super.onRevoke()
    }

    override fun onDestroy() {
        closeTun()
        if (instance === this) instance = null
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "boxvpn_status"
        private const val NOTIFICATION_ID = 1
        const val ACTION_DISCONNECT = "com.boxvpn.tv.action.DISCONNECT"

        @Volatile
        var instance: BoxVpnService? = null
            private set

        private val readyWaiters = mutableListOf<java.util.concurrent.CountDownLatch>()

        /** Starts the foreground service and waits until it is up. Must be called off the main thread. */
        fun ensureRunning(context: Context): BoxVpnService {
            instance?.let { return it }
            val latch = java.util.concurrent.CountDownLatch(1)
            synchronized(readyWaiters) { readyWaiters += latch }
            context.startForegroundService(Intent(context, BoxVpnService::class.java))
            latch.await(10, java.util.concurrent.TimeUnit.SECONDS)
            return instance ?: throw IllegalStateException("VPN service did not start")
        }
    }
}

private fun RoutePrefixIterator.toList(): List<RoutePrefix> {
    val list = mutableListOf<RoutePrefix>()
    while (hasNext()) list += next()
    return list
}

private fun StringIterator.toList(): List<String> {
    val list = mutableListOf<String>()
    while (hasNext()) list += next()
    return list
}
