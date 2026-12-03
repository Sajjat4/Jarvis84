package com.jarvis.assistant.automation.command

import java.util.Locale

/**
 * Pure-Kotlin matcher for natural-language standby/minimize/sleep/hang-up commands
 * and "close/remove app from minimized/recents" requests across English, Bengali, and Banglish.
 */
object StandbyAndCloseCommandMatcher {

    private val questionOrConditionalPrefixes = listOf(
        "why ", "how ", "what ", "when ", "where ", "who ", "should i ", "can you explain",
        "কেন ", "কীভাবে ", "কিভাবে ", "কি ", "কী ", "যদি "
    )

    private val negationMarkers = listOf(
        "don't", "dont", "do not", "never ", "not now", "mat ", "nahi",
        "না ", "করো না", "করবে না", "যাবে না", "হবে না", "বোলো না"
    )

    // Phrases clearly targeting JARVIS itself going to background / sleep / minimize / hang-up
    private val explicitStandbyPhrases = listOf(
        "go to background",
        "go background",
        "go in background",
        "go in the background",
        "send to background",
        "move to background",
        "run in background",
        "stay in background",
        "background me jao",
        "background mein jao",
        "background e jao",
        "background a jao",
        "background e chole jao",
        "background a chole jao",
        "background e thako",
        "go to home screen",
        "go home",
        "go to home",
        "go to sleep",
        "sleep jarvis",
        "jarvis sleep",
        "go back to sleep",
        "enter standby",
        "standby mode",
        "go to standby",
        "go standby",
        "hang up",
        "hangup",
        "hang up jarvis",
        "end conversation",
        "end this call",
        "stop listening",
        "take a break",
        "rest now",
        "so jao",
        "so ja",
        "band kar do khud ko",
        "khud ko band karo",
        "khud ko minimize karo",
        "minimize jarvis",
        "minimise jarvis",
        "minimize yourself",
        "close jarvis",
        "jarvis go to background",
        "jarvis minimize",
        "jarvis sleep mode",
        "sleep mode",
        // Bengali script phrases & common STT variants
        "ব্যাকগ্রাউন্ডে চলে যাও",
        "ব্যাকগ্রাউন্ডে যাও",
        "ব্যাকগ্রাউন্ডে থাকো",
        "ব্যাকগ্রাউন্ডে নিয়ে যাও",
        "ব্যাকগ্রাউন্ডে নিয়ে যাও",
        "ব্যাকগ্রাউন্ড হও",
        "ব্যাকগ্রাউন্ড মোডে যাও",
        "ব্যাকগ্রাউন্ড",
        "প্যাকগ্রাউন্ডে যাও",
        "কভার যাও",
        "আড়ালে যাও",
        "আড়ালে যাও",
        "মিনিমাইজ হও",
        "মিনিমাইজ করো",
        "মিনিমাইজ হয়ে যাও",
        "মিনিমাইজ হয়ে যাও",
        "নিজেকে মিনিমাইজ করো",
        "নিজেকে মিনিমাইজ করে দাও",
        "নিজেকে বন্ধ করে দাও",
        "নিজেকে বন্ধ করো",
        "স্লিপ করো",
        "স্লিপে যাও",
        "স্লিপ মোড",
        "স্লিপ মোডে যাও",
        "ঘুমাও",
        "ঘুমিয়ে যাও",
        "ঘুমিয়ে যাও",
        "ঘুমাতে যাও",
        "রেস্ট নাও",
        "হ্যাং আপ",
        "হ্যাং আপ করো",
        "কল কাটো",
        "কল কেটে দাও",
        "কথা শেষ",
        "কথা বলা বন্ধ করো",
        "হোম স্ক্রিনে যাও",
        "হোমে ফিরে যাও",
        "হোমে যাও",
        "হোম স্ক্রিনে ফিরে যাও",
        "বন্ধ হও",
        "বন্ধ হয়ে যাও",
        "বন্ধ হয়ে যাও",
        "বন্ধ করে দাও নিজেকে",
        "তুমি বন্ধ হও",
        "তুমি চলে যাও",
        "তুমি এখন যাও",
        "চলে যাও এখন",
        "নিজে বন্ধ হও",
        "বিশ্রাম নাও",
        // Banglish variations
        "minimize koro",
        "minimize hoye jao",
        "minimize hao",
        "background chole jao",
        "background e chole jao",
        "background e jao",
        "chole jao",
        "ghumao",
        "bondho hou",
        "bondu hou",
        "bondho hoye jao"
    )

    private val exactSingleWordStandby = setOf(
        "minimize", "minimise", "sleep", "standby", "hangup",
        "মিনিমাইজ", "স্লিপ", "ঘুমাও", "স্ট্যান্ডবাই", "ব্যাকগ্রাউন্ড"
    )

    private val hardwareOrTaskNouns = listOf(
        "torch", "flashlight", "flash", "light", "music", "song", "video", "automation",
        "screen share", "screenshare", "notification", "wifi", "bluetooth", "alarm",
        "টর্চ", "ফ্ল্যাশ", "ফ্ল্যাশলাইট", "লাইট", "গান", "ভিডিও", "অটোমেশন", "স্ক্রিন শেয়ার", "স্ক্রিন শেয়ার"
    )

    private val selfJarvisTokens = listOf(
        "jarvis", "জারভিস", "জার্ভিস", "তুমি", "নিজে", "নিজেকে", "yourself", "khud", "app ta", "অ্যাপটা"
    )

    private val recentsCloseCues = listOf(
        "from minimize", "from minimized", "from recents", "from recent",
        "minimize theke", "minimize theka", "recent theke", "recents theke",
        "মিনিমাইজ থেকে", "রিসেন্ট থেকে", "থেকে বন্ধ", "থেকে ক্লোজ", "থেকে সরাও", "থেকে কেটে",
        "close ", "kill ", "remove ", "clear ", "swipe ", "dismiss ",
        "বন্ধ করো", "বন্ধ করুন", "বন্ধ করে দাও", "ক্লোজ করো", "ক্লোজ করে দাও", "কেটে দাও", "সরিয়ে দাও", "সরিয়ে দাও"
    )

    fun isExplicitStandbyOrMinimizeCommand(rawText: String): Boolean {
        val clean = normalizeInput(rawText)
        if (clean.isBlank()) return false

        // Reject questions, conditionals, or negated sentences
        if (clean.contains("?") || clean.endsWith("কিনা") || clean.endsWith("নাকি")) return false
        if (questionOrConditionalPrefixes.any { clean.startsWith(it) }) return false
        if (negationMarkers.any { containsTokenOrPhrase(clean, it.trim()) }) return false

        val targetsJarvisSelf = selfJarvisTokens.any { clean.contains(it) }

        // Never enter JARVIS standby if the utterance asks to close/remove another app or all recent apps
        if (!targetsJarvisSelf && extractCloseAppTarget(clean) != null) {
            return false
        }
        if (!targetsJarvisSelf && recentsCloseCues.any { clean.contains(it) }) {
            return false
        }

        // Single-word exact commands (after wake word stripping)
        val strippedWake = clean
            .replace(Regex("^(hey jarvis|hi jarvis|hello jarvis|ok jarvis|jarvis|হেই জারভিস|জারভিস|জার্ভিস|দয়া করে|দয়া করে|please)[,\\s]*"), "")
            .trim()
        if (strippedWake in exactSingleWordStandby) return true

        if (hardwareOrTaskNouns.any { clean.contains(it) } && !targetsJarvisSelf) {
            return false
        }

        return explicitStandbyPhrases.any { containsTokenOrPhrase(clean, it) }
    }

    /**
     * Returns true when an utterance is purely asking to stop/cancel/hold automation rather than
     * launching a new automation goal (prevents stop phrases from poisoning LIFO task goals).
     */
    fun isStopOrCancelAutomationUtterance(rawText: String): Boolean {
        val clean = normalizeInput(rawText)
        if (clean.isBlank()) return false
        if (isExplicitStandbyOrMinimizeCommand(clean)) return true
        val stopPatterns = listOf(
            "stop automation", "cancel automation", "abort automation", "stop task", "cancel task",
            "stop everything", "cancel everything", "rakho rakho", "rakho",
            "automation band karo", "automation bondho koro",
            "সব বন্ধ করো", "সব বন্ধ করে দাও", "সব থামাও", "বন্ধ করো সব",
            "অটোমেশন বন্ধ", "অটোমেশন থামাও", "অটোমেশন বাদ দাও", "থামো", "রাখো", "বাদ দাও", "কাজ বন্ধ করো"
        )
        return stopPatterns.any { containsTokenOrPhrase(clean, it) }
    }

    /**
     * Extracts target app name if user asks to close/remove an app from screen or minimized Recents.
     * Returns `"__ALL__"` when user explicitly wants to clear/close all minimized apps.
     */
    fun extractCloseAppTarget(rawText: String): String? {
        val clean = normalizeInput(rawText)
            .replace(Regex("^(hey jarvis|hi jarvis|hello jarvis|ok jarvis|jarvis|হেই জারভিস|জারভিস|জার্ভিস|দয়া করে|দয়া করে|please)[,\\s]*"), "")
            .trim()
        if (clean.isBlank()) return null

        // Explicit close-all minimized apps
        val clearAllPatterns = listOf(
            "close all apps", "close all recent apps", "clear all apps", "clear recents",
            "remove all from recents", "kill all apps", "close all minimized apps",
            "clear all from minimize", "close all from minimize", "close all from minimized",
            "সব অ্যাপ বন্ধ করো", "সব অ্যাপ ক্লোজ করো", "সব রিসেন্ট অ্যাপ বন্ধ করো",
            "মিনিমাইজ থেকে সব অ্যাপ বন্ধ করো", "মিনিমাইজ থেকে সব বন্ধ করো",
            "মিনিমাইজ থেকে সব অ্যাপ কেটে দাও", "সব অ্যাপ রিমুভ করো"
        )
        if (clearAllPatterns.any { clean.contains(it) }) {
            return "__ALL__"
        }

        // Ignore hardware, door, automation, or screen share close requests
        if (hardwareOrTaskNouns.any { clean.contains(it) } &&
            !clean.contains("recent") && !clean.contains("minimized") && !clean.contains("minimize") &&
            !clean.contains("মিনিমাইজ") && !clean.contains("রিসেন্ট")
        ) {
            return null
        }
        if (clean.contains("uninstall") || clean.contains("আনইনস্টল")) return null
        if (explicitStandbyPhrases.any { clean == it } && !clean.startsWith("close ")) return null

        val patterns = listOf(
            // English: "close youtube", "close chrome from recents/minimize", "remove instagram from minimized"
            Regex("^(?:please\\s+|can you\\s+|just\\s+)?(?:close|kill|exit|quit|force close|dismiss|remove|clear|swipe away)\\s+(?:the\\s+)?([a-z0-9._\\-\\s]{2,36}?)(?:\\s+(?:app|application|tab|window))?(?:\\s+(?:from|in)\\s+(?:recents?|recent\\s+apps?|minimized|minimize|background)|\\s+completely)?$"),
            // English prefix: "from minimize close youtube" / "from recents remove chrome"
            Regex("^from\\s+(?:recents?|recent\\s+apps?|minimized|minimize|background)\\s+(?:please\\s+)?(?:close|kill|dismiss|remove|clear)\\s+(?:the\\s+)?([a-z0-9._\\-\\s]{2,36}?)(?:\\s+(?:app|application))?$"),
            // Banglish: "youtube close koro", "chrome bondho koro", "minimize theke youtube close koro", "youtube ta minimize theke bondho koro"
            Regex("^(?:minimize\\s+(?:theke|theka)\\s+)?([a-z0-9._\\-\\s]{2,36}?)\\s*(?:ta|ti)?\\s*(?:app\\s+|apps\\s+)?(?:minimize\\s+(?:theke|theka)\\s+)?(?:close|bondho|bandh|band|off|remove|clear|kete)\\s+(?:koro|karo|kor|korun|kardo|dao|kore dao)(?:\\s+(?:from\\s+(?:recents?|minimized|minimize)|minimize\\s+(?:theke|theka)))?$"),
            // Bengali: "মিনিমাইজ থেকে YouTube বন্ধ করো", "YouTube টা মিনিমাইজ থেকে কেটে দাও"
            Regex("^(?:মিনিমাইজ\\s+থেকে\\s+|রিসেন্ট\\s+থেকে\\s+|ব্যাকগ্রাউন্ড\\s+থেকে\\s+)?(.{2,36}?)\\s*(?:টা|টি)?\\s*(?:অ্যাপটি|অ্যাপটা|অ্যাপ)?\\s*(?:মিনিমাইজ\\s+থেকে\\s+|রিসেন্ট\\s+থেকে\\s+|ব্যাকগ্রাউন্ড\\s+থেকে\\s+)?(?:বন্ধ করো|বন্ধ করুন|বন্ধ করে দাও|ক্লোজ করো|ক্লোজ করুন|ক্লোজ করে দাও|রিমুভ করো|রিমুভ করে দাও|সরিয়ে দাও|সরিয়ে দাও|কেটে দাও|সরাও)$"),
            // Bengali verb-first: "বন্ধ করো YouTube", "মিনিমাইজ থেকে বন্ধ করো Chrome"
            Regex("^(?:মিনিমাইজ\\s+থেকে\\s+|রিসেন্ট\\s+থেকে\\s+)?(?:বন্ধ করো|ক্লোজ করো|রিমুভ করো|কেটে দাও)\\s+(.{2,36}?)(?:\\s+(?:অ্যাপটি|অ্যাপটা|অ্যাপ))?$")
        )

        val blockedTargets = setOf(
            "this", "that", "it", "the door", "door", "window", "my eyes", "jarvis",
            "জারভিস", "জার্ভিস", "তুমি", "নিজে", "নিজেকে", "automation", "অটোমেশন",
            "task", "কাজ", "কাজটা", "mic", "মাইক", "conversation", "কল", "call",
            "background", "recents", "recent", "minimize", "minimized", "মিনিমাইজ", "সব", "all"
        )

        for (regex in patterns) {
            val match = regex.find(clean) ?: continue
            var candidate = match.groupValues[1]
                .replace(Regex("^(?:মিনিমাইজ থেকে|রিসেন্ট থেকে|ব্যাকগ্রাউন্ড থেকে|from recents|from minimized|from minimize|minimize theke|minimize theka|the|my)\\s+"), "")
                .replace(Regex("\\s+(?:মিনিমাইজ থেকে|রিসেন্ট থেকে|ব্যাকগ্রাউন্ড থেকে|from recents|from minimized|from minimize|minimize theke|app|অ্যাপ|অ্যাপটা|অ্যাপটি|টা|টি)$"), "")
                .trim()
            if (candidate.isBlank() || candidate.length < 2) continue
            if (candidate in blockedTargets) continue
            if (hardwareOrTaskNouns.any { candidate.contains(it) }) continue
            return candidate
        }
        return null
    }

    private fun normalizeInput(raw: String): String =
        raw.lowercase(Locale.ROOT)
            .replace(Regex("[।,!?;:\"']+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

    private fun containsTokenOrPhrase(text: String, phrase: String): Boolean {
        val pattern = Regex("(?<![\\p{L}\\p{N}])" + Regex.escape(phrase) + "(?![\\p{L}\\p{N}])")
        return pattern.containsMatchIn(text)
    }
}
