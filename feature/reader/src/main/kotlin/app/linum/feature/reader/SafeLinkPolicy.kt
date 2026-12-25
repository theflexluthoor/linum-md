package app.linum.feature.reader

import java.util.Locale

/**
 * Security classification for tapped Markdown links before dispatching Android `Intent`s.
 */
sealed interface SafeLinkAction {
    /** Verified `https://` or `http://` web URL. */
    data class ExternalWeb(val url: String) : SafeLinkAction

    /** Verified `mailto:` email URI. */
    data class Email(val mailtoUrl: String) : SafeLinkAction

    /** In-document `#heading-slug` jump. */
    data class HeadingAnchor(val slug: String) : SafeLinkAction

    /** Disallowed or malformed link scheme (`javascript:`, `file:`, `content:`, `intent:`, etc.). */
    data class Blocked(val rawTarget: String) : SafeLinkAction
}

/**
 * Enforces the Reader link trust boundary (`docs/ARCHITECTURE.md` / `linum-parser`):
 * strictly allowlists `https`, `http`, `mailto`, and `#anchor` links, blocking all other schemes,
 * control characters, embedded whitespace, authority confusion, and header injection sequences.
 */
object SafeLinkPolicy {
    fun classify(rawTarget: String): SafeLinkAction {
        val trimmed = rawTarget.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isISOControl() }) {
            return SafeLinkAction.Blocked(rawTarget)
        }
        if (trimmed.startsWith('#')) {
            val slug = trimmed.substring(1).trim()
            return if (slug.isNotEmpty()) {
                SafeLinkAction.HeadingAnchor(slug)
            } else {
                SafeLinkAction.Blocked(rawTarget)
            }
        }
        if (trimmed.any { it.isWhitespace() } || containsPercentEncodedControl(trimmed)) {
            return SafeLinkAction.Blocked(rawTarget)
        }
        val colonIdx = trimmed.indexOf(':')
        if (colonIdx <= 0) {
            return SafeLinkAction.Blocked(rawTarget)
        }
        val scheme = trimmed.substring(0, colonIdx).lowercase(Locale.ROOT)
        return when (scheme) {
            "https", "http" -> classifyHttp(rawTarget, scheme, trimmed.substring(colonIdx + 1))
            "mailto" -> classifyMailto(rawTarget, trimmed.substring(colonIdx + 1))
            else -> SafeLinkAction.Blocked(rawTarget)
        }
    }

    private fun classifyHttp(rawTarget: String, scheme: String, afterScheme: String): SafeLinkAction {
        if (!afterScheme.startsWith("//")) return SafeLinkAction.Blocked(rawTarget)
        val remainder = afterScheme.substring(2)
        if (remainder.isEmpty()) return SafeLinkAction.Blocked(rawTarget)

        val authorityEnd = remainder.indexOfAny(charArrayOf('/', '?', '#')).let {
            if (it >= 0) it else remainder.length
        }
        val authority = remainder.substring(0, authorityEnd)
        val pathPart = remainder.substring(authorityEnd).substringBefore('?').substringBefore('#')
        if (authority.isEmpty() || '\\' in authority || '@' in authority || '\\' in pathPart) {
            return SafeLinkAction.Blocked(rawTarget)
        }
        if (!isValidHostPort(authority)) {
            return SafeLinkAction.Blocked(rawTarget)
        }
        return SafeLinkAction.ExternalWeb("$scheme:$afterScheme")
    }

    private fun isValidHostPort(authority: String): Boolean {
        if (authority.startsWith('[')) {
            val closeIdx = authority.indexOf(']')
            if (closeIdx <= 1) return false
            val ipv6 = authority.substring(1, closeIdx)
            if (':' !in ipv6 || ipv6.any { ch -> ch != ':' && ch != '.' && !isAsciiHex(ch) }) {
                return false
            }
            val tail = authority.substring(closeIdx + 1)
            return tail.isEmpty() || (tail.startsWith(':') && isValidPort(tail.substring(1)))
        }

        val colonIdx = authority.indexOf(':')
        val host: String
        if (colonIdx >= 0) {
            if (authority.indexOf(':', colonIdx + 1) >= 0) return false
            host = authority.substring(0, colonIdx)
            if (!isValidPort(authority.substring(colonIdx + 1))) return false
        } else {
            host = authority
        }

        if (host.isEmpty() || host.startsWith('.') || host.endsWith('.') || host.contains("..")) {
            return false
        }
        if (host.startsWith('-') || host.endsWith('-')) return false
        var hasAlnum = false
        for (ch in host) {
            when {
                ch.isLetterOrDigit() -> hasAlnum = true
                ch == '.' || ch == '-' -> Unit
                else -> return false
            }
        }
        return hasAlnum
    }

    private fun isValidPort(port: String): Boolean {
        if (port.isEmpty() || port.length > 5 || port.any { it !in '0'..'9' }) return false
        val num = port.toIntOrNull() ?: return false
        return num in 1..65_535
    }

    private fun classifyMailto(rawTarget: String, rest: String): SafeLinkAction {
        if (rest.isEmpty()) return SafeLinkAction.Blocked(rawTarget)
        val addr = rest.substringBefore('?')
        val atIdx = addr.indexOf('@')
        if (atIdx <= 0 || addr.indexOf('@', atIdx + 1) >= 0) {
            return SafeLinkAction.Blocked(rawTarget)
        }
        val local = addr.substring(0, atIdx)
        val domain = addr.substring(atIdx + 1)
        if (local.isEmpty() || domain.isEmpty()) return SafeLinkAction.Blocked(rawTarget)
        if (local.any { it in DISALLOWED_MAILTO_CHARS } || domain.any { it in DISALLOWED_MAILTO_CHARS }) {
            return SafeLinkAction.Blocked(rawTarget)
        }
        if (domain.startsWith('.') || domain.endsWith('.') || domain.contains("..") ||
            !domain.any { it.isLetterOrDigit() }
        ) {
            return SafeLinkAction.Blocked(rawTarget)
        }
        return SafeLinkAction.Email("mailto:$rest")
    }

    private fun containsPercentEncodedControl(value: String): Boolean {
        var i = 0
        while (i + 2 < value.length) {
            if (value[i] == '%') {
                val hi = hexValue(value[i + 1])
                val lo = hexValue(value[i + 2])
                if (hi >= 0 && lo >= 0) {
                    val decoded = (hi shl 4) or lo
                    if (decoded <= 0x1F || decoded == 0x7F) {
                        return true
                    }
                    i += 3
                    continue
                }
            }
            i += 1
        }
        return false
    }

    private fun isAsciiHex(ch: Char): Boolean = hexValue(ch) >= 0

    private fun hexValue(ch: Char): Int = when (ch) {
        in '0'..'9' -> ch - '0'
        in 'a'..'f' -> ch - 'a' + 10
        in 'A'..'F' -> ch - 'A' + 10
        else -> -1
    }

    private const val DISALLOWED_MAILTO_CHARS: String = "\\<>,;"
}
