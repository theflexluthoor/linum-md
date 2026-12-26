package app.linum.feature.settings

import java.util.Locale

/**
 * Pure, JVM-testable validation and display formatting helpers for the optional voluntary
 * author support URL configured via `gradle.properties`.
 */
object SupportUrlFormatter {

    private const val FORBIDDEN_URL_CHARS: String = "\"\\<>{}|^`"

    /**
     * Validates and canonicalizes [raw], allowing strictly printable ASCII `https://` URLs with a
     * valid public DNS hostname (no userinfo `@`, no quotes/backslashes, no control characters or
     * percent-encoded controls, and valid optional port `1..65535`). Returns `null` when empty or
     * unsafe.
     */
    fun normalizeHttpsUrl(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (!trimmed.startsWith("https://", ignoreCase = true)) return null
        if (!isSafePrintableAscii(trimmed) || containsEncodedControlByte(trimmed)) return null

        val afterScheme = trimmed.substring(8)
        val authorityEnd = afterScheme.indexOfAny(charArrayOf('/', '?', '#'))
            .let { if (it < 0) afterScheme.length else it }
        val authority = afterScheme.substring(0, authorityEnd)
        val rest = afterScheme.substring(authorityEnd)
        if (authority.isEmpty() || '@' in authority) return null

        val firstColon = authority.indexOf(':')
        val hostPart: String
        val portSuffix: String
        if (firstColon >= 0) {
            if (authority.indexOf(':', firstColon + 1) >= 0) return null
            hostPart = authority.substring(0, firstColon)
            val portStr = authority.substring(firstColon + 1)
            if (portStr.isEmpty() || portStr.length > 5 || !portStr.all { it in '0'..'9' }) return null
            val port = portStr.toIntOrNull() ?: return null
            if (port !in 1..65535) return null
            portSuffix = ":$port"
        } else {
            hostPart = authority
            portSuffix = ""
        }

        if (!isValidDnsHost(hostPart)) return null
        val normalizedHost = hostPart.lowercase(Locale.ROOT)
        return "https://$normalizedHost$portSuffix$rest"
    }

    /**
     * Formats an `https://` URL for calm, transparent UI display (omitting the scheme prefix and
     * trailing slash).
     */
    fun displayLabel(httpsUrl: String): String {
        val withoutScheme = if (httpsUrl.startsWith("https://", ignoreCase = true)) {
            httpsUrl.substring(8)
        } else {
            httpsUrl
        }
        return withoutScheme.trimEnd('/')
    }

    private fun isSafePrintableAscii(value: String): Boolean = value.all { ch ->
        ch in '\u0021'..'\u007E' && ch !in FORBIDDEN_URL_CHARS
    }

    private fun containsEncodedControlByte(value: String): Boolean {
        var i = 0
        while (i + 2 < value.length) {
            if (value[i] == '%') {
                val hi = hexValue(value[i + 1])
                val lo = hexValue(value[i + 2])
                if (hi >= 0 && lo >= 0) {
                    val decoded = (hi shl 4) or lo
                    if (decoded <= 0x1F || decoded == 0x7F) return true
                    i += 3
                    continue
                }
            }
            i += 1
        }
        return false
    }

    private fun hexValue(ch: Char): Int = when (ch) {
        in '0'..'9' -> ch - '0'
        in 'a'..'f' -> ch - 'a' + 10
        in 'A'..'F' -> ch - 'A' + 10
        else -> -1
    }

    private fun isValidDnsHost(host: String): Boolean {
        if (host.length !in 1..253) return false
        val labels = host.split('.')
        if (labels.size < 2) return false
        for (label in labels) {
            if (label.length !in 1..63) return false
            if (!isAsciiAlnum(label.first()) || !isAsciiAlnum(label.last())) return false
            if (!label.all { isAsciiAlnum(it) || it == '-' }) return false
        }
        val tld = labels.last()
        if (tld.length < 2 || tld.all { it in '0'..'9' }) return false
        return true
    }

    private fun isAsciiAlnum(ch: Char): Boolean = ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9'
}
