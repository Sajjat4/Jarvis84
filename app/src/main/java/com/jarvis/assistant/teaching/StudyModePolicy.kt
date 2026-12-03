package com.jarvis.assistant.teaching

import java.util.Locale

/**
 * Pure-Kotlin Study Mode, Japanese Kanji/Furigana reconstruction detection,
 * and strict ordered MCQ tutor guidance shared across online Gemini Live & offline LLMs.
 */
object StudyModePolicy {

    private val studyKeywords = listOf(
        "study", "quiz", "mcq", "multiple choice", "question", "option", "options",
        "answer", "kanji", "furigana", "hiragana", "katakana", "jlpt", "japanese",
        "grammar", "vocab", "vocabulary", "translate", "meaning", "explain", "read",
        "পড়া", "পড়া", "পড়াশোনা", "পড়াশোনা", "প্রশ্ন", "অপশন", "উত্তর",
        "কোনটা ঠিক", "কোনটা সঠিক", "কোনটি সঠিক", "কানজি", "ফুরিগানা", "জাপানি",
        "বুঝিয়ে", "বুঝিয়ে", "পড়ে দাও", "পড়ে দাও", "সাজাও", "ব্যাখ্যা"
    )

    private val optionPattern = Regex("(?m)(^|\\s)(?:[A-Da-d]|[1-4]|[ক-ঘ]|[ア-エ]|[あ-お])[\\.)．、:)]\\s+")
    private val blankGapPattern = Regex("(?:_{2,}|＿{2,}|[□◯〇⬜（）()【】]{2,}|\\[\\s*\\])")

    fun containsJapaneseScript(text: String): Boolean {
        return text.any { ch ->
            ch in '\u3040'..'\u309F' || // Hiragana
                ch in '\u30A0'..'\u30FF' || // Katakana
                ch in '\u4E00'..'\u9FFF' // CJK Kanji
        }
    }

    fun isStudyOrMcqQuery(
        userPrompt: String,
        screenText: String = "",
        surfaceMode: TeachingSurfaceMode = TeachingSurfaceMode.NONE
    ): Boolean {
        if (surfaceMode != TeachingSurfaceMode.NONE) return true
        val combined = "$userPrompt\n$screenText".lowercase(Locale.ROOT)
        if (studyKeywords.any { combined.contains(it) }) return true
        if (containsJapaneseScript(combined)) return true
        if (optionPattern.findAll(screenText).count() >= 2) return true
        return false
    }

    fun isMcqOrExamVerificationQuery(query: String): Boolean {
        val clean = query.lowercase(Locale.ROOT).trim()
        if (clean.isBlank()) return false
        if (containsJapaneseScript(clean)) return true
        if (optionPattern.findAll(query).count() >= 2) return true
        val verificationTerms = listOf(
            "mcq", "multiple choice", "jlpt", "kanji", "furigana", "hiragana", "katakana",
            "grammar", "option", "options", "quiz", "অপশন", "কানজি", "ফুরিগানা", "ব্যাকরণ"
        )
        return verificationTerms.any { clean.contains(it) }
    }

    fun hasMissingKanjiOrTrailingFurigana(text: String): Boolean {
        if (text.isBlank()) return false
        if (blankGapPattern.containsMatchIn(text)) return true
        if (!containsJapaneseScript(text)) return false

        val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        // Heuristic: standalone pure-kana furigana line(s) separated from sentence body
        val isolatedKanaLines = lines.count { line ->
            line.length in 1..12 && line.all { ch -> ch in '\u3040'..'\u30FF' || ch == 'ー' }
        }
        if (isolatedKanaLines >= 2) return true

        // Trailing furigana cluster separated by whitespace/separator at end of line
        val trailingRuby = Regex("[\\u4E00-\\u9FFF\\u3040-\\u30FF。、]+\\s{2,}[\\u3040-\\u309Fー]{2,}$")
        return lines.any { trailingRuby.containsMatchIn(it) }
    }

    fun cleanBrokenScreenRubySpacing(rawText: String): String {
        if (rawText.isBlank()) return ""
        return rawText
            .replace("\u200B", "")
            .replace("\uFEFF", "")
            .replace("\u00A0", " ")
            .lines()
            .joinToString("\n") { line ->
                line.replace(Regex("[ \\t\\u3000]{2,}"), " ").trim()
            }
            .trim()
    }

    fun buildOnlineStudyModePromptBlock(): String = """
[STUDY MODE, KANJI/FURIGANA RECONSTRUCTION & MULTIPLE-CHOICE (MCQ) STRICT PROTOCOL — ULTRA-FAST TUTOR]:
Follow this EXACT step sequence whenever reading, teaching, or answering any study question, Japanese text, or multiple-choice (MCQ) on Screen Share, Camera, or chat:

0. KANJI / FURIGANA SENTENCE RECONSTRUCTION (MANDATORY BEFORE READING):
   - On Study screens or web/app captures where ruby furigana splits or Kanji glyphs are missing/shifted to the end of the line:
   - ALWAYS reconstruct the complete, grammatical Japanese/source sentence FIRST by combining the trailing furigana/words, context clues, and grammar particles.
   - Speak ONLY the cleanly reconstructed full sentence aloud!
   - STRICT PROHIBITION: NEVER read broken, fragmented, or kanji-missing raw OCR/screen text aloud as-is!

1. STEP 1 — IMMEDIATE SHORT OPENER (<0.3s):
   - Begin speaking right away with ONE tiny natural phrase first ("দেখছি।" in Bengali, or equivalent short opener in the active spoken language) so the user hears instant response with zero dead silence.

2. STEP 2 — SPEAK RECONSTRUCTED FULL QUESTION / SENTENCE FIRST:
   - Next, clearly read/state the properly reconstructed complete question sentence before evaluating choices.

3. STEP 3 — VERIFY EVERY OPTION INDIVIDUALLY (ZERO SKIPPING):
   - Examine EVERY single visible option one by one in order (Option 1/2/3/4, A/B/C/D, or ক/খ/গ/ঘ).
   - Explicitly explain in 1 concise clause why each option fits or is wrong. Do NOT skip any option!

4. STEP 4 — ANSWER STRICTLY AT THE VERY END:
   - State the final correct answer ONLY LAST after checking every option above! NEVER announce the final answer first or early!

5. STEP 5 — WEB SEARCH VERIFICATION WHEN UNCERTAIN:
   - If you are unsure about any JLPT kanji, reading, tricky grammar nuance, fact, formula, or option accuracy: IMMEDIATELY invoke `builtin_chrome_search(query=...)` to verify before declaring the final answer — never guess!

6. FAST RESPONSE:
   - Be brisk, natural, and focused on clarity—zero rambling or hidden thinking delays.
""".trimIndent()

    fun buildOfflineStudyModePromptBlock(alreadySpokeOpener: Boolean): String = buildString {
        appendLine("[STUDY MODE & MCQ RULES — FOLLOW EXACTLY]:")
        if (alreadySpokeOpener) {
            appendLine("1. You already spoke 'দেখছি।' — DO NOT repeat it; move straight to step 2.")
        } else {
            appendLine("1. Start IMMEDIATELY with one tiny sentence: \"দেখছি।\"")
        }
        appendLine("2. KANJI/FURIGANA FIX: If any Japanese Kanji is missing or furigana/words shifted to the end on screen, reconstruct the complete grammatical sentence FIRST from trailing furigana/context and speak that clean full sentence. NEVER read broken text verbatim.")
        appendLine("3. CHECK ALL OPTIONS: Inspect EVERY visible MCQ option one by one concisely (do not skip any).")
        appendLine("4. ANSWER LAST: State the final correct answer STRICTLY AT THE END after checking all options, NEVER first.")
        appendLine("5. WEB CHECK IF UNSURE: If unsure about any option/fact/grammar, call builtin_chrome_search(query) before giving the final answer.")
        append("6. Respond cleanly sentence by sentence (। ? ! or newline) with zero markdown.")
    }
}
