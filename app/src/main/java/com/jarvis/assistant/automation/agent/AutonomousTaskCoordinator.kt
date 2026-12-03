package com.jarvis.assistant.automation.agent

import com.jarvis.assistant.automation.command.StandbyAndCloseCommandMatcher
import java.util.Locale

/**
 * Pure Kotlin coordinator for multi-step autonomous task continuity, race-free goal hydration,
 * fast follow-up detection, and bilingual (Bengali/Banglish/Hindi/English) goal verification.
 */
object AutonomousTaskCoordinator {

    private val PLACEHOLDER_GOAL_REGEX = Regex(
        "^(complete\\s+[a-z0-9_\\-]+\\s+automation\\s+task|অটোমেশন|automation\\s+task)$",
        RegexOption.IGNORE_CASE
    )

    private val FOLLOW_UP_MARKERS = listOf(
        // English connectors & multi-step verbs
        " and ", " then ", " after ", " inside ", " into ", " onto ", " from ", " until ",
        "click", "tap", "press", "select", "choose", "allow", "not allow", "deny",
        "toggle", "turn on", "turn off", "enable", "disable", "switch on", "switch off",
        "type", "write", "enter", "fill", "submit", "send", "generate", "create",
        "search", "find", "look for", "login", "log in", "sign in", "signup", "sign up",
        "register", "download", "install", "delete", "remove", "unlike", "comment", "like",
        "follow", "subscribe", "share", "upload", "post", "scroll", "play",
        "book", "order", "pay", "check", "read", "fix", "solve", "setup", "set up",
        "configure", "multi", "list",
        // Bengali connectors & multi-step verbs
        "ক্লিক", "ট্যাপ", "টাইপ", "সার্চ", "খুঁজ", "অ্যালাউ", "অ্যাক্সেস", "সিলেক্ট",
        "সাবমিট", "পাঠা", "মেসেজ", "ডাউনলোড", "ইনস্টল", "লগইন", "সেটআপ",
        "চাপ", "গিয়ে", "গিয়ে", "খুলে", "তারপর", "এরপর", "দিয়ে", "দিয়ে",
        "যাও", "চলাও", "চালু", "বন্ধ", "অন কর", "অফ কর", "সেট কর", "বাজাও", "লিখ",
        "করে", "করতে হবে", "দেখ", "এবং", "ও", "ভিতরে", "মধ্যে", "থেকে",
        // Banglish / Hindi romanized markers
        "likho", "bhejo", "dhundo", "dhoondh", "bajao", "chalao", "chalu", "band", "bondho",
        "giye", "khule", "tarpor", "kore", "theke", "moddhe", "jao", "dabao"
    )

    private val STOPWORDS = setOf(
        // English
        "jarvis", "hey", "please", "open", "launch", "start", "go", "to", "in", "on", "at",
        "for", "and", "the", "with", "into", "inside", "from", "then", "after", "make",
        "set", "turn", "switch", "click", "tap", "press", "type", "write", "enter", "search",
        "find", "look", "select", "choose", "enable", "disable", "app", "website", "page",
        "spotify", "youtube", "instagram", "chrome", "browser", "whatsapp", "telegram",
        "settings", "playlist", "song", "track", "video", "play", "all", "every", "each",
        "liked", "reels", "posts", "unlike", "my", "me", "it", "this", "that", "do",
        // Hindi / Banglish
        "karo", "kar", "koro", "kor", "korun", "dao", "de", "dijiye", "kholo", "khol",
        "khule", "giye", "jaye", "jao", "tarpor", "erpor", "kore", "diye", "chalu",
        "chalao", "bondho", "band", "banao", "likho", "bhejo", "dhundo", "dhoondh",
        "bajao", "meri", "mera", "amar", "par", "mein", "aur", "ebong", "ko", "pe", "se",
        "ke", "ki", "ka", "wale", "wali", "ta", "ti", "te", "er", "e", "bhai", "yaar",
        "dost", "sir", "boss", "abhi", "zara", "jara", "ekbar", "toh", "hi", "bhi",
        "nahi", "na", "haan", "han", "accha", "acha", "plz", "pls", "arre", "are",
        // Bengali
        "জারভিস", "দয়া", "করে", "খোলো", "খুলুন", "খুলে", "যাও", "যান", "গিয়ে", "গিয়ে",
        "তারপর", "এরপর", "এবং", "দিয়ে", "দিয়ে", "থেকে", "মধ্যে", "ভিতরে", "ওখানে",
        "সেখানে", "চালু", "বন্ধ", "অন", "অফ", "করো", "করুন", "কর", "দাও", "দিন",
        "ক্লিক", "ট্যাপ", "চাপ", "চাপো", "লিখো", "লিখে", "টাইপ", "সার্চ", "খুঁজো",
        "খুঁজে", "পাঠাও", "পাঠিয়ে", "দেখো", "বাজাও", "অ্যাপ", "অ্যাপে", "ওয়েবসাইট",
        "ওয়েবসাইটে", "সেটিংস", "সেটিংসে", "ইউটিউব", "ইউটিউবে", "হোয়াটসঅ্যাপ", "হোয়াটসঅ্যাপে",
        "ইনস্টাগ্রাম", "ক্রোম", "ক্রোমে", "এটা", "ওটা", "সেটা", "সব", "সবগুলো", "হবে", "যাবে",
        "ভাই", "দাদা", "বন্ধু", "একটু", "এখন", "না", "তো"
    )

    // Cross-language concept equivalences so Bengali/Banglish goals verify cleanly against English Android UI trees
    private val BILINGUAL_UI_EQUIVALENTS: Map<String, List<String>> = mapOf(
        "ডার্ক" to listOf("dark", "night", "dark theme", "dark mode"),
        "মোড" to listOf("mode", "theme", "dark"),
        "থিম" to listOf("theme", "dark theme", "light theme"),
        "dark" to listOf("dark", "dark theme", "dark mode", "night"),
        "ওয়াইফাই" to listOf("wi-fi", "wifi", "internet", "wlan"),
        "ওয়াইফাই" to listOf("wi-fi", "wifi", "internet", "wlan"),
        "ব্লুটুথ" to listOf("bluetooth"),
        "ফ্ল্যাশলাইট" to listOf("flashlight", "torch"),
        "টর্চ" to listOf("torch", "flashlight"),
        "ব্রাইটনেস" to listOf("brightness", "display"),
        "ভলিউম" to listOf("volume", "sound", "media"),
        "সাউন্ড" to listOf("sound", "audio", "volume"),
        "ডিসপ্লে" to listOf("display", "brightness", "screen"),
        "লোকেশন" to listOf("location", "gps"),
        "নোটিফিকেশন" to listOf("notification", "notifications"),
        "ব্যাটারি" to listOf("battery", "power"),
        "ক্যামেরা" to listOf("camera"),
        "স্টোরেজ" to listOf("storage"),
        "অ্যাক্সেসিবিলিটি" to listOf("accessibility"),
        "অ্যালার্ম" to listOf("alarm", "clock"),
        "মেসেজ" to listOf("message", "messages", "chat", "sent"),
        "গান" to listOf("song", "music", "track", "pause", "playing"),
        "ভিডিও" to listOf("video", "watch", "pause", "playing"),
        "প্রোফাইল" to listOf("profile", "account"),
        "সাবস্ক্রাইব" to listOf("subscribe", "subscribed"),
        "লাইক" to listOf("like", "liked"),
        "ডু নট ডিস্টার্ব" to listOf("do not disturb", "dnd"),
        "হটস্পট" to listOf("hotspot", "tethering"),
        "ফ্লাইট" to listOf("airplane", "flight"),
        "এয়ারপ্লেন" to listOf("airplane")
    )

    fun isPlaceholderGoal(goal: String): Boolean {
        val trimmed = goal.trim()
        return trimmed.isBlank() || PLACEHOLDER_GOAL_REGEX.matches(trimmed)
    }

    /**
     * Prevents late-arriving Gemini `inputTranscription` for the SAME command from cancelling or
     * LIFO-pushing an autonomous task that started moments earlier when `onToolCall` arrived first.
     */
    fun shouldHydrateSameTurnTranscript(
        isTaskRunning: Boolean,
        currentGoal: String,
        incomingTranscript: String,
        taskStartedAtMs: Long,
        nowMs: Long,
        confirmedNewVadUtteranceSinceStart: Boolean
    ): Boolean {
        if (!isTaskRunning) return false
        val incoming = incomingTranscript.trim()
        if (incoming.isBlank()) return false
        if (isPlaceholderGoal(currentGoal)) return true

        val elapsedMs = nowMs - taskStartedAtMs
        if (!confirmedNewVadUtteranceSinceStart && elapsedMs in 0L..4_500L) {
            return true
        }
        val cleanCur = normalizeWords(currentGoal)
        val cleanInc = normalizeWords(incoming)
        if (cleanCur.isNotBlank() && cleanInc.isNotBlank()) {
            if (cleanCur.contains(cleanInc) || cleanInc.contains(cleanCur)) return true
        }
        return false
    }

    fun mergeStreamingGoal(existingGoal: String, incomingChunk: String): String {
        val incoming = incomingChunk.trim()
        if (incoming.isBlank()) return existingGoal
        if (isPlaceholderGoal(existingGoal)) return incoming

        val curTrimmed = existingGoal.trim()
        if (curTrimmed.equals(incoming, ignoreCase = true)) return curTrimmed
        if (curTrimmed.lowercase(Locale.ROOT).endsWith(incoming.lowercase(Locale.ROOT))) return curTrimmed
        if (incoming.lowercase(Locale.ROOT).contains(curTrimmed.lowercase(Locale.ROOT))) return incoming
        if (curTrimmed.lowercase(Locale.ROOT).contains(incoming.lowercase(Locale.ROOT))) return curTrimmed
        return "$curTrimmed $incoming".replace(Regex("\\s+"), " ").trim()
    }

    private val NON_PLAYBACK_PLAY_BRAND_REGEX = Regex(
        "\\b(?:google\\s+play\\s+store|google\\s+play|play\\s+store|play\\s+it|playit|play\\s+app)\\b"
    )

    private val HARDWARE_CONTROL_CLAUSE_REGEX = Regex(
        "\\b(?:volume|brightness)\\s+(?:to\\s+|at\\s+|level\\s+)?\\d+(?:\\s*%|\\b)(?:\\s+(?:karo|koro|kar|set|করো|করুন)\\b)?"
    )

    fun hasFollowUpWorkInGoal(goal: String): Boolean {
        val clean = goal.lowercase(Locale.ROOT)
            .replace(NON_PLAYBACK_PLAY_BRAND_REGEX, " ")
            .trim()
        if (clean.isBlank()) return false
        return FOLLOW_UP_MARKERS.any { clean.contains(it) }
    }

    fun isCloseFromRecentsGoal(goal: String): Boolean =
        StandbyAndCloseCommandMatcher.extractCloseAppTarget(goal) != null

    fun isMinimizeToHomeGoal(goal: String): Boolean {
        if (isCloseFromRecentsGoal(goal)) return false
        return StandbyAndCloseCommandMatcher.isExplicitStandbyOrMinimizeCommand(goal)
    }

    fun isLauncherOrHomePackage(packageName: String): Boolean {
        val pkg = packageName.trim().lowercase(Locale.ROOT)
        if (pkg.isBlank()) return false
        return pkg == "com.miui.home" ||
            pkg.contains("launcher") ||
            pkg == "com.android.launcher3" ||
            pkg == "com.google.android.apps.nexuslauncher" ||
            pkg == "com.sec.android.app.launcher" ||
            pkg == "com.oppo.launcher" ||
            pkg == "com.bbk.launcher2" ||
            pkg == "com.transsion.XOSLauncher"
    }

    fun expectedPackageForTask(goal: String): String? {
        if (isCloseFromRecentsGoal(goal) || isMinimizeToHomeGoal(goal)) return null
        val text = goal.lowercase(Locale.ROOT)
        return when {
            "instagram" in text || "ইনস্টাগ্রাম" in text -> "instagram"
            "spotify" in text || "স্পটিফাই" in text -> "spotify"
            "youtube" in text || "ইউটিউব" in text -> "youtube"
            "amazon" in text -> "amazon"
            "gmail" in text || "email" in text || "ইমেইল" in text -> "com.google.android.gm"
            "whatsapp" in text || "হোয়াটসঅ্যাপ" in text -> "whatsapp"
            "telegram" in text || "টেলিগ্রাম" in text -> "telegram"
            "settings" in text || "সেটিংস" in text || "সেটিং" in text -> "settings"
            "play it" in text || "playit" in text || "প্লে ইট" in text -> "playit"
            "play store" in text || "প্লে স্টোর" in text -> "com.android.vending"
            "snaptube" in text || "স্ন্যাপটিউব" in text -> "snaptube"
            "messenger" in text || "মেসেঞ্জার" in text -> "com.facebook.orca"
            "chatgpt" in text || "chat gpt" in text || "চ্যাটজিপিটি" in text -> "chatgpt"
            "where is my train" in text || ("train" in text && ("station" in text || "route" in text)) -> "whereismytrain"
            "google photos" in text || "photos app" in text -> "photos"
            "chrome" in text || "ক্রোম" in text || "browser" in text || "github" in text ||
                "repository" in text || "google search" in text || ".com" in text || ".dev" in text -> "chrome"
            else -> null
        }
    }

    internal fun isMediaPlaybackGoal(normalizedGoal: String): Boolean {
        val scrubbed = normalizedGoal.lowercase(Locale.ROOT)
            .replace(NON_PLAYBACK_PLAY_BRAND_REGEX, " ")
        return listOf("play karo", "bajao", "বাজাও", "চালাও").any(scrubbed::contains) ||
            Regex("\\bplay\\b").containsMatchIn(scrubbed)
    }

    fun buildContinuationInstruction(
        goal: String,
        stepCount: Int,
        verifiedActions: Int,
        lastAction: String?,
        lastResult: String?,
        uiReadiness: String,
        observedScreen: String
    ): String {
        val displayGoal = goal.ifBlank { "Complete the user's active request" }
        val progressSummary = buildString {
            append("Steps executed so far: $stepCount (verified: $verifiedActions).")
            if (!lastAction.isNullOrBlank()) {
                append(" Last action: '$lastAction'")
                if (!lastResult.isNullOrBlank()) {
                    append(" -> '${lastResult.take(180)}'")
                }
                append(".")
            }
        }
        return "AUTONOMOUS CONTINUATION REQUIRED — DO NOT PAUSE OR WAIT FOR USER TO SPEAK AGAIN. " +
            "USER GOAL: '$displayGoal'. " +
            "$progressSummary " +
            "MESSAGING & PROFILE SAFETY: NEVER invent or send your own unprompted message in any messaging app; if multiple contacts/profiles match or no message was requested at the composer, stop and ask the user first. " +
            "If user asked to reply explicitly ('reply'/'রিপ্লাই'/'উত্তর দাও'), compose a brief reply to the previous message; if user gave literal text or said 'silent', type ONLY their exact words. " +
            "SPEED & MILESTONE CADENCE: Execute 3-5 UI steps in quick succession without pausing to speak on every single step; speak brief done+next updates only after ~4-5 steps (unless silent). " +
            "Evaluate the current screen below: if the ENTIRE goal is NOT 100% done yet, IMMEDIATELY invoke the next concrete tool call (click_ui_element, type_text, scroll_screen, multi_touch_gesture, or press_key) right now! " +
            "If the entire goal IS clearly completed and verified on screen, invoke task_completed(summary=...). " +
            "UI readiness: $uiReadiness. " +
            "Current accessibility elements: ${observedScreen.take(5000)}. " +
            "Execute smoothly without asking 'Should I continue?' or 'How can I help?'."
    }

    fun verifyGoalCompletion(
        goal: String,
        foregroundPackage: String,
        expectedPackage: String?,
        elementLabels: List<String>,
        nonEditableLabels: List<String>,
        screenSummary: String,
        verifiedActionsCount: Int,
        hasAnyCompletedStep: Boolean,
        lastActionVerified: Boolean,
        isSystemMediaPlaying: Boolean = false
    ): Pair<Boolean, String> {
        val pkgLower = foregroundPackage.lowercase(Locale.ROOT)
        if (isMinimizeToHomeGoal(goal)) {
            if (isLauncherOrHomePackage(pkgLower)) {
                return true to "Launcher/home screen ($foregroundPackage) verified in foreground for minimize goal"
            }
            if (verifiedActionsCount > 0 || lastActionVerified || hasAnyCompletedStep) {
                return true to "Minimize/home action completed cleanly (foreground=$foregroundPackage)"
            }
            return false to "Device is not at home/launcher yet for '$goal' (foreground=$foregroundPackage)"
        }

        if (isCloseFromRecentsGoal(goal)) {
            if (verifiedActionsCount > 0 || lastActionVerified || hasAnyCompletedStep || isLauncherOrHomePackage(pkgLower)) {
                return true to "Recents close goal verified (foreground=$foregroundPackage)"
            }
            return false to "Recents close action has not completed yet for '$goal'"
        }

        if (expectedPackage != null && !pkgLower.contains(expectedPackage.lowercase(Locale.ROOT))) {
            return false to "Foreground app is '$foregroundPackage'; expected '$expectedPackage'"
        }

        val normalizedGoal = AgentTaskEngine.normalize(goal)
        val openIntent = listOf("open", "launch", "start", "kholo", "khol do", "খোলো", "খুলুন")
            .any(normalizedGoal::contains)
        val hasFollowUp = hasFollowUpWorkInGoal(goal)

        val expectedAppWords = when {
            expectedPackage == "spotify" -> setOf("spotify", "স্পটিফাই")
            expectedPackage == "instagram" -> setOf("instagram", "insta", "ইনস্টাগ্রাম")
            expectedPackage == "chrome" -> setOf("chrome", "browser", "google", "ক্রোম")
            expectedPackage == "com.google.android.gm" -> setOf("gmail", "email")
            expectedPackage == "com.facebook.orca" -> setOf("messenger", "orca", "মেসেঞ্জার")
            expectedPackage == "settings" -> setOf("settings", "সেটিংস")
            else -> setOf(expectedPackage.orEmpty().substringAfterLast('.'))
        }

        val goalForTargetTerms = if (expectedPackage != null && expectedPackage != "settings") {
            normalizedGoal.replace(HARDWARE_CONTROL_CLAUSE_REGEX, " ")
        } else {
            normalizedGoal
        }

        val openTargetTerms = tokenizeTerms(goalForTargetTerms)
            .filterNot { it in expectedAppWords || it in STOPWORDS }

        if (expectedPackage != null && openIntent && !hasFollowUp) {
            if (openTargetTerms.isEmpty()) {
                return true to "Expected app '$expectedPackage' is verified in foreground ($foregroundPackage)"
            }
            val destMatch = nonEditableLabels.any { label ->
                val l = label.lowercase(Locale.ROOT)
                openTargetTerms.all { termMatchesLabel(it, l) }
            }
            if (destMatch) {
                return true to "Expected app '$expectedPackage' is foreground and destination is visible"
            }
        }

        val targetTerms = tokenizeTerms(goalForTargetTerms)
            .filterNot { it in STOPWORDS }

        val matchingVisibleItems = nonEditableLabels.filter { label ->
            val l = label.lowercase(Locale.ROOT)
            targetTerms.isNotEmpty() && targetTerms.all { termMatchesLabel(it, l) }
        }

        val playbackRequested = isMediaPlaybackGoal(normalizedGoal)
        if (playbackRequested) {
            val mediaApp = pkgLower.contains("spotify") || pkgLower.contains("youtube")
            if (!mediaApp) {
                return false to "Expected Spotify or YouTube in foreground for playback verification"
            }
            val playbackEvidence = elementLabels.any { raw ->
                val label = raw.lowercase(Locale.ROOT)
                label.contains("pause") || label.contains("now playing") ||
                    label.contains("currently playing") || label.contains("player") || label.contains("seekbar")
            }
            val shortsPlayerActive = pkgLower.contains("youtube") && elementLabels.count { raw ->
                val label = raw.lowercase(Locale.ROOT)
                label == "like" || label.contains("like this") || label.contains("dislike") ||
                    label.contains("comment") || label.contains("remix") || label.contains("shorts")
            } >= 2
            val anyActionDone = verifiedActionsCount > 0 || lastActionVerified || hasAnyCompletedStep
            if (isSystemMediaPlaying && anyActionDone) {
                return true to "Active audio/media playback confirmed by system AudioManager in $foregroundPackage"
            }
            if (playbackEvidence && (matchingVisibleItems.isNotEmpty() || anyActionDone)) {
                return true to "Active playback controls and target track state verified on screen"
            }
            if (shortsPlayerActive && anyActionDone) {
                return true to "YouTube Shorts player controls verified active after playback selection"
            }
            if (matchingVisibleItems.size == 1 && verifiedActionsCount > 0) {
                return true to "Unique requested track is selected in active player"
            }
            return false to "Requested playback state could not be confirmed yet in foreground player"
        }

        val searchRequested = listOf("search", "find", "look for", "dhundo", "dhoondh", "সার্চ", "খুঁজ")
            .any(normalizedGoal::contains)
        if (searchRequested && matchingVisibleItems.size == 1 && !hasFollowUp) {
            return true to "One visible result matches the requested search terms"
        }

        val screenLower = (screenSummary + " " + elementLabels.joinToString(" ")).lowercase(Locale.ROOT)
        val matchedTermsCount = targetTerms.count { termMatchesLabel(it, screenLower) }
        val hasVerifiedProgress = verifiedActionsCount > 0 || lastActionVerified || hasAnyCompletedStep

        if (elementLabels.isNotEmpty() && hasVerifiedProgress) {
            if (targetTerms.isEmpty() || matchedTermsCount >= 1) {
                return true to "Verified foreground state and on-screen evidence for '$goal'"
            }
            // If all unmatched terms are non-ASCII (e.g. Bengali transliterated names not literally in Android's English UI)
            // AND at least one verified action completed inside the expected package (or screen changed cleanly):
            val allNonAsciiTargets = targetTerms.all { term -> term.any { ch -> ch.code > 127 } }
            if (allNonAsciiTargets && (expectedPackage != null || verifiedActionsCount >= 1)) {
                return true to "Verified action progress ($verifiedActionsCount verified steps) in $foregroundPackage for goal '$goal'"
            }
        }

        return false to "Verification did not confirm requested completion state for '$goal'"
    }

    private fun termMatchesLabel(term: String, haystackLower: String): Boolean {
        if (haystackLower.contains(term)) return true
        val equivalents = BILINGUAL_UI_EQUIVALENTS[term]
        if (equivalents != null && equivalents.any { haystackLower.contains(it) }) {
            return true
        }
        // Prefix overlap for inflected Bengali/English words (e.g., সেটিংসে / সেটিংস)
        BILINGUAL_UI_EQUIVALENTS.forEach { (key, values) ->
            if (term.startsWith(key) && values.any { haystackLower.contains(it) }) return true
        }
        return false
    }

    private fun tokenizeTerms(text: String): List<String> =
        text.split(Regex("[^\\p{L}\\p{N}]+"))
            .map { it.trim().lowercase(Locale.ROOT) }
            .filter { it.length >= 2 }

    private fun normalizeWords(text: String): String =
        text.lowercase(Locale.ROOT)
            .replace(Regex("[^\\p{L}\\p{N} ]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
}
