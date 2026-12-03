package com.jarvis.assistant.automation

import com.jarvis.assistant.security.DomainValidator
import java.util.Locale

enum class NavigationDecision {
    ALLOW,
    BLOCK_AD_REDIRECT,
    BLOCK_UNSAFE_SCHEME,
    HANDOVER_OAUTH
}

/**
 * Guards against ad pop-ups, malicious redirects, unsafe URI schemes, and back-button loops.
 */
class AdNavigationHandler {

    private val adDomainTokens = listOf(
        "doubleclick.net",
        "googlesyndication.com",
        "googleadservices.com",
        "adservice.google",
        "popads.net",
        "popcash.net",
        "propellerads.com",
        "adsterra.com",
        "highperformanceformat.com",
        "profitableratecpm.com",
        "onclickalgo.com",
        "exoclick.com",
        "juicyads.com",
        "trafficjunky",
        "taboola.com",
        "outbrain.com",
        "mgid.com",
        "revcontent.com",
        "adnxs.com",
        "criteo.com",
        "rubiconproject.com",
        "pubmatic.com",
        "openx.net",
        "tapad.com",
        "mc.yandex.ru",
        "analytics.tiktok.com"
    )

    private val trackingPathHints = listOf(
        "/pagead/",
        "/aclk?",
        "/adsid/",
        "/popunder",
        "/afu.php",
        "/redirect/ad"
    )

    private val backHistoryStack = ArrayDeque<String>()
    private val seenRedirectCounts = HashMap<String, Int>()

    fun recordNavigation(url: String) {
        val clean = url.trim()
        if (clean.isEmpty() || !DomainValidator.isSafeHttpUrl(clean)) return
        if (backHistoryStack.lastOrNull() != clean) {
            backHistoryStack.addLast(clean)
            while (backHistoryStack.size > 30) {
                backHistoryStack.removeFirst()
            }
        }
    }

    fun evaluateTopLevelNavigation(
        currentUrl: String?,
        targetUrl: String?,
        isRedirect: Boolean,
        hasUserGesture: Boolean
    ): NavigationDecision {
        val target = targetUrl?.trim().orEmpty()
        if (target.isEmpty()) return NavigationDecision.BLOCK_UNSAFE_SCHEME

        if (DomainValidator.isBlockedNavigationScheme(target)) {
            return NavigationDecision.BLOCK_UNSAFE_SCHEME
        }

        if (DomainValidator.isGoogleOAuthUrl(target)) {
            return NavigationDecision.HANDOVER_OAUTH
        }

        if (DomainValidator.isEssentialAuthOrCaptchaHost(target)) {
            return NavigationDecision.ALLOW
        }

        if (isKnownAdUrl(target)) {
            return NavigationDecision.BLOCK_AD_REDIRECT
        }

        // Unsolicited automatic cross-origin redirect chains (>2 bounces to off-origin hosts without user gesture)
        if (!hasUserGesture && isRedirect && currentUrl != null &&
            !DomainValidator.isSameOriginOrSubdomain(currentUrl, target)
        ) {
            val host = DomainValidator.extractHost(target) ?: return NavigationDecision.BLOCK_AD_REDIRECT
            val count = (seenRedirectCounts[host] ?: 0) + 1
            seenRedirectCounts[host] = count
            if (count >= 3 && !DomainValidator.isEssentialAuthOrCaptchaHost(target)) {
                return NavigationDecision.BLOCK_AD_REDIRECT
            }
        }

        return NavigationDecision.ALLOW
    }

    fun isKnownAdUrl(rawUrl: String?): Boolean {
        val lower = rawUrl?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (lower.isEmpty()) return false
        val host = DomainValidator.extractHost(lower).orEmpty()
        if (adDomainTokens.any { token -> host == token || host.endsWith(".$token") || host.contains(token) }) {
            return true
        }
        return trackingPathHints.any { hint -> lower.contains(hint) }
    }

    /**
     * Evaluates whether a pop-up window requested via WebChromeClient.onCreateWindow is legitimate
     * (e.g., OAuth window or same-origin modal) vs an ad pop-under.
     */
    fun shouldAllowPopupWindow(
        currentUrl: String?,
        targetHintUrl: String?,
        isUserGesture: Boolean
    ): Boolean {
        val target = targetHintUrl?.trim().orEmpty()
        if (target.isEmpty()) return false
        if (DomainValidator.isBlockedNavigationScheme(target)) return false
        if (isKnownAdUrl(target)) return false
        if (DomainValidator.isGoogleOAuthUrl(target) || DomainValidator.isEssentialAuthOrCaptchaHost(target)) {
            return true
        }
        return isUserGesture && DomainValidator.isSameOriginOrSubdomain(currentUrl, target)
    }

    /**
     * Picks the best safe back target if going back 1 step would trap the user in an ad bounce URL.
     */
    fun findSafeBackTarget(currentUrl: String?): String? {
        if (backHistoryStack.isEmpty()) return null
        val currentOrigin = DomainValidator.extractOrigin(currentUrl)
        // Walk backward past current URL and any ad/redirect bounce URLs
        val list = backHistoryStack.toList()
        for (i in list.size - 2 downTo 0) {
            val candidate = list[i]
            if (!isKnownAdUrl(candidate) &&
                DomainValidator.extractOrigin(candidate) != currentOrigin
            ) {
                return candidate
            }
        }
        return list.getOrNull(list.size - 2)?.takeIf { !isKnownAdUrl(it) }
    }

    fun reset() {
        backHistoryStack.clear()
        seenRedirectCounts.clear()
    }
}
