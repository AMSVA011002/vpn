package com.boxvpn.tv

/**
 * Builds a sing-box 1.14 (new-style) JSON config for one VLESS profile.
 *
 * Shape verified against sing-box v1.14.2 parsers (option/dns.go, option/route.go,
 * option/rule.go, option/vless.go, option/tls.go, option/v2ray_transport.go,
 * option/tun.go):
 *  - dns.servers uses the typed form ({"type":"local"|"https",...}); the legacy
 *    {"address": ...} format was removed in 1.14.
 *  - tun uses `dns_mode: "hijack"`; packets to the DNS address are marked as protocol dns
 *    and caught by the route rule `{protocol:"dns", action:"hijack-dns"}`.
 *  - dialer options take `domain_resolver` (a string DNS server tag in 1.14).
 *  - the `local` DNS server is served by libbox through PlatformInterface.localDNSTransport(),
 *    i.e. Android's own resolver on the real (non-VPN) network.
 */
object SingBoxConfig {

    private val LAN_CIDRS = listOf(
        "10.0.0.0/8",
        "100.64.0.0/10",
        "169.254.0.0/16",
        "172.16.0.0/12",
        "192.168.0.0/16",
        "224.0.0.0/4",
        "255.255.255.255/32",
    )

    private val IPV4_RE = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")

    // The tun's own addresses. `route_exclude_address` is handed to Android as
    // VpnService.Builder.excludeRoute(), so NO excluded range may contain these — otherwise
    // the OS sends DNS queries to the tun's DNS address outside the VPN where nothing answers,
    // which breaks every app that uses the system resolver (browsers with DoH still work).
    private const val TUN_V4_NETWORK = "172.19.0.0/30"
    private const val TUN_V6_NETWORK = "fdfe:dcba:9876::/126"

    const val LOCAL_DNS_TAG = "local-dns"
    const val REMOTE_DNS_TAG = "remote-dns"
    const val PROXY_TAG = "proxy-out"
    const val DIRECT_TAG = "direct-out"
    const val TUN_TAG = "tun-in"

    private data class Doh(val tag: String, val ip: String, val host: String, val path: String)

    // DoH resolvers, all dialled through the proxy. Their endpoints are IP literals, so no
    // bootstrap resolution is needed, and DNS never leaves the tunnel in plaintext.
    private val DOH_SERVERS = listOf(
        Doh(REMOTE_DNS_TAG, "1.1.1.1", "cloudflare-dns.com", "/dns-query"),
        Doh("remote-dns-2", "8.8.8.8", "dns.google", "/dns-query"),
        Doh("remote-dns-3", "9.9.9.9", "dns.quad9.net", "/dns-query"),
    )

    /**
     * @param allowInsecure force `tls.insecure = true` even when the link did not ask for it.
     *   Used when the server's certificate does not match the SNI from the link (a spoofed SNI
     *   for DPI evasion, e.g. `sni=tiktok.us` on a server that serves a cert for its own host),
     *   which normal certificate verification can never accept.
     */
    fun build(
        profile: VlessProfile,
        selfPackage: String = "com.boxvpn.tv",
        allowInsecure: Boolean = false,
    ): String = buildString {
        append("{\n")
        append("  \"log\": {\"level\": \"warn\", \"timestamp\": true},\n")
        // Android's system trust store works, but the bundled Mozilla store is what Foxify/sing-box
        // use on Android and avoids OEM-modified system roots rejecting valid certificates.
        append("  \"certificate\": {\"store\": \"mozilla\"},\n")
        append("  \"dns\": ")
        append(dnsSection())
        append(",\n")
        append("  \"inbounds\": ")
        append(inboundSection(selfPackage))
        append(",\n")
        append("  \"outbounds\": ")
        append(outboundSection(profile, allowInsecure))
        append(",\n")
        append("  \"route\": ")
        append(routeSection(profile))
        append("\n}\n")
    }

    // ---------------------------------------------------------------- helpers

    private fun jsonString(value: String): String = buildString {
        append('"')
        for (c in value) {
            when (c) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (c < ' ') append("\\u%04x".format(c.code)) else append(c)
            }
        }
        append('"')
    }

    private fun jsonArray(values: List<String>): String = values.joinToString(", ", "[", "]") { jsonString(it) }

    private fun isIpLiteral(host: String): Boolean = host.contains(':') || IPV4_RE.matches(host)

    // ---------------------------------------------------------------- cidr helpers

    private fun ipv4ToLong(ip: String): Long {
        var v = 0L
        for (part in ip.split('.')) v = (v shl 8) or part.toLong()
        return v
    }

    private fun longToIpv4(v: Long): String =
        "${(v shr 24) and 0xFF}.${(v shr 16) and 0xFF}.${(v shr 8) and 0xFF}.${v and 0xFF}"

    /** IPv4 CIDR as an inclusive [start, end] pair. */
    private fun cidrRange(cidr: String): Pair<Long, Long> {
        val ip = cidr.substringBefore('/')
        val bits = cidr.substringAfter('/').toInt()
        val mask = if (bits == 0) 0L else (0xFFFFFFFFL shl (32 - bits)) and 0xFFFFFFFFL
        val start = ipv4ToLong(ip) and mask
        val size = 1L shl (32 - bits)
        return start to (start + size - 1)
    }

    /** Decomposes an inclusive IPv4 range into the minimal list of CIDRs. */
    private fun rangeToCidrs(start: Long, end: Long): List<String> {
        val out = ArrayList<String>()
        var s = start
        while (s <= end) {
            var len = 1L
            while (len < (1L shl 32)) {
                val next = len shl 1
                if (s % next == 0L && s + next - 1 <= end) len = next else break
            }
            val bits = 32 - java.lang.Long.numberOfTrailingZeros(len)
            out += "${longToIpv4(s)}/$bits"
            s += len
        }
        return out
    }

    /**
     * [LAN_CIDRS] with the tun's own IPv4 subnet cut out, for `route_exclude_address`.
     * 172.16.0.0/12 contains the tun (172.19.0.0/30), so it is split around it.
     */
    private fun tunRouteExcludes(): List<String> {
        val reserved = listOf(cidrRange(TUN_V4_NETWORK))
        val out = ArrayList<String>()
        for (cidr in LAN_CIDRS) {
            var ranges = listOf(cidrRange(cidr))
            for (r in reserved) {
                val next = ArrayList<Pair<Long, Long>>()
                for ((a, b) in ranges) {
                    if (r.second < a || r.first > b) {
                        next += a to b
                        continue
                    }
                    if (r.first > a) next += a to (r.first - 1)
                    if (r.second < b) next += (r.second + 1) to b
                }
                ranges = next
            }
            for ((a, b) in ranges) out += rangeToCidrs(a, b)
        }
        return out
    }

    // ---------------------------------------------------------------- sections

    private fun dnsSection(): String {
        val servers = buildList {
            // `local` is served by PlatformInterface.localDNSTransport(): Android's resolver
            // on the underlying (non-VPN) network. It resolves the VLESS server hostname.
            add("{\"type\": \"local\", \"tag\": ${jsonString(LOCAL_DNS_TAG)}}")
            for (d in DOH_SERVERS) {
                add(
                    buildString {
                        append("{\"type\": \"https\", ")
                        append("\"tag\": ${jsonString(d.tag)}, ")
                        append("\"server\": ${jsonString(d.ip)}, ")
                        append("\"path\": ${jsonString(d.path)}, ")
                        append("\"tls\": {\"enabled\": true, \"server_name\": ${jsonString(d.host)}}, ")
                        append("\"detour\": ${jsonString(PROXY_TAG)}}")
                    },
                )
            }
        }
        return buildString {
            append("{")
            append("\"servers\": [${servers.joinToString(", ")}], ")
            // The DoH resolvers' own names must not be resolved through the tunnel.
            append("\"rules\": [{\"domain\": ${jsonArray(DOH_SERVERS.map { it.host })}, \"server\": ${jsonString(LOCAL_DNS_TAG)}}], ")
            // sing-box fails over to the next server in the list when one is unhealthy.
            append("\"final\": ${jsonString(REMOTE_DNS_TAG)}, ")
            append("\"strategy\": \"ipv4_only\", ")
            append("\"disable_cache\": false, ")
            append("\"cache_capacity\": 4096, ")
            append("\"timeout\": \"6s\", ")
            append("\"optimistic\": {\"enabled\": true, \"timeout\": \"1h\"}")
            append("}")
        }
    }

    private fun inboundSection(selfPackage: String): String =
        "[" + buildString {
            append("{")
            append("\"type\": \"tun\", ")
            append("\"tag\": ${jsonString(TUN_TAG)}, ")
            append("\"mtu\": 1400, ")
            // IPv6 is declared so Android routes IPv6 into the tun too; the route rules
            // below then reject IPv6 so nothing can leak around the proxy.
            append("\"address\": [\"172.19.0.1/30\", \"fdfe:dcba:9876::1/126\"], ")
            append("\"dns_mode\": \"hijack\", ")
            append("\"dns_address\": [\"172.19.0.2\", \"fdfe:dcba:9876::2\"], ")
            append("\"auto_route\": true, ")
            append("\"strict_route\": true, ")
            // `mixed` = system TCP stack + gvisor UDP: the standard Android choice.
            append("\"stack\": \"mixed\", ")
            append("\"route_exclude_address\": ${jsonArray(tunRouteExcludes())}, ")
            // Keep this app out of its own tunnel.
            append("\"exclude_package\": ${jsonArray(listOf(selfPackage))}")
            append("}")
        } + "]"

    private fun outboundSection(profile: VlessProfile, allowInsecure: Boolean): String {
        val e = ArrayList<String>()
        e += "\"type\": \"vless\""
        e += "\"tag\": ${jsonString(PROXY_TAG)}"
        e += "\"server\": ${jsonString(profile.host)}"
        e += "\"server_port\": ${profile.port}"
        e += "\"uuid\": ${jsonString(profile.uuid)}"
        if (profile.flow.isNotEmpty()) e += "\"flow\": ${jsonString(profile.flow)}"
        // The VLESS server's own hostname is resolved by Android's resolver (`local-dns`),
        // never through the proxy itself. An IP server needs no resolver.
        if (!isIpLiteral(profile.host)) e += "\"domain_resolver\": ${jsonString(LOCAL_DNS_TAG)}"
        e += "\"connect_timeout\": \"15s\""
        e += "\"tcp_keep_alive\": \"25s\""
        e += "\"tcp_keep_alive_interval\": \"10s\""

        when (profile.security) {
            "tls" -> e += "\"tls\": {" + buildString {
                append("\"enabled\": true, ")
                append("\"server_name\": ${jsonString(profile.sni.ifEmpty { profile.wsHost.ifEmpty { profile.host } })}, ")
                append("\"insecure\": ${profile.insecure || allowInsecure}, ")
                if (profile.alpn.isNotEmpty()) append("\"alpn\": ${jsonArray(profile.alpn)}, ")
                append("\"utls\": {\"enabled\": true, \"fingerprint\": ${jsonString(profile.fingerprint)}}")
            } + "}"
            "reality" -> e += "\"tls\": {" + buildString {
                append("\"enabled\": true, ")
                append("\"server_name\": ${jsonString(profile.sni.ifEmpty { profile.host })}, ")
                append("\"insecure\": false, ")
                append("\"utls\": {\"enabled\": true, \"fingerprint\": ${jsonString(profile.fingerprint)}}, ")
                append("\"reality\": {\"enabled\": true, \"public_key\": ${jsonString(profile.publicKey)}, \"short_id\": ${jsonString(profile.shortId)}}")
            } + "}"
        }

        when (profile.transport) {
            "ws" -> {
                val host = profile.wsHost.ifEmpty { profile.sni.ifEmpty { profile.host } }
                val path = profile.wsPath.ifEmpty { "/" }
                e += "\"transport\": {\"type\": \"ws\", \"path\": ${jsonString(path)}, \"headers\": {\"Host\": ${jsonString(host)}}}"
            }
            "grpc" -> e += "\"transport\": {\"type\": \"grpc\", \"service_name\": ${jsonString(profile.grpcServiceName)}}"
            "http" -> {
                val host = profile.wsHost.ifEmpty { profile.sni.ifEmpty { profile.host } }
                e += "\"transport\": {\"type\": \"http\", \"path\": ${jsonString(profile.wsPath.ifEmpty { "/" })}, \"host\": ${jsonArray(listOf(host))}}"
            }
            "httpupgrade" -> e += "\"transport\": {\"type\": \"httpupgrade\", \"path\": ${jsonString(profile.wsPath.ifEmpty { "/" })}, \"host\": ${jsonString(profile.wsHost.ifEmpty { profile.host })}}"
        }

        val proxy = "{${e.joinToString(", ")}}"
        return "[$proxy, {\"type\": \"direct\", \"tag\": ${jsonString(DIRECT_TAG)}}]"
    }

    private fun routeSection(profile: VlessProfile): String {
        val rules = buildList {
            // Sniff TLS/HTTP/QUIC so connections to IP literals still carry their domain.
            add("{\"action\": \"sniff\"}")
            // DNS arriving on the tun (to the dns_address) is answered by sing-box.
            add("{\"protocol\": \"dns\", \"action\": \"hijack-dns\"}")
            add("{\"port\": 53, \"action\": \"hijack-dns\"}")
            // Android's "Private DNS: Automatic" probes the VPN's own DNS address over DoT
            // (port 853). Refuse that one so the resolver falls back to plain DNS to 172.19.0.2,
            // which the rules above hijack into sing-box. DoT to real resolvers configured as
            // "Private DNS provider hostname" is left alone and travels through the proxy.
            add("{\"ip_cidr\": ${jsonArray(listOf(TUN_V4_NETWORK, TUN_V6_NETWORK))}, \"port\": 853, \"action\": \"reject\"}")
            // Private / LAN ranges stay on the local network.
            add("{\"ip_cidr\": ${jsonArray(LAN_CIDRS)}, \"outbound\": ${jsonString(DIRECT_TAG)}}")
            // QUIC (UDP 443) is refused so apps fall back to HTTPS over TCP right away: VLESS UDP
            // goes through XUDP over the websocket and many servers relay it poorly or not at all,
            // which makes YouTube and other QUIC-first apps hang or stay blank.
            add("{\"network\": \"udp\", \"port\": 443, \"action\": \"reject\"}")
            // An IP-literal VLESS server is dialled directly (no loop).
            if (isIpLiteral(profile.host)) {
                val cidr = if (profile.host.contains(':')) "${profile.host}/128" else "${profile.host}/32"
                add("{\"ip_cidr\": ${jsonArray(listOf(cidr))}, \"outbound\": ${jsonString(DIRECT_TAG)}}")
            }
            // IPv6 is not proxied: drop it to avoid leaks.
            add("{\"ip_version\": 6, \"action\": \"reject\"}")
        }
        return buildString {
            append("{")
            append("\"rules\": [${rules.joinToString(", ")}], ")
            append("\"final\": ${jsonString(PROXY_TAG)}, ")
            append("\"auto_detect_interface\": true, ")
            append("\"override_android_vpn\": true, ")
            append("\"default_domain_resolver\": ${jsonString(LOCAL_DNS_TAG)}")
            append("}")
        }
    }
}
