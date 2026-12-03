package com.jarvis.assistant.vision

import java.util.Locale

/**
 * Pure Kotlin routing policy distinguishing pure visual Q&A / reading / teaching over
 * active Screen Share from UI automation that requires Accessibility permissions.
 */
object ScreenInspectionPolicy {

    private val EXPLICIT_UI_ACTION_CUES = listOf(
        "click", "tap", "press", "touch", "type", "write into", "enter into",
        "scroll", "swipe", "open ", "launch", "install", "uninstall", "download",
        "delete", "remove", "unlike", "subscribe", "send message", "call ",
        "toggle", "turn on", "turn off", "enable", "disable", "switch on", "switch off",
        "ক্লিক", "ট্যাপ", "চাপ", "টাইপ", "লিখে দাও", "স্ক্রল", "সোয়াপ", "খোলো", "ওপেন",
        "ডাউনলোড", "ইনস্টল", "ডিলিট", "পাঠাও", "কল করো", "চালু করো", "বন্ধ করো",
        "dabao", "kholo", "bhejo", "chalu", "band"
    )

    private val VISUAL_READ_TEACH_CUES = listOf(
        "what is written", "what does this say", "what does it say", "what's on my screen",
        "what is on my screen", "read this", "read the screen", "read aloud", "explain",
        "teach me", "help me understand", "meaning of", "translate", "summarize",
        "describe", "what is this", "this line", "which line", "question on screen",
        "solve this", "answer this",
        "কি লেখা", "কী লেখা", "কি বলছে", "কী বলছে", "এটা কি", "এটা কী",
        "পড়ে দাও", "পড়ে দাও", "পড়ে শুনাও", "পড়ে শুনাও", "পড়ার", "পড়ার",
        "শিখাও", "শেখাও", "শিখিয়ে দাও", "শিখিয়ে দাও", "বোঝাও", "বুঝাও", "বুঝিয়ে দাও", "বুঝিয়ে দাও",
        "মানে কি", "মানে কী", "অর্থ কি", "অর্থ কী", "এই লাইন", "লাইনটা", "স্ক্রিনে কি", "স্ক্রিনে কী",
        "দেখো তো", "দেখে বলো", "ভিজুয়ালি", "ভিজ্যুয়ালি", "kya likha", "samjhao", "padho", "sikhao",
        "ki lekha", "ki bolche", "poro", "sikhao", "bojhao"
    )

    fun isVisualReadOrTeachRequest(utterance: String): Boolean {
        val clean = utterance.lowercase(Locale.ROOT).trim()
        if (clean.isBlank()) return false
        val hasUiAction = EXPLICIT_UI_ACTION_CUES.any { clean.contains(it) }
        if (hasUiAction) return false
        return VISUAL_READ_TEACH_CUES.any { clean.contains(it) } ||
            clean.endsWith("?") ||
            clean.contains("কেন") ||
            clean.contains("কিভাবে") ||
            clean.contains("কীভাবে")
    }

    fun shouldStartAutomationForInspectScreen(
        isAutonomousTaskRunning: Boolean,
        utterance: String,
        hasFollowUpWork: Boolean
    ): Boolean {
        if (isAutonomousTaskRunning) return true
        if (!hasFollowUpWork) return false
        return !isVisualReadOrTeachRequest(utterance)
    }

    fun shouldRequestAccessibilityForInspectScreen(
        accessibilityEnabled: Boolean,
        screenShareActive: Boolean,
        utterance: String
    ): Boolean {
        if (accessibilityEnabled) return false
        if (screenShareActive) {
            // Active Screen Share already provides full visual sight of the display;
            // only request Accessibility if the user explicitly asked for UI actions.
            val clean = utterance.lowercase(Locale.ROOT).trim()
            return EXPLICIT_UI_ACTION_CUES.any { clean.contains(it) }
        }
        return true
    }

    fun isReadOnlyInfoTool(
        toolName: String,
        isAutonomousTaskRunning: Boolean,
        utterance: String
    ): Boolean {
        return when (toolName) {
            "builtin_chrome_search",
            "list_downloadable_apps",
            "highlight_screen_region",
            "focus_target",
            "highlight_ranges",
            "show_quiz",
            "camera_control",
            "vision_mark" -> true
            "inspect_screen" -> !isAutonomousTaskRunning && isVisualReadOrTeachRequest(utterance)
            else -> false
        }
    }

    enum class ScreenShareTurnIntent {
        SCREEN_ACTION,
        SCREEN_GROUNDED_QUERY,
        GENERAL_CONVERSATION
    }

    private val SCREEN_DEICTIC_OR_CONTEXT_CUES = listOf(
        "this", "that", "here", "there", "screen", "visible", "showing", "on my phone",
        "read", "written", "check", "solve", "answer", "option", "mcq", "question",
        "page", "article", "image", "photo", "button", "error", "look at", "see",
        "এটা", "ওটা", "সেটা", "এখানে", "ওখানে", "স্ক্রিন", "স্ক্রিনে", "দেখা", "দেখছো", "দেখতে",
        "লেখা", "পড়", "পড়", "বলছে", "কী এটা", "কি এটা", "কোনটা", "ঠিক কর", "সমাধান",
        "eta", "ota", "seta", "ekhane", "screen", "dekho", "dekhteso", "ki lekha",
        "ki bolche", "konta", "poro", "bujhao", "solve", "kya hai", "likha hai", "screen pe"
    )

    private val GENERAL_CONVERSATION_CUES = listOf(
        "how are you", "who made you", "who created you", "your name", "good morning",
        "good night", "thank you", "thanks", "hello", "hi jarvis", "hey jarvis",
        "tell me a joke", "sing a song", "weather", "time now",
        "কেমন আছো", "কেমন আছেন", "কে বানিয়েছে", "কে বানিয়েছে", "তোমার নাম",
        "ধন্যবাদ", "হ্যালো", "শুভ সকাল", "শুভ রাত্রি", "কেমন চলছে", "গল্প বলো",
        "kemon acho", "ke baniyeche", "tomar nam", "dhonnobad"
    )

    /**
     * Classifies a spoken utterance during an active Screen Share session into:
     * - SCREEN_ACTION: explicit UI interaction command
     * - SCREEN_GROUNDED_QUERY: question/reference grounded in the live shared screen
     * - GENERAL_CONVERSATION: general conversational turn unrelated to screen UI
     */
    fun classifyScreenShareUtterance(
        utterance: String,
        isScreenShareActive: Boolean,
        hasVisibleScreenMatch: Boolean = false
    ): ScreenShareTurnIntent {
        if (!isScreenShareActive) return ScreenShareTurnIntent.GENERAL_CONVERSATION
        val clean = utterance.lowercase(Locale.ROOT).trim()
        if (clean.isBlank()) return ScreenShareTurnIntent.GENERAL_CONVERSATION

        if (EXPLICIT_UI_ACTION_CUES.any { clean.contains(it) }) {
            return ScreenShareTurnIntent.SCREEN_ACTION
        }
        if (hasVisibleScreenMatch) {
            return ScreenShareTurnIntent.SCREEN_GROUNDED_QUERY
        }
        if (GENERAL_CONVERSATION_CUES.any { clean.contains(it) } &&
            !SCREEN_DEICTIC_OR_CONTEXT_CUES.any { clean.contains(it) }
        ) {
            return ScreenShareTurnIntent.GENERAL_CONVERSATION
        }
        if (VISUAL_READ_TEACH_CUES.any { clean.contains(it) } ||
            SCREEN_DEICTIC_OR_CONTEXT_CUES.any { clean.contains(it) }
        ) {
            return ScreenShareTurnIntent.SCREEN_GROUNDED_QUERY
        }
        return if (clean.endsWith("?")) {
            ScreenShareTurnIntent.SCREEN_GROUNDED_QUERY
        } else {
            ScreenShareTurnIntent.GENERAL_CONVERSATION
        }
    }

    private val SLOW_READ_ALOUD_CUES = listOf(
        "আস্তে আস্তে পড়ে",
        "আস্তে আস্তে পড়ে",
        "পড়ে পড়ে শোনাও",
        "পড়ে পড়ে শোনাও",
        "পড়ে শোনাও",
        "পড়ে শুনাও",
        "পড়ে শোনাও",
        "read aloud slowly",
        "read this page slowly",
        "read line by line",
        "read step by step",
        "aste aste pore"
    )

    fun isSlowReadAloudRequest(utterance: String): Boolean {
        val clean = utterance.lowercase(Locale.ROOT).trim()
        if (clean.isBlank()) return false
        return SLOW_READ_ALOUD_CUES.any { clean.contains(it) }
    }

    /**
     * Detects when the user asks a clarifying/learning question while Screen Share is active
     * and an external video (e.g., YouTube lecture/tutorial) is playing.
     */
    fun isVideoClassQuestion(utterance: String): Boolean {
        val clean = utterance.lowercase(Locale.ROOT).trim()
        if (clean.isBlank()) return false
        if (EXPLICIT_UI_ACTION_CUES.any { clean.contains(it) }) return false
        // Exclude explicit playback transport commands ("play", "pause", "stop", "skip ad")
        val isPlaybackCmd = clean.contains("pause") || clean.contains("resume") ||
            clean.contains("play ") || clean.endsWith(" play") || clean.contains("stop") ||
            clean.contains("next video") || clean.contains("previous video") || clean.contains("skip") ||
            clean.contains("পজ") || clean.contains("প্লে") || clean.contains("রিজিউম") || clean.contains("স্কিপ") ||
            clean.contains("বন্ধ করো") || clean.contains("থামাও") || clean.contains("চালাও")
        if (isPlaybackCmd) return false
        return isVisualReadOrTeachRequest(clean) ||
            SCREEN_DEICTIC_OR_CONTEXT_CUES.any { clean.contains(it) } ||
            clean.endsWith("?")
    }

    /**
     * Screen-First optimization: skip restarting `open_app` when the target package is already in the foreground.
     */
    fun shouldSkipRedundantAppLaunch(
        requestedPackage: String,
        currentForegroundPackage: String?,
        hasPlayStoreQuery: Boolean
    ): Boolean {
        if (hasPlayStoreQuery) return false
        val target = requestedPackage.trim()
        val current = currentForegroundPackage?.trim().orEmpty()
        if (target.isBlank() || current.isBlank()) return false
        return target.equals(current, ignoreCase = true)
    }
}
