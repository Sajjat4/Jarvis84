package com.jarvis.assistant.audio

import com.google.gson.JsonParser
import org.vosk.Model
import org.vosk.Recognizer
import java.util.Locale
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt

data class EnrollmentPromptSpec(
    val stepNumber: Int,
    val phrase: String,
    val languageHint: String,
    val pronunciationTip: String
)

enum class SampleQualityGrade(val label: String) {
    EXCELLENT("Excellent"),
    GOOD("Good"),
    TOO_SHORT("Too Short"),
    TOO_QUIET("Too Quiet"),
    CLIPPED("Distorted / Clipped"),
    TOO_NOISY("High Background Noise")
}

data class SampleAnalysisResult(
    val passedQuality: Boolean,
    val grade: SampleQualityGrade,
    val durationMs: Long,
    val rmsNormalized: Float,
    val snrDb: Float,
    val clippingRatio: Float,
    val voicedFrameRatio: Float,
    val recognizedTranscript: String = "",
    val pronunciationMatched: Boolean = false,
    val voskChecked: Boolean = false,
    val qualitySummary: String,
    val pronunciationSummary: String,
    val speakerVector: FloatArray? = null
)

/**
 * Analyzes 16kHz Mono PCM16 wake-phrase recordings for the 5-step personal enrollment flow.
 *
 * Measures signal duration, RMS level, SNR, clipping, and voiced-frame consistency, and
 * optionally verifies wake-word pronunciation against the loaded Vosk model without claiming
 * to retrain Vosk neural network weights.
 */
object WakeSampleQualityAnalyzer {

    val ENROLLMENT_PROMPTS: List<EnrollmentPromptSpec> = listOf(
        EnrollmentPromptSpec(
            stepNumber = 1,
            phrase = "JARVIS",
            languageHint = "English • Primary Wake Word",
            pronunciationTip = "Speak naturally at a comfortable volume"
        ),
        EnrollmentPromptSpec(
            stepNumber = 2,
            phrase = "Hey JARVIS",
            languageHint = "English • Conversational Greeting",
            pronunciationTip = "Natural everyday pace"
        ),
        EnrollmentPromptSpec(
            stepNumber = 3,
            phrase = "জার্ভিস",
            languageHint = "Bengali • Primary Wake Word",
            pronunciationTip = "Pronounce naturally in Bengali accent"
        ),
        EnrollmentPromptSpec(
            stepNumber = 4,
            phrase = "হেই জার্ভিস",
            languageHint = "Bengali • Greeting + Wake Word",
            pronunciationTip = "Clear Bengali tone"
        ),
        EnrollmentPromptSpec(
            stepNumber = 5,
            phrase = "Jarvis shono",
            languageHint = "Banglish • Wake Command",
            pronunciationTip = "Speak as you would call Jarvis casually"
        )
    )

    private const val SAMPLE_RATE = 16000
    private const val MIN_DURATION_MS = 380L
    private const val MIN_RMS_THRESHOLD = 0.0020f
    private const val MAX_CLIPPING_RATIO = 0.06f
    private const val MIN_VOICED_RATIO = 0.10f
    private const val MIN_SNR_DB = 4.5f

    /**
     * Pure JVM-safe acoustic quality analysis on 16kHz 16-bit mono PCM audio.
     */
    fun analyzeAcousticQuality(
        pcmAudio: ByteArray,
        sampleRate: Int = SAMPLE_RATE
    ): SampleAnalysisResult {
        val totalSamples = pcmAudio.size / 2
        val durationMs = (totalSamples * 1000L) / sampleRate.coerceAtLeast(1)

        if (totalSamples < (sampleRate * MIN_DURATION_MS / 1000L)) {
            return SampleAnalysisResult(
                passedQuality = false,
                grade = SampleQualityGrade.TOO_SHORT,
                durationMs = durationMs,
                rmsNormalized = 0f,
                snrDb = 0f,
                clippingRatio = 0f,
                voicedFrameRatio = 0f,
                qualitySummary = "Recording too short (${durationMs}ms). Speak the full wake phrase cleanly.",
                pronunciationSummary = "Repeat this sample and speak for ~1 second."
            )
        }

        val frameSamples = (sampleRate / 50).coerceAtLeast(160) // 20ms frames
        val frameRmsList = ArrayList<Float>((totalSamples / frameSamples) + 1)

        var sumSq = 0.0
        var clippedCount = 0
        var idx = 0
        var frameSumSq = 0.0
        var frameCount = 0

        while (idx < totalSamples) {
            val low = pcmAudio[idx * 2].toInt() and 0xFF
            val high = pcmAudio[idx * 2 + 1].toInt()
            val sample = ((high shl 8) or low).toShort().toInt()
            if (abs(sample) >= 31500) {
                clippedCount++
            }
            val sq = sample.toDouble() * sample.toDouble()
            sumSq += sq
            frameSumSq += sq
            frameCount++
            if (frameCount == frameSamples) {
                val fRms = (sqrt(frameSumSq / frameCount) / 3500.0).toFloat().coerceIn(0f, 1f)
                frameRmsList.add(fRms)
                frameSumSq = 0.0
                frameCount = 0
            }
            idx++
        }
        if (frameCount > 0) {
            val fRms = (sqrt(frameSumSq / frameCount) / 3500.0).toFloat().coerceIn(0f, 1f)
            frameRmsList.add(fRms)
        }

        val overallRms = (sqrt(sumSq / totalSamples) / 3500.0).toFloat().coerceIn(0f, 1f)
        val clippingRatio = clippedCount.toFloat() / totalSamples.coerceAtLeast(1)

        val sortedFrames = frameRmsList.sorted()
        val noisePercentileIdx = ((sortedFrames.size - 1) * 0.20f).toInt().coerceIn(0, (sortedFrames.size - 1).coerceAtLeast(0))
        val speechPercentileIdx = ((sortedFrames.size - 1) * 0.85f).toInt().coerceIn(0, (sortedFrames.size - 1).coerceAtLeast(0))
        val noiseFloor = sortedFrames.getOrElse(noisePercentileIdx) { 0.0005f }.coerceAtLeast(0.0002f)
        val speechPeakRms = sortedFrames.getOrElse(speechPercentileIdx) { overallRms }.coerceAtLeast(noiseFloor)
        val snrDb = (20.0 * log10((speechPeakRms / noiseFloor).toDouble().coerceAtLeast(1.0))).toFloat()

        val voicedGate = maxOf(0.0022f, noiseFloor * 1.8f)
        val voicedFrames = frameRmsList.count { it >= voicedGate }
        val voicedRatio = if (frameRmsList.isNotEmpty()) voicedFrames.toFloat() / frameRmsList.size else 0f

        val grade: SampleQualityGrade
        val passed: Boolean
        val summary: String

        when {
            clippingRatio > MAX_CLIPPING_RATIO -> {
                grade = SampleQualityGrade.CLIPPED
                passed = false
                summary = "Audio clipped (${(clippingRatio * 100).toInt()}%). Hold phone slightly farther away and repeat."
            }
            overallRms < MIN_RMS_THRESHOLD || voicedRatio < MIN_VOICED_RATIO -> {
                grade = SampleQualityGrade.TOO_QUIET
                passed = false
                summary = "Speech level too faint (RMS=${String.format(Locale.US, "%.4f", overallRms)}). Speak slightly closer and repeat."
            }
            snrDb < MIN_SNR_DB && noiseFloor > 0.01f -> {
                grade = SampleQualityGrade.TOO_NOISY
                passed = false
                summary = "High background noise (SNR=${String.format(Locale.US, "%.1f", snrDb)} dB). Try a quieter spot or speak closer."
            }
            snrDb >= 14f && voicedRatio >= 0.25f -> {
                grade = SampleQualityGrade.EXCELLENT
                passed = true
                summary = "Excellent clarity (${durationMs}ms • SNR ${String.format(Locale.US, "%.1f", snrDb)} dB)"
            }
            else -> {
                grade = SampleQualityGrade.GOOD
                passed = true
                summary = "Good clarity (${durationMs}ms • SNR ${String.format(Locale.US, "%.1f", snrDb)} dB)"
            }
        }

        return SampleAnalysisResult(
            passedQuality = passed,
            grade = grade,
            durationMs = durationMs,
            rmsNormalized = overallRms,
            snrDb = snrDb,
            clippingRatio = clippingRatio,
            voicedFrameRatio = voicedRatio,
            qualitySummary = summary,
            pronunciationSummary = if (passed) "Audio quality verified." else "Tap Repeat to re-record this phrase."
        )
    }

    /**
     * Full analysis combining acoustic quality checks, optional Vosk offline pronunciation check,
     * and speaker biometric vector extraction for local voice profile storage.
     */
    fun evaluateEnrollmentSample(
        pcmAudio: ByteArray,
        prompt: EnrollmentPromptSpec,
        voskModel: Model? = VoskModelManager.model
    ): SampleAnalysisResult {
        val acoustic = analyzeAcousticQuality(pcmAudio)
        if (!acoustic.passedQuality) {
            return acoustic
        }

        val speakerVector = OwnerVoiceManager.extractSpeakerVector(pcmAudio)
        if (speakerVector == null || speakerVector.isEmpty()) {
            return acoustic.copy(
                passedQuality = false,
                grade = SampleQualityGrade.TOO_QUIET,
                qualitySummary = "Insufficient voiced energy for voiceprint extraction. Please repeat cleanly.",
                pronunciationSummary = "Speak the phrase clearly at a natural pace."
            )
        }

        var recognized = ""
        var matched = false
        var voskChecked = false

        if (voskModel != null) {
            voskChecked = true
            recognized = runVoskTranscriptCheck(pcmAudio, voskModel)
            matched = WakeWordMatcher.isWakePhrase(recognized)
        }

        val isBengaliScriptPrompt = prompt.phrase.any { it in '\u0980'..'\u09FF' }
        val pronunciationNote = when {
            !voskChecked -> {
                "Offline Vosk model not loaded yet — acoustic voiceprint verified locally."
            }
            matched -> {
                "Wake phrase pronunciation recognized offline (\"$recognized\")."
            }
            isBengaliScriptPrompt && recognized.isNotBlank() -> {
                "Note: Downloaded Vosk model is English/Banglish-only; Bengali speech captured cleanly (phonetic ASR heard \"$recognized\")."
            }
            recognized.isNotBlank() -> {
                "Offline ASR heard \"$recognized\" instead of \"${prompt.phrase}\" — you can keep this sample or repeat for clearer pronunciation."
            }
            else -> {
                "Acoustic sample is clear, though offline Vosk did not decode text — repeat if spoken too softly."
            }
        }

        return acoustic.copy(
            recognizedTranscript = recognized,
            pronunciationMatched = matched,
            voskChecked = voskChecked,
            pronunciationSummary = pronunciationNote,
            speakerVector = speakerVector
        )
    }

    private fun runVoskTranscriptCheck(pcmAudio: ByteArray, model: Model): String {
        var rec: Recognizer? = null
        return try {
            rec = Recognizer(model, SAMPLE_RATE.toFloat(), PcmWakeWordEngine.WAKE_GRAMMAR)
            var offset = 0
            val chunkSize = 4096
            while (offset < pcmAudio.size) {
                val len = minOf(chunkSize, pcmAudio.size - offset)
                rec.acceptWaveForm(pcmAudio.copyOfRange(offset, offset + len), len)
                offset += len
            }
            val trailingSilence = ByteArray(9600)
            rec.acceptWaveForm(trailingSilence, trailingSilence.size)
            val jsonStr = rec.finalResult.orEmpty()
            if (jsonStr.isBlank()) return ""
            val obj = JsonParser.parseString(jsonStr).asJsonObject
            obj.get("text")?.takeIf { !it.isJsonNull }?.asString?.trim().orEmpty()
        } catch (_: Throwable) {
            ""
        } finally {
            try { rec?.close() } catch (_: Exception) {}
        }
    }
}
