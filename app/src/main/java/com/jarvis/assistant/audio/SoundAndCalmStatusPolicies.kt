package com.jarvis.assistant.audio

import com.jarvis.assistant.automation.session.AvatarState

/**
 * Semantic acoustic feedback categories modeled on serene futuristic AI cues:
 * warm process-start shimmer, gentle ambient compute pulse, crystalline lock-in chime,
 * muted soft attention tone, and matte standby tap.
 */
enum class SemanticSoundCue {
    NONE,
    PROCESS_START,
    PROCESSING_PULSE,
    MODEL_READY,
    SOFT_ERROR,
    STANDBY_PAUSE,
    WAKE
}

data class SoundFeedbackPolicyConfig(
    val globalCooldownMs: Long = 2_400L,
    val processingPulseCooldownMs: Long = 14_000L,
    val pausedCooldownMs: Long = 4_000L,
    val readyCooldownMs: Long = 3_500L,
    val errorCooldownMs: Long = 4_000L
)

/**
 * Pure thread-safe policy eliminating repetitive, noisy, overlapping state sounds.
 * - Never chimes on IDLE auto-resets, LISTENING, or SPEAKING.
 * - Never chimes over active Gemini Live playback, TTS playback, or user speech.
 * - Enforces generous global and category cooldowns so THINKING/PROCESSING loops stay tranquil.
 */
class SoundFeedbackPolicy(
    private val config: SoundFeedbackPolicyConfig = SoundFeedbackPolicyConfig()
) {
    private val lock = Any()
    private var lastState: AvatarState = AvatarState.IDLE
    private var lastCue: SemanticSoundCue = SemanticSoundCue.NONE
    private var lastPlayedAtMs: Long = -100_000L
    private val lastCueTimeMs = HashMap<SemanticSoundCue, Long>()

    fun evaluate(
        state: AvatarState,
        audioFeedbackEnabled: Boolean,
        silentExecutionMode: Boolean,
        isLiveSpeakerActive: Boolean,
        isTtsSpeaking: Boolean,
        isUserSpeaking: Boolean = false,
        nowMs: Long = System.currentTimeMillis()
    ): SemanticSoundCue {
        synchronized(lock) {
            val previousState = lastState
            lastState = state

            if (!audioFeedbackEnabled || silentExecutionMode || isLiveSpeakerActive || isTtsSpeaking) {
                return SemanticSoundCue.NONE
            }
            if (isUserSpeaking && state !in setOf(AvatarState.FAILED, AvatarState.ERROR)) {
                return SemanticSoundCue.NONE
            }

            val candidate = when (state) {
                AvatarState.IDLE,
                AvatarState.LISTENING,
                AvatarState.SPEAKING,
                AvatarState.DISCONNECTED,
                AvatarState.ENDED,
                AvatarState.RECONNECTING,
                AvatarState.CONNECTING,
                AvatarState.ACKNOWLEDGING -> SemanticSoundCue.NONE

                AvatarState.EXECUTING,
                AvatarState.PLANNING,
                AvatarState.THINKING,
                AvatarState.VERIFYING -> {
                    val wasWorking = previousState in setOf(
                        AvatarState.EXECUTING,
                        AvatarState.PLANNING,
                        AvatarState.THINKING,
                        AvatarState.VERIFYING
                    )
                    if (!wasWorking) SemanticSoundCue.PROCESS_START else SemanticSoundCue.PROCESSING_PULSE
                }

                AvatarState.SUCCESS -> SemanticSoundCue.MODEL_READY
                AvatarState.FAILED, AvatarState.ERROR, AvatarState.WARNING, AvatarState.RETRYING -> SemanticSoundCue.SOFT_ERROR
                AvatarState.PAUSED, AvatarState.WAITING -> SemanticSoundCue.STANDBY_PAUSE
            }

            if (candidate == SemanticSoundCue.NONE) return SemanticSoundCue.NONE

            // Avoid double playing PROCESS_START and immediately pulsing
            if (nowMs - lastPlayedAtMs < config.globalCooldownMs &&
                !(candidate == SemanticSoundCue.MODEL_READY && lastCue != SemanticSoundCue.MODEL_READY)
            ) {
                return SemanticSoundCue.NONE
            }

            val cueCooldown = when (candidate) {
                SemanticSoundCue.PROCESS_START -> 5_500L
                SemanticSoundCue.PROCESSING_PULSE -> config.processingPulseCooldownMs
                SemanticSoundCue.MODEL_READY -> config.readyCooldownMs
                SemanticSoundCue.SOFT_ERROR -> config.errorCooldownMs
                SemanticSoundCue.STANDBY_PAUSE -> config.pausedCooldownMs
                SemanticSoundCue.WAKE -> 2_000L
                SemanticSoundCue.NONE -> 0L
            }

            val prevCueAt = lastCueTimeMs[candidate] ?: -100_000L
            if (nowMs - prevCueAt < cueCooldown) {
                return SemanticSoundCue.NONE
            }

            lastCue = candidate
            lastPlayedAtMs = nowMs
            lastCueTimeMs[candidate] = nowMs
            if (candidate == SemanticSoundCue.PROCESS_START) {
                lastCueTimeMs[SemanticSoundCue.PROCESSING_PULSE] = nowMs
            }
            return candidate
        }
    }

    fun reset() {
        synchronized(lock) {
            lastState = AvatarState.IDLE
            lastCue = SemanticSoundCue.NONE
            lastPlayedAtMs = -100_000L
            lastCueTimeMs.clear()
        }
    }
}

enum class CalmStatusPhase {
    PROCESS_STARTED,
    PROCESSING_ONGOING,
    DELAY_NOTICE,
    MODEL_OR_TASK_READY,
    STANDBY_PAUSED
}

enum class CalmStatusLanguage {
    BENGALI,
    HINDI,
    ENGLISH
}

data class CalmStatusDecision(
    val shouldSpeak: Boolean,
    val phrase: String = "",
    val language: CalmStatusLanguage = CalmStatusLanguage.ENGLISH,
    val reason: String = ""
)

data class CalmStatusPolicyConfig(
    val globalCooldownMs: Long = 6_500L,
    val ongoingReminderCooldownMs: Long = 18_000L,
    val ongoingMinWaitAfterStartMs: Long = 3_000L,
    val readyCooldownMs: Long = 5_000L
)

/**
 * Determines contextually WHEN and WHAT JARVIS should announce softly in a calm AI tone
 * (e.g., "Process started", "Processing...", "Model ready") so spoken status never collides
 * with active user speech, live Gemini voice playback, or rapid responses.
 */
class CalmStatusPolicy(
    private val config: CalmStatusPolicyConfig = CalmStatusPolicyConfig()
) {
    private val lock = Any()
    private var lastAnnouncementAtMs: Long = -100_000L
    private var lastOngoingAtMs: Long = -100_000L
    private var lastReadyAtMs: Long = -100_000L
    private var processStartedAtMs: Long = 0L

    fun markProcessStarted(nowMs: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            processStartedAtMs = nowMs
        }
    }

    fun evaluate(
        phase: CalmStatusPhase,
        audioFeedbackEnabled: Boolean,
        silentExecutionMode: Boolean,
        isLiveSpeakerActive: Boolean,
        isTtsSpeaking: Boolean,
        isUserSpeaking: Boolean,
        assistantAlreadySpoke: Boolean = false,
        preferredLanguage: String = "",
        recentUserUtterance: String = "",
        nowMs: Long = System.currentTimeMillis(),
        isLiveVoiceSessionConnected: Boolean = false
    ): CalmStatusDecision {
        synchronized(lock) {
            val lang = resolveLanguage(preferredLanguage, recentUserUtterance)
            if (!audioFeedbackEnabled) {
                return CalmStatusDecision(false, language = lang, reason = "audio_feedback_disabled")
            }
            if (silentExecutionMode) {
                return CalmStatusDecision(false, language = lang, reason = "silent_execution_mode")
            }
            if (isLiveVoiceSessionConnected &&
                (phase == CalmStatusPhase.PROCESS_STARTED || phase == CalmStatusPhase.PROCESSING_ONGOING)
            ) {
                return CalmStatusDecision(false, language = lang, reason = "live_voice_session_connected")
            }
            if (isLiveSpeakerActive) {
                return CalmStatusDecision(false, language = lang, reason = "live_speaker_active")
            }
            if (isTtsSpeaking) {
                return CalmStatusDecision(false, language = lang, reason = "tts_already_speaking")
            }
            if (isUserSpeaking) {
                return CalmStatusDecision(false, language = lang, reason = "user_speaking")
            }
            if (phase == CalmStatusPhase.MODEL_OR_TASK_READY && assistantAlreadySpoke) {
                return CalmStatusDecision(false, language = lang, reason = "assistant_already_spoke")
            }

            if (nowMs - lastAnnouncementAtMs < config.globalCooldownMs) {
                return CalmStatusDecision(false, language = lang, reason = "global_cooldown")
            }

            when (phase) {
                CalmStatusPhase.PROCESS_STARTED -> {
                    processStartedAtMs = nowMs
                }
                CalmStatusPhase.PROCESSING_ONGOING -> {
                    if (processStartedAtMs > 0L && nowMs - processStartedAtMs < config.ongoingMinWaitAfterStartMs) {
                        return CalmStatusDecision(false, language = lang, reason = "too_early_after_start")
                    }
                    if (nowMs - lastOngoingAtMs < config.ongoingReminderCooldownMs) {
                        return CalmStatusDecision(false, language = lang, reason = "ongoing_cooldown")
                    }
                    lastOngoingAtMs = nowMs
                }
                CalmStatusPhase.DELAY_NOTICE -> {
                    if (nowMs - lastOngoingAtMs < config.globalCooldownMs) {
                        return CalmStatusDecision(false, language = lang, reason = "delay_cooldown")
                    }
                    lastOngoingAtMs = nowMs
                }
                CalmStatusPhase.MODEL_OR_TASK_READY -> {
                    if (nowMs - lastReadyAtMs < config.readyCooldownMs) {
                        return CalmStatusDecision(false, language = lang, reason = "ready_cooldown")
                    }
                    lastReadyAtMs = nowMs
                }
                CalmStatusPhase.STANDBY_PAUSED -> Unit
            }

            lastAnnouncementAtMs = nowMs
            return CalmStatusDecision(
                shouldSpeak = true,
                phrase = phraseFor(phase, lang),
                language = lang,
                reason = "approved"
            )
        }
    }

    fun reset() {
        synchronized(lock) {
            lastAnnouncementAtMs = -100_000L
            lastOngoingAtMs = -100_000L
            lastReadyAtMs = -100_000L
            processStartedAtMs = 0L
        }
    }

    companion object {
        fun resolveLanguage(preferredLanguage: String, recentUtterance: String): CalmStatusLanguage {
            val pref = preferredLanguage.trim().lowercase()
            if (pref.contains("bengali") || pref.contains("bangla") || pref == "bn") {
                return CalmStatusLanguage.BENGALI
            }
            if (pref.contains("hindi") || pref == "hi") {
                return CalmStatusLanguage.HINDI
            }
            val hasBengaliScript = recentUtterance.any { it in '\u0980'..'\u09FF' }
            if (hasBengaliScript) return CalmStatusLanguage.BENGALI
            val hasDevanagari = recentUtterance.any { it in '\u0900'..'\u097F' }
            if (hasDevanagari) return CalmStatusLanguage.HINDI
            if (pref.contains("english") || pref == "en") {
                return CalmStatusLanguage.ENGLISH
            }
            return CalmStatusLanguage.ENGLISH
        }

        fun phraseFor(phase: CalmStatusPhase, language: CalmStatusLanguage): String = when (language) {
            CalmStatusLanguage.BENGALI -> when (phase) {
                CalmStatusPhase.PROCESS_STARTED -> "প্রসেস শুরু হয়েছে।"
                CalmStatusPhase.PROCESSING_ONGOING -> "প্রসেস চলছে, একটু অপেক্ষা করুন।"
                CalmStatusPhase.DELAY_NOTICE -> "একটু সময় নিচ্ছি, কাজটি প্রসেস করছি।"
                CalmStatusPhase.MODEL_OR_TASK_READY -> "প্রস্তুত, কাজ সম্পন্ন।"
                CalmStatusPhase.STANDBY_PAUSED -> "বিরতিতে আছি।"
            }
            CalmStatusLanguage.HINDI -> when (phase) {
                CalmStatusPhase.PROCESS_STARTED -> "प्रोसेस शुरू।"
                CalmStatusPhase.PROCESSING_ONGOING -> "प्रोसेस हो रहा है।"
                CalmStatusPhase.DELAY_NOTICE -> "थोड़ा समय लग रहा है, प्रोसेस जारी है।"
                CalmStatusPhase.MODEL_OR_TASK_READY -> "मॉडल तैयार है।"
                CalmStatusPhase.STANDBY_PAUSED -> "विराम मोड।"
            }
            CalmStatusLanguage.ENGLISH -> when (phase) {
                CalmStatusPhase.PROCESS_STARTED -> "Process started."
                CalmStatusPhase.PROCESSING_ONGOING -> "Processing, almost there."
                CalmStatusPhase.DELAY_NOTICE -> "Taking a brief moment, still processing."
                CalmStatusPhase.MODEL_OR_TASK_READY -> "Ready."
                CalmStatusPhase.STANDBY_PAUSED -> "Paused."
            }
        }
    }
}
