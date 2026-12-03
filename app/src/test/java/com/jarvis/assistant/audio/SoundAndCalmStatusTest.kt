package com.jarvis.assistant.audio

import com.jarvis.assistant.automation.session.AvatarState
import com.jarvis.assistant.automation.session.SessionStateManager
import com.jarvis.assistant.automation.session.VoiceSessionState
import com.jarvis.assistant.automation.voice.VoiceResponseManager
import com.jarvis.assistant.automation.voice.VoiceResponseType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SoundAndCalmStatusTest {

    @Before
    fun setUp() {
        VoiceResponseManager.resetForTests()
        SessionStateManager.resetForTests()
    }

    @Test
    fun `sound policy suppresses IDLE auto-reset LISTENING SPEAKING and active speech`() {
        val policy = SoundFeedbackPolicy()

        assertEquals(
            SemanticSoundCue.NONE,
            policy.evaluate(
                state = AvatarState.IDLE,
                audioFeedbackEnabled = true,
                silentExecutionMode = false,
                isLiveSpeakerActive = false,
                isTtsSpeaking = false,
                nowMs = 1_000L
            )
        )
        assertEquals(
            SemanticSoundCue.NONE,
            policy.evaluate(
                state = AvatarState.LISTENING,
                audioFeedbackEnabled = true,
                silentExecutionMode = false,
                isLiveSpeakerActive = false,
                isTtsSpeaking = false,
                nowMs = 2_000L
            )
        )
        assertEquals(
            SemanticSoundCue.NONE,
            policy.evaluate(
                state = AvatarState.SPEAKING,
                audioFeedbackEnabled = true,
                silentExecutionMode = false,
                isLiveSpeakerActive = true,
                isTtsSpeaking = false,
                nowMs = 3_000L
            )
        )
        // Thinking while Gemini Live audio is playing must remain silent
        assertEquals(
            SemanticSoundCue.NONE,
            policy.evaluate(
                state = AvatarState.THINKING,
                audioFeedbackEnabled = true,
                silentExecutionMode = false,
                isLiveSpeakerActive = true,
                isTtsSpeaking = false,
                nowMs = 4_000L
            )
        )
        // Immediate acknowledgment phase must remain silent without adding chime latency
        assertEquals(
            SemanticSoundCue.NONE,
            policy.evaluate(
                state = AvatarState.ACKNOWLEDGING,
                audioFeedbackEnabled = true,
                silentExecutionMode = false,
                isLiveSpeakerActive = false,
                isTtsSpeaking = false,
                nowMs = 4_500L
            )
        )
    }

    @Test
    fun `sound policy emits single process start then throttles repeated thinking pulses`() {
        val policy = SoundFeedbackPolicy()

        assertEquals(
            SemanticSoundCue.PROCESS_START,
            policy.evaluate(
                state = AvatarState.THINKING,
                audioFeedbackEnabled = true,
                silentExecutionMode = false,
                isLiveSpeakerActive = false,
                isTtsSpeaking = false,
                nowMs = 10_000L
            )
        )
        // Rapid switch to EXECUTING / VERIFYING within cooldown must not chime again
        assertEquals(
            SemanticSoundCue.NONE,
            policy.evaluate(
                state = AvatarState.EXECUTING,
                audioFeedbackEnabled = true,
                silentExecutionMode = false,
                isLiveSpeakerActive = false,
                isTtsSpeaking = false,
                nowMs = 11_000L
            )
        )
        assertEquals(
            SemanticSoundCue.NONE,
            policy.evaluate(
                state = AvatarState.VERIFYING,
                audioFeedbackEnabled = true,
                silentExecutionMode = false,
                isLiveSpeakerActive = false,
                isTtsSpeaking = false,
                nowMs = 15_000L
            )
        )
        // After 14s cooldown, one gentle ambient compute pulse is permitted
        assertEquals(
            SemanticSoundCue.PROCESSING_PULSE,
            policy.evaluate(
                state = AvatarState.THINKING,
                audioFeedbackEnabled = true,
                silentExecutionMode = false,
                isLiveSpeakerActive = false,
                isTtsSpeaking = false,
                nowMs = 26_000L
            )
        )
        // Completion plays MODEL_READY lock-in chime
        assertEquals(
            SemanticSoundCue.MODEL_READY,
            policy.evaluate(
                state = AvatarState.SUCCESS,
                audioFeedbackEnabled = true,
                silentExecutionMode = false,
                isLiveSpeakerActive = false,
                isTtsSpeaking = false,
                nowMs = 27_000L
            )
        )
    }

    @Test
    fun `sound policy respects disabled feedback and silent execution mode`() {
        val policy = SoundFeedbackPolicy()
        assertEquals(
            SemanticSoundCue.NONE,
            policy.evaluate(
                state = AvatarState.SUCCESS,
                audioFeedbackEnabled = false,
                silentExecutionMode = false,
                isLiveSpeakerActive = false,
                isTtsSpeaking = false,
                nowMs = 5_000L
            )
        )
        assertEquals(
            SemanticSoundCue.NONE,
            policy.evaluate(
                state = AvatarState.THINKING,
                audioFeedbackEnabled = true,
                silentExecutionMode = true,
                isLiveSpeakerActive = false,
                isTtsSpeaking = false,
                nowMs = 8_000L
            )
        )
    }

    @Test
    fun `calm status policy speaks in matched language and blocks during active user or Gemini speech`() {
        val policy = CalmStatusPolicy()

        val blockedLive = policy.evaluate(
            phase = CalmStatusPhase.PROCESS_STARTED,
            audioFeedbackEnabled = true,
            silentExecutionMode = false,
            isLiveSpeakerActive = true,
            isTtsSpeaking = false,
            isUserSpeaking = false,
            preferredLanguage = "Bengali",
            nowMs = 10_000L
        )
        assertFalse(blockedLive.shouldSpeak)

        val blockedUser = policy.evaluate(
            phase = CalmStatusPhase.PROCESS_STARTED,
            audioFeedbackEnabled = true,
            silentExecutionMode = false,
            isLiveSpeakerActive = false,
            isTtsSpeaking = false,
            isUserSpeaking = true,
            preferredLanguage = "Bengali",
            nowMs = 10_500L
        )
        assertFalse(blockedUser.shouldSpeak)

        val startBengali = policy.evaluate(
            phase = CalmStatusPhase.PROCESS_STARTED,
            audioFeedbackEnabled = true,
            silentExecutionMode = false,
            isLiveSpeakerActive = false,
            isTtsSpeaking = false,
            isUserSpeaking = false,
            preferredLanguage = "Auto",
            recentUserUtterance = "আমার হোয়াটসঅ্যাপ ওপেন করো",
            nowMs = 12_000L
        )
        assertTrue(startBengali.shouldSpeak)
        assertEquals(CalmStatusLanguage.BENGALI, startBengali.language)
        assertTrue(startBengali.phrase.contains("প্রসেস"))

        // Ongoing right after start (< 3s / < global cooldown) is suppressed
        val tooSoon = policy.evaluate(
            phase = CalmStatusPhase.PROCESSING_ONGOING,
            audioFeedbackEnabled = true,
            silentExecutionMode = false,
            isLiveSpeakerActive = false,
            isTtsSpeaking = false,
            isUserSpeaking = false,
            preferredLanguage = "Hindi",
            nowMs = 13_500L
        )
        assertFalse(tooSoon.shouldSpeak)

        // After wait & cooldown, ongoing Hindi cue is approved
        val hindiOngoing = policy.evaluate(
            phase = CalmStatusPhase.PROCESSING_ONGOING,
            audioFeedbackEnabled = true,
            silentExecutionMode = false,
            isLiveSpeakerActive = false,
            isTtsSpeaking = false,
            isUserSpeaking = false,
            preferredLanguage = "Auto",
            recentUserUtterance = "प्रोसेस चेक करो",
            nowMs = 20_000L
        )
        assertTrue(hindiOngoing.shouldSpeak)
        assertEquals(CalmStatusLanguage.HINDI, hindiOngoing.language)

        // Ready is blocked if Gemini already spoke verbally
        val alreadySpoke = policy.evaluate(
            phase = CalmStatusPhase.MODEL_OR_TASK_READY,
            audioFeedbackEnabled = true,
            silentExecutionMode = false,
            isLiveSpeakerActive = false,
            isTtsSpeaking = false,
            isUserSpeaking = false,
            assistantAlreadySpoke = true,
            preferredLanguage = "English",
            nowMs = 30_000L
        )
        assertFalse(alreadySpoke.shouldSpeak)

        val suppressedStartInLiveSession = policy.evaluate(
            phase = CalmStatusPhase.PROCESS_STARTED,
            audioFeedbackEnabled = true,
            silentExecutionMode = false,
            isLiveSpeakerActive = false,
            isTtsSpeaking = false,
            isUserSpeaking = false,
            preferredLanguage = "Bengali",
            nowMs = 40_000L,
            isLiveVoiceSessionConnected = true
        )
        assertFalse(suppressedStartInLiveSession.shouldSpeak)
        assertEquals("live_voice_session_connected", suppressedStartInLiveSession.reason)

        val suppressedOngoingInLiveSession = policy.evaluate(
            phase = CalmStatusPhase.PROCESSING_ONGOING,
            audioFeedbackEnabled = true,
            silentExecutionMode = false,
            isLiveSpeakerActive = false,
            isTtsSpeaking = false,
            isUserSpeaking = false,
            preferredLanguage = "Bengali",
            nowMs = 60_000L,
            isLiveVoiceSessionConnected = true
        )
        assertFalse(suppressedOngoingInLiveSession.shouldSpeak)
        assertEquals("live_voice_session_connected", suppressedOngoingInLiveSession.reason)
    }

    @Test
    fun `shapeForOrb amplifies soft conversational voice while settling ambient noise to zero`() {
        val noiseOnly = AudioUtils.shapeForOrb(
            raw = AudioFrequencyData(amplitude = 0.025f, bass = 0.02f, mid = 0.02f, high = 0.01f),
            noiseFloor = 0.03f
        )
        assertEquals(0f, noiseOnly.amplitude, 0.0001f)
        assertEquals(0f, noiseOnly.bass, 0.0001f)
        assertEquals(0f, noiseOnly.high, 0.0001f)

        val normalVoice = AudioUtils.shapeForOrb(
            raw = AudioFrequencyData(amplitude = 0.14f, bass = 0.11f, mid = 0.15f, high = 0.09f),
            noiseFloor = 0.03f
        )
        assertTrue("Expected boosted visible orb amplitude (>0.30) for soft speech, got ${normalVoice.amplitude}", normalVoice.amplitude > 0.30f)
        assertTrue("Expected boosted bass band (>0.25), got ${normalVoice.bass}", normalVoice.bass > 0.25f)
        assertTrue("Expected boosted high band (>0.20), got ${normalVoice.high}", normalVoice.high > 0.20f)
    }

    @Test
    fun `voice response manager accepts CALM_STATUS and session manager exposes spectral updates`() {
        val res = VoiceResponseManager.enqueue(
            taskId = "calm_test",
            sessionId = "s1",
            text = "প্রসেস চলছে, একটু অপেক্ষা করুন।",
            type = VoiceResponseType.CALM_STATUS
        )
        assertTrue(res.accepted)

        val freq = AudioFrequencyData(amplitude = 0.62f, bass = 0.54f, mid = 0.68f, high = 0.44f)
        SessionStateManager.updateAudioFrequency(freq)
        assertEquals(0.62f, SessionStateManager.audioLevel.value, 0.001f)
        assertEquals(0.54f, SessionStateManager.audioFrequency.value.bass, 0.001f)
        assertEquals(0.44f, SessionStateManager.audioFrequency.value.high, 0.001f)

        SessionStateManager.updateState(VoiceSessionState.LISTENING)
        assertEquals(VoiceSessionState.LISTENING, SessionStateManager.voiceState.value)
    }
}
