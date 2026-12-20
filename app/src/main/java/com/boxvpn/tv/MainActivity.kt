package com.boxvpn.tv

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.VpnService
import android.os.Bundle
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/** Persistent storage for the single saved profile (a VLESS URI). */
object ProfileStore {
    private const val PREFS = "boxvpn_prefs"
    private const val KEY_URI = "vless_uri"
    private const val KEY_INSECURE_URI = "vless_insecure_uri"

    fun loadUri(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_URI, "").orEmpty()

    fun saveUri(context: Context, uri: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_URI, uri).apply()
    }

    /**
     * Remembers that [uri] only connects when the certificate check is relaxed (the link's SNI
     * is not covered by the server's certificate), so later connects skip the failing attempt.
     */
    fun saveInsecureUri(context: Context, uri: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_INSECURE_URI, uri).apply()
    }

    fun isInsecureUri(context: Context, uri: String): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_INSECURE_URI, "") == uri
}

class BoxVpnApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Tunnel.init(this)
    }
}

/**
 * Single-screen UI built from plain Android views: no AndroidX / Compose dependency, light on
 * a 2 GB TV box, and every control is a normal focusable widget so a D-pad remote works.
 */
class MainActivity : Activity() {

    private var pendingStartUri: String? = null
    private val tunnelListener: (TunnelState) -> Unit = { state -> runOnUiThread { render(state) } }

    private lateinit var uriInput: EditText
    private lateinit var infoText: TextView
    private lateinit var statusDot: View
    private lateinit var statusText: TextView
    private lateinit var statsText: TextView
    private lateinit var errorText: TextView
    private lateinit var connectButton: Button
    private lateinit var logText: TextView

    private var currentStatus: TunnelStatus = TunnelStatus.STOPPED

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Android 13+: without this the foreground-service notification stays hidden
        // (the VPN itself still works).
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            val perm = "android.permission.POST_NOTIFICATIONS"
            if (checkSelfPermission(perm) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(perm), 1002)
            }
        }
        handleIntent(intent)
        buildUi()
        uriInput.setText(ProfileStore.loadUri(this))
        onUriChanged()
        Tunnel.addListener(tunnelListener)
        render(Tunnel.state())
    }

    override fun onDestroy() {
        Tunnel.removeListener(tunnelListener)
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        handleIntent(intent)
        uriInput.setText(ProfileStore.loadUri(this))
        onUriChanged()
    }

    /** Accepts a vless:// link sent from another app (VIEW intent). */
    private fun handleIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_VIEW) return
        val data = intent.dataString ?: return
        if (data.startsWith("vless://", ignoreCase = true)) {
            ProfileStore.saveUri(this, data)
            intent.data = null
        }
    }

    // ------------------------------------------------------------------ UI

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    private fun rounded(color: Int, radiusDp: Int, strokeColor: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeColor != 0) setStroke(dp(1), strokeColor)
        }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BG)
            setPadding(dp(44), dp(28), dp(44), dp(28))
        }

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(BG)
        }
        scroll.addView(root, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // Title
        root.addView(TextView(this).apply {
            text = "BoxVPN"
            setTextColor(ACCENT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 30f)
            setTypeface(typeface, Typeface.BOLD)
        })
        root.addView(TextView(this).apply {
            text = "VLESS proxy for Android TV · app ${BuildConfig.VERSION_NAME} · sing-box core ${Core.version()}"
            setTextColor(MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        })

        // ---- status card
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(SURFACE, 14)
            setPadding(dp(20), dp(16), dp(20), dp(16))
        }
        val statusRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        statusDot = View(this).apply {
            background = rounded(Color.GRAY, 7)
            layoutParams = LinearLayout.LayoutParams(dp(14), dp(14))
        }
        statusText = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(12), 0, 0, 0)
        }
        statusRow.addView(statusDot)
        statusRow.addView(statusText)
        card.addView(statusRow)

        statsText = TextView(this).apply {
            setTextColor(TEAL)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.MONOSPACE
            setPadding(0, dp(8), 0, 0)
            visibility = View.GONE
        }
        card.addView(statsText)
        errorText = TextView(this).apply {
            setTextColor(ERROR)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(0, dp(8), 0, 0)
            visibility = View.GONE
        }
        card.addView(errorText)
        root.addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(20)
        })

        // ---- VLESS input
        root.addView(TextView(this).apply {
            text = "VLESS link (paste it here, or send a vless:// link to this app)"
            setTextColor(MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(0, dp(18), 0, dp(6))
        })
        uriInput = EditText(this).apply {
            setTextColor(Color.WHITE)
            setHintTextColor(DIM)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.MONOSPACE
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_VARIATION_URI
            minLines = 3
            maxLines = 4
            background = rounded(INPUT_BG, 10, BORDER)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            hint = "vless://uuid@server:443?security=tls&type=ws&sni=…&host=…#name"
        }
        root.addView(uriInput, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        uriInput.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) = onUriChanged()
        })
        // Focus starts on the URI field so pasting works immediately with a remote / keyboard.
        uriInput.requestFocus()

        infoText = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(dp(2), dp(8), 0, 0)
        }
        root.addView(infoText)

        // ---- buttons
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(18), 0, 0)
        }
        connectButton = Button(this).apply {
            text = "Connect"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(ON_ACCENT)
            background = rounded(ACCENT, 10)
            setPadding(dp(24), dp(12), dp(24), dp(12))
            isAllCaps = false
            setOnClickListener { onConnectClicked() }
        }
        buttons.addView(connectButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val clearButton = Button(this).apply {
            text = "Clear log"
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(TEXT)
            background = rounded(SURFACE, 10, BORDER)
            setPadding(dp(20), dp(12), dp(20), dp(12))
            setOnClickListener { Tunnel.clearLogs() }
        }
        buttons.addView(clearButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = dp(14)
        })
        root.addView(buttons)

        // ---- log
        root.addView(TextView(this).apply {
            text = "Log"
            setTextColor(MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(0, dp(18), 0, dp(6))
        })
        logText = TextView(this).apply {
            setTextColor(TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.MONOSPACE
            background = rounded(Color.parseColor("#0A0D12"), 10, BORDER)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            text = " "
        }
        root.addView(logText, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        setContentView(scroll)
    }

    // ------------------------------------------------------------------ actions

    private fun onUriChanged() {
        val text = uriInput.text?.toString().orEmpty()
        if (text.isBlank()) {
            infoText.text = ""
            connectButton.isEnabled = currentStatus == TunnelStatus.RUNNING
            if (currentStatus == TunnelStatus.STOPPED) connectButton.isEnabled = false
            return
        }
        try {
            val profile = VlessUri.parse(text)
            val sniNote = if (profile.security == "tls" && profile.sni.isNotEmpty() && !profile.sni.equals(profile.host, ignoreCase = true)) {
                "\nNote: SNI is ${profile.sni} but the server is ${profile.host}. If its certificate is issued for ${profile.host} (not ${profile.sni}), certificate verification is relaxed automatically."
            } else {
                ""
            }
            val insecureNote = if (ProfileStore.isInsecureUri(this, text)) "\nCertificate check relaxed for this link." else ""
            infoText.text = "✓ ${profile.name} · ${profile.summary}$sniNote$insecureNote"
            infoText.setTextColor(TEAL)
            if (currentStatus == TunnelStatus.STOPPED) connectButton.isEnabled = true
        } catch (e: Exception) {
            infoText.text = "✗ ${e.message ?: "Invalid VLESS link"}"
            infoText.setTextColor(ERROR)
            if (currentStatus == TunnelStatus.STOPPED) connectButton.isEnabled = false
        }
    }

    private fun onConnectClicked() {
        if (currentStatus == TunnelStatus.RUNNING) {
            Tunnel.stop()
            return
        }
        val uri = uriInput.text?.toString().orEmpty()
        val profile = try {
            VlessUri.parse(uri)
        } catch (e: Exception) {
            infoText.text = "✗ ${e.message}"
            infoText.setTextColor(ERROR)
            return
        }
        ProfileStore.saveUri(this, uri)
        val prepareIntent = VpnService.prepare(this)
        if (prepareIntent != null) {
            pendingStartUri = uri
            @Suppress("DEPRECATION")
            startActivityForResult(prepareIntent, REQUEST_VPN)
        } else {
            Tunnel.start(profile)
        }
    }

    @Deprecated("Plain android.app.Activity result callback")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_VPN) {
            val uri = pendingStartUri
            pendingStartUri = null
            if (resultCode == RESULT_OK && uri != null) {
                val profile = runCatching { VlessUri.parse(uri) }.getOrNull() ?: return
                Tunnel.start(profile)
            } else if (resultCode != RESULT_OK) {
                Toast.makeText(this, "VPN permission was not granted", Toast.LENGTH_LONG).show()
            }
        }
    }

    // ------------------------------------------------------------------ state rendering

    private fun render(state: TunnelState) {
        currentStatus = state.status
        statusDot.background = rounded(
            when (state.status) {
                TunnelStatus.STOPPED -> Color.parseColor("#6E7681")
                TunnelStatus.STARTING, TunnelStatus.STOPPING -> ACCENT
                TunnelStatus.RUNNING -> Color.parseColor("#4CAF50")
            },
            7,
        )
        statusText.text = buildString {
            append(
                when (state.status) {
                    TunnelStatus.STOPPED -> "Disconnected"
                    TunnelStatus.STARTING -> "Connecting…"
                    TunnelStatus.RUNNING -> "Connected"
                    TunnelStatus.STOPPING -> "Stopping…"
                },
            )
            if (state.profileName.isNotEmpty() && state.status != TunnelStatus.STOPPED) {
                append("  ·  ")
                append(state.profileName)
            }
        }
        statusText.append(if (state.insecure) "  (certificate check off)" else "")

        if (state.status == TunnelStatus.RUNNING) {
            statsText.visibility = View.VISIBLE
            statsText.text = "▼ ${formatBytes(state.downlink)}/s   ▲ ${formatBytes(state.uplink)}/s\n" +
                "Total ▼ ${formatBytes(state.downlinkTotal)}   ▲ ${formatBytes(state.uplinkTotal)}"
        } else {
            statsText.visibility = View.GONE
        }

        if (state.error.isNotEmpty()) {
            errorText.visibility = View.VISIBLE
            errorText.text = state.error
        } else {
            errorText.visibility = View.GONE
        }

        when (state.status) {
            TunnelStatus.RUNNING -> {
                connectButton.text = "Disconnect"
                connectButton.background = rounded(Color.parseColor("#D32F2F"), 10)
                connectButton.setTextColor(Color.WHITE)
                connectButton.isEnabled = true
            }
            TunnelStatus.STARTING, TunnelStatus.STOPPING -> {
                connectButton.text = if (state.status == TunnelStatus.STARTING) "Connecting…" else "Stopping…"
                connectButton.background = rounded(Color.parseColor("#5A4A20"), 10)
                connectButton.setTextColor(MUTED)
                connectButton.isEnabled = false
            }
            TunnelStatus.STOPPED -> {
                connectButton.text = "Connect"
                connectButton.background = rounded(ACCENT, 10)
                connectButton.setTextColor(ON_ACCENT)
                connectButton.isEnabled = uriInput.text?.toString()?.let { text ->
                    text.isNotBlank() && runCatching { VlessUri.parse(text) }.isSuccess
                } == true
            }
        }

        logText.text = if (state.logs.isEmpty()) " " else state.logs.takeLast(14).joinToString("\n")
    }

    companion object {
        private const val REQUEST_VPN = 1001

        private val BG = Color.parseColor("#0E1116")
        private val SURFACE = Color.parseColor("#161B22")
        private val INPUT_BG = Color.parseColor("#0A0D12")
        private val BORDER = Color.parseColor("#30363D")
        private val ACCENT = Color.parseColor("#FFB300")
        private val ON_ACCENT = Color.parseColor("#1A1200")
        private val TEXT = Color.parseColor("#E6EDF3")
        private val MUTED = Color.parseColor("#9AA4B2")
        private val DIM = Color.parseColor("#6E7681")
        private val TEAL = Color.parseColor("#80CBC4")
        private val ERROR = Color.parseColor("#FF8A80")
    }
}

private fun formatBytes(value: Long): String {
    if (value < 0) return "0 B"
    if (value < 1024) return "$value B"
    val units = arrayOf("KB", "MB", "GB", "TB")
    var v = value.toDouble() / 1024.0
    var i = 0
    while (v >= 1024.0 && i < units.size - 1) {
        v /= 1024.0
        i++
    }
    return String.format(java.util.Locale.US, "%.1f %s", v, units[i])
}
