package com.onebitmonochrome.blacksbbox.network.vpn

/**
 * A SOCKS5 or HTTP proxy the user added, e.g. a static residential IP from a proxy shop
 * or a free proxy from a list.
 *
 * Understands the usual formats proxy shops give out:
 *   host:port
 *   host:port:user:pass
 *   user:pass@host:port
 *   socks5://user:pass@host:port   http://host:port   socks5h://…   https://…
 */
data class ProxyProfile(
    val type: Type,
    val host: String,
    val port: Int,
    val username: String = "",
    val password: String = ""
) {
    enum class Type { SOCKS5, HTTP }

    val hasLogin: Boolean get() = username.isNotEmpty()

    /** Stored in VpnChoice.Saved.config. */
    fun address(): String = if (host.contains(':')) "[$host]:$port" else "$host:$port"

    fun kind(): String = if (type == Type.SOCKS5) VpnChoice.KIND_SOCKS else VpnChoice.KIND_HTTP

    companion object {
        /** Parses one proxy line. [defaultType] is used when the line has no socks5:// or http://. */
        fun parse(raw: String, defaultType: Type): ProxyProfile? {
            var line = raw.trim()
            if (line.isEmpty() || line.startsWith("#") || line.startsWith("//")) return null
            // Lists often add extra columns after a space or tab, e.g. "1.2.3.4:1080 US".
            line = line.split(' ', '\t', ',', ';').first { it.isNotBlank() }

            var type = defaultType
            val scheme = line.substringBefore("://", "").lowercase()
            if (line.contains("://")) {
                type = when (scheme) {
                    "socks5", "socks5h", "socks", "socks4", "socks4a" -> Type.SOCKS5
                    "http", "https" -> Type.HTTP
                    else -> return null
                }
                line = line.substringAfter("://").trimEnd('/')
            }

            var user = ""
            var pass = ""
            if (line.contains('@')) {
                val creds = line.substringBeforeLast('@')
                line = line.substringAfterLast('@')
                user = creds.substringBefore(':')
                pass = creds.substringAfter(':', "")
            }

            val host: String
            val port: Int
            if (line.startsWith("[")) {
                // [ipv6]:port
                host = line.substringAfter('[').substringBefore(']')
                val rest = line.substringAfter("]:", "")
                val parts = rest.split(':')
                port = parts.getOrNull(0)?.toIntOrNull() ?: return null
                if (user.isEmpty() && parts.size >= 3) {
                    user = parts[1]
                    pass = parts.subList(2, parts.size).joinToString(":")
                }
            } else {
                val parts = line.split(':')
                if (parts.size < 2) return null
                host = parts[0]
                port = parts[1].toIntOrNull() ?: return null
                if (user.isEmpty() && parts.size >= 4) {
                    // host:port:user:pass (password may contain ':')
                    user = parts[2]
                    pass = parts.subList(3, parts.size).joinToString(":")
                } else if (parts.size == 3) {
                    return null
                }
            }
            if (host.isBlank() || port !in 1..65535) return null
            if (!host.all { it.isLetterOrDigit() || it == '.' || it == '-' || it == ':' || it == '_' }) return null
            return ProxyProfile(type, host, port, user, pass)
        }

        /** Every proxy line found in a text or file. */
        fun parseAll(text: String, defaultType: Type): List<ProxyProfile> =
            text.lines().mapNotNull { parse(it, defaultType) }.distinct()

        fun fromSaved(s: VpnChoice.Saved): ProxyProfile? {
            val type = when (s.kind) {
                VpnChoice.KIND_SOCKS -> Type.SOCKS5
                VpnChoice.KIND_HTTP -> Type.HTTP
                else -> return null
            }
            val p = parse(s.config, type) ?: return null
            return p.copy(username = s.username, password = s.password)
        }
    }
}
