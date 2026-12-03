package com.jarvis.assistant.automation.intelligence

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Browser
import com.jarvis.assistant.automation.phone.DomainNormalizer
import com.jarvis.assistant.util.ActivityLauncherHelper
import java.net.URLEncoder
import java.util.Locale

data class WebsiteTarget(
    val url: String,
    val title: String,
    val isVerifiedOfficial: Boolean,
    val isPlayStore: Boolean = false,
    val isGoogleSearch: Boolean = false
)

interface BrowserLaunchDriver {
    fun openUrl(url: String, preferCustomTabs: Boolean = false): Boolean
    fun openPlayStore(packageName: String?, fallbackQuery: String?): Boolean
}

class AndroidBrowserLaunchDriver(private val context: Context) : BrowserLaunchDriver {
    override fun openUrl(url: String, preferCustomTabs: Boolean): Boolean {
        val uri = Uri.parse(url)
        val chromeIntent = Intent(Intent.ACTION_VIEW, uri).apply {
            setPackage("com.android.chrome")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(Browser.EXTRA_APPLICATION_ID, context.packageName)
            putExtra("com.android.browser.application_id", context.packageName)
            if (preferCustomTabs) {
                putExtras(Bundle().apply {
                    putBinder("android.support.customtabs.extra.SESSION", null)
                })
            }
        }
        if (ActivityLauncherHelper.startActivitySafely(context, chromeIntent)) {
            return true
        }
        val fallbackIntent = Intent(Intent.ACTION_VIEW, uri).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(Browser.EXTRA_APPLICATION_ID, context.packageName)
        }
        return ActivityLauncherHelper.startActivitySafely(context, fallbackIntent)
    }

    override fun openPlayStore(packageName: String?, fallbackQuery: String?): Boolean {
        val marketUri = WebsiteResolver.buildPlayStoreMarketUri(packageName, fallbackQuery)
        val marketIntent = Intent(Intent.ACTION_VIEW, Uri.parse(marketUri)).apply {
            setPackage("com.android.vending")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (ActivityLauncherHelper.startActivitySafely(context, marketIntent)) {
            return true
        }
        val webUrl = WebsiteResolver.buildPlayStoreWebUrl(packageName, fallbackQuery)
        return openUrl(webUrl, preferCustomTabs = false)
    }
}

/**
 * Resolves explicit websites, verified official app websites, and Play Store listings.
 * Never fabricates domains for unknown apps and avoids unnecessary Google Search fallbacks.
 */
object WebsiteResolver {

    private val VERIFIED_WEB_ONLY_PLATFORMS: Map<String, WebsiteTarget> = mapOf(
        "googleflow" to WebsiteTarget("https://labs.google/flow", "Google Flow", true),
        "flow" to WebsiteTarget("https://labs.google/flow", "Google Flow", true),
        "vercel" to WebsiteTarget("https://vercel.com", "Vercel", true),
        "21stdev" to WebsiteTarget("https://21st.dev", "21st.dev", true),
        "runway" to WebsiteTarget("https://runwayml.com", "Runway", true),
        "pika" to WebsiteTarget("https://pika.art", "Pika", true),
        "midjourney" to WebsiteTarget("https://www.midjourney.com", "Midjourney", true),
        "luma" to WebsiteTarget("https://lumalabs.ai", "Luma", true),
        "kling" to WebsiteTarget("https://klingai.com", "Kling AI", true),
        "elevenlabs" to WebsiteTarget("https://elevenlabs.io", "ElevenLabs", true),
        "suno" to WebsiteTarget("https://suno.com", "Suno", true),
        "huggingface" to WebsiteTarget("https://huggingface.co", "Hugging Face", true),
        "stackoverflow" to WebsiteTarget("https://stackoverflow.com", "Stack Overflow", true),
        "wikipedia" to WebsiteTarget("https://www.wikipedia.org", "Wikipedia", true),
        "firebase" to WebsiteTarget("https://firebase.google.com", "Firebase", true)
    )

    private val EXPLICIT_DOMAIN_REGEX = Regex(
        """^(?:https?://)?(?:www\.)?[a-zA-Z0-9-]+(?:\.[a-zA-Z0-9-]+)+(?:/[^\s]*)?$""",
        RegexOption.IGNORE_CASE
    )

    fun resolveExplicitWebsite(rawInput: String): WebsiteTarget? {
        val cleaned = rawInput.trim()
            .replace(Regex("(?i)^(open|launch|visit|go to|browse|খোলো|ওপেন করো|দেখাও)\\s+"), "")
            .replace(Regex("(?i)^(website|site|web|ওয়েবসাইট|সাইট)\\s+"), "")
            .replace(Regex("(?i)\\s+(website|site|web|in browser|in chrome|ওয়েবসাইট|সাইট|ব্রাউজারে)$"), "")
            .replace(Regex("\\s+dot\\s+", RegexOption.IGNORE_CASE), ".")
            .trim()
        if (cleaned.isBlank()) return null

        // Direct URL or valid domain typed/spoken explicitly
        if (cleaned.startsWith("http://", true) || cleaned.startsWith("https://", true) ||
            (EXPLICIT_DOMAIN_REGEX.matches(cleaned) && cleaned.contains("."))
        ) {
            val normalized = DomainNormalizer.normalizeToUrl(cleaned)
            return WebsiteTarget(url = normalized, title = cleaned, isVerifiedOfficial = true)
        }

        // Verified web-only platform
        val normKey = AppAliasResolver.normalizeToken(cleaned)
        VERIFIED_WEB_ONLY_PLATFORMS[normKey]?.let { return it }

        // Verified official website of a known catalog app
        AppAliasResolver.lookupKnownCatalog(cleaned)?.let { entry ->
            val url = entry.verifiedWebsiteUrl
            if (!url.isNullOrBlank()) {
                return WebsiteTarget(url = url, title = entry.displayName, isVerifiedOfficial = true)
            }
        }

        return null
    }

    /**
     * Returns ONLY a verified official website for an app (never fabricates "<name>.com").
     */
    fun resolveVerifiedOfficialWebsiteForApp(appQueryOrPackage: String): WebsiteTarget? {
        val normKey = AppAliasResolver.normalizeToken(appQueryOrPackage)
        VERIFIED_WEB_ONLY_PLATFORMS[normKey]?.let { return it }

        val catalog = AppAliasResolver.knownPackageCatalog()[appQueryOrPackage]
            ?: AppAliasResolver.lookupKnownCatalog(appQueryOrPackage)
        val url = catalog?.verifiedWebsiteUrl ?: return null
        return WebsiteTarget(
            url = url,
            title = catalog.displayName,
            isVerifiedOfficial = true
        )
    }

    fun buildPlayStoreMarketUri(packageName: String?, fallbackQuery: String?): String {
        return if (!packageName.isNullOrBlank()) {
            "market://details?id=${URLEncoder.encode(packageName, "UTF-8")}"
        } else {
            val q = URLEncoder.encode((fallbackQuery ?: "").trim(), "UTF-8")
            "market://search?q=$q&c=apps"
        }
    }

    fun buildPlayStoreWebUrl(packageName: String?, fallbackQuery: String?): String {
        return if (!packageName.isNullOrBlank()) {
            "https://play.google.com/store/apps/details?id=${URLEncoder.encode(packageName, "UTF-8")}"
        } else {
            val q = URLEncoder.encode((fallbackQuery ?: "").trim(), "UTF-8")
            "https://play.google.com/store/search?q=$q&c=apps"
        }
    }

    fun buildGoogleSearchUrl(query: String): String {
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        return "https://www.google.com/search?q=$encoded"
    }
}
