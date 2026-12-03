package com.jarvis.assistant.automation.agent

import java.util.Locale

/**
 * Enforces messaging app safety rules:
 * - Never auto-invent or send unprompted messages when user only asked to open/browse a chat or profile.
 * - Require explicit user request to reply before generating a contextual reply.
 * - Enforce verbatim text and explicit submit intent (no forced send on silent/draft typing).
 * - Guard against accidental Call / Block / Delete taps inside messaging apps.
 */
object MessagingSafetyGuard {

    data class ClickGuardResult(
        val allowed: Boolean,
        val refusalMessage: String = ""
    )

    data class TypeGuardResult(
        val authorized: Boolean,
        val shouldAutoSubmit: Boolean,
        val mode: Mode,
        val refusalMessage: String = ""
    )

    enum class Mode {
        RECIPIENT_OR_SEARCH,
        VERBATIM_OR_DICTATED,
        EXPLICIT_REPLY,
        BLOCKED
    }

    private val CALL_CONTROL_KEYWORDS = listOf(
        "audio call", "voice call", "video call", "start call", "call button"
    )

    private val DESTRUCTIVE_CONTROL_KEYWORDS = listOf(
        "delete", "block", "report", "clear chat", "unfriend", "leave group", "exit group"
    )

    private val USER_CALL_INTENT_KEYWORDS = listOf(
        "call", "ring", "dial", "phone", "video", "audio",
        "কল", "ফোন", "ভিডিও", "অডিও"
    )

    private val USER_DESTRUCTIVE_INTENT_KEYWORDS = listOf(
        "delete", "remove", "block", "report", "clear", "leave", "exit", "unfriend",
        "ডিলিট", "মুছ", "ব্লক", "রিপোর্ট", "ক্লিয়ার"
    )

    private val REPLY_INTENT_KEYWORDS = listOf(
        "reply", "respond", "answer", "रिप्लाई", "जवाब",
        "রিপ্লাই", "উত্তর", "জবাব"
    )

    private val MESSAGE_WRITE_INTENT_KEYWORDS = listOf(
        "send", "message", "msg", "text", "type", "write", "draft", "say", "tell", "ask", "ping", "sorry",
        "likho", "likhun", "likh", "lekho", "lekh", "bhejo", "bhej", "bhejna", "bol", "bolo", "bolun",
        "bolna", "bolega", "kaho", "kahna", "bata", "batao", "patha", "pathao", "patiye",
        "jiges", "jigesh", "jiggash", "jiggasa", "jiga", "puch", "pucho", "pooch", "poochho", "khoma",
        "পাঠা", "লিখ", "লেখ", "টাইপ", "মেসেজ", "বলো", "বলুন", "জানাও", "কথা", "জিজ্ঞেস", "জিজ্ঞাসা",
        "বলে দে", "বলে দাও", "লিখে দে", "লিখে দাও", "ক্ষমা", "মাফ", "হাই", "হ্যালো", "সালাম"
    )

    private val SILENT_LITERAL_KEYWORDS = listOf(
        "silent", "silently", "quietly", "সাইলেন্ট", "নিঃশব্দে", "চুপচাপ", "নীরবে"
    )

    private val HEADER_UI_CHROME = setOf(
        "back", "go back", "navigate up", "more options", "menu", "search",
        "audio call", "voice call", "video call", "call", "profile", "info",
        "online", "offline", "typing", "last seen", "tap here for contact info",
        "whatsapp", "telegram", "messenger", "instagram", "imo", "discord", "messages"
    )

    fun evaluateMessagingClick(
        taskGoal: String,
        targetLabel: String,
        description: String? = null
    ): ClickGuardResult {
        val goalLower = taskGoal.lowercase(Locale.ROOT)
        val combinedTarget = "$targetLabel ${description.orEmpty()}".lowercase(Locale.ROOT).trim()
        if (combinedTarget.isEmpty()) return ClickGuardResult(allowed = true)

        val isCallControl = CALL_CONTROL_KEYWORDS.any { combinedTarget.contains(it) } ||
            combinedTarget == "call" || combinedTarget == "video"
        if (isCallControl && USER_CALL_INTENT_KEYWORDS.none { goalLower.contains(it) }) {
            return ClickGuardResult(
                allowed = false,
                refusalMessage = "Blocked accidental call button tap ('$targetLabel'): user goal '$taskGoal' did not request a voice or video call."
            )
        }

        val isDestructive = DESTRUCTIVE_CONTROL_KEYWORDS.any { combinedTarget.contains(it) }
        if (isDestructive && USER_DESTRUCTIVE_INTENT_KEYWORDS.none { goalLower.contains(it) }) {
            return ClickGuardResult(
                allowed = false,
                refusalMessage = "Blocked sensitive action tap ('$targetLabel'): user goal '$taskGoal' did not ask to delete, block, or report."
            )
        }

        return ClickGuardResult(allowed = true)
    }

    fun evaluateMessagingType(
        taskGoal: String,
        typedText: String,
        recipientOnlyField: Boolean,
        submitRequested: Boolean,
        stopControlActive: Boolean,
        headerLabels: List<String> = emptyList()
    ): TypeGuardResult {
        if (recipientOnlyField) {
            return TypeGuardResult(
                authorized = true,
                shouldAutoSubmit = !stopControlActive && submitRequested,
                mode = Mode.RECIPIENT_OR_SEARCH
            )
        }

        val goalLower = taskGoal.lowercase(Locale.ROOT).trim()
        val hasReplyIntent = REPLY_INTENT_KEYWORDS.any { goalLower.contains(it) }
        val hasMessageIntent = MESSAGE_WRITE_INTENT_KEYWORDS.any { goalLower.contains(it) }
        val isSilentLiteral = SILENT_LITERAL_KEYWORDS.any { goalLower.contains(it) }

        // If goal explicitly exists, verify the user actually authorized composing or replying.
        // Never allow JARVIS to open a chat and invent its own message unprompted.
        if (goalLower.isNotBlank() && !hasReplyIntent && !hasMessageIntent && !isSilentLiteral) {
            return TypeGuardResult(
                authorized = false,
                shouldAutoSubmit = false,
                mode = Mode.BLOCKED,
                refusalMessage = "Stopped before typing in chat composer: user goal '$taskGoal' did not ask to write, dictate, or reply to a message. Ask the user clearly what message to type instead of inventing text."
            )
        }

        // Confirmed Decision 3: Preserve Bengali verbatim — block unrequested translation to English
        if (detectUnexpectedTranslationToEnglish(taskGoal, typedText)) {
            return TypeGuardResult(
                authorized = false,
                shouldAutoSubmit = false,
                mode = Mode.BLOCKED,
                refusalMessage = "Bangla Lock guard: আপনি বাংলায় মেসেজ বলেছেন কিন্তু ড্রাফটটি ইংরেজিতে ('${typedText.take(60)}') তৈরি হয়েছে। অনুবাদ করতে না চাইলে হুবহু বাংলায় পাঠাবো—নিশ্চিত করবেন?"
            )
        }

        // Verify recipient header alignment when both an expected recipient token and non-chrome header exist.
        val expectedRecipientTokens = extractLikelyRecipientTokens(goalLower)
        if (expectedRecipientTokens.isNotEmpty() && headerLabels.isNotEmpty()) {
            val cleanHeaders = headerLabels
                .map { it.trim() }
                .filter { label ->
                    val l = label.lowercase(Locale.ROOT)
                    l.length >= 2 && l !in HEADER_UI_CHROME && !l.startsWith("last seen") && !l.startsWith("tap here")
                }
            if (cleanHeaders.isNotEmpty()) {
                val joinedHeaders = cleanHeaders.joinToString(" ").lowercase(Locale.ROOT)
                val matchesHeader = expectedRecipientTokens.any { tok ->
                    matchesRecipientHeader(tok, joinedHeaders, cleanHeaders)
                }
                if (!matchesHeader) {
                    return TypeGuardResult(
                        authorized = false,
                        shouldAutoSubmit = false,
                        mode = Mode.BLOCKED,
                        refusalMessage = "Recipient mismatch guard: active chat header (${cleanHeaders.take(2).joinToString(", ")}) does not match requested recipient tokens (${expectedRecipientTokens.joinToString(", ")}). Navigate to the exact chat or ask the user to confirm before typing or sending."
                    )
                }
            }
        }

        val mode = when {
            isSilentLiteral -> Mode.VERBATIM_OR_DICTATED
            hasReplyIntent -> Mode.EXPLICIT_REPLY
            else -> Mode.VERBATIM_OR_DICTATED
        }

        // Submit strictly honors explicit caller/user submit flag (never unconditionally forced by open composer)
        val allowSubmit = !stopControlActive && submitRequested && typedText.isNotBlank()
        return TypeGuardResult(
            authorized = true,
            shouldAutoSubmit = allowSubmit,
            mode = mode
        )
    }

    /**
     * Returns true when the spoken/task goal contains Bengali script without an explicit request
     * to translate into English, yet [draftText] is predominantly ASCII/English prose without Bengali script.
     */
    fun detectUnexpectedTranslationToEnglish(taskGoal: String, draftText: String): Boolean {
        val cleanGoal = taskGoal.trim()
        val cleanDraft = draftText.trim()
        if (cleanGoal.isBlank() || cleanDraft.isBlank()) return false

        val goalHasBengali = cleanGoal.any { it in '\u0980'..'\u09FF' }
        if (!goalHasBengali) return false

        val lowerGoal = cleanGoal.lowercase(Locale.ROOT)
        val explicitTranslateIntent = listOf(
            "translate", "in english", "to english", "english e", "english এ",
            "ইংরেজিতে", "ইংরেজি করে", "ইংলিশে", "অনুবাদ", "ট্রান্সলেট"
        ).any { lowerGoal.contains(it) }
        if (explicitTranslateIntent) return false

        val draftHasBengali = cleanDraft.any { it in '\u0980'..'\u09FF' }
        if (draftHasBengali) return false

        val latinLetters = cleanDraft.count { it in 'a'..'z' || it in 'A'..'Z' }
        val nonUrlWords = cleanDraft.split(Regex("\\s+")).filter { it.isNotBlank() && !it.startsWith("http") }
        return latinLetters >= 6 && nonUrlWords.size >= 2
    }

    /**
     * Returns true when the user only asked to open/launch a messaging app (e.g.,
     * "মেসেঞ্জার খোলো", "open messenger") without requesting any message compose,
     * reply, or call action inside a thread.
     */
    fun isOpenAppOnlyGoal(goal: String): Boolean {
        val clean = goal.lowercase(Locale.ROOT).trim()
        if (clean.isBlank()) return false
        val hasOpenCue = listOf(
            "open", "launch", "start", "খোলো", "খুলো", "খুলুন", "ওপেন", "চালু", "kholo", "khulo"
        ).any { clean.contains(it) }
        if (!hasOpenCue) return false

        val hasActionInsideChat = REPLY_INTENT_KEYWORDS.any { clean.contains(it) } ||
            MESSAGE_WRITE_INTENT_KEYWORDS.any { clean.contains(it) } ||
            USER_CALL_INTENT_KEYWORDS.any { clean.contains(it) } ||
            USER_DESTRUCTIVE_INTENT_KEYWORDS.any { clean.contains(it) }
        return !hasActionInsideChat
    }

    private fun extractLikelyRecipientTokens(goalLower: String): List<String> {
        val toPattern = Regex("""\b(?:to|for|with|on)\s+([\p{L}\p{M}0-9_]{2,24})(?:\b|\s|$)""")
        val banglaKePattern = Regex("""([\p{L}\p{M}0-9_]{2,24})কে(?:\s|$|[.,!?])""")
        val banglishKoPattern = Regex("""\b([a-z0-9_]{2,24})\s+(?:ko|ke)\b""")
        val ignored = setOf(
            "whatsapp", "telegram", "instagram", "messenger", "discord", "reddit", "imo",
            "message", "messages", "chat", "profile", "reply", "this", "that", "here",
            "his", "her", "him", "them", "their", "theirs", "the", "our", "your", "you",
            "last", "latest", "previous", "new", "recent", "someone", "anyone", "everyone",
            "send", "write", "type", "open", "hindi", "bengali", "bangla", "banglish", "hinglish",
            "urdu", "english", "voice", "silent", "silently", "home", "bhai", "bro", "friend",
            "mate", "aaj", "kal", "abhi", "please",
            "ও", "তা", "উনা", "এ", "তাদের", "সবাই", "অমুক", "আজ", "কাল", "কালকে", "আমি"
        )
        return sequence {
            toPattern.findAll(goalLower).forEach { yield(it.groupValues[1]) }
            banglaKePattern.findAll(goalLower).forEach { yield(it.groupValues[1]) }
            banglishKoPattern.findAll(goalLower).forEach { yield(it.groupValues[1]) }
        }
            .filter { it !in ignored }
            .distinct()
            .toList()
    }

    private fun matchesRecipientHeader(
        token: String,
        joinedHeadersLower: String,
        cleanHeaders: List<String>
    ): Boolean {
        if (joinedHeadersLower.contains(token)) return true
        val tokFold = phoneticSkeleton(token)
        if (tokFold.length < 3) return false
        return cleanHeaders.any { header ->
            header.lowercase(Locale.ROOT)
                .split(Regex("[\\s,._-]+"))
                .filter { it.length >= 2 }
                .any { part ->
                    val partFold = phoneticSkeleton(part)
                    partFold == tokFold || (partFold.length >= 4 && tokFold.length >= 4 && partFold.contains(tokFold))
                }
        }
    }

    private fun phoneticSkeleton(raw: String): String {
        val sb = StringBuilder()
        for (ch in raw.lowercase(Locale.ROOT)) {
            when (ch) {
                'অ', 'আ', 'া', 'a' -> Unit // omit inherent/short 'a' for Bangla-English alignment (রহিম == Rahim)
                'ই', 'ঈ', 'ি', 'ী', 'e', 'i', 'y' -> sb.append('i')
                'উ', 'ঊ', 'ু', 'ূ', 'u' -> sb.append('u')
                'এ', 'ঐ', 'ে', 'ৈ' -> sb.append('e')
                'ও', 'ঔ', 'ো', 'ৌ', 'o' -> sb.append('o')
                'ক', 'খ', 'c', 'k', 'q' -> sb.append('k')
                'গ', 'ঘ', 'g' -> sb.append('g')
                'চ', 'ছ' -> sb.append("ch")
                'জ', 'ঝ', 'য', 'j', 'z' -> sb.append('j')
                'ট', 'ঠ', 'ত', 'থ', 'ৎ', 't' -> sb.append('t')
                'ড', 'ঢ', 'দ', 'ধ', 'ড়', 'ঢ়', 'd' -> sb.append('d')
                'ন', 'ণ', 'ং', 'ঙ', 'ঞ', 'n' -> sb.append('n')
                'প', 'ফ', 'p', 'f' -> sb.append('p')
                'ব', 'ভ', 'b', 'v', 'w' -> sb.append('b')
                'ম', 'm' -> sb.append('m')
                'র', 'r' -> sb.append('r')
                'ল', 'l' -> sb.append('l')
                'শ', 'ষ', 'স', 's' -> sb.append('s')
                'হ', 'h' -> sb.append('h')
                in '0'..'9' -> sb.append(ch)
                else -> Unit
            }
        }
        return sb.toString()
            .replace("ph", "p")
            .replace("bh", "b")
            .replace("kh", "k")
            .replace("gh", "g")
            .replace("th", "t")
            .replace("dh", "d")
            .replace("sh", "s")
    }
}
