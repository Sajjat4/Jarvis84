package com.jarvis.assistant.automation.video.motion.multimodal

import android.content.Context
import com.jarvis.assistant.automation.video.motion.SoundDesignEngine
import com.jarvis.assistant.automation.video.motion.SpeechTranscriptSegment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs
import kotlin.math.sqrt

data class AudioAnalysisReport(
    val fullTranscript: String,
    val totalDurationMs: Long,
    val detectedLanguage: String,
    val segments: List<SpeechTranscriptSegment>,
    val usedCloudTranscription: Boolean
)

/**
 * Analyzes uploaded audio for Audio-to-Video production:
 * Analyzes RMS acoustic energy, pauses, intensity, and emotion cadence per segment
 * so scene transitions, captions, and audio-reactive visuals match speech cleanly.
 */
class AudioTranscriptAnalyzer(private val context: Context) {

    suspend fun analyzeAudioFile(
        decodedWavFile: File,
        fallbackTopicHint: String = "",
        languageHint: String = "en"
    ): AudioAnalysisReport = withContext(Dispatchers.IO) {
        val samples = SoundDesignEngine.readWavSamples(decodedWavFile)
        val totalMs = if (samples != null && samples.isNotEmpty()) {
            (samples.size * 1000L) / SoundDesignEngine.SAMPLE_RATE
        } else {
            4000L
        }.coerceAtLeast(3000L)

        // Offline deterministic acoustic segmentation & phrase cadence mapping
        val targetSegCount = (totalMs / 4500L).toInt().coerceIn(3, 14)
        val windows = if (samples != null && samples.isNotEmpty()) {
            SoundDesignEngine.segmentWavByEnergy(samples, targetSegments = targetSegCount)
        } else {
            val chunk = totalMs / targetSegCount
            List(targetSegCount) { i -> (i * chunk) to chunk }
        }

        val topicKeywords = extractKeywords(fallbackTopicHint)
        val segments = windows.mapIndexed { idx, (startMs, durMs) ->
            val endMs = (startMs + durMs).coerceAtMost(totalMs)
            val rms = computeSegmentRms(samples, startMs, endMs)
            val hasPause = detectTrailingPause(samples, endMs)
            val emotion = when {
                rms > 0.42f -> "energetic"
                hasPause -> "dramatic"
                rms < 0.14f -> "calm"
                else -> "focused"
            }
            val label = buildSegmentFallbackText(idx, windows.size, fallbackTopicHint, emotion, topicKeywords)
            SpeechTranscriptSegment(
                segmentId = "seg_%02d".format(idx + 1),
                startMs = startMs,
                endMs = endMs,
                text = label,
                keywords = topicKeywords.drop(idx % (topicKeywords.size.coerceAtLeast(1))).take(3),
                intensity = rms.coerceIn(0.25f, 0.98f),
                isPauseAfter = hasPause,
                emotionCue = emotion
            )
        }

        AudioAnalysisReport(
            fullTranscript = segments.joinToString(" ") { it.text },
            totalDurationMs = totalMs,
            detectedLanguage = languageHint,
            segments = segments,
            usedCloudTranscription = false
        )
    }

    private fun enrichAcousticIntensity(
        segments: List<SpeechTranscriptSegment>,
        samples: ShortArray?
    ): List<SpeechTranscriptSegment> {
        if (samples == null || samples.isEmpty()) return segments
        return segments.map { seg ->
            val rms = computeSegmentRms(samples, seg.startMs, seg.endMs)
            val pauseAfter = seg.isPauseAfter || detectTrailingPause(samples, seg.endMs)
            val emotion = when {
                rms > 0.45f -> "energetic"
                pauseAfter -> "dramatic"
                rms < 0.14f -> "calm"
                else -> "clear"
            }
            seg.copy(
                intensity = rms.coerceIn(0.2f, 1.0f),
                isPauseAfter = pauseAfter,
                emotionCue = emotion
            )
        }
    }

    private fun computeSegmentRms(samples: ShortArray?, startMs: Long, endMs: Long): Float {
        if (samples == null || samples.isEmpty()) return 0.55f
        val startIdx = ((startMs * SoundDesignEngine.SAMPLE_RATE) / 1000L).toInt().coerceIn(0, samples.lastIndex)
        val endIdx = ((endMs * SoundDesignEngine.SAMPLE_RATE) / 1000L).toInt().coerceIn(startIdx + 1, samples.size)
        var sumSq = 0.0
        var count = 0
        for (i in startIdx until endIdx step 4) {
            val norm = samples[i] / 32768.0
            sumSq += norm * norm
            count++
        }
        if (count == 0) return 0.5f
        val rms = sqrt(sumSq / count).toFloat()
        return (rms * 2.8f).coerceIn(0.1f, 1.0f)
    }

    private fun detectTrailingPause(samples: ShortArray?, boundaryMs: Long): Boolean {
        if (samples == null || samples.isEmpty()) return false
        val endIdx = ((boundaryMs * SoundDesignEngine.SAMPLE_RATE) / 1000L).toInt().coerceIn(1, samples.size)
        val startIdx = (endIdx - (SoundDesignEngine.SAMPLE_RATE / 5)).coerceAtLeast(0)
        var maxAmp = 0
        for (i in startIdx until endIdx step 2) {
            val a = abs(samples[i].toInt())
            if (a > maxAmp) maxAmp = a
        }
        return maxAmp < 450
    }

    private fun extractKeywords(text: String): List<String> {
        return text.lowercase()
            .replace(Regex("[^\\p{L}\\p{N}\\s]"), " ")
            .split(Regex("\\s+"))
            .filter { it.length >= 3 }
            .distinct()
            .take(8)
    }

    private fun buildSegmentFallbackText(
        idx: Int,
        total: Int,
        topic: String,
        emotion: String,
        keywords: List<String>
    ): String {
        val cleanTopic = topic.ifBlank { "Audio Showcase" }.take(34)
        val kw = keywords.getOrNull(idx % keywords.size.coerceAtLeast(1)) ?: cleanTopic
        return when {
            idx == 0 -> "$cleanTopic — Opening Beat"
            idx == total - 1 -> "$cleanTopic — Closing Impact"
            else -> "${kw.replaceFirstChar { it.uppercase() }} (${emotion.replaceFirstChar { it.uppercase() }} Beat)"
        }
    }
}
