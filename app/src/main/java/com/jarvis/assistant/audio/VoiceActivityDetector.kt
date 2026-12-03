package com.jarvis.assistant.audio

import kotlin.math.max

/**
 * Adaptive Voice Activity Detection (VAD) and Full-Duplex Barge-In Detector.
 *
 * Supports:
 * - Adaptive ambient noise floor tracking during quiet intervals.
 * - Normal conversational speech onset & silence hangover detection.
 * - Reliable barge-in interruption while the assistant is actively speaking
 *   over BOTH headsets and phone loudspeakers (using echo-compensated thresholds
 *   and spectral speech-band checks to prevent false self-interruption).
 */
class VoiceActivityDetector(
    private var minThreshold: Float = 0.05f,
    private var noiseMultiplier: Float = 2.0f,
    private var startFrames: Int = 5,
    private var silenceHangoverMs: Long = 1250L,
    private var postPlaybackDecayMs: Long = 650L
) {
    enum class Sensitivity {
        LOW,
        NORMAL,
        HIGH
    }

    enum class SpeechSource {
        USER_SPEECH,
        JARVIS_TTS,
        BACKGROUND_MEDIA,
        NOISE
    }

    data class FrameDecision(
        val isVoiced: Boolean,
        val shouldBargeIn: Boolean,
        val speechStarted: Boolean,
        val speechEnded: Boolean,
        val activeThreshold: Float
    )

    var ambientNoiseFloor: Float = 0.03f
        private set

    var consecutiveVoicedFrames: Int = 0
        private set

    var totalVoicedFramesInUtterance: Int = 0
        private set

    var isSpeechActive: Boolean = false
        private set

    var lastSpeechDetectedTimeMs: Long = 0L
        private set

    private var smoothedPlaybackAmp: Float = 0f
    private var adaptiveMediaFloor: Float = 0.06f
    private var bargeInConsecutiveFrames: Int = 0
    private var sensitivity: Sensitivity = Sensitivity.NORMAL

    @Volatile
    private var ttsActive: Boolean = false

    @Volatile
    private var ttsLastUtteranceText: String = ""

    @Volatile
    private var ttsLastEndedMs: Long = 0L

    fun markTtsPlayback(
        isActive: Boolean,
        utteranceText: String = "",
        nowMs: Long = System.currentTimeMillis()
    ) {
        ttsActive = isActive
        if (utteranceText.isNotBlank()) {
            ttsLastUtteranceText = utteranceText.trim()
        }
        if (isActive) {
            // Treat active Android TextToSpeech synthesis similarly to moderate speaker output
            smoothedPlaybackAmp = max(smoothedPlaybackAmp, 0.42f)
        } else {
            ttsLastEndedMs = nowMs
        }
    }

    fun isTtsOrPlaybackEchoWindow(nowMs: Long, lastPlaybackEndTimeMs: Long, hasHeadset: Boolean): Boolean {
        if (ttsActive) return true
        val effectiveEnd = max(lastPlaybackEndTimeMs, ttsLastEndedMs)
        val decayMs = if (hasHeadset) 220L else postPlaybackDecayMs
        return effectiveEnd > 0L && (nowMs - effectiveEnd) < decayMs
    }

    /**
     * Distinguishes real user barge-in / commands from JARVIS's own TTS or loudspeaker echo.
     */
    fun classifyUtteranceSource(
        transcript: String,
        lastAssistantUtterance: String = ttsLastUtteranceText,
        isAssistantSpeaking: Boolean = ttsActive,
        externalMediaPlaying: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
        lastPlaybackEndTimeMs: Long = ttsLastEndedMs,
        hasHeadset: Boolean = false,
        ownerVoiceConfigured: Boolean = false,
        ownerVoiceVerified: Boolean = true,
        explicitWakeOrQuestionCue: Boolean = false,
        hasLocalVadActivity: Boolean = false
    ): SpeechSource {
        val cleanTranscript = transcript.lowercase()
            .replace(Regex("[^\\p{L}\\p{N} ]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (cleanTranscript.length < 2) return SpeechSource.NOISE

        val explicitBargeInCues = setOf(
            "stop", "pause", "cancel", "jarvis", "wait", "রুকো", "থামো", "বন্ধ",
            "জারভিস", "জার্ভিস", "hey", "listen", "full", "screen", "skip", "next",
            "volume", "mute", "unmute", "play", "open", "close", "hello", "hi"
        )
        val transcriptWords = cleanTranscript.split(' ').filter { it.isNotBlank() }

        val effectiveEnd = max(lastPlaybackEndTimeMs, ttsLastEndedMs)
        val insideEchoCorrelationWindow = isAssistantSpeaking ||
            (effectiveEnd > 0L && (nowMs - effectiveEnd) <= 4_200L)

        val assistantReference = lastAssistantUtterance.ifBlank { ttsLastUtteranceText }
            .lowercase()
            .replace(Regex("[^\\p{L}\\p{N} ]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

        if (insideEchoCorrelationWindow && assistantReference.isNotBlank()) {
            val userSet = transcriptWords.filter { it.length > 1 }.toSet()
            val refSet = assistantReference.split(' ').filter { it.length > 1 }.toSet()
            if (userSet.isNotEmpty() && refSet.isNotEmpty()) {
                val overlapCount = userSet.intersect(refSet).size
                val containment = overlapCount.toFloat() / userSet.size.toFloat()
                val jaccard = overlapCount.toFloat() / userSet.union(refSet).size.toFloat()
                val exactSubstring = assistantReference.contains(cleanTranscript) ||
                    (cleanTranscript.length >= 10 && cleanTranscript.contains(assistantReference))
                val hasExplicitBargeCue = transcriptWords.any { it in explicitBargeInCues } && overlapCount == 0

                if (!hasExplicitBargeCue && (exactSubstring || containment >= 0.55f || jaccard >= 0.45f)) {
                    return SpeechSource.JARVIS_TTS
                }
            }
        }

        if (externalMediaPlaying) {
            val hasWakeOrCommandCue = explicitWakeOrQuestionCue ||
                transcriptWords.any { it in explicitBargeInCues }
            if (!hasHeadset && ownerVoiceConfigured && !ownerVoiceVerified && !hasWakeOrCommandCue && !hasLocalVadActivity) {
                return SpeechSource.BACKGROUND_MEDIA
            }
            if (transcriptWords.size <= 3 && !hasWakeOrCommandCue && !hasLocalVadActivity) {
                return SpeechSource.BACKGROUND_MEDIA
            }
        }

        return SpeechSource.USER_SPEECH
    }

    fun setSensitivity(mode: Sensitivity) {
        sensitivity = mode
        when (mode) {
            Sensitivity.LOW -> {
                minThreshold = 0.07f
                startFrames = 6
            }
            Sensitivity.NORMAL -> {
                minThreshold = 0.042f
                startFrames = 5
            }
            Sensitivity.HIGH -> {
                minThreshold = 0.028f
                startFrames = 4
            }
        }
    }

    fun setSensitivity(name: String) {
        val parsed = when (name.trim().lowercase()) {
            "low" -> Sensitivity.LOW
            "high" -> Sensitivity.HIGH
            else -> Sensitivity.NORMAL
        }
        setSensitivity(parsed)
    }

    fun setSilenceHangoverMs(hangoverMs: Long) {
        silenceHangoverMs = hangoverMs.coerceIn(250L, 2500L)
    }

    fun updatePlaybackAmplitude(playbackAmplitude: Float) {
        val clamped = playbackAmplitude.coerceIn(0f, 1f)
        // Fast attack, gentle peak-hold release to cover loudspeaker-to-mic acoustic travel (~80-180ms)
        smoothedPlaybackAmp = if (clamped >= smoothedPlaybackAmp) {
            clamped
        } else {
            smoothedPlaybackAmp * 0.92f + clamped * 0.08f
        }
    }

    fun resetPlaybackTracking() {
        smoothedPlaybackAmp = 0f
        bargeInConsecutiveFrames = 0
        ttsActive = false
    }

    fun resetUtterance() {
        consecutiveVoicedFrames = 0
        totalVoicedFramesInUtterance = 0
        isSpeechActive = false
        bargeInConsecutiveFrames = 0
    }

    private fun isImpulsiveTransient(frequencyData: AudioFrequencyData): Boolean {
        if (frequencyData.crestFactor <= 0f) return false
        val sharpHighTransient = frequencyData.high > frequencyData.mid * 1.35f || frequencyData.zcr > 0.35f
        return frequencyData.crestFactor > 5.8f && sharpHighTransient
    }

    /**
     * Evaluates one incoming 20ms microphone PCM frame.
     */
    fun processFrame(
        amplitude: Float,
        frequencyData: AudioFrequencyData,
        nowMs: Long,
        isAssistantSpeaking: Boolean,
        hasHeadset: Boolean,
        externalMediaPlaying: Boolean,
        lastPlaybackEndTimeMs: Long,
        bargeInEnabled: Boolean = true
    ): FrameDecision {
        // 1. Acoustic Echo Decay Protection right after playback ends
        val decayWindowMs = if (hasHeadset) 220L else postPlaybackDecayMs
        if (!isAssistantSpeaking && lastPlaybackEndTimeMs > 0L && (nowMs - lastPlaybackEndTimeMs) < decayWindowMs) {
            consecutiveVoicedFrames = 0
            bargeInConsecutiveFrames = 0
            return FrameDecision(
                isVoiced = false,
                shouldBargeIn = false,
                speechStarted = false,
                speechEnded = false,
                activeThreshold = 1.0f
            )
        }

        val impulsiveNoise = isImpulsiveTransient(frequencyData)

        // 2. While assistant is actively speaking -> Barge-In detection mode
        if (isAssistantSpeaking) {
            if (!bargeInEnabled) {
                consecutiveVoicedFrames = 0
                bargeInConsecutiveFrames = 0
                return FrameDecision(
                    isVoiced = false,
                    shouldBargeIn = false,
                    speechStarted = false,
                    speechEnded = false,
                    activeThreshold = 1.0f
                )
            }

            val requiredFrames: Int
            val bargeInThreshold: Float
            val spectralSpeechConfirm: Boolean

            if (hasHeadset) {
                requiredFrames = when (sensitivity) {
                    Sensitivity.HIGH -> 3
                    Sensitivity.NORMAL -> 3
                    Sensitivity.LOW -> 4
                } + if (externalMediaPlaying) 1 else 0
                val baseHeadset = when (sensitivity) {
                    Sensitivity.HIGH -> 0.15f
                    Sensitivity.NORMAL -> 0.20f
                    Sensitivity.LOW -> 0.26f
                }
                bargeInThreshold = max(baseHeadset, ambientNoiseFloor * 2.5f)
                spectralSpeechConfirm = !impulsiveNoise
            } else {
                // Loudspeaker barge-in: guard against playback echo & external YouTube/media speaker audio
                // using echo-compensated threshold + vocal pitch/mid-band speech presence.
                requiredFrames = when (sensitivity) {
                    Sensitivity.HIGH -> 4
                    Sensitivity.NORMAL -> 5
                    Sensitivity.LOW -> 6
                } + if (externalMediaPlaying) 2 else 0
                val baseSpeakerMin = when (sensitivity) {
                    Sensitivity.HIGH -> 0.19f
                    Sensitivity.NORMAL -> 0.25f
                    Sensitivity.LOW -> 0.34f
                } + if (externalMediaPlaying) 0.08f else 0f
                val echoMargin = when (sensitivity) {
                    Sensitivity.HIGH -> 1.24f
                    Sensitivity.NORMAL -> 1.35f
                    Sensitivity.LOW -> 1.48f
                }
                bargeInThreshold = maxOf(
                    baseSpeakerMin,
                    ambientNoiseFloor * 2.8f,
                    (smoothedPlaybackAmp * echoMargin).coerceAtMost(0.92f),
                    if (externalMediaPlaying) (adaptiveMediaFloor + 0.14f).coerceAtMost(0.52f) else 0f
                )
                val speechBandEnergy = frequencyData.mid + (frequencyData.high * 0.45f)
                val notBoomEcho = frequencyData.bass <= (frequencyData.mid * 2.2f + 0.05f)
                val vocalPitchRange = frequencyData.pitchHz <= 0f || frequencyData.pitchHz in 75f..1400f
                val clearSpeakerMargin = smoothedPlaybackAmp < 0.25f ||
                    amplitude >= (smoothedPlaybackAmp + 0.14f) ||
                    amplitude >= 0.95f
                spectralSpeechConfirm = !impulsiveNoise &&
                    notBoomEcho &&
                    vocalPitchRange &&
                    clearSpeakerMargin &&
                    speechBandEnergy >= if (externalMediaPlaying) 0.22f else 0.16f
            }

            if (amplitude > bargeInThreshold && spectralSpeechConfirm) {
                bargeInConsecutiveFrames++
                if (bargeInConsecutiveFrames >= requiredFrames) {
                    bargeInConsecutiveFrames = 0
                    consecutiveVoicedFrames = requiredFrames
                    totalVoicedFramesInUtterance = requiredFrames
                    isSpeechActive = true
                    lastSpeechDetectedTimeMs = nowMs
                    return FrameDecision(
                        isVoiced = true,
                        shouldBargeIn = true,
                        speechStarted = true,
                        speechEnded = false,
                        activeThreshold = bargeInThreshold
                    )
                }
            } else {
                if (bargeInConsecutiveFrames > 0) bargeInConsecutiveFrames--
            }

            return FrameDecision(
                isVoiced = false,
                shouldBargeIn = false,
                speechStarted = false,
                speechEnded = false,
                activeThreshold = bargeInThreshold
            )
        }

        // Decay playback tracker rapidly when not speaking
        if (smoothedPlaybackAmp > 0.001f) {
            smoothedPlaybackAmp *= 0.7f
            if (smoothedPlaybackAmp < 0.005f) smoothedPlaybackAmp = 0f
        }
        bargeInConsecutiveFrames = 0

        // 3. Normal Listening Mode
        if (amplitude < 0.10f) {
            ambientNoiseFloor = (ambientNoiseFloor * 0.97f + amplitude * 0.03f).coerceIn(0.015f, 0.10f)
        }

        if (externalMediaPlaying) {
            val isVocalCandidate = amplitude >= minThreshold &&
                frequencyData.mid >= frequencyData.bass * 1.1f &&
                frequencyData.mid >= amplitude * 0.45f &&
                !impulsiveNoise
            if (!isSpeechActive && !isVocalCandidate) {
                val rawTarget = amplitude.coerceAtMost(0.28f)
                val alpha = if (rawTarget > adaptiveMediaFloor) 0.24f else 0.08f
                adaptiveMediaFloor = (adaptiveMediaFloor * (1f - alpha) + rawTarget * alpha).coerceIn(0.045f, 0.25f)
            }
        } else {
            adaptiveMediaFloor = 0.06f
        }

        val voiceThreshold = if (externalMediaPlaying) {
            val mediaMargin = when (sensitivity) {
                Sensitivity.HIGH -> 0.035f
                Sensitivity.NORMAL -> 0.055f
                Sensitivity.LOW -> 0.085f
            }
            maxOf(minThreshold * 1.15f, ambientNoiseFloor * 2.0f, adaptiveMediaFloor + mediaMargin).coerceAtMost(0.35f)
        } else {
            maxOf(minThreshold, ambientNoiseFloor * noiseMultiplier)
        }

        val mediaVocalOk = if (!externalMediaPlaying || frequencyData.amplitude <= 0.001f) {
            true
        } else {
            val speechBandEnergy = frequencyData.mid + (frequencyData.high * 0.45f)
            val pitchOk = frequencyData.pitchHz <= 0f || frequencyData.pitchHz in 75f..1500f
            val bassOk = frequencyData.bass <= (frequencyData.mid * 2.5f + 0.08f)
            pitchOk && bassOk && (isSpeechActive || speechBandEnergy >= voiceThreshold * 0.30f)
        }

        val acceptedVoice = amplitude > voiceThreshold && mediaVocalOk && (!impulsiveNoise || isSpeechActive)
        return if (acceptedVoice) {
            consecutiveVoicedFrames++
            lastSpeechDetectedTimeMs = nowMs
            var startedNow = false
            if (consecutiveVoicedFrames >= startFrames) {
                if (!isSpeechActive) {
                    isSpeechActive = true
                    totalVoicedFramesInUtterance = maxOf(totalVoicedFramesInUtterance, consecutiveVoicedFrames)
                    startedNow = true
                } else {
                    totalVoicedFramesInUtterance++
                }
            }
            FrameDecision(
                isVoiced = true,
                shouldBargeIn = false,
                speechStarted = startedNow,
                speechEnded = false,
                activeThreshold = voiceThreshold
            )
        } else {
            if (consecutiveVoicedFrames > 0) consecutiveVoicedFrames--
            val silentMs = if (lastSpeechDetectedTimeMs > 0L) (nowMs - lastSpeechDetectedTimeMs) else Long.MAX_VALUE
            val endedNow = isSpeechActive && silentMs >= silenceHangoverMs
            FrameDecision(
                isVoiced = false,
                shouldBargeIn = false,
                speechStarted = false,
                speechEnded = endedNow,
                activeThreshold = voiceThreshold
            )
        }
    }
}
