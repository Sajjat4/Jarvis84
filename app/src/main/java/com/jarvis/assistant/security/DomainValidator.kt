package com.jarvis.assistant.security

import java.net.URI
import java.util.Locale

/**
 * Strict URL, origin, scheme, and OAuth host validation for JARVIS Smart Browser.
 * Prevents credential leakage across redirects, subdomains, or unsafe URL schemes.
 */
object DomainValidator {

    private val GOOGLE_OAUTH_HOSTS = setOf(
        "accounts.google.com",
        "accounts.youtube.com",
        "oauth2.googleapis.com",
        "apis.google.com"
    )

    private val SAFE_SCHEMES = setOf("http", "https")

    private val BLOCKED_SCHEMES = setOf(
        "javascript",
        "vbscript",
        "data",
        "file",
        "content",
        "intent",
        "market"
    )

    private val ESSENTIAL_AUTH_AND_CAPTCHA_HOSTS = setOf(
        "accounts.google.com",
        "apis.google.com",
        "accounts.youtube.com",
        "oauth2.googleapis.com",
        "www.google.com",
        "google.com",
        "www.gstatic.com",
        "gstatic.com",
        "www.recaptcha.net",
        "recaptcha.net",
        "hcaptcha.com",
        "js.hcaptcha.com",
        "newassets.hcaptcha.com",
        "challenges.cloudflare.com",
        "appleid.apple.com",
        "github.com",
        "login.microsoftonline.com"
    )

    fun isSafeHttpUrl(rawUrl: String?): Boolean {
        val trimmed = rawUrl?.trim().orEmpty()
        if (trimmed.isEmpty()) return false
        val uri = parseUri(trimmed) ?: return false
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
        if (scheme !in SAFE_SCHEMES) return false
        if (!uri.userInfo.isNullOrBlank()) return false
        val host = uri.host?.lowercase(Locale.ROOT)?.trim('.') ?: return false
        return host.isNotBlank() && !host.contains(' ')
    }

    fun extractOrigin(rawUrl: String?): String? {
        val trimmed = rawUrl?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val uri = parseUri(trimmed) ?: return null
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
        if (scheme !in SAFE_SCHEMES) return null
        val host = uri.host?.lowercase(Locale.ROOT)?.trim('.') ?: return null
        if (host.isBlank()) return null
        val port = effectivePort(scheme, uri.port)
        val defaultPort = if (scheme == "https") 443 else 80
        return if (port == defaultPort) {
            "$scheme://$host"
        } else {
            "$scheme://$host:$port"
        }
    }

    fun extractHost(rawUrl: String?): String? {
        val uri = parseUri(rawUrl?.trim().orEmpty()) ?: return null
        return uri.host?.lowercase(Locale.ROOT)?.trim('.')?.takeIf { it.isNotBlank() }
    }

    fun extractDisplayDomain(rawUrl: String?): String {
        val origin = extractOrigin(rawUrl) ?: return rawUrl?.trim().orEmpty()
        return origin.removePrefix("https://").removePrefix("http://")
    }

    /**
     * Exact scheme + host + effective port equality check.
     * Rejects mismatched schemes (http vs https), subdomains, and different ports.
     */
    fun isExactOriginMatch(expectedOriginOrUrl: String?, currentUrl: String?): Boolean {
        val left = extractOrigin(expectedOriginOrUrl) ?: return false
        val right = extractOrigin(currentUrl) ?: return false
        return left.equals(right, ignoreCase = false)
    }

    fun isSameOriginOrSubdomain(baseUrl: String?, candidateUrl: String?): Boolean {
        val baseHost = extractHost(baseUrl) ?: return false
        val candHost = extractHost(candidateUrl) ?: return false
        return candHost == baseHost || candHost.endsWith(".$baseHost")
    }

    fun isGoogleOAuthUrl(rawUrl: String?): Boolean {
        val trimmed = rawUrl?.trim().orEmpty()
        if (trimmed.isEmpty()) return false
        val uri = parseUri(trimmed) ?: return false
        val host = uri.host?.lowercase(Locale.ROOT)?.trim('.') ?: return false
        if (host in GOOGLE_OAUTH_HOSTS) return true
        val path = uri.path?.lowercase(Locale.ROOT).orEmpty()
        return (host == "google.com" || host == "www.google.com") &&
            (path.contains("/o/oauth2") || path.contains("/signin") || path.contains("/accountchooser"))
    }

    fun isEssentialAuthOrCaptchaHost(rawUrl: String?): Boolean {
        val host = extractHost(rawUrl) ?: return false
        return ESSENTIAL_AUTH_AND_CAPTCHA_HOSTS.any { essential ->
            host == essential || host.endsWith(".$essential")
        }
    }

    fun isBlockedNavigationScheme(rawUrl: String?): Boolean {
        val trimmed = rawUrl?.trim().orEmpty()
        if (trimmed.isEmpty()) return true
        val colonIdx = trimmed.indexOf(':')
        if (colonIdx <= 0) return false
        val scheme = trimmed.substring(0, colonIdx).lowercase(Locale.ROOT)
        return scheme in BLOCKED_SCHEMES || scheme !in SAFE_SCHEMES
    }

    fun normalizeUserInputToUrl(rawInput: String): String {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return "https://www.google.com"
        if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) {
            return if (isSafeHttpUrl(trimmed)) trimmed else "https://www.google.com"
        }
        val looksLikeDomain = !trimmed.contains(' ') &&
            trimmed.contains('.') &&
            !trimmed.startsWith('.') &&
            !trimmed.endsWith('.')
        if (looksLikeDomain) {
            val candidate = "https://$trimmed"
            if (isSafeHttpUrl(candidate)) return candidate
        }
        val encoded = java.net.URLEncoder.encode(trimmed, "UTF-8")
        return "https://www.google.com/search?q=$encoded"
    }

    private fun effectivePort(scheme: String, port: Int): Int {
        if (port > 0) return port
        return if (scheme == "https") 443 else 80
    }

    private fun parseUri(raw: String): URI? {
        if (raw.isBlank()) return null
        return try {
            URI(raw)
        } catch (_: Exception) {
            null
        }
    }
}
