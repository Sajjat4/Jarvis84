package com.jarvis.assistant.wake

import com.google.gson.Gson
import com.jarvis.assistant.audio.WakeWordMatcher
import java.io.File
import java.text.Normalizer
import java.util.Locale

data class WakeGrammarValidationResult(
    val grammarJson: String?,
    val lexiconFound: Boolean,
    val validatedPhrases: List<String>,
    val droppedPhrases: List<String>,
    val droppedTokens: List<String>,
    val bengaliWakeSupported: Boolean,
    val statusMessage: String
)

/**
 * Inspects the active Vosk model lexicon (`graph/words.txt` or `words.txt`) and filters
 * wake-word grammar phrases against actually compiled vocabulary tokens.
 *
 * Prevents silent OOV drops, logs dropped tokens to [WakeWordDiagnostics], and reports
 * honestly whether Bengali-script wake words ("জারবেস" / "জার্ভিস") exist in the current model.
 */
object WakeGrammarValidator {

    val CANDIDATE_GRAMMAR_PHRASES: List<String> = listOf(
        // Strict "Hey Jarvis" English & Banglish core
        "hey jarvis",
        "hei jarvis",
        "hey jar vis",
        "hey jarvish",
        "hey jarves",
        "hey jarbes",
        "hey jarbez",
        "hey jarbis",
        "hey jarbish",
        "hey jarwis",
        "hey jahvis",
        "hey zarvis",
        "hey jarvez",
        // Bengali script forms
        "হেই জারবেস",
        "হেই জার্বেস",
        "হেই জার্ভিস",
        "হেই জারভিস",
        "হেই জারভেস",
        "হেই জার্ভেস"
    )

    private val BENGALI_CHAR_REGEX = Regex("[\\u0980-\\u09FF]")
    private val WHITESPACE_REGEX = Regex("\\s+")
    private val gson get() = com.jarvis.assistant.util.GsonProvider.shared

    fun locateLexiconFile(modelDir: File): File? {
        val candidates = listOf(
            File(modelDir, "graph/words.txt"),
            File(modelDir, "words.txt"),
            File(modelDir, "graph/phones/words.txt")
        )
        return candidates.firstOrNull { it.exists() && it.isFile && it.length() > 0L }
    }

    fun loadLexiconFromFile(wordsFile: File): Set<String> {
        if (!wordsFile.exists() || !wordsFile.isFile) return emptySet()
        val tokens = HashSet<String>(4096)
        runCatching {
            wordsFile.bufferedReader(Charsets.UTF_8).useLines { lines ->
                lines.forEach { rawLine ->
                    val trimmed = rawLine.trim()
                    if (trimmed.isEmpty()) return@forEach
                    val spaceIdx = trimmed.indexOfFirst { it.isWhitespace() }
                    val token = (if (spaceIdx > 0) trimmed.substring(0, spaceIdx) else trimmed)
                        .let { Normalizer.normalize(it, Normalizer.Form.NFC) }
                        .lowercase(Locale.ROOT)
                    if (token.isNotEmpty() && token != "<eps>" && !token.startsWith("#")) {
                        tokens.add(token)
                    }
                }
            }
        }
        return tokens
    }

    fun validateForModelDirectory(
        modelDir: File?,
        recordDiagnostics: Boolean = true
    ): WakeGrammarValidationResult {
        if (modelDir == null || !modelDir.exists() || !modelDir.isDirectory) {
            return buildFallbackResult(
                lexiconFound = false,
                reason = "Model directory unavailable; using default offline grammar"
            )
        }
        val lexiconFile = locateLexiconFile(modelDir) ?: return buildFallbackResult(
            lexiconFound = false,
            reason = "No words.txt lexicon file found in ${modelDir.name}; Bengali script wake cannot be verified"
        )
        val lexicon = loadLexiconFromFile(lexiconFile)
        if (lexicon.isEmpty()) {
            return buildFallbackResult(
                lexiconFound = false,
                reason = "Model lexicon file ${lexiconFile.name} is empty"
            )
        }
        return validateAgainstLexicon(lexicon, lexiconFound = true, recordDiagnostics = recordDiagnostics)
    }

    fun validateAgainstLexicon(
        lexicon: Set<String>,
        lexiconFound: Boolean = true,
        candidatePhrases: List<String> = CANDIDATE_GRAMMAR_PHRASES,
        recordDiagnostics: Boolean = true
    ): WakeGrammarValidationResult {
        val accepted = mutableListOf<String>()
        val dropped = mutableListOf<String>()
        val missingTokens = linkedSetOf<String>()

        for (rawPhrase in candidatePhrases) {
            val normalized = WakeWordMatcher.normalizeTranscript(rawPhrase)
            if (normalized.isEmpty()) continue
            val words = normalized.split(WHITESPACE_REGEX).filter { it.isNotBlank() }
            if (words.isEmpty()) continue

            val missingInPhrase = words.filter { w -> !lexicon.contains(w) }
            if (missingInPhrase.isEmpty()) {
                accepted.add(normalized)
            } else {
                dropped.add(rawPhrase)
                missingTokens.addAll(missingInPhrase)
            }
        }

        val bengaliSupported = accepted.any { BENGALI_CHAR_REGEX.containsMatchIn(it) }
        val uniqueAccepted = accepted.distinct()
        val grammarJson = if (uniqueAccepted.isNotEmpty()) {
            gson.toJson(uniqueAccepted + "[unk]")
        } else {
            null
        }

        val statusMessage = when {
            uniqueAccepted.isEmpty() ->
                "None of the wake phrases matched current model lexicon — using open vocabulary fallback"
            !bengaliSupported ->
                "Bengali wake word is not supported by the current model lexicon; English/Banglish wake words active (${uniqueAccepted.size} phrases)"
            else ->
                "English & Bengali wake words validated against model lexicon (${uniqueAccepted.size} phrases)"
        }

        if (recordDiagnostics && missingTokens.isNotEmpty()) {
            val preview = missingTokens.take(12).joinToString(", ")
            WakeWordDiagnostics.record(
                DiagnosticEventType.GRAMMAR_TOKENS_DROPPED,
                "Dropped ${missingTokens.size} OOV wake tokens ($preview); bengaliSupported=$bengaliSupported"
            )
        }

        return WakeGrammarValidationResult(
            grammarJson = grammarJson,
            lexiconFound = lexiconFound,
            validatedPhrases = uniqueAccepted,
            droppedPhrases = dropped,
            droppedTokens = missingTokens.toList(),
            bengaliWakeSupported = bengaliSupported,
            statusMessage = statusMessage
        )
    }

    private fun buildFallbackResult(lexiconFound: Boolean, reason: String): WakeGrammarValidationResult {
        val grammarJson = gson.toJson(CANDIDATE_GRAMMAR_PHRASES + "[unk]")
        return WakeGrammarValidationResult(
            grammarJson = grammarJson,
            lexiconFound = lexiconFound,
            validatedPhrases = CANDIDATE_GRAMMAR_PHRASES,
            droppedPhrases = emptyList(),
            droppedTokens = emptyList(),
            bengaliWakeSupported = false,
            statusMessage = reason
        )
    }
}
