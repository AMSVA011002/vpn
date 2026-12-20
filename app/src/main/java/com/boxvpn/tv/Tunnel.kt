package com.boxvpn.tv

import android.content.Context
import android.os.SystemClock
import io.nekohasekai.libbox.CommandClient
import io.nekohasekai.libbox.CommandClientHandler
import io.nekohasekai.libbox.CommandClientOptions
import io.nekohasekai.libbox.CommandServer
import io.nekohasekai.libbox.CommandServerHandler
import io.nekohasekai.libbox.ConnectionEvents
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.LogIterator
import io.nekohasekai.libbox.OutboundGroupItemIterator
import io.nekohasekai.libbox.OutboundGroupIterator
import io.nekohasekai.libbox.OverrideOptions
import io.nekohasekai.libbox.StatusMessage
import io.nekohasekai.libbox.StringIterator
import io.nekohasekai.libbox.SystemProxyStatus
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

enum class TunnelStatus { STOPPED, STARTING, RUNNING, STOPPING }

data class TunnelState(
    val status: TunnelStatus = TunnelStatus.STOPPED,
    val profileName: String = "",
    val uplink: Long = 0L,
    val downlink: Long = 0L,
    val uplinkTotal: Long = 0L,
    val downlinkTotal: Long = 0L,
    val error: String = "",
    val logs: List<String> = emptyList(),
    val insecure: Boolean = false,
)

/**
 * Owns the sing-box core lifecycle: a [CommandServer] + [Platform] pair per session.
 * All mutating operations run on one background worker thread, so callers never block
 * the UI thread. UI code subscribes with [addListener] and gets every [TunnelState] change.
 */
object Tunnel {
    private const val MAX_LOGS = 120

    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "boxvpn-tunnel").apply { isDaemon = true }
    }
    private val listeners = CopyOnWriteArrayList<(TunnelState) -> Unit>()

    @Volatile
    private var state = TunnelState()

    private val busy = AtomicBoolean(false)
    private var appContext: Context? = null
    private var server: CommandServer? = null
    private var client: CommandClient? = null
    private val logs = CopyOnWriteArrayList<String>()

    // Profile of the session that is running (or was last started) and whether the last
    // start used an insecure TLS override.
    @Volatile
    private var currentProfile: VlessProfile? = null

    @Volatile
    private var sessionInsecure = false

    // One automatic retry with `tls.insecure = true` when the server's certificate does not
    // cover the SNI from the link. Reset for every user-initiated start.
    private val autoRetryUsed = AtomicBoolean(false)
    private val autoRetryPending = AtomicBoolean(false)

    fun init(context: Context) {
        appContext = context.applicationContext
        Core.setup(context)
        Networks.init(context)
    }

    fun state(): TunnelState = state

    fun addListener(listener: (TunnelState) -> Unit) {
        listeners += listener
        listener(state)
    }

    fun removeListener(listener: (TunnelState) -> Unit) {
        listeners -= listener
    }

    private fun update(transform: (TunnelState) -> TunnelState) {
        val next = transform(state)
        state = next
        for (l in listeners) {
            try {
                l(next)
            } catch (_: Throwable) {
            }
        }
    }

    /** Starts the tunnel for [profile]. Errors are delivered through [TunnelState.error]. */
    fun start(profile: VlessProfile) {
        if (!busy.compareAndSet(false, true)) return
        worker.execute {
            try {
                autoRetryPending.set(false)
                val knownInsecure = appContext?.let { ProfileStore.isInsecureUri(it, profile.uri) } == true
                autoRetryUsed.set(knownInsecure)
                sessionInsecure = knownInsecure
                startBlocking(profile)
            } catch (e: Throwable) {
                fail(e.message ?: e.javaClass.simpleName)
            } finally {
                busy.set(false)
            }
        }
    }

    fun stop() {
        if (!busy.compareAndSet(false, true)) return
        worker.execute {
            try {
                stopBlocking()
            } finally {
                busy.set(false)
            }
        }
    }

    /** The system revoked our VPN (another VPN app, or user action in Settings). */
    fun onRevoked() {
        if (!busy.compareAndSet(false, true)) return
        worker.execute {
            try {
                stopBlocking()
                update { it.copy(error = "VPN was disconnected by the system") }
            } finally {
                autoRetryPending.set(false)
                busy.set(false)
            }
        }
    }

    /** Used by always-on VPN: connects using the saved VLESS link, if there is one. */
    fun startSaved(context: Context) {
        val uri = ProfileStore.loadUri(context)
        if (uri.isBlank()) return
        val profile = runCatching { VlessUri.parse(uri) }.getOrNull() ?: return
        start(profile)
    }

    fun clearLogs() {
        logs.clear()
        update { it.copy(logs = emptyList()) }
    }

    // ------------------------------------------------------------- internals

    private fun startBlocking(profile: VlessProfile) {
        val context = appContext ?: throw IllegalStateException("Application not initialized")
        currentProfile = profile
        autoRetryPending.set(false)
        if (state.status == TunnelStatus.RUNNING || state.status == TunnelStatus.STARTING) {
            stopBlocking()
        }
        logs.clear()
        update {
            it.copy(
                status = TunnelStatus.STARTING,
                profileName = profile.name,
                error = "",
                uplink = 0,
                downlink = 0,
                uplinkTotal = 0,
                downlinkTotal = 0,
                logs = emptyList(),
                insecure = sessionInsecure,
            )
        }

        Core.setup(context)
        Networks.init(context)

        // Preflight: the TV's own network must be able to resolve and reach the proxy server.
        // If it cannot, the tunnel would come up and show "Connected" while no traffic can ever
        // flow (the classic "Wi-Fi says No internet" hotspot case) — say so plainly instead.
        NetworkPreflight.check(context, profile)?.let { problem ->
            fail(problem)
            return
        }

        BoxVpnService.ensureRunning(context)

        val config = SingBoxConfig.build(profile, context.packageName, sessionInsecure)
        appendLog("Config built: ${profile.name} (${profile.summary})${if (sessionInsecure) " [untrusted certificate allowed]" else ""}")
        Core.checkConfig(config)?.let { err ->
            fail("Config rejected by core: $err")
            return
        }

        val handler = object : CommandServerHandler {
            override fun serviceStop() {
                BoxVpnService.instance?.closeTun()
            }

            override fun serviceReload() {}

            override fun getSystemProxyStatus(): SystemProxyStatus = SystemProxyStatus()

            override fun setSystemProxyEnabled(enabled: Boolean) {}

            override fun triggerNativeCrash() {}

            override fun writeDebugMessage(message: String?) {
                if (!message.isNullOrBlank()) appendLog("[core] $message")
            }

            override fun connectSSHAgent(): Int = -1
        }

        val srv = Libbox.newCommandServer(handler, Platform(context))
        srv.start()
        server = srv
        try {
            srv.startOrReloadService(config, OverrideOptions())
        } catch (e: Exception) {
            fail("Core failed to start: ${e.message ?: e.javaClass.simpleName}")
            return
        }

        update { it.copy(status = TunnelStatus.RUNNING, error = "") }
        BoxVpnService.instance?.updateNotification("Connected · ${profile.name}")
        attachStatusClient()
        appendLog("Tunnel is up. Traffic is routed through ${profile.displayHost}.")
        startTrafficWatchdog(profile)
    }

    /** Cancels the idle-traffic watchdog when the tunnel stops or restarts. */
    private var watchdog: java.util.concurrent.ScheduledFuture<*>? = null

    private fun stopTrafficWatchdog() {
        try {
            watchdog?.cancel(false)
        } catch (_: Exception) {
        }
        watchdog = null
    }

    /**
     * After 12 s with (almost) no traffic, appends a diagnostic line: which real network the
     * tunnel is riding on, whether Android marks it validated, and whether the server is
     * reachable from it. Purely informational; never stops the tunnel.
     */
    private fun startTrafficWatchdog(profile: VlessProfile) {
        stopTrafficWatchdog()
        try {
            watchdog = watchdogExecutor.schedule(
                {
                    if (state.status != TunnelStatus.RUNNING) return@schedule
                    if (state.uplinkTotal + state.downlinkTotal >= 2048) return@schedule
                    val ctx = appContext ?: return@schedule
                    val net = Networks.underlying
                    appendLog("No traffic after 12 s. Real network: ${Networks.describe(net)}.")
                    if (net != null) {
                        val caps = Networks.capabilities(net)
                        if (caps?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED) == false) {
                            appendLog("Android has NOT validated this network (\"No internet\" on the hotspot). Apps will not send traffic until the TV's Wi-Fi has working internet.")
                        }
                        try {
                            val (addrs, ms) = Networks.probeReachable(net, profile.host, profile.port)
                            appendLog("Server reachable from the TV's network: ${addrs.joinToString { it.hostAddress ?: "?" }} in ${ms} ms.")
                        } catch (e: Exception) {
                            appendLog("Server NOT reachable from the TV's network: ${e.message}")
                        }
                    }
                },
                12,
                java.util.concurrent.TimeUnit.SECONDS,
            )
        } catch (_: Exception) {
        }
    }

    private val watchdogExecutor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "boxvpn-watchdog").apply { isDaemon = true }
    }

    private fun stopBlocking() {
        if (state.status == TunnelStatus.STOPPED && server == null) return
        stopTrafficWatchdog()
        update { it.copy(status = TunnelStatus.STOPPING) }
        detachStatusClient()
        try {
            server?.closeService()
        } catch (_: Exception) {
        }
        try {
            server?.close()
        } catch (_: Exception) {
        }
        server = null
        BoxVpnService.instance?.let {
            it.closeTun()
            it.shutdown()
        }
        update { it.copy(status = TunnelStatus.STOPPED, uplink = 0, downlink = 0) }
    }

    private fun fail(message: String) {
        stopTrafficWatchdog()
        appendLog("ERROR: $message")
        detachStatusClient()
        try {
            server?.closeService()
        } catch (_: Exception) {
        }
        try {
            server?.close()
        } catch (_: Exception) {
        }
        server = null
        try {
            BoxVpnService.instance?.let {
                it.closeTun()
                it.shutdown()
            }
        } catch (_: Exception) {
        }
        update { it.copy(status = TunnelStatus.STOPPED, error = message, uplink = 0, downlink = 0) }
    }

    private fun detachStatusClient() {
        try {
            client?.disconnect()
        } catch (_: Exception) {
        }
        client = null
    }

    private fun attachStatusClient() {
        detachStatusClient()
        val options = CommandClientOptions().apply {
            addCommand(Libbox.CommandStatus)
            addCommand(Libbox.CommandLog)
            statusInterval = 1_000_000_000L // nanoseconds: one update per second
        }
        val handler = object : CommandClientHandler {
            override fun connected() {}

            override fun disconnected(message: String?) {}

            override fun clearLogs() {}

            override fun setDefaultLogLevel(level: Int) {}

            override fun writeLogs(messageList: LogIterator?) {
                if (messageList == null) return
                try {
                    while (messageList.hasNext()) {
                        val entry = messageList.next() ?: continue
                        val line = entry.message.orEmpty().trim()
                        if (line.isEmpty()) continue
                        if (entry.level <= 3) {
                            appendLog(line)
                            if (isCertMismatch(line)) scheduleInsecureRetry()
                        }
                    }
                } catch (_: Exception) {
                }
            }

            override fun writeStatus(message: StatusMessage?) {
                val m = message ?: return
                update {
                    it.copy(
                        uplink = m.uplink,
                        downlink = m.downlink,
                        uplinkTotal = m.uplinkTotal,
                        downlinkTotal = m.downlinkTotal,
                    )
                }
            }

            override fun writeGroups(groups: OutboundGroupIterator?) {}

            override fun writeOutbounds(items: OutboundGroupItemIterator?) {}

            override fun initializeClashMode(modeList: StringIterator?, currentMode: String?) {}

            override fun updateClashMode(newMode: String?) {}

            override fun writeConnectionEvents(events: ConnectionEvents?) {}
        }
        try {
            val c = Libbox.newCommandClient(handler, options)
            c.connect()
            client = c
        } catch (e: Exception) {
            appendLog("Status stream unavailable: ${e.message}")
        }
    }

    /** True for the TLS hostname-verification failure sing-box logs per failed dial. */
    private fun isCertMismatch(line: String): Boolean =
        line.contains("certificate is valid for") ||
            line.contains("failed to verify certificate") ||
            line.contains("x509: certificate")

    /**
     * The server's certificate does not cover the link's SNI (e.g. `sni=tiktok.us` while the
     * server serves a certificate for its own hostname). Verification can never pass with that
     * SNI, so retry the same profile once with `tls.insecure = true`.
     */
    private fun scheduleInsecureRetry() {
        if (autoRetryUsed.get() || sessionInsecure) return
        if (!autoRetryPending.compareAndSet(false, true)) return
        val profile = currentProfile ?: return
        appendLog("Certificate does not match SNI \"${profile.sni.ifEmpty { profile.host }}\"; retrying with certificate check disabled.")
        worker.execute {
            try {
                if (!busy.compareAndSet(false, true)) return@execute
                try {
                    autoRetryUsed.set(true)
                    sessionInsecure = true
                    appContext?.let { ProfileStore.saveInsecureUri(it, profile.uri) }
                    startBlocking(profile)
                } catch (e: Throwable) {
                    fail(e.message ?: e.javaClass.simpleName)
                } finally {
                    busy.set(false)
                }
            } finally {
                autoRetryPending.set(false)
            }
        }
    }

    @Synchronized
    private fun appendLog(line: String) {
        val seconds = SystemClock.elapsedRealtime() / 1000 % 86400
        val stamped = String.format(java.util.Locale.US, "%02d:%02d:%02d  %s", seconds / 3600, (seconds / 60) % 60, seconds % 60, line)
        logs.add(stamped)
        while (logs.size > MAX_LOGS) logs.removeAt(0)
        val snapshot = logs.toList()
        update { it.copy(logs = snapshot) }
    }
}
