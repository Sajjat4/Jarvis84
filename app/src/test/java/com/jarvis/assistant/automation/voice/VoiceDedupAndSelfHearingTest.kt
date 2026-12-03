package com.jarvis.assistant.automation.voice

import com.jarvis.assistant.audio.VoiceActivityDetector
import com.jarvis.assistant.automation.state.CentralTaskStateManager
import com.jarvis.assistant.automation.state.VerificationOutcome
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class VoiceDedupAndSelfHearingTest {

    private var clockMs = 5_000_000L

    @Before
    fun setUp() {
        CentralTaskStateManager.resetForTests()
        VoiceResponseManager.resetForTests()
        VoiceResponseManager.setClockForTests { clockMs }
    }

    @After
    fun tearDown() {
        VoiceResponseManager.resetForTests()
        CentralTaskStateManager.resetForTests()
    }

    @Test
    fun `voice response manager prevents duplicate confirmation from live and tts fallback`() {
        VoiceResponseManager.recordAssistantLiveSpeech(
            text = "I have opened YouTube for you.",
            sessionId = "s1",
            taskId = "task_yt_1"
        )

        val duplicateTts = VoiceResponseManager.enqueue(
            taskId = "task_yt_1",
            sessionId = "s1",
            text = "I have opened YouTube for you!",
            type = VoiceResponseType.COMPLETION
        )
        assertFalse(duplicateTts.accepted)

        val sameTextCooldown = VoiceResponseManager.enqueue(
            taskId = "task_yt_2",
            sessionId = "s1",
            text = "Opened YouTube for you",
            type = VoiceResponseType.COMPLETION
        )
        assertFalse(sameTextCooldown.accepted)

        // After cooldown with a distinct taskId, a new confirmation is allowed
        clockMs += 8_000L
        val freshTaskConfirm = VoiceResponseManager.enqueue(
            taskId = "task_sp_1",
            sessionId = "s1",
            text = "Spotify is now playing.",
            type = VoiceResponseType.COMPLETION
        )
        assertTrue(freshTaskConfirm.accepted)
    }

    @Test
    fun `multilingual bangla banglish english commands deduplicate during active or cooldown window`() {
        val dedup = CommandDeduplicator(defaultWindowMs = 3_500L) { clockMs }

        val sigBn1 = dedup.canonicalize("YouTube খোলো")
        val sigBn2 = dedup.canonicalize("YouTube ওপেন করো")
        val sigBn3 = dedup.canonicalize("ইউটিউব চালু করো")
        val sigEn = dedup.canonicalize("Open YouTube")

        assertEquals(sigEn.compositeKey, sigBn1.compositeKey)
        assertEquals(sigEn.compositeKey, sigBn2.compositeKey)
        assertEquals(sigEn.compositeKey, sigBn3.compositeKey)

        // Record initial command execution and mark task active
        val d1 = dedup.checkAndRecord("YouTube খোলো", "yt_1")
        assertFalse(d1.isDuplicate)
        val task = CentralTaskStateManager.startTask("YouTube খোলো", "OPEN_APP", taskId = "yt_1")

        // Rapid synonym repeat while active must be blocked & tracked in dashboard excluded count
        val d2 = dedup.checkAndRecord("YouTube ওপেন করো", "yt_2")
        assertTrue(d2.isDuplicate)
        assertEquals(1, CentralTaskStateManager.dashboardMetrics.value.deduplicatedExcludedCount)

        // Finish task and advance past cooldown -> intentional re-execution allowed
        CentralTaskStateManager.completeWithVerification(task.taskId, VerificationOutcome.VERIFIED_SUCCESS, "Opened")
        clockMs += 4_000L
        val d3 = dedup.checkAndRecord("Open YouTube", "yt_3")
        assertFalse(d3.isDuplicate)
    }

    @Test
    fun `vad utterance classifier filters jarvis tts self hearing while preserving user barge in`() {
        val vad = VoiceActivityDetector()
        vad.markTtsPlayback(
            isActive = true,
            utteranceText = "ইন্টারনেট সংযোগ ফিরে এসেছে, আমি আগের কাজটি আবার শুরু করছি",
            nowMs = clockMs
        )

        val selfEcho = vad.classifyUtteranceSource(
            transcript = "ইন্টারনেট সংযোগ ফিরে এসেছে আমি আগের কাজটি",
            nowMs = clockMs + 300L
        )
        assertEquals(VoiceActivityDetector.SpeechSource.JARVIS_TTS, selfEcho)

        val realBargeIn = vad.classifyUtteranceSource(
            transcript = "Stop Jarvis cancel this",
            nowMs = clockMs + 350L
        )
        assertEquals(VoiceActivityDetector.SpeechSource.USER_SPEECH, realBargeIn)
    }
}
