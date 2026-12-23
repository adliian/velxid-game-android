package id.velx.game.model

import java.util.UUID

data class ParsedEndpoint(
    val host: String,
    val port: Int
) {
    val display: String
        get() = if (host.contains(':') && !host.startsWith('[')) {
            "[$host]:$port"
        } else {
            "$host:$port"
        }
}

data class ConnectionProfile(
    val id: String = UUID.randomUUID().toString(),
    val name: String = "",
    val host: String,
    val port: Int = 3389,
    val username: String,
    val password: String = "",
    val preset: GamePreset = GamePreset.MINECRAFT,
    val resolution: ResolutionOption = ResolutionOption.HD_720P
) {
    val endpointDisplay: String
        get() = ParsedEndpoint(host, port).display

    val displayTitle: String
        get() = name.ifBlank { endpointDisplay }
}

/**
 * Parses raw RDP host/port input from users:
 * - Strips schemes: tcp://, rdp://, http://, https://, ms-rd://
 * - Strips all leading/trailing/embedded whitespace and trailing slashes/paths
 * - Supports IPv4 (192.168.1.10:3389), domains (0.tcp.ap.ngrok.io:14820, xx.gl.ply.gg:55123),
 *   Tailscale hostnames, IPv6 bracketed ([::1]:3389) and bare IPv6 (2001:db8::1)
 * - Defaults port to 3389 when omitted or invalid
 */
object HostPortParser {
    const val DEFAULT_PORT = 3389

    private val SCHEME_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://")

    fun parse(rawInput: String): ParsedEndpoint? {
        var cleaned = rawInput.trim().replace(Regex("\\s+"), "")
        if (cleaned.isEmpty()) return null

        // Strip protocol prefixes like tcp://, rdp://, http://, https://
        cleaned = SCHEME_REGEX.replaceFirst(cleaned, "")

        // Strip any trailing path or query segment (e.g. tcp://host:1234/foo)
        val slashIndex = cleaned.indexOf('/')
        if (slashIndex >= 0) {
            cleaned = cleaned.substring(0, slashIndex)
        }
        if (cleaned.isEmpty()) return null

        // Case 1: Bracketed IPv6 e.g. [2001:db8::1]:3390 or [::1]
        if (cleaned.startsWith('[')) {
            val closeBracket = cleaned.indexOf(']')
            if (closeBracket <= 1) return null
            val host = cleaned.substring(1, closeBracket)
            if (host.isBlank()) return null
            val remainder = cleaned.substring(closeBracket + 1)
            val port = if (remainder.startsWith(':')) {
                remainder.substring(1).toIntOrNull()?.takeIf { it in 1..65535 } ?: DEFAULT_PORT
            } else {
                DEFAULT_PORT
            }
            return ParsedEndpoint(host, port)
        }

        val firstColon = cleaned.indexOf(':')
        val lastColon = cleaned.lastIndexOf(':')

        // Case 2: Multiple colons without brackets -> bare IPv6 address (no port)
        if (firstColon != lastColon) {
            return ParsedEndpoint(cleaned, DEFAULT_PORT)
        }

        // Case 3: Single colon -> host:port (IPv4 / domain / ngrok / Playit / FRP / Tailscale)
        if (firstColon > 0) {
            val host = cleaned.substring(0, firstColon)
            val portPart = cleaned.substring(firstColon + 1)
            if (host.isBlank()) return null
            val port = if (portPart.isEmpty()) {
                DEFAULT_PORT
            } else {
                portPart.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            }
            return ParsedEndpoint(host, port)
        }

        // Case 4: Host only
        if (firstColon == 0) return null
        return ParsedEndpoint(cleaned, DEFAULT_PORT)
    }

    /**
     * Splits "DOMAIN\\user" into Pair(domain, username) when present.
     */
    fun splitDomainUser(rawUser: String): Pair<String, String> {
        val trimmed = rawUser.trim()
        val idx = trimmed.indexOf('\\')
        return if (idx > 0 && idx < trimmed.lastIndex) {
            trimmed.substring(0, idx) to trimmed.substring(idx + 1)
        } else {
            "" to trimmed
        }
    }
}
