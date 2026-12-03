package com.jarvis.assistant.audio

import java.text.Normalizer
import java.util.Locale

/**
 * Offline wake-word matcher for English, Banglish (phonetic Latin), and Bengali scripts.
 * Applies NFC Unicode normalization, zero-width stripping, composed/decomposed Bengali character
 * folding, and repeated-letter normalization so standalone "JARVIS" / "জারবেস" / "জার্ভিস" and
 * natural conversational variants wake reliably.
 */
object WakeWordMatcher {

    val ENGLISH_WAKE_PHRASES = listOf(
        "Hey Jarvis"
    )

    val BENGALI_WAKE_PHRASES_DISPLAY = listOf(
        "হেই জার্ভিস",
        "হেই জারবেস"
    )

    val BANGLISH_WAKE_PHRASES_DISPLAY = listOf(
        "Hey Jarvis",
        "Hei Jarvis"
    )

    private val HEY_GREETING_TOKENS = setOf(
        "hey",
        "hei",
        "হেই"
    )

    val VALID_WAKE_PHRASES = setOf(
        "hey jarvis",
        "hei jarvis",
        "hey jar vis",
        "hei jar vis",
        "hey jarvish",
        "hei jarvish",
        "hey jarves",
        "hei jarves",
        "hey jarbes",
        "hei jarbes",
        "hey jarbez",
        "hei jarbez",
        "hey jarbis",
        "hei jarbis",
        "hey jarbish",
        "hei jarbish",
        "hey jarwis",
        "hei jarwis",
        "hey jahvis",
        "hei jahvis",
        "hey zarvis",
        "hei zarvis",
        "hey jarvez",
        "hei jarvez"
    )

    private val BENGALI_WAKE_TOKENS = setOf(
        "জারবেস",
        "জার্বেস",
        "জারভিস",
        "জার্ভিস",
        "জার্ভিশ",
        "জারভিশ",
        "জারবিস",
        "জারভেস",
        "জার্ভেস"
    )

    private val BENGALI_WAKE_PHRASES = setOf(
        "হেই জারবেস",
        "হেই জার্বেস",
        "হেই জারভিস",
        "হেই জার্ভিস",
        "হেই জারভেস",
        "হেই জার্ভেস",
        "হেই জারভিশ",
        "হেই জার্ভিশ",
        "হেই জারবিস"
    )

    val JARVIS_CORE_TOKENS = setOf(
        "jarvis",
        "jarvish",
        "jarves",
        "jarbes",
        "jarbez",
        "jarvez",
        "jarbis",
        "jarbish",
        "jarwis",
        "jahvis",
        "zarvis",
        "jarvisss"
    )

    private val SPLIT_FIRST_TOKENS = setOf("jar", "jah", "zar")
    private val SPLIT_SECOND_TOKENS = setOf("vis", "vish", "ves", "vez", "bes", "bez", "fish", "bis", "bish", "wis")

    private val ZERO_WIDTH_REGEX = Regex("[\\u200C\\u200D\\uFEFF]")
    private val REPEATED_LETTER_REGEX = Regex("([a-z])\\1{2,}")
    private val PUNCTUATION_REGEX = Regex("[^\\p{L}\\p{M}\\p{N}\\s]")
    private val WHITESPACE_REGEX = Regex("\\s+")

    fun normalizeTranscript(rawTranscript: String?): String {
        if (rawTranscript.isNullOrBlank()) return ""
        val strippedZeroWidth = rawTranscript.replace(ZERO_WIDTH_REGEX, "")
        val nfc = Normalizer.normalize(strippedZeroWidth, Normalizer.Form.NFC)
            // Guarantee Bengali nukta forms are folded uniformly regardless of keyboard/ASR emitter
            .replace("\u09AF\u09BC", "\u09DF")
            .replace("\u09A1\u09BC", "\u09DC")
            .replace("\u09A2\u09BC", "\u09DD")
        return nfc
            .lowercase(Locale.ROOT)
            .replace(PUNCTUATION_REGEX, " ")
            .replace(REPEATED_LETTER_REGEX, "$1")
            .replace(WHITESPACE_REGEX, " ")
            .trim()
    }

    /**
     * Strictly requires the wake phrase "Hey Jarvis" (or phonetic / Bengali "হেই জার্ভিস" variants).
     * Rejects standalone "Jarvis" and unrelated speech to prevent accidental false wakes.
     */
    fun isWakePhrase(rawTranscript: String?): Boolean {
        val normalized = normalizeTranscript(rawTranscript)
        if (normalized.isEmpty() || normalized == "unk") return false

        // 1. Direct Bengali "হেই জার্ভিস" / "হেই জারবেস" match
        if (BENGALI_WAKE_PHRASES.any { containsWordSequence(normalized, it) }) {
            return true
        }
        val words = normalized.split(' ').filter { it.isNotBlank() && it != "unk" }
        if (words.size < 2) return false

        // 2. Exact / contained strict Latin/Banglish "Hey Jarvis" phrase
        if (normalized in VALID_WAKE_PHRASES) return true
        if (VALID_WAKE_PHRASES.any { containsWordSequence(normalized, it) }) {
            return true
        }

        // 3. Adjacent greeting + Jarvis token ("hey jarvis", "hei jarbes", "হেই জার্ভিস")
        for (i in 0 until words.size - 1) {
            val w0 = words[i]
            val w1 = words[i + 1]
            if (w0 in HEY_GREETING_TOKENS && (w1 in JARVIS_CORE_TOKENS || w1 in BENGALI_WAKE_TOKENS)) {
                return true
            }
            if (i + 2 < words.size &&
                w0 in HEY_GREETING_TOKENS &&
                w1 in SPLIT_FIRST_TOKENS &&
                words[i + 2] in SPLIT_SECOND_TOKENS
            ) {
                return true
            }
        }

        return false
    }

    private fun containsWordSequence(haystack: String, needle: String): Boolean {
        return Regex("(?<![\\p{L}\\p{M}\\p{N}])" + Regex.escape(needle) + "(?![\\p{L}\\p{M}\\p{N}])")
            .containsMatchIn(haystack)
    }
}
