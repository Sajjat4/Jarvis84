package com.jarvis.assistant.audio

import com.jarvis.assistant.vision.ScreenInspectionPolicy

/**
 * Policy governing audio coexistence with external apps (YouTube, Spotify, browsers)
 * and interactive Video Class Tutor auto-pause/resume state.
 */
object AudioFocusPolicy {

    /**
     * Never steal transient duck focus when external media is playing (or when simultaneous
     * media audio is active) so YouTube/video playback stays audible alongside JARVIS's voice
     * without being paused or muted by Android AudioFocus.
     */
    fun shouldRequestDuckFocus(
        externalMediaPlaying: Boolean,
        pausedForClassTutor: Boolean = false
    ): Boolean {
        if (externalMediaPlaying || pausedForClassTutor) return false
        return false
    }
}

class MediaClassTutorState {

    @Volatile
    var isPausedForQuestion: Boolean = false
        private set

    @Volatile
    var pausedAtMs: Long = 0L
        private set

    fun shouldAutoPauseForQuestion(
        screenShareActive: Boolean,
        externalMediaPlaying: Boolean,
        utterance: String
    ): Boolean {
        if (!screenShareActive || !externalMediaPlaying) return false
        if (isPausedForQuestion) return false
        return ScreenInspectionPolicy.isVideoClassQuestion(utterance)
    }

    fun markMediaPausedForQuestion(nowMs: Long = System.currentTimeMillis()) {
        isPausedForQuestion = true
        pausedAtMs = nowMs
    }

    fun consumePendingResumeIfFinished(assistantAudioActive: Boolean): Boolean {
        if (!isPausedForQuestion || assistantAudioActive) return false
        isPausedForQuestion = false
        pausedAtMs = 0L
        return true
    }

    fun reset() {
        isPausedForQuestion = false
        pausedAtMs = 0L
    }
}
