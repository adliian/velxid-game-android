package id.velx.game.model

import android.net.Uri
import java.util.UUID

data class ParsedEndpoint(
    val protocol: ResolvedProtocol,
    val host: String,
    val port: Int,
    val fullUrl: String = ""
) {
    val display: String
        get() = when (protocol) {
            ResolvedProtocol.NOVNC_WEB, ResolvedProtocol.NOVNC_WS -> fullUrl
            ResolvedProtocol.VNC_RAW -> "vnc://${formatHostPort(host, port)}"
            ResolvedProtocol.RDP -> formatHostPort(host, port)
        }

    companion object {
        fun formatHostPort(host: String, port: Int): String =
            if (host.contains(':') && !host.startsWith('[')) "[$host]:$port" else "$host:$port"
    }
}

data class ConnectionProfile(
    val id: String = UUID.randomUUID().toString(),
    val name: String = "",
    val rawAddress: String = "",
    val host: String,
    val port: Int = 3389,
    val username: String = "",
    val password: String = "",
    val preset: GamePreset = GamePreset.MINECRAFT,
    val resolution: ResolutionOption = ResolutionOption.HD_720P,
    val mode: ConnectionMode = ConnectionMode.AUTO,
    val resolvedProtocol: ResolvedProtocol = ResolvedProtocol.RDP,
    val fullUrl: String = ""
) {
    val endpointDisplay: String
        get() = when (resolvedProtocol) {
            ResolvedProtocol.NOVNC_WEB, ResolvedProtocol.NOVNC_WS -> fullUrl.ifBlank { rawAddress }
            ResolvedProtocol.VNC_RAW -> "vnc://${ParsedEndpoint.formatHostPort(host, port)}"
            ResolvedProtocol.RDP -> ParsedEndpoint.formatHostPort(host, port)
        }

    val displayTitle: String
        get() = name.ifBlank { endpointDisplay }
}

/**
 * Multi-protocol endpoint parser supporting ALL RDP & noVNC / VNC formats:
 * - RDP: host, host:port, tcp://host:port, rdp://host:port, [::1]:3389, ngrok, Playit, FRP, Tailscale
 * - noVNC Web: http(s)://.../vnc.html, http(s)://host:6080, host:6080/vnc.html
 * - noVNC WebSocket: ws://host:port/websockify, wss://host/websockify
 * - Direct VNC: vnc://host:5900
 */
object HostPortParser {
    const val DEFAULT_RDP_PORT = 3389
    const val DEFAULT_NOVNC_PORT = 6080
    const val DEFAULT_VNC_PORT = 5900

    private val SCHEME_REGEX = Regex("^([a-zA-Z][a-zA-Z0-9+.-]*)://")

    fun parse(rawInput: String, mode: ConnectionMode = ConnectionMode.AUTO): ParsedEndpoint? {
        val trimmed = rawInput.trim().replace(Regex("\\s+"), "")
        if (trimmed.isEmpty()) return null

        val schemeMatch = SCHEME_REGEX.find(trimmed)
        val scheme = schemeMatch?.groupValues?.getOrNull(1)?.lowercase()

        // 1. Explicit WebSocket noVNC (ws:// or wss://)
        if (scheme == "ws" || scheme == "wss") {
            return parseUriEndpoint(trimmed, ResolvedProtocol.NOVNC_WS, if (scheme == "wss") 443 else DEFAULT_NOVNC_PORT)
        }

        // 2. Explicit raw VNC (vnc://)
        if (scheme == "vnc") {
            val rest = trimmed.removePrefix("vnc://")
            val (h, p) = parseHostPort(rest, DEFAULT_VNC_PORT) ?: return null
            return ParsedEndpoint(ResolvedProtocol.VNC_RAW, h, p, "vnc://${ParsedEndpoint.formatHostPort(h, p)}")
        }

        // 3. Explicit HTTP/HTTPS URL -> noVNC Web (unless user forced RDP)
        if ((scheme == "http" || scheme == "https") && mode != ConnectionMode.RDP) {
            val defaultPort = if (scheme == "https") 443 else 80
            return parseUriEndpoint(trimmed, ResolvedProtocol.NOVNC_WEB, defaultPort)
        }

        // 4. Auto-detect bare noVNC paths (e.g. myhost.com:6080/vnc.html or domain/novnc)
        if (mode != ConnectionMode.RDP && scheme == null && trimmed.contains('/')) {
            val lower = trimmed.lowercase()
            if (lower.contains("vnc") || lower.contains("websockify") || lower.contains(":6080") || lower.contains(":6081")) {
                val guessedScheme = if (lower.contains(":6080") || lower.startsWith("192.168.") || lower.startsWith("10.") || lower.startsWith("127.")) {
                    "http://"
                } else {
                    "https://"
                }
                val withScheme = guessedScheme + trimmed
                val defaultPort = if (guessedScheme == "https://") 443 else 80
                return parseUriEndpoint(withScheme, ResolvedProtocol.NOVNC_WEB, defaultPort)
            }
        }

        // 5. Forced noVNC mode with bare host[:port]
        if (mode == ConnectionMode.NOVNC) {
            val stripped = SCHEME_REGEX.replaceFirst(trimmed, "")
            val (h, p) = parseHostPort(stripped, DEFAULT_NOVNC_PORT) ?: return null
            val urlScheme = if (p == 443 || p == 8443) "https" else "http"
            val hostPortStr = ParsedEndpoint.formatHostPort(h, p)
            val url = "$urlScheme://$hostPortStr/vnc.html?autoconnect=1&resize=scale"
            return ParsedEndpoint(ResolvedProtocol.NOVNC_WEB, h, p, url)
        }

        // 6. Standard / Tunneled RDP (strips tcp://, rdp://, http://, https://, trailing paths)
        var cleaned = SCHEME_REGEX.replaceFirst(trimmed, "")
        val slashIndex = cleaned.indexOf('/')
        if (slashIndex >= 0) {
            cleaned = cleaned.substring(0, slashIndex)
        }
        val (h, p) = parseHostPort(cleaned, DEFAULT_RDP_PORT) ?: return null
        return ParsedEndpoint(ResolvedProtocol.RDP, h, p, "")
    }

    private fun parseUriEndpoint(url: String, protocol: ResolvedProtocol, defaultPort: Int): ParsedEndpoint? {
        return try {
            val uri = Uri.parse(url)
            val host = uri.host?.takeIf { it.isNotBlank() } ?: return null
            val port = if (uri.port in 1..65535) uri.port else defaultPort
            ParsedEndpoint(protocol, host, port, url)
        } catch (_: Exception) {
            null
        }
    }

    private fun parseHostPort(cleaned: String, defaultPort: Int): Pair<String, Int>? {
        if (cleaned.isEmpty()) return null

        // Bracketed IPv6 e.g. [2001:db8::1]:3390 or [::1]
        if (cleaned.startsWith('[')) {
            val closeBracket = cleaned.indexOf(']')
            if (closeBracket <= 1) return null
            val host = cleaned.substring(1, closeBracket)
            if (host.isBlank()) return null
            val remainder = cleaned.substring(closeBracket + 1)
            val port = if (remainder.startsWith(':')) {
                remainder.substring(1).toIntOrNull()?.takeIf { it in 1..65535 } ?: defaultPort
            } else {
                defaultPort
            }
            return host to port
        }

        val firstColon = cleaned.indexOf(':')
        val lastColon = cleaned.lastIndexOf(':')

        // Bare IPv6 address (multiple colons)
        if (firstColon != lastColon) {
            return cleaned to defaultPort
        }

        // Single colon -> host:port
        if (firstColon > 0) {
            val host = cleaned.substring(0, firstColon)
            val portPart = cleaned.substring(firstColon + 1)
            if (host.isBlank()) return null
            val port = if (portPart.isEmpty()) {
                defaultPort
            } else {
                portPart.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            }
            return host to port
        }

        if (firstColon == 0) return null
        return cleaned to defaultPort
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
