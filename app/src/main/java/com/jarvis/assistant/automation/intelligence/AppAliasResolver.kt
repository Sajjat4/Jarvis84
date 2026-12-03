package com.jarvis.assistant.automation.intelligence

import com.jarvis.assistant.data.appintelligence.InstalledAppRecord
import java.text.Normalizer
import java.util.Locale
import kotlin.math.min

data class KnownAppCatalogEntry(
    val packageName: String,
    val displayName: String,
    val verifiedWebsiteUrl: String? = null,
    val aliases: List<String> = emptyList(),
    val supportsAppLinks: Boolean = false
)

sealed class AppResolutionResult {
    data class ExactMatch(val record: InstalledAppRecord, val matchType: String = "EXACT") : AppResolutionResult()
    data class AliasMatch(val record: InstalledAppRecord, val matchedAlias: String) : AppResolutionResult()
    data class FuzzyMatch(val record: InstalledAppRecord, val similarity: Float) : AppResolutionResult()
    data class DisabledApp(val record: InstalledAppRecord, val matchType: String = "DISABLED") : AppResolutionResult()
    data class DisambiguationRequired(val query: String, val candidates: List<InstalledAppRecord>) : AppResolutionResult()
    data class NotInstalled(
        val query: String,
        val canonicalName: String,
        val knownPackageId: String?,
        val verifiedWebsiteUrl: String?
    ) : AppResolutionResult()
}

/**
 * Resolves spoken/typed app references in English, Bengali script, Banglish,
 * abbreviations, and typo-tolerant fuzzy variants against the installed app registry
 * and a verified catalog of well-known apps.
 */
object AppAliasResolver {

    private val VERIFIED_CATALOG: List<KnownAppCatalogEntry> = listOf(
        KnownAppCatalogEntry(
            packageName = "com.openai.chatgpt",
            displayName = "ChatGPT",
            verifiedWebsiteUrl = "https://chatgpt.com",
            aliases = listOf("chatgpt", "chat gpt", "gpt", "openai", "open ai", "চ্যাটজিপিটি", "চেটজিপিটি", "চ্যাট জিপিটি", "জিপিটি", "চ্যাটগিপিটি"),
            supportsAppLinks = true
        ),
        KnownAppCatalogEntry(
            packageName = "com.google.android.apps.bard",
            displayName = "Gemini",
            verifiedWebsiteUrl = "https://gemini.google.com",
            aliases = listOf("gemini", "google gemini", "bard", "জেমিনি", "গুগল জেমিনি", "বার্ড"),
            supportsAppLinks = true
        ),
        KnownAppCatalogEntry(
            packageName = "com.anthropic.claude",
            displayName = "Claude",
            verifiedWebsiteUrl = "https://claude.ai",
            aliases = listOf("claude", "claude ai", "ক্লড", "ক্লড এআই"),
            supportsAppLinks = true
        ),
        KnownAppCatalogEntry(
            packageName = "ai.perplexity.app.android",
            displayName = "Perplexity",
            verifiedWebsiteUrl = "https://www.perplexity.ai",
            aliases = listOf("perplexity", "পারপ্লেক্সিটি"),
            supportsAppLinks = true
        ),
        KnownAppCatalogEntry(
            packageName = "com.whatsapp",
            displayName = "WhatsApp",
            verifiedWebsiteUrl = "https://web.whatsapp.com",
            aliases = listOf("whatsapp", "whats app", "wa", "whatapp", "whatspp", "whtsapp", "wtsp", "হোয়াটসঅ্যাপ", "হোয়াটসঅ্যাপ", "হোয়াটসাপ", "হোয়াটসাপ", "ওয়াটসঅ্যাপ", "হোয়াটস অ্যাপ", "হোয়াটস অ্যাপ"),
            supportsAppLinks = true
        ),
        KnownAppCatalogEntry(
            packageName = "com.whatsapp.w4b",
            displayName = "WhatsApp Business",
            verifiedWebsiteUrl = "https://web.whatsapp.com",
            aliases = listOf("whatsapp business", "wa business", "হোয়াটসঅ্যাপ বিজনেস"),
            supportsAppLinks = true
        ),
        KnownAppCatalogEntry(
            packageName = "com.google.android.youtube",
            displayName = "YouTube",
            verifiedWebsiteUrl = "https://www.youtube.com",
            aliases = listOf("youtube", "you tube", "yt", "utube", "youtbe", "ytb", "ইউটিউব", "ইউটুব", "ইউ টিউব", "ওয়াইটি"),
            supportsAppLinks = true
        ),
        KnownAppCatalogEntry(
            packageName = "com.google.android.apps.youtube.music",
            displayName = "YouTube Music",
            verifiedWebsiteUrl = "https://music.youtube.com",
            aliases = listOf("youtube music", "yt music", "ইউটিউব মিউজিক"),
            supportsAppLinks = true
        ),
        KnownAppCatalogEntry(
            packageName = "com.facebook.katana",
            displayName = "Facebook",
            verifiedWebsiteUrl = "https://www.facebook.com",
            aliases = listOf("facebook", "face book", "fb", "ফেসবুক", "ফেস বুক", "এফবি"),
            supportsAppLinks = true
        ),
        KnownAppCatalogEntry(
            packageName = "com.facebook.lite",
            displayName = "Facebook Lite",
            verifiedWebsiteUrl = "https://www.facebook.com",
            aliases = listOf("facebook lite", "fb lite", "ফেসবুক লাইট")
        ),
        KnownAppCatalogEntry(
            packageName = "com.facebook.orca",
            displayName = "Messenger",
            verifiedWebsiteUrl = "https://www.messenger.com",
            aliases = listOf("messenger", "fb messenger", "facebook messenger", "msg", "মেসেঞ্জার", "মেসেনজার", "ম্যাসেঞ্জার")
        ),
        KnownAppCatalogEntry(
            packageName = "com.instagram.android",
            displayName = "Instagram",
            verifiedWebsiteUrl = "https://www.instagram.com",
            aliases = listOf("instagram", "insta", "ig", "instagrm", "ইনস্টাগ্রাম", "ইন্সটাগ্রাম", "ইনস্টা"),
            supportsAppLinks = true
        ),
        KnownAppCatalogEntry(
            packageName = "org.telegram.messenger",
            displayName = "Telegram",
            verifiedWebsiteUrl = "https://web.telegram.org",
            aliases = listOf("telegram", "tg", "telgram", "টেলিগ্রাম", "টেলি"),
            supportsAppLinks = true
        ),
        KnownAppCatalogEntry(
            packageName = "com.android.chrome",
            displayName = "Chrome",
            verifiedWebsiteUrl = "https://www.google.com",
            aliases = listOf("chrome", "google chrome", "browser", "ক্রোম", "গুগল ক্রোম", "ব্রাউজার")
        ),
        KnownAppCatalogEntry(
            packageName = "com.google.android.gm",
            displayName = "Gmail",
            verifiedWebsiteUrl = "https://mail.google.com",
            aliases = listOf("gmail", "g mail", "google mail", "email", "mail", "জিমেইল", "ইমেইল", "মেইল"),
            supportsAppLinks = true
        ),
        KnownAppCatalogEntry(
            packageName = "com.google.android.apps.maps",
            displayName = "Maps",
            verifiedWebsiteUrl = "https://maps.google.com",
            aliases = listOf("maps", "google maps", "map", "ম্যাপস", "গুগল ম্যাপস", "ম্যাপ"),
            supportsAppLinks = true
        ),
        KnownAppCatalogEntry(
            packageName = "com.android.vending",
            displayName = "Google Play Store",
            verifiedWebsiteUrl = "https://play.google.com/store",
            aliases = listOf("play store", "playstore", "google play", "google play store", "প্লে স্টোর", "গুগল প্লে স্টোর")
        ),
        KnownAppCatalogEntry(
            packageName = "com.google.android.apps.nbu.paisa.user",
            displayName = "Google Pay",
            verifiedWebsiteUrl = "https://pay.google.com",
            aliases = listOf("google pay", "gpay", "g pay", "জিপে", "গুগল পে")
        ),
        KnownAppCatalogEntry(
            packageName = "com.bKash.customerapp",
            displayName = "bKash",
            verifiedWebsiteUrl = "https://www.bkash.com",
            aliases = listOf("bkash", "b kash", "বিকাশ", "বিকাশ অ্যাপ")
        ),
        KnownAppCatalogEntry(
            packageName = "com.konasl.nagad",
            displayName = "Nagad",
            verifiedWebsiteUrl = "https://nagad.com.bd",
            aliases = listOf("nagad", "নগদ", "নগদ অ্যাপ")
        ),
        KnownAppCatalogEntry(
            packageName = "com.dbbl.nexus.pay",
            displayName = "Rocket",
            verifiedWebsiteUrl = "https://www.dutchbanglabank.com/rocket/rocket.html",
            aliases = listOf("rocket", "রকেট")
        ),
        KnownAppCatalogEntry(
            packageName = "com.spotify.music",
            displayName = "Spotify",
            verifiedWebsiteUrl = "https://open.spotify.com",
            aliases = listOf("spotify", "spotfy", "স্পটিফাই", "স্পোটিফাই"),
            supportsAppLinks = true
        ),
        KnownAppCatalogEntry(
            packageName = "com.netflix.mediaclient",
            displayName = "Netflix",
            verifiedWebsiteUrl = "https://www.netflix.com",
            aliases = listOf("netflix", "নেটফ্লিক্স"),
            supportsAppLinks = true
        ),
        KnownAppCatalogEntry(
            packageName = "com.canva.editor",
            displayName = "Canva",
            verifiedWebsiteUrl = "https://www.canva.com",
            aliases = listOf("canva", "ক্যানভা")
        ),
        KnownAppCatalogEntry(
            packageName = "com.github.android",
            displayName = "GitHub",
            verifiedWebsiteUrl = "https://github.com",
            aliases = listOf("github", "git hub", "গিটহাব"),
            supportsAppLinks = true
        ),
        KnownAppCatalogEntry(
            packageName = "com.linkedin.android",
            displayName = "LinkedIn",
            verifiedWebsiteUrl = "https://www.linkedin.com",
            aliases = listOf("linkedin", "linked in", "লিংকডইন"),
            supportsAppLinks = true
        ),
        KnownAppCatalogEntry(
            packageName = "com.twitter.android",
            displayName = "X",
            verifiedWebsiteUrl = "https://x.com",
            aliases = listOf("twitter", "x", "টুইটার", "এক্স"),
            supportsAppLinks = true
        ),
        KnownAppCatalogEntry(
            packageName = "com.snapchat.android",
            displayName = "Snapchat",
            verifiedWebsiteUrl = "https://www.snapchat.com",
            aliases = listOf("snapchat", "snap", "স্ন্যাপচ্যাট")
        ),
        KnownAppCatalogEntry(
            packageName = "com.discord",
            displayName = "Discord",
            verifiedWebsiteUrl = "https://discord.com",
            aliases = listOf("discord", "ডিসকর্ড"),
            supportsAppLinks = true
        ),
        KnownAppCatalogEntry(
            packageName = "com.google.android.apps.photos",
            displayName = "Google Photos",
            verifiedWebsiteUrl = "https://photos.google.com",
            aliases = listOf("photos", "google photos", "gallery", "ফটোজ", "গ্যালারি", "ছবি")
        ),
        KnownAppCatalogEntry(
            packageName = "com.google.android.apps.docs",
            displayName = "Google Drive",
            verifiedWebsiteUrl = "https://drive.google.com",
            aliases = listOf("drive", "google drive", "gdrive", "ড্রাইভ", "গুগল ড্রাইভ")
        ),
        KnownAppCatalogEntry(
            packageName = "com.google.android.apps.tachyon",
            displayName = "Google Meet",
            verifiedWebsiteUrl = "https://meet.google.com",
            aliases = listOf("meet", "google meet", "মিট", "গুগল মিট"),
            supportsAppLinks = true
        ),
        KnownAppCatalogEntry(
            packageName = "com.google.android.keep",
            displayName = "Google Keep",
            verifiedWebsiteUrl = "https://keep.google.com",
            aliases = listOf("keep", "google keep", "notes", "কিপ", "নোটস")
        ),
        KnownAppCatalogEntry(
            packageName = "com.google.android.apps.translate",
            displayName = "Google Translate",
            verifiedWebsiteUrl = "https://translate.google.com",
            aliases = listOf("translate", "google translate", "ট্রান্সলেট", "অনুবাদ")
        ),
        KnownAppCatalogEntry(
            packageName = "com.google.android.apps.nbu.files",
            displayName = "Files",
            verifiedWebsiteUrl = null,
            aliases = listOf(
                "files", "files by google", "google files", "google file manager", "file manager",
                "ফাইলস", "ফাইলস বাই গুগল", "গুগল ফাইলস", "গুগল ফাইল ম্যানেজার", "ফাইল ম্যানেজার"
            )
        ),
        KnownAppCatalogEntry(
            packageName = "com.google.android.calculator",
            displayName = "Calculator",
            verifiedWebsiteUrl = null,
            aliases = listOf("calculator", "calc", "ক্যালকুলেটর")
        ),
        KnownAppCatalogEntry(
            packageName = "com.android.settings",
            displayName = "Settings",
            verifiedWebsiteUrl = null,
            aliases = listOf("settings", "setting", "সেটিংস", "সেটিং")
        ),
        KnownAppCatalogEntry(
            packageName = "com.google.android.dialer",
            displayName = "Phone",
            verifiedWebsiteUrl = null,
            aliases = listOf("phone", "dialer", "ফোন", "ডায়ালার")
        ),
        KnownAppCatalogEntry(
            packageName = "com.google.android.apps.messaging",
            displayName = "Messages",
            verifiedWebsiteUrl = "https://messages.google.com",
            aliases = listOf("messages", "sms", "মেসেজ", "মেসেজেস", "এসএমএস")
        ),
        KnownAppCatalogEntry(
            packageName = "com.zhiliaoapp.musically",
            displayName = "TikTok",
            verifiedWebsiteUrl = "https://www.tiktok.com",
            aliases = listOf("tiktok", "tik tok", "টিকটক")
        ),
        KnownAppCatalogEntry(
            packageName = "com.ss.android.ugc.trill",
            displayName = "TikTok",
            verifiedWebsiteUrl = "https://www.tiktok.com",
            aliases = listOf("tiktok", "tik tok", "টিকটক")
        ),
        KnownAppCatalogEntry(
            packageName = "com.microsoft.copilot",
            displayName = "Copilot",
            verifiedWebsiteUrl = "https://copilot.microsoft.com",
            aliases = listOf("copilot", "microsoft copilot", "কোপাইলট")
        ),
        KnownAppCatalogEntry(
            packageName = "notion.id",
            displayName = "Notion",
            verifiedWebsiteUrl = "https://www.notion.so",
            aliases = listOf("notion", "নোশন")
        ),
        KnownAppCatalogEntry(
            packageName = "com.playit.videoplayer",
            displayName = "PLAYit",
            verifiedWebsiteUrl = null,
            aliases = listOf("playit", "play it", "plate", "playit app", "play it app", "প্লে ইট", "প্লে-ইট", "প্লেইট")
        ),
        KnownAppCatalogEntry(
            packageName = "com.snaptube.premium",
            displayName = "Snaptube",
            verifiedWebsiteUrl = null,
            aliases = listOf("snaptube", "snap tube", "snaptube vip", "স্ন্যাপটিউব")
        ),
        KnownAppCatalogEntry(
            packageName = "com.aistudio.jarvis.higqec",
            displayName = "JARVIS",
            verifiedWebsiteUrl = null,
            aliases = listOf("jarvis", "jarvee", "jarvesh", "jarvis app", "জারভিস", "জার্ভিস")
        )
    )

    private val CATALOG_BY_PKG: Map<String, KnownAppCatalogEntry> =
        VERIFIED_CATALOG.associateBy { it.packageName }

    private val ALIAS_TO_CATALOG: Map<String, KnownAppCatalogEntry> by lazy {
        val map = linkedMapOf<String, KnownAppCatalogEntry>()
        for (entry in VERIFIED_CATALOG) {
            map[normalizeToken(entry.displayName)] = entry
            for (alias in entry.aliases) {
                val norm = normalizeToken(alias)
                if (norm.isNotEmpty() && !map.containsKey(norm)) {
                    map[norm] = entry
                }
            }
        }
        map
    }

    /** Standalone Bengali-script -> canonical English alias map for generic apps. */
    private val BENGALI_APP_ALIASES: Map<String, List<String>> = mapOf(
        "চ্যাটজিপিটি" to listOf("chatgpt", "chat gpt"),
        "চেটজিপিটি" to listOf("chatgpt", "chat gpt"),
        "চ্যাট জিপিটি" to listOf("chatgpt", "chat gpt"),
        "চ্যাটগিপিটি" to listOf("chatgpt", "chat gpt"),
        "জিপিটি" to listOf("chatgpt"),
        "ইউটিউব" to listOf("youtube"),
        "ইউটুব" to listOf("youtube"),
        "ইউ টিউব" to listOf("youtube"),
        "হোয়াটসঅ্যাপ" to listOf("whatsapp"),
        "হোয়াটসঅ্যাপ" to listOf("whatsapp"),
        "হোয়াটসাপ" to listOf("whatsapp"),
        "হোয়াটসাপ" to listOf("whatsapp"),
        "ওয়াটসঅ্যাপ" to listOf("whatsapp"),
        "হোয়াটস অ্যাপ" to listOf("whatsapp"),
        "হোয়াটস অ্যাপ" to listOf("whatsapp"),
        "ফেসবুক" to listOf("facebook"),
        "ফেস বুক" to listOf("facebook"),
        "ইনস্টাগ্রাম" to listOf("instagram"),
        "ইন্সটাগ্রাম" to listOf("instagram"),
        "টেলিগ্রাম" to listOf("telegram"),
        "বিকাশ" to listOf("bkash"),
        "নগদ" to listOf("nagad"),
        "রকেট" to listOf("rocket"),
        "ক্রোম" to listOf("chrome"),
        "গুগল ক্রোম" to listOf("chrome", "google chrome"),
        "জিমেইল" to listOf("gmail"),
        "ম্যাপস" to listOf("maps", "google maps"),
        "প্লে স্টোর" to listOf("play store", "google play store"),
        "স্পটিফাই" to listOf("spotify"),
        "নেটফ্লিক্স" to listOf("netflix"),
        "ক্যানভা" to listOf("canva"),
        "জেমিনি" to listOf("gemini"),
        "ক্লড" to listOf("claude"),
        "ক্যামেরা" to listOf("camera"),
        "ক্যালকুলেটর" to listOf("calculator"),
        "গ্যালারি" to listOf("gallery", "photos"),
        "সেটিংস" to listOf("settings"),
        "মেসেঞ্জার" to listOf("messenger"),
        "মেসেনজার" to listOf("messenger"),
        "ম্যাসেঞ্জার" to listOf("messenger"),
        "ফোন" to listOf("phone", "dialer"),
        "টিকটক" to listOf("tiktok"),
        "গিটহাব" to listOf("github"),
        "প্লে ইট" to listOf("playit", "play it"),
        "প্লে-ইট" to listOf("playit", "play it"),
        "প্লেইট" to listOf("playit", "play it"),
        "স্ন্যাপটিউব" to listOf("snaptube"),
        "জারভিস" to listOf("jarvis"),
        "জার্ভিস" to listOf("jarvis"),
        "ফাইলস বাই গুগল" to listOf("files by google", "google files", "files"),
        "গুগল ফাইলস" to listOf("files by google", "google files", "files"),
        "গুগল ফাইল ম্যানেজার" to listOf("files by google", "google file manager", "files"),
        "ফাইলস" to listOf("files", "files by google")
    )

    private val FILLER_TOKENS = Regex(
        "(?i)(?:^|\\s)(app|application|অ্যাপ|অ্যাপটা|অ্যাপটি|সফটওয়্যার|খোলো|খুলো|খুলুন|ওপেন|ওপেন করো|চালু করো|চালাও|open|launch|start|run|the|my|please|একটু|দাও)(?=\\s|$)"
    )

    fun knownPackageCatalog(): Map<String, KnownAppCatalogEntry> = CATALOG_BY_PKG

    fun lookupKnownCatalog(query: String): KnownAppCatalogEntry? {
        val cleaned = cleanSpokenQuery(query)
        val norm = normalizeToken(cleaned)
        ALIAS_TO_CATALOG[norm]?.let { return it }
        BENGALI_APP_ALIASES[cleaned.lowercase(Locale.ROOT)]?.forEach { mapped ->
            ALIAS_TO_CATALOG[normalizeToken(mapped)]?.let { return it }
        }
        return VERIFIED_CATALOG.firstOrNull { entry ->
            entry.packageName.equals(cleaned, ignoreCase = true) ||
                normalizeToken(entry.displayName) == norm
        }
    }

    /**
     * Normalizes English & Bengali strings into a compact, deterministic lookup token.
     * Unifies Bengali Unicode NFC variants (`য়`/`য়`, zero-width joiners) and strips punctuation/spaces.
     */
    fun normalizeToken(raw: String): String {
        val nfc = Normalizer.normalize(raw.trim(), Normalizer.Form.NFC)
            .replace("\u200C", "")
            .replace("\u200D", "")
            .replace("য়", "য়")
            .replace("ড়", "ড়")
            .replace("ঢ়", "ঢ়")
            .lowercase(Locale.ROOT)
        return nfc.replace(Regex("[\\s._\\-:'\"!?/\\\\()\\[\\]]+"), "")
    }

    fun cleanSpokenQuery(raw: String): String {
        return raw.trim()
            .replace(FILLER_TOKENS, " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .ifBlank { raw.trim() }
    }

    fun buildAliasesForApp(label: String, packageName: String): List<String> {
        val out = linkedSetOf<String>()
        val cleanLabel = label.trim().lowercase(Locale.ROOT)
        if (cleanLabel.isNotBlank()) {
            out.add(cleanLabel)
            out.add(normalizeToken(cleanLabel))
            cleanLabel.split(Regex("[\\s._-]+"))
                .filter { it.length >= 2 }
                .forEach { out.add(it) }
        }

        CATALOG_BY_PKG[packageName]?.let { entry ->
            out.add(entry.displayName.lowercase(Locale.ROOT))
            out.add(normalizeToken(entry.displayName))
            entry.aliases.forEach { alias ->
                out.add(alias.lowercase(Locale.ROOT))
                out.add(normalizeToken(alias))
            }
        }

        for ((bnKey, engTargets) in BENGALI_APP_ALIASES) {
            if (engTargets.any { cleanLabel.contains(it, ignoreCase = true) }) {
                out.add(bnKey)
                out.add(normalizeToken(bnKey))
            }
        }

        // Package tail token (e.g. com.openai.chatgpt -> chatgpt)
        val pkgTail = packageName.substringAfterLast('.').lowercase(Locale.ROOT)
        if (pkgTail.length >= 3 && pkgTail != "android" && pkgTail != "app" && pkgTail != "client") {
            out.add(pkgTail)
        }
        return out.toList()
    }

    fun expandAliasCandidates(
        cleaned: String,
        normQuery: String,
        catalogEntry: KnownAppCatalogEntry?
    ): Set<String> {
        val expanded = linkedSetOf(cleaned.lowercase(Locale.ROOT), normQuery)
        BENGALI_APP_ALIASES[cleaned.lowercase(Locale.ROOT)]?.forEach {
            expanded.add(it)
            expanded.add(normalizeToken(it))
        }
        catalogEntry?.aliases?.forEach {
            expanded.add(it.lowercase(Locale.ROOT))
            expanded.add(normalizeToken(it))
        }
        return expanded
    }

    fun resolveInstalled(query: String, installedApps: List<InstalledAppRecord>): AppResolutionResult {
        return AppNameMatcher.matchWithMetrics(query, installedApps).result
    }

    fun similarity(s1: String, s2: String): Float {
        if (s1 == s2) return 1.0f
        val longer = if (s1.length >= s2.length) s1 else s2
        val shorter = if (s1.length >= s2.length) s2 else s1
        if (longer.isEmpty()) return 1.0f
        val dist = levenshtein(longer, shorter)
        return ((longer.length - dist).toFloat() / longer.length.toFloat()).coerceIn(0f, 1f)
    }

    fun levenshtein(lhs: CharSequence, rhs: CharSequence): Int {
        var cost = IntArray(lhs.length + 1) { it }
        var newCost = IntArray(lhs.length + 1) { 0 }
        for (i in 1..rhs.length) {
            newCost[0] = i
            for (j in 1..lhs.length) {
                val match = if (lhs[j - 1] == rhs[i - 1]) 0 else 1
                val costReplace = cost[j - 1] + match
                val costInsert = cost[j] + 1
                val costDelete = newCost[j - 1] + 1
                newCost[j] = min(min(costInsert, costDelete), costReplace)
            }
            val swap = cost
            cost = newCost
            newCost = swap
        }
        return cost[lhs.length]
    }
}
