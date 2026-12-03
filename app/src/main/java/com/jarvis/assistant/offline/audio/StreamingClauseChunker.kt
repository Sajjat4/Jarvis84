package com.jarvis.assistant.offline.audio

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * Buffers streaming LLM tokens and immediately emits natural spoken sentences/clauses (Bangla,
 * English, Japanese) for low-latency streaming TTS while suppressing `<tool_call>...</tool_call>`,
 * `<think>...</think>`, and raw markdown formatting.
 */
class StreamingClauseChunker(
    private val firstClauseMaxWords: Int = 9,
    private val minPauseClauseWords: Int = 4,
    private val maxSoftClauseChars: Int = 110
) {
    private val rawAccumulated = StringBuilder()
    private val spokenBuffer = StringBuilder()
    private var hasEmittedFirstClause = false
    private var scanCursor = 0
    private var insideHiddenTag = false
    private var activeHiddenCloseTag = ""

    private val sentenceTerminators = setOf('।', '.', '?', '!', '\n', '。', '？', '！')
    private val softClauseBreaks = setOf(',', ';', ':', '—', '–', '、')

    fun feedToken(token: String): List<String> {
        if (token.isEmpty()) return emptyList()
        rawAccumulated.append(token)
        extractVisibleTokens()
        return drainReadyClauses(flushAll = false)
    }

    fun finish(): List<String> {
        extractVisibleTokens(forceFlushPartialTag = true)
        return drainReadyClauses(flushAll = true)
    }

    fun reset() {
        rawAccumulated.clear()
        spokenBuffer.clear()
        hasEmittedFirstClause = false
        scanCursor = 0
        insideHiddenTag = false
        activeHiddenCloseTag = ""
    }

    fun rawFullText(): String = rawAccumulated.toString()

    private fun extractVisibleTokens(forceFlushPartialTag: Boolean = false) {
        val full = rawAccumulated
        while (scanCursor < full.length) {
            if (insideHiddenTag) {
                val closeIdx = full.indexOf(activeHiddenCloseTag, startIndex = scanCursor, ignoreCase = true)
                if (closeIdx >= 0) {
                    scanCursor = closeIdx + activeHiddenCloseTag.length
                    insideHiddenTag = false
                    activeHiddenCloseTag = ""
                } else {
                    if (forceFlushPartialTag) {
                        scanCursor = full.length
                    }
                    break
                }
            } else {
                val ltIdx = full.indexOf('<', startIndex = scanCursor)
                if (ltIdx < 0) {
                    spokenBuffer.append(full, scanCursor, full.length)
                    scanCursor = full.length
                    break
                }
                if (ltIdx > scanCursor) {
                    spokenBuffer.append(full, scanCursor, ltIdx)
                    scanCursor = ltIdx
                }
                val remaining = full.substring(scanCursor)
                val lowerRem = remaining.lowercase()
                when {
                    lowerRem.startsWith("<tool_call") -> {
                        val gtIdx = remaining.indexOf('>')
                        if (gtIdx < 0 && !forceFlushPartialTag) break
                        scanCursor += if (gtIdx >= 0) gtIdx + 1 else remaining.length
                        insideHiddenTag = true
                        activeHiddenCloseTag = "</tool_call>"
                    }
                    lowerRem.startsWith("<think") -> {
                        val gtIdx = remaining.indexOf('>')
                        if (gtIdx < 0 && !forceFlushPartialTag) break
                        scanCursor += if (gtIdx >= 0) gtIdx + 1 else remaining.length
                        insideHiddenTag = true
                        activeHiddenCloseTag = "</think>"
                    }
                    !forceFlushPartialTag && ("<tool_call>".startsWith(lowerRem) || "<think>".startsWith(lowerRem)) -> {
                        // Wait for more characters to confirm if this '<' starts a hidden tag
                        break
                    }
                    else -> {
                        spokenBuffer.append('<')
                        scanCursor++
                    }
                }
            }
        }
    }

    private fun drainReadyClauses(flushAll: Boolean): List<String> {
        val out = mutableListOf<String>()
        while (true) {
            val text = spokenBuffer.toString()
            if (text.isBlank()) {
                if (flushAll) spokenBuffer.clear()
                break
            }

            val cutIndex = findBestCutIndex(text, flushAll)
            if (cutIndex <= 0) break

            val rawClause = text.substring(0, cutIndex)
            spokenBuffer.delete(0, cutIndex)

            val cleanClause = sanitizeForSpeech(rawClause)
            if (cleanClause.isNotBlank()) {
                out.add(cleanClause)
                hasEmittedFirstClause = true
            }
        }
        return out
    }

    private fun findBestCutIndex(text: String, flushAll: Boolean): Int {
        // 1. Always split on strong sentence boundary (avoid splitting decimals like 3.5 or domains like example.com)
        for (i in text.indices) {
            val ch = text[i]
            if (ch in sentenceTerminators) {
                if (ch == '.' && i > 0 && i + 1 < text.length) {
                    val prev = text[i - 1]
                    val next = text[i + 1]
                    if (prev.isDigit() && next.isDigit()) continue
                    if (prev.isLetterOrDigit() && next in 'a'..'z') continue
                }
                if (text.substring(0, i + 1).isNotBlank()) {
                    return i + 1
                }
            }
        }

        val words = countWords(text)
        val softWordFloor = if (!hasEmittedFirstClause) 3 else minPauseClauseWords

        // 2. Split on comma/pause only when softWordFloor is configured below Int.MAX_VALUE
        if (softWordFloor < Int.MAX_VALUE && words >= softWordFloor) {
            for (i in text.indices) {
                if (text[i] in softClauseBreaks) {
                    val left = text.substring(0, i + 1)
                    if (countWords(left) >= softWordFloor) {
                        return i + 1
                    }
                }
            }
        }

        // 3. First-chunk ultra-low-latency emission (when enabled) or long-line whitespace fallback
        val wordLimit = if (!hasEmittedFirstClause) firstClauseMaxWords else Int.MAX_VALUE
        if (words >= wordLimit || text.length >= maxSoftClauseChars) {
            val lastSpace = text.lastIndexOf(' ')
            if (lastSpace > 8) {
                return lastSpace + 1
            }
        }

        if (flushAll) return text.length
        return -1
    }

    private fun countWords(text: String): Int {
        var count = 0
        var inWord = false
        for (ch in text) {
            if (ch.isWhitespace()) {
                inWord = false
            } else if (!inWord) {
                inWord = true
                count++
            }
        }
        return count
    }

    companion object {
        fun sanitizeForSpeech(raw: String): String {
            return raw
                .replace(Regex("(?s)<tool_call>.*?</tool_call>"), " ")
                .replace(Regex("(?s)<think>.*?</think>"), " ")
                .replace(Regex("```[a-zA-Z0-9_-]*\\s*"), " ")
                .replace("```", " ")
                .replace("**", "")
                .replace("__", "")
                .replace("`", "")
                .replace(Regex("(?m)^\\s{0,3}#{1,6}\\s+"), "")
                .replace(Regex("(?m)^\\s*[-*•]\\s+"), "")
                .replace(Regex("\\s+"), " ")
                .trim()
        }

        fun containsBengaliScript(text: String): Boolean {
            return text.any { it in '\u0980'..'\u09FF' }
        }

        data class BilingualSpeechSpan(
            val text: String,
            val isBengali: Boolean
        )

        /**
         * Splits mixed Bangla+English speech clauses into consecutive script spans so each span
         * can be rendered natively by its matching Neural TTS pack without garbling loanwords
         * or splitting numbers like 78.5 / ৭৮.৫.
         */
        fun splitBilingualSpeechSpans(text: String): List<BilingualSpeechSpan> {
            val clean = sanitizeForSpeech(text)
            if (clean.isBlank()) return emptyList()

            val spans = mutableListOf<BilingualSpeechSpan>()
            val buf = StringBuilder()
            var currentBengali: Boolean? = null

            for (ch in clean) {
                val charScript: Boolean? = when {
                    ch in '\u0980'..'\u09FF' -> true
                    ch in 'A'..'Z' || ch in 'a'..'z' -> false
                    else -> null
                }

                if (charScript == null) {
                    buf.append(ch)
                } else if (currentBengali == null) {
                    currentBengali = charScript
                    buf.append(ch)
                } else if (currentBengali == charScript) {
                    buf.append(ch)
                } else {
                    val flushed = buf.toString().trim()
                    if (flushed.isNotBlank()) {
                        spans.add(BilingualSpeechSpan(flushed, currentBengali))
                    }
                    buf.clear()
                    buf.append(ch)
                    currentBengali = charScript
                }
            }

            val tail = buf.toString().trim()
            if (tail.isNotBlank()) {
                val resolvedScript = currentBengali ?: containsBengaliScript(tail)
                val hasLettersOrDigits = tail.any { it.isLetterOrDigit() }
                if (!hasLettersOrDigits && spans.isNotEmpty()) {
                    val last = spans.removeAt(spans.lastIndex)
                    spans.add(last.copy(text = "${last.text}$tail"))
                } else {
                    spans.add(BilingualSpeechSpan(tail, resolvedScript))
                }
            }

            return spans.ifEmpty {
                listOf(BilingualSpeechSpan(clean, containsBengaliScript(clean)))
            }
        }
    }
}

/**
 * Streams a raw LLM token [Flow] into complete spoken sentences split immediately upon
 * hitting sentence boundaries (`।`, `.`, `?`, `!`, `。`, `？`, `！`, or `\n`) so TTS starts
 * playing the first sentence while subsequent sentences are still generating.
 */
fun Flow<String>.streamSentencesForTts(maxFallbackChars: Int = 480): Flow<String> = flow {
    val chunker = StreamingClauseChunker(
        firstClauseMaxWords = Int.MAX_VALUE,
        minPauseClauseWords = Int.MAX_VALUE,
        maxSoftClauseChars = maxFallbackChars
    )
    collect { token ->
        val ready = chunker.feedToken(token)
        for (sentence in ready) {
            emit(sentence)
        }
    }
    val tail = chunker.finish()
    for (sentence in tail) {
        emit(sentence)
    }
}

/**
 * Ultra-low-latency streaming clause splitter: flushes the very first natural phrase (~6 words or
 * comma/pause) immediately in milliseconds so speech starts almost instantly while the rest generates.
 */
fun Flow<String>.streamClausesForTts(
    firstClauseMaxWords: Int = 6,
    minPauseClauseWords: Int = 4,
    maxFallbackChars: Int = 150
): Flow<String> = flow {
    val chunker = StreamingClauseChunker(
        firstClauseMaxWords = firstClauseMaxWords,
        minPauseClauseWords = minPauseClauseWords,
        maxSoftClauseChars = maxFallbackChars
    )
    collect { token ->
        val ready = chunker.feedToken(token)
        for (clause in ready) {
            emit(clause)
        }
    }
    val tail = chunker.finish()
    for (clause in tail) {
        emit(clause)
    }
}
