package com.jarvis.assistant.audio

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceActivityDetectorTest {

    private fun speechFreq(
        amplitude: Float,
        mid: Float = amplitude * 0.7f,
        high: Float = amplitude * 0.3f,
        bass: Float = amplitude * 0.4f,
        pitchHz: Float = 175f,
        crestFactor: Float = 2.4f,
        zcr: Float = 0.14f
    ) =
        AudioFrequencyData(
            amplitude = amplitude,
            pitchHz = pitchHz,
            bass = bass,
            mid = mid,
            high = high,
            crestFactor = crestFactor,
            zcr = zcr
        )

    @Test
    fun normalListeningDetectsSpeechOnsetAndHangoverEnd() {
        val vad = VoiceActivityDetector()
        vad.setSensitivity(VoiceActivityDetector.Sensitivity.NORMAL)

        var timeMs = 10_000L
        // Background room noise stays unvoiced
        repeat(10) {
            val d = vad.processFrame(
                amplitude = 0.02f,
                frequencyData = speechFreq(0.02f),
                nowMs = timeMs,
                isAssistantSpeaking = false,
                hasHeadset = false,
                externalMediaPlaying = false,
                lastPlaybackEndTimeMs = 0L
            )
            assertFalse(d.isVoiced)
            assertFalse(d.speechStarted)
            timeMs += 20L
        }

        // 5 consecutive frames above threshold start speech
        var started = false
        repeat(5) {
            val d = vad.processFrame(
                amplitude = 0.16f,
                frequencyData = speechFreq(0.16f),
                nowMs = timeMs,
                isAssistantSpeaking = false,
                hasHeadset = false,
                externalMediaPlaying = false,
                lastPlaybackEndTimeMs = 0L
            )
            if (d.speechStarted) started = true
            timeMs += 20L
        }
        assertTrue("Expected speechStarted after onset frames", started)
        assertTrue(vad.isSpeechActive)

        // Medium pause (~620ms) MUST NOT prematurely cut off user speech before user finishes speaking
        repeat(31) {
            val d = vad.processFrame(
                amplitude = 0.01f,
                frequencyData = speechFreq(0.01f),
                nowMs = timeMs,
                isAssistantSpeaking = false,
                hasHeadset = false,
                externalMediaPlaying = false,
                lastPlaybackEndTimeMs = 0L
            )
            assertFalse("Speech should not cut off early at ~620ms pause", d.speechEnded)
            timeMs += 20L
        }

        // Reaching >= 1250ms silence fires speechEnded cleanly
        timeMs += 700L
        val endDecision = vad.processFrame(
            amplitude = 0.01f,
            frequencyData = speechFreq(0.01f),
            nowMs = timeMs,
            isAssistantSpeaking = false,
            hasHeadset = false,
            externalMediaPlaying = false,
            lastPlaybackEndTimeMs = 0L
        )
        assertTrue("Expected speechEnded after 1250ms hangover duration", endDecision.speechEnded)
    }

    @Test
    fun headsetBargeInInterruptsAssistantSpeechQuickly() {
        val vad = VoiceActivityDetector()
        vad.setSensitivity(VoiceActivityDetector.Sensitivity.NORMAL)

        var timeMs = 20_000L
        var bargedIn = false
        repeat(4) {
            val d = vad.processFrame(
                amplitude = 0.28f,
                frequencyData = speechFreq(0.28f),
                nowMs = timeMs,
                isAssistantSpeaking = true,
                hasHeadset = true,
                externalMediaPlaying = false,
                lastPlaybackEndTimeMs = 0L,
                bargeInEnabled = true
            )
            if (d.shouldBargeIn) bargedIn = true
            timeMs += 20L
        }
        assertTrue("Headset voice should trigger barge-in", bargedIn)
    }

    @Test
    fun loudspeakerEchoIsRejectedWhileStrongUserVoiceInterrupts() {
        val vad = VoiceActivityDetector()
        vad.setSensitivity(VoiceActivityDetector.Sensitivity.NORMAL)
        vad.updatePlaybackAmplitude(0.32f)

        var timeMs = 30_000L
        // Moderate playback echo below echo-compensated threshold with low mid-band energy should NOT barge in
        repeat(8) {
            val d = vad.processFrame(
                amplitude = 0.36f,
                frequencyData = speechFreq(0.36f, mid = 0.08f, high = 0.04f),
                nowMs = timeMs,
                isAssistantSpeaking = true,
                hasHeadset = false,
                externalMediaPlaying = false,
                lastPlaybackEndTimeMs = 0L,
                bargeInEnabled = true
            )
            assertFalse("Loudspeaker echo should not self-interrupt", d.shouldBargeIn)
            timeMs += 20L
        }

        // Genuine close-mic speech clearly exceeding playback echo + speech band energy DOES barge in
        vad.updatePlaybackAmplitude(0.20f)
        var bargedIn = false
        repeat(6) {
            val d = vad.processFrame(
                amplitude = 0.58f,
                frequencyData = speechFreq(0.58f, mid = 0.35f, high = 0.15f),
                nowMs = timeMs,
                isAssistantSpeaking = true,
                hasHeadset = false,
                externalMediaPlaying = false,
                lastPlaybackEndTimeMs = 0L,
                bargeInEnabled = true
            )
            if (d.shouldBargeIn) bargedIn = true
            timeMs += 20L
        }
        assertTrue("Genuine user voice over loudspeaker should trigger barge-in", bargedIn)
    }

    @Test
    fun impulsiveMetallicTransientIsRejectedWithoutFalselyTriggeringSpeechOrBargeIn() {
        val vad = VoiceActivityDetector()
        vad.setSensitivity(VoiceActivityDetector.Sensitivity.NORMAL)
        var timeMs = 35_000L

        // Sharp clink / desk tap (high crest factor + sharp high/zcr) should be rejected in both idle & speaking states
        repeat(6) {
            val idleDecision = vad.processFrame(
                amplitude = 0.45f,
                frequencyData = speechFreq(
                    amplitude = 0.45f,
                    mid = 0.10f,
                    high = 0.32f,
                    bass = 0.05f,
                    crestFactor = 7.2f,
                    zcr = 0.48f
                ),
                nowMs = timeMs,
                isAssistantSpeaking = false,
                hasHeadset = false,
                externalMediaPlaying = false,
                lastPlaybackEndTimeMs = 0L,
                bargeInEnabled = true
            )
            assertFalse("Impulsive transient should not count as voiced speech", idleDecision.isVoiced)
            assertFalse("Impulsive transient should not start speech", idleDecision.speechStarted)
            timeMs += 20L
        }

        repeat(6) {
            val bargeDecision = vad.processFrame(
                amplitude = 0.62f,
                frequencyData = speechFreq(
                    amplitude = 0.62f,
                    mid = 0.14f,
                    high = 0.40f,
                    bass = 0.08f,
                    crestFactor = 7.5f,
                    zcr = 0.52f
                ),
                nowMs = timeMs,
                isAssistantSpeaking = true,
                hasHeadset = false,
                externalMediaPlaying = false,
                lastPlaybackEndTimeMs = 0L,
                bargeInEnabled = true
            )
            assertFalse("Impulsive metallic click must not trigger barge-in", bargeDecision.shouldBargeIn)
            timeMs += 20L
        }
    }

    @Test
    fun classifyUtteranceSourceSeparatesJarvisEchoFromUserInterruption() {
        val vad = VoiceActivityDetector()
        val nowMs = 60_000L
        vad.markTtsPlayback(true, "Opening Chrome and checking your running project now", nowMs)

        val echoSource = vad.classifyUtteranceSource(
            transcript = "checking your running project",
            nowMs = nowMs + 200L
        )
        assertTrue(echoSource == VoiceActivityDetector.SpeechSource.JARVIS_TTS)

        val userStopSource = vad.classifyUtteranceSource(
            transcript = "stop",
            nowMs = nowMs + 300L
        )
        assertTrue(userStopSource == VoiceActivityDetector.SpeechSource.USER_SPEECH)
    }

    @Test
    fun bargeInDisabledSuppressesInterruptionAndPostPlaybackAedpBlocksDecay() {
        val vad = VoiceActivityDetector()
        var timeMs = 40_000L
        repeat(6) {
            val d = vad.processFrame(
                amplitude = 0.65f,
                frequencyData = speechFreq(0.65f),
                nowMs = timeMs,
                isAssistantSpeaking = true,
                hasHeadset = true,
                externalMediaPlaying = false,
                lastPlaybackEndTimeMs = 0L,
                bargeInEnabled = false
            )
            assertFalse("Barge-in should stay disabled when setting is off", d.shouldBargeIn)
            timeMs += 20L
        }

        // Within 650ms loudspeaker echo decay guard (e.g. +300ms after playback stops), speaker echo is rejected
        val aedpDecision = vad.processFrame(
            amplitude = 0.30f,
            frequencyData = speechFreq(0.30f),
            nowMs = 50_300L,
            isAssistantSpeaking = false,
            hasHeadset = false,
            externalMediaPlaying = false,
            lastPlaybackEndTimeMs = 50_000L,
            bargeInEnabled = true
        )
        assertFalse("Extended 650ms echo guard must suppress speaker tail reverberation", aedpDecision.isVoiced)

        // After 650ms echo guard expires (+750ms), genuine user voice resumes normally
        val postGuardDecision = vad.processFrame(
            amplitude = 0.30f,
            frequencyData = speechFreq(0.30f),
            nowMs = 50_750L,
            isAssistantSpeaking = false,
            hasHeadset = false,
            externalMediaPlaying = false,
            lastPlaybackEndTimeMs = 50_000L,
            bargeInEnabled = true
        )
        assertTrue("User speech should be accepted cleanly after 650ms echo guard", postGuardDecision.isVoiced)
    }

    @Test
    fun loudPlaybackEchoAboveOldCapIsRejectedAndExternalMediaAdaptsFloor() {
        val vad = VoiceActivityDetector()
        vad.setSensitivity(VoiceActivityDetector.Sensitivity.NORMAL)
        vad.updatePlaybackAmplitude(0.78f)

        var timeMs = 70_000L
        // Echo at 0.80f (would previously exceed old 0.60f cap and 0.50f bypass) must NOT barge in
        repeat(6) {
            val d = vad.processFrame(
                amplitude = 0.80f,
                frequencyData = speechFreq(0.80f, mid = 0.45f, high = 0.18f),
                nowMs = timeMs,
                isAssistantSpeaking = true,
                hasHeadset = false,
                externalMediaPlaying = false,
                lastPlaybackEndTimeMs = 0L,
                bargeInEnabled = true
            )
            assertFalse("Loudspeaker echo at 0.80f when playback=0.78f must not barge in", d.shouldBargeIn)
            timeMs += 20L
        }

        // Now reset to idle listening while external media (e.g. YouTube) plays at moderate ~0.26f
        vad.resetPlaybackTracking()
        vad.resetUtterance()
        repeat(25) {
            vad.processFrame(
                amplitude = 0.26f,
                frequencyData = speechFreq(0.26f, mid = 0.08f, bass = 0.24f),
                nowMs = timeMs,
                isAssistantSpeaking = false,
                hasHeadset = false,
                externalMediaPlaying = true,
                lastPlaybackEndTimeMs = 0L
            )
            timeMs += 20L
        }

        // Once adapted to ~0.26f background media, 0.26f playback frame is rejected
        val mediaFrame = vad.processFrame(
            amplitude = 0.26f,
            frequencyData = speechFreq(0.26f, mid = 0.10f, bass = 0.22f),
            nowMs = timeMs,
            isAssistantSpeaking = false,
            hasHeadset = false,
            externalMediaPlaying = true,
            lastPlaybackEndTimeMs = 0L
        )
        assertFalse("Steady external media playback should be suppressed after adaptive floor converges", mediaFrame.isVoiced)

        // Strong close-mic user speech above adapted floor IS accepted
        var userStarted = false
        repeat(5) {
            val d = vad.processFrame(
                amplitude = 0.58f,
                frequencyData = speechFreq(0.58f, mid = 0.36f, high = 0.16f, bass = 0.14f),
                nowMs = timeMs,
                isAssistantSpeaking = false,
                hasHeadset = false,
                externalMediaPlaying = true,
                lastPlaybackEndTimeMs = 0L
            )
            if (d.speechStarted) userStarted = true
            timeMs += 20L
        }
        assertTrue("Strong close-mic user speech during external media should start utterance", userStarted)
    }

    @Test
    fun speechOnsetPreservesConsecutiveFramesAndShortSevenFrameUtterance() {
        val vad = VoiceActivityDetector()
        vad.setSensitivity(VoiceActivityDetector.Sensitivity.NORMAL)

        var timeMs = 80_000L
        var started = false
        repeat(5) {
            val d = vad.processFrame(
                amplitude = 0.16f,
                frequencyData = speechFreq(0.16f),
                nowMs = timeMs,
                isAssistantSpeaking = false,
                hasHeadset = false,
                externalMediaPlaying = false,
                lastPlaybackEndTimeMs = 0L
            )
            if (d.speechStarted) started = true
            timeMs += 20L
        }
        assertTrue("Expected speechStarted after 5 onset frames", started)
        assertTrue(
            "Expected onset frames to be preserved in totalVoicedFramesInUtterance (was ${vad.totalVoicedFramesInUtterance})",
            vad.totalVoicedFramesInUtterance >= 5
        )

        repeat(2) {
            vad.processFrame(
                amplitude = 0.16f,
                frequencyData = speechFreq(0.16f),
                nowMs = timeMs,
                isAssistantSpeaking = false,
                hasHeadset = false,
                externalMediaPlaying = false,
                lastPlaybackEndTimeMs = 0L
            )
            timeMs += 20L
        }
        assertTrue(
            "Expected 7-frame short utterance to reach >= 7 voiced frames (was ${vad.totalVoicedFramesInUtterance})",
            vad.totalVoicedFramesInUtterance >= 7
        )
    }

    @Test
    fun externalMediaAdaptiveThresholdStaysBoundedUnderSustainedLoudPlayback() {
        val vad = VoiceActivityDetector()
        vad.setSensitivity(VoiceActivityDetector.Sensitivity.NORMAL)

        var timeMs = 90_000L
        var lastThreshold = 0f
        repeat(40) {
            val d = vad.processFrame(
                amplitude = 0.42f,
                frequencyData = speechFreq(0.42f, mid = 0.10f, bass = 0.38f),
                nowMs = timeMs,
                isAssistantSpeaking = false,
                hasHeadset = false,
                externalMediaPlaying = true,
                lastPlaybackEndTimeMs = 0L
            )
            lastThreshold = d.activeThreshold
            timeMs += 20L
        }
        assertTrue(
            "Expected external media voiceThreshold to stay <= 0.35f (was $lastThreshold)",
            lastThreshold <= 0.35f
        )

        // Direct user speech above bounded 0.35f threshold (0.40f) still starts speech cleanly
        var userStarted = false
        repeat(5) {
            val d = vad.processFrame(
                amplitude = 0.40f,
                frequencyData = speechFreq(0.40f, mid = 0.28f, high = 0.12f, bass = 0.10f),
                nowMs = timeMs,
                isAssistantSpeaking = false,
                hasHeadset = false,
                externalMediaPlaying = true,
                lastPlaybackEndTimeMs = 0L
            )
            if (d.speechStarted) userStarted = true
            timeMs += 20L
        }
        assertTrue("Expected user speech at 0.40f over bounded threshold to start utterance", userStarted)
    }

    @Test
    fun normalConversationalSpeechTriggersOverQuietOrAecAttenuatedExternalMedia() {
        val vad = VoiceActivityDetector()
        vad.setSensitivity(VoiceActivityDetector.Sensitivity.NORMAL)

        var timeMs = 100_000L
        // Quiet / AEC-attenuated YouTube background leakage (~0.04f)
        repeat(20) {
            val d = vad.processFrame(
                amplitude = 0.04f,
                frequencyData = speechFreq(0.04f, mid = 0.015f, bass = 0.03f),
                nowMs = timeMs,
                isAssistantSpeaking = false,
                hasHeadset = false,
                externalMediaPlaying = true,
                lastPlaybackEndTimeMs = 0L
            )
            assertFalse("Quiet background media leakage should remain unvoiced", d.isVoiced)
            timeMs += 20L
        }

        // Normal conversational speech (~0.13f) should reliably start speech rather than being blocked by a rigid 0.20f floor
        var userStarted = false
        repeat(5) {
            val d = vad.processFrame(
                amplitude = 0.13f,
                frequencyData = speechFreq(0.13f, mid = 0.085f, high = 0.04f, bass = 0.04f),
                nowMs = timeMs,
                isAssistantSpeaking = false,
                hasHeadset = false,
                externalMediaPlaying = true,
                lastPlaybackEndTimeMs = 0L
            )
            if (d.speechStarted) userStarted = true
            timeMs += 20L
        }
        assertTrue("Expected normal conversational voice (0.13f) over YouTube to trigger speechStarted", userStarted)
    }

    @Test
    fun shortUserCommandsOverYouTubeAreNotDroppedWhenLocalVadActive() {
        val vad = VoiceActivityDetector()
        val nowMs = 110_000L

        assertTrue(
            vad.classifyUtteranceSource(
                transcript = "full screen",
                externalMediaPlaying = true,
                nowMs = nowMs,
                hasLocalVadActivity = true
            ) == VoiceActivityDetector.SpeechSource.USER_SPEECH
        )
        assertTrue(
            vad.classifyUtteranceSource(
                transcript = "স্ক্রিন বড় করো",
                externalMediaPlaying = true,
                nowMs = nowMs,
                ownerVoiceConfigured = true,
                ownerVoiceVerified = false,
                hasLocalVadActivity = true
            ) == VoiceActivityDetector.SpeechSource.USER_SPEECH
        )
    }

    @Test
    fun briefLoudspeakerEchoBurstDoesNotKillAssistantAudioOutput() {
        val vad = VoiceActivityDetector()
        vad.setSensitivity(VoiceActivityDetector.Sensitivity.NORMAL)
        vad.updatePlaybackAmplitude(0.30f)

        var timeMs = 120_000L
        repeat(4) {
            val d = vad.processFrame(
                amplitude = 0.36f,
                frequencyData = speechFreq(0.36f, mid = 0.20f, high = 0.08f, bass = 0.14f),
                nowMs = timeMs,
                isAssistantSpeaking = true,
                hasHeadset = false,
                externalMediaPlaying = false,
                lastPlaybackEndTimeMs = 0L,
                bargeInEnabled = true
            )
            assertFalse("Brief loudspeaker self-echo must not barge-in and flush AudioPlayer", d.shouldBargeIn)
            timeMs += 20L
        }
    }
}


