package com.boxvpn.tv

import java.net.URLDecoder

/**
 * A parsed VLESS share link (the `vless://uuid@host:port?params#name` format used by
 * v2rayNG, v2rayTun, xray clients and most subscription providers).
 */
data class VlessProfile(
    val uri: String,
    val name: String,
    val uuid: String,
    val host: String,
    val port: Int,
    val flow: String = "",
    val security: String = "none",
    val sni: String = "",
    val fingerprint: String = "chrome",
    val alpn: List<String> = emptyList(),
    val publicKey: String = "",
    val shortId: String = "",
    val transport: String = "tcp",
    val wsHost: String = "",
    val wsPath: String = "",
    val grpcServiceName: String = "",
    val insecure: Boolean = false,
) {
    val displayHost: String
        get() = if (host.contains(':')) "[$host]:$port" else "$host:$port"

    val summary: String
        get() {
            val sec = security.uppercase()
            return "$displayHost · $sec · ${transport.uppercase()}"
        }
}

object VlessUri {
    private val UUID_RE = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

    /**
     * Parses one vless:// link. Throws [IllegalArgumentException] with a user-readable
     * message when the link is malformed or uses a transport this app cannot build.
     */
    fun parse(raw: String): VlessProfile {
        val text = raw.trim()
        if (!text.startsWith("vless://", ignoreCase = true)) {
            throw IllegalArgumentException("Not a vless:// link")
        }
        var rest = text.substring(8)

        var name = ""
        val hash = rest.indexOf('#')
        if (hash >= 0) {
            name = decode(rest.substring(hash + 1)).trim()
            rest = rest.substring(0, hash)
        }

        var query = ""
        val q = rest.indexOf('?')
        if (q >= 0) {
            query = rest.substring(q + 1)
            rest = rest.substring(0, q)
        }

        // Ignore any path after the authority (vless links do not use it).
        val slash = rest.indexOf('/')
        if (slash >= 0) rest = rest.substring(0, slash)

        val at = rest.lastIndexOf('@')
        if (at <= 0) throw IllegalArgumentException("Link is missing uuid@host")
        val uuid = decode(rest.substring(0, at)).trim()
        if (!UUID_RE.matches(uuid)) throw IllegalArgumentException("Invalid UUID: $uuid")

        val hostPort = rest.substring(at + 1)
        val host: String
        val portStr: String
        if (hostPort.startsWith("[")) {
            val end = hostPort.indexOf(']')
            if (end < 0) throw IllegalArgumentException("Invalid IPv6 address")
            host = hostPort.substring(1, end)
            portStr = hostPort.substring(end + 1).removePrefix(":")
        } else {
            val colon = hostPort.lastIndexOf(':')
            if (colon < 0) throw IllegalArgumentException("Link is missing a port")
            host = hostPort.substring(0, colon)
            portStr = hostPort.substring(colon + 1)
        }
        if (host.isBlank()) throw IllegalArgumentException("Link is missing a server address")
        val port = portStr.trim().toIntOrNull() ?: throw IllegalArgumentException("Invalid port: $portStr")
        if (port !in 1..65535) throw IllegalArgumentException("Port out of range: $port")

        val params = HashMap<String, String>()
        if (query.isNotEmpty()) {
            for (part in query.split('&')) {
                if (part.isEmpty()) continue
                val eq = part.indexOf('=')
                if (eq < 0) {
                    params[decode(part).lowercase()] = ""
                } else {
                    params[decode(part.substring(0, eq)).lowercase()] = decode(part.substring(eq + 1))
                }
            }
        }

        val encryption = params["encryption"]?.trim().orEmpty()
        if (encryption.isNotEmpty() && encryption != "none") {
            throw IllegalArgumentException("Unsupported VLESS encryption: $encryption")
        }

        val security = when (params["security"]?.trim()?.lowercase().orEmpty()) {
            "", "none" -> "none"
            "tls" -> "tls"
            "reality" -> "reality"
            else -> throw IllegalArgumentException("Unsupported security: ${params["security"]}")
        }

        val typeRaw = params["type"]?.trim()?.lowercase().orEmpty()
        val transport = when (typeRaw) {
            "", "tcp", "raw" -> "tcp"
            "ws", "websocket" -> "ws"
            "grpc" -> "grpc"
            "http", "h2" -> "http"
            "httpupgrade" -> "httpupgrade"
            else -> throw IllegalArgumentException("Unsupported transport type: $typeRaw")
        }

        val headerType = params["headertype"]?.trim()?.lowercase().orEmpty()
        if (transport == "tcp" && headerType.isNotEmpty() && headerType != "none") {
            throw IllegalArgumentException("Unsupported headerType: $headerType")
        }

        val publicKey = params["pbk"]?.trim().orEmpty()
        if (security == "reality" && publicKey.isEmpty()) {
            throw IllegalArgumentException("Reality link is missing the public key (pbk)")
        }

        val wsPath = params["path"]?.trim().orEmpty()
        val wsHost = params["host"]?.trim().orEmpty()
        val sni = params["sni"]?.trim()?.takeIf { it.isNotEmpty() }
            ?: params["peer"]?.trim()?.takeIf { it.isNotEmpty() }
            ?: ""
        val fingerprint = params["fp"]?.trim()?.takeIf { it.isNotEmpty() } ?: "chrome"
        val alpn = params["alpn"]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        val flow = params["flow"]?.trim().orEmpty()
        val grpcServiceName = params["servicename"]?.trim()?.takeIf { it.isNotEmpty() }
            ?: params["service_name"]?.trim().orEmpty()
        val insecure = params["allowinsecure"]?.trim() == "1" ||
            params["allowinsecure"]?.trim().equals("true", ignoreCase = true) ||
            params["insecure"]?.trim() == "1" ||
            params["insecure"]?.trim().equals("true", ignoreCase = true)

        if (name.isEmpty()) name = "$host:$port"

        return VlessProfile(
            uri = text,
            name = name,
            uuid = uuid,
            host = host,
            port = port,
            flow = flow,
            security = security,
            sni = sni,
            fingerprint = fingerprint,
            alpn = alpn,
            publicKey = publicKey,
            shortId = params["sid"]?.trim().orEmpty(),
            transport = transport,
            wsHost = wsHost,
            wsPath = wsPath,
            grpcServiceName = grpcServiceName,
            insecure = insecure,
        )
    }

    private fun decode(value: String): String = try {
        URLDecoder.decode(value.replace("+", "%2B"), "UTF-8")
    } catch (_: Exception) {
        value
    }
}
