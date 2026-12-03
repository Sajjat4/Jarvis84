package com.jarvis.assistant.teaching

import androidx.compose.ui.text.TextRange
import com.jarvis.assistant.audio.ElevenLabsAlignmentResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Module 5: Audio Sync Engine.
 * Drives word and sentence TextRange highlights from:
 *  1. ElevenLabs TTS character/word timestamps (when ElevenLabs key is configured), OR
 *  2. Estimated word timing synced to Gemini Live audio playback & cadence when ElevenLabs
 *     is unconfigured.
 */
class AudioSyncEngine(
    private val scope: CoroutineScope,
    private val highlightEngine: HighlightEngine,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {

    private val _syncState = MutableStateFlow(AudioSyncState())
    val syncState: StateFlow<AudioSyncState> = _syncState.asStateFlow()

    private var syncJob: Job? = null
    private var wordTimeline: List<WordTimestamp> = emptyList()
    private var sentenceTimeline: List<SentenceTimestamp> = emptyList()
    private var currentStartMs: Long = 0L
    private var isPaused: Boolean = false
    private var pausedElapsedMs: Long = 0L

    fun startFromElevenLabsAlignment(
        text: String,
        alignment: ElevenLabsAlignmentResult
    ) {
        stop()
        val (words, sentences) = buildTimelinesFromElevenLabs(text, alignment)
        if (words.isEmpty()) {
            startEstimatedTiming(text)
            return
        }
        wordTimeline = words
        sentenceTimeline = sentences
        runTimelineLoop(text, sourceLabel = "elevenlabs_timestamps")
    }

    /**
     * Builds an estimated word and sentence timeline driven by Gemini Live audio cadence
     * (default ~155 words/minute with punctuation pauses) and advances active highlights.
     */
    fun startEstimatedTiming(
        text: String,
        wordsPerMinute: Float = 155f
    ) {
        stop()
        if (text.isBlank()) return
        val (words, sentences) = buildEstimatedTimelines(text, wordsPerMinute)
        if (words.isEmpty()) return
        wordTimeline = words
        sentenceTimeline = sentences
        runTimelineLoop(text, sourceLabel = "gemini_audio_estimate")
    }

    /**
     * Synchronizes an explicit playback timestamp (ms) into active word & sentence TextRange highlights.
     */
    fun seekToPositionMs(text: String, positionMs: Long, sourceLabel: String = _syncState.value.sourceLabel) {
        val activeWord = wordTimeline.firstOrNull { positionMs in it.startMs..it.endMs }
            ?: wordTimeline.lastOrNull { it.endMs <= positionMs }
        val activeSentence = sentenceTimeline.firstOrNull { positionMs in it.startMs..it.endMs }
            ?: sentenceTimeline.lastOrNull { it.endMs <= positionMs }

        val wordRange = activeWord?.let { TextRange(it.startChar, it.endChar) }
        val sentenceRange = activeSentence?.let { TextRange(it.startChar, it.endChar) }

        _syncState.value = AudioSyncState(
            fullText = text,
            isPlaying = true,
            positionMs = positionMs,
            activeWordRange = wordRange,
            activeSentenceRange = sentenceRange,
            sourceLabel = sourceLabel
        )

        // Drive HighlightEngine non-destructively (keep existing vocab/grammar ranges, update sync ranges)
        val preserved = highlightEngine.highlights.value.filterNot {
            it.id == SYNC_WORD_HIGHLIGHT_ID || it.id == SYNC_SENTENCE_HIGHLIGHT_ID
        }
        val next = preserved.toMutableList()
        if (sentenceRange != null && !sentenceRange.collapsed) {
            next += HighlightRangeSpec(
                id = SYNC_SENTENCE_HIGHLIGHT_ID,
                range = sentenceRange,
                category = HighlightCategory.IMPORTANT,
                alpha = 0.16f
            )
        }
        if (wordRange != null && !wordRange.collapsed) {
            next += HighlightRangeSpec(
                id = SYNC_WORD_HIGHLIGHT_ID,
                range = wordRange,
                category = HighlightCategory.AUDIO_SYNC,
                alpha = 0.28f
            )
        }
        highlightEngine.setHighlights(next)
    }

    fun pause() {
        if (syncJob == null || isPaused) return
        isPaused = true
        pausedElapsedMs = (clockMs() - currentStartMs).coerceAtLeast(0L)
        syncJob?.cancel()
        syncJob = null
        _syncState.value = _syncState.value.copy(isPlaying = false)
    }

    fun resume() {
        if (!isPaused || wordTimeline.isEmpty()) return
        val text = _syncState.value.fullText
        val label = _syncState.value.sourceLabel
        isPaused = false
        runTimelineLoop(text, label, initialElapsedMs = pausedElapsedMs)
    }

    fun stop() {
        syncJob?.cancel()
        syncJob = null
        isPaused = false
        pausedElapsedMs = 0L
        wordTimeline = emptyList()
        sentenceTimeline = emptyList()
        highlightEngine.removeHighlight(SYNC_WORD_HIGHLIGHT_ID)
        highlightEngine.removeHighlight(SYNC_SENTENCE_HIGHLIGHT_ID)
        _syncState.value = AudioSyncState()
    }

    private fun runTimelineLoop(
        text: String,
        sourceLabel: String,
        initialElapsedMs: Long = 0L
    ) {
        syncJob?.cancel()
        currentStartMs = clockMs() - initialElapsedMs
        val totalEndMs = wordTimeline.maxOfOrNull { it.endMs } ?: 0L
        syncJob = scope.launch {
            try {
                while (isActive) {
                    val elapsed = (clockMs() - currentStartMs).coerceAtLeast(0L)
                    seekToPositionMs(text, elapsed, sourceLabel)
                    if (elapsed > totalEndMs + 150L) break
                    delay(45L)
                }
                _syncState.value = _syncState.value.copy(isPlaying = false)
                highlightEngine.removeHighlight(SYNC_WORD_HIGHLIGHT_ID)
                highlightEngine.removeHighlight(SYNC_SENTENCE_HIGHLIGHT_ID)
            } catch (ce: CancellationException) {
                throw ce
            }
        }
    }

    companion object {
        const val SYNC_WORD_HIGHLIGHT_ID = "audio_sync_word"
        const val SYNC_SENTENCE_HIGHLIGHT_ID = "audio_sync_sentence"

        fun buildTimelinesFromElevenLabs(
            text: String,
            alignment: ElevenLabsAlignmentResult
        ): Pair<List<WordTimestamp>, List<SentenceTimestamp>> {
            if (text.isBlank() || alignment.characters.isEmpty()) {
                return emptyList<WordTimestamp>() to emptyList()
            }
            val words = mutableListOf<WordTimestamp>()
            val count = minOf(text.length, alignment.startTimesSec.size, alignment.endTimesSec.size)
            var idx = 0
            while (idx < count) {
                while (idx < count && text[idx].isWhitespace()) idx++
                if (idx >= count) break
                val start = idx
                while (idx < count && !text[idx].isWhitespace()) idx++
                val end = idx
                val startMs = (alignment.startTimesSec[start] * 1000.0).toLong().coerceAtLeast(0L)
                val endMs = (alignment.endTimesSec[(end - 1).coerceAtLeast(start)] * 1000.0)
                    .toLong().coerceAtLeast(startMs + 80L)
                words += WordTimestamp(
                    word = text.substring(start, end),
                    startChar = start,
                    endChar = end,
                    startMs = startMs,
                    endMs = endMs
                )
            }
            val sentences = groupWordsIntoSentences(text, words)
            return words to sentences
        }

        fun buildEstimatedTimelines(
            text: String,
            wordsPerMinute: Float = 155f
        ): Pair<List<WordTimestamp>, List<SentenceTimestamp>> {
            if (text.isBlank()) return emptyList<WordTimestamp>() to emptyList()
            val baseWordMs = ((60_000f / wordsPerMinute.coerceIn(80f, 260f))).toLong()
            val words = mutableListOf<WordTimestamp>()
            var cursorMs = 0L
            var idx = 0
            while (idx < text.length) {
                while (idx < text.length && text[idx].isWhitespace()) idx++
                if (idx >= text.length) break
                val start = idx
                while (idx < text.length && !text[idx].isWhitespace()) idx++
                val end = idx
                val token = text.substring(start, end)
                val lengthFactor = (token.length / 5f).coerceIn(0.65f, 1.85f)
                val punctuationPause = when {
                    token.endsWith(".") || token.endsWith("!") || token.endsWith("?") || token.endsWith("।") -> 240L
                    token.endsWith(",") || token.endsWith(";") || token.endsWith(":") -> 120L
                    else -> 0L
                }
                val durMs = (baseWordMs * lengthFactor).toLong().coerceAtLeast(140L)
                words += WordTimestamp(
                    word = token,
                    startChar = start,
                    endChar = end,
                    startMs = cursorMs,
                    endMs = cursorMs + durMs
                )
                cursorMs += durMs + punctuationPause
            }
            val sentences = groupWordsIntoSentences(text, words)
            return words to sentences
        }

        private fun groupWordsIntoSentences(
            text: String,
            words: List<WordTimestamp>
        ): List<SentenceTimestamp> {
            if (words.isEmpty()) return emptyList()
            val sentences = mutableListOf<SentenceTimestamp>()
            var sentStartIdx = 0
            for (i in words.indices) {
                val w = words[i].word
                val endsSentence = w.endsWith(".") || w.endsWith("!") || w.endsWith("?") || w.endsWith("।")
                if (endsSentence || i == words.lastIndex) {
                    val first = words[sentStartIdx]
                    val last = words[i]
                    sentences += SentenceTimestamp(
                        sentence = text.substring(first.startChar, last.endChar),
                        startChar = first.startChar,
                        endChar = last.endChar,
                        startMs = first.startMs,
                        endMs = last.endMs
                    )
                    sentStartIdx = i + 1
                }
            }
            return sentences
        }
    }
}
