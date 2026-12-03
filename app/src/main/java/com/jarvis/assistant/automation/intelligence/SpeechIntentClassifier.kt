package com.jarvis.assistant.automation.intelligence

import java.util.Locale

enum class SpeechIntentCategory {
    ONE_SHOT_DICTATION,
    CANCEL_DICTATION,
    TEXT_EDIT,
    INTENT_COMPOSE_WRITE,
    MESSAGE_COMPOSE_OR_SEND,
    VISUAL_MARK,
    SYSTEM_COMMAND_META,
    CONVERSATION
}

data class SpeechIntentClassification(
    val category: SpeechIntentCategory,
    val confidence: Float,
    val reason: String
)

/**
 * Semantic pre-typing intent classifier.
 * Guarantees that editing requests, meta-commands, messaging instructions, and visual commands
 * are NEVER mistakenly dumped into active text fields as raw dictation text — even right after
 * a bounded one-shot dictation session finishes.
 */
object SpeechIntentClassifier {

    private val EDIT_PATTERNS = listOf(
        "শব্দটা কেটে দাও", "শব্দটা বাদ দাও", "শব্দ বাদ দাও", "কথাটা বাদ দাও", "অংশটা বাদ দাও",
        "বাক্যটা বাদ দাও", "বাক্য বাদ দাও", "শেষেরটা বাদ দাও", "কেটে দাও",
        "sentence-টা delete", "sentenceটা delete", "sentence টা delete", "বাক্যটা মুছে", "বাক্যটা বাদ",
        "মাঝখানের এই কথাটা", "মাঝখানের অংশ",
        "বানান ঠিক", "spelling", "পরিবর্তন করো", "বদলে দাও", "চেঞ্জ করো",
        "ছোট করে দাও", "সংক্ষেপ করো", "shorten", "প্রশ্ন যোগ করো", "যোগ করো",
        "আগের লেখাটা রেখে", "delete করো", "ডিলিট করো", "রিমুভ করো", "মুছে দাও",
        "এটা ঠিক করো", "লেখাটা ঠিক করো", "বাক্যটা ঠিক করো", "শব্দটা ঠিক করো",
        "সংশোধন করো", "edit ", "replace ", "remove word", "delete last"
    )

    private val TEXT_REPLACE_REGEX = Regex(
        """(?:জায়গায়|জায়গায়)\s+\S+.*(?:লিখো|লেখো|লিখে|বসাও|দাও|করো)"""
    )

    private val NON_TEXT_EDIT_GUARDS = listOf(
        "অটোমেশন", "ভিডিও এরর", "video error", "কাজটা"
    )

    private val TEXT_DOMAIN_CUES = listOf(
        "শব্দ", "বাক্য", "লেখা", "বানান", "sentence", "word", "spelling", "মাঝখানের"
    )

    private val COMMAND_FOLLOW_META = listOf(
        "এখন থেকে এই কমান্ড ফলো করো", "কমান্ড ফলো করো", "follow this command",
        "এভাবে কাজ করো", "মনে রাখো", "এখন থেকে"
    )

    private val CANCEL_DICTATION_PATTERNS = listOf(
        "টাইপ বন্ধ", "টাইপিং বন্ধ", "টাইপ শেষ", "টাইপ অফ", "টাইপ ক্যান্সেল",
        "stop typing", "cancel typing", "exit typing", "stop dictation", "cancel dictation"
    )

    private val ONE_SHOT_TYPING_TRIGGERS = listOf(
        "টাইপ", "এবার টাইপ", "এখন টাইপ", "টাইপ করো", "টাইপ কর",
        "start typing", "dictate", "typing mode"
    )

    private val COMPOSE_WRITE_TRIGGERS = listOf(
        "এখানে লেখো", "এখানে লিখো", "লেখো যে", "লিখো যে",
        "compose ", "write here", "write that"
    )

    private val MESSAGING_COMPOSE_MARKERS = listOf(
        "জিজ্ঞেস করো", "জিজ্ঞাসা করো", "বলে দাও", "বলে দে", "মেসেজ পাঠাও",
        "মেসেঞ্জারে বলো", "হোয়াটসঅ্যাপে বলো", "হোয়াটসঅ্যাপে বলো", "টেলিগ্রামে বলো",
        "ওকে বলো", "তাকে বলো", "ওকে জিজ্ঞেস", "তাকে জিজ্ঞেস",
        "jiges koro", "jigesh koro", "bol ", "bolo ", "oke bol", "message ", "send message", "reply "
    )

    fun classify(rawUtterance: String, dictationArmedOrCapturing: Boolean = false): SpeechIntentClassification {
        val clean = rawUtterance.trim()
        if (clean.isEmpty()) {
            return SpeechIntentClassification(SpeechIntentCategory.CONVERSATION, 0f, "empty")
        }
        val lower = clean.lowercase(Locale.ROOT)
            .replace(Regex("[।.!?]+$"), "")
            .trim()

        // 1. Cancel dictation always wins
        if (CANCEL_DICTATION_PATTERNS.any { lower == it || lower.contains(it) }) {
            return SpeechIntentClassification(SpeechIntentCategory.CANCEL_DICTATION, 0.98f, "cancel_dictation")
        }

        // 2. Meta-commands & post-dictation corrections must NEVER be typed verbatim
        if (COMMAND_FOLLOW_META.any { lower.contains(it) } &&
            !dictationArmedOrCapturing &&
            !startsWithTypingTrigger(lower)
        ) {
            return SpeechIntentClassification(SpeechIntentCategory.SYSTEM_COMMAND_META, 0.94f, "meta_command")
        }

        // 3. Explicit Text Editing / Deletion / Replacement
        val blockedNonTextEdit = NON_TEXT_EDIT_GUARDS.any { lower.contains(it) } &&
            TEXT_DOMAIN_CUES.none { lower.contains(it) }
        val matchesTextEdit = !blockedNonTextEdit &&
            (EDIT_PATTERNS.any { lower.contains(it) } || TEXT_REPLACE_REGEX.containsMatchIn(lower))
        if (matchesTextEdit && !startsWithTypingTrigger(lower)) {
            return SpeechIntentClassification(SpeechIntentCategory.TEXT_EDIT, 0.95f, "text_edit_pattern")
        }

        // 4. Bounded One-Shot Dictation Trigger ("টাইপ", "এবার টাইপ", "টাইপ ...")
        if (isExplicitOneShotTypingTrigger(lower)) {
            return SpeechIntentClassification(SpeechIntentCategory.ONE_SHOT_DICTATION, 0.97f, "one_shot_typing_trigger")
        }

        // 5. While actively armed/capturing one-shot dictation, ordinary speech is verbatim text unless cancel
        if (dictationArmedOrCapturing) {
            return SpeechIntentClassification(SpeechIntentCategory.ONE_SHOT_DICTATION, 0.90f, "dictation_capture_turn")
        }

        // 6. Visual highlighting / marking intent
        if (com.jarvis.assistant.teaching.VisualMarkingIntentPolicy.isVisualMarkingOrTrackingQuery(clean)) {
            return SpeechIntentClassification(SpeechIntentCategory.VISUAL_MARK, 0.93f, "visual_mark_intent")
        }

        // 7. Natural-language Messaging ("ওকে জিজ্ঞেস করো সে কালকে আসবে কিনা", "মেসেঞ্জারে বলো ...")
        if (MESSAGING_COMPOSE_MARKERS.any { lower.contains(it) }) {
            return SpeechIntentClassification(SpeechIntentCategory.MESSAGE_COMPOSE_OR_SEND, 0.94f, "natural_messaging_intent")
        }

        // 8. Intent-Composed Writing ("এখানে লেখো যে আমি কাল আসব")
        if (COMPOSE_WRITE_TRIGGERS.any { lower.contains(it) } ||
            lower == "লেখো" || lower == "লিখো" ||
            lower.startsWith("লেখো ") || lower.startsWith("লিখো ") ||
            lower.startsWith("লেখো:") || lower.startsWith("লিখো:")
        ) {
            return SpeechIntentClassification(SpeechIntentCategory.INTENT_COMPOSE_WRITE, 0.93f, "compose_write_intent")
        }

        return SpeechIntentClassification(SpeechIntentCategory.CONVERSATION, 0.6f, "conversation_default")
    }

    fun isProtectedCommandNotForRawTyping(rawUtterance: String): Boolean {
        val res = classify(rawUtterance, dictationArmedOrCapturing = false)
        return res.category in setOf(
            SpeechIntentCategory.TEXT_EDIT,
            SpeechIntentCategory.SYSTEM_COMMAND_META,
            SpeechIntentCategory.CANCEL_DICTATION,
            SpeechIntentCategory.VISUAL_MARK
        )
    }

    private fun startsWithTypingTrigger(lowerNoPunct: String): Boolean {
        val strippedWake = lowerNoPunct
            .removePrefix("জার্ভিস ")
            .removePrefix("জারভিস ")
            .removePrefix("jarvis ")
            .removePrefix("hey jarvis ")
            .trim()
        return ONE_SHOT_TYPING_TRIGGERS.any { strippedWake == it || strippedWake.startsWith("$it ") || strippedWake.startsWith("$it:") }
    }

    private fun isExplicitOneShotTypingTrigger(lowerNoPunct: String): Boolean {
        val strippedWake = lowerNoPunct
            .removePrefix("জার্ভিস ")
            .removePrefix("জারভিস ")
            .removePrefix("jarvis ")
            .removePrefix("hey jarvis ")
            .trim()
        return strippedWake == "টাইপ" ||
            strippedWake == "এবার টাইপ" ||
            strippedWake == "এখন টাইপ" ||
            strippedWake == "টাইপ করো" ||
            strippedWake == "টাইপ কর" ||
            strippedWake == "start typing" ||
            strippedWake.startsWith("টাইপ ") ||
            strippedWake.startsWith("টাইপ:") ||
            strippedWake.startsWith("এবার টাইপ ") ||
            strippedWake.startsWith("এখন টাইপ ") ||
            strippedWake.startsWith("টাইপ করো ")
    }
}
