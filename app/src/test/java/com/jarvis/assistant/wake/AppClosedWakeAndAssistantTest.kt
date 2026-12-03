package com.jarvis.assistant.wake

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AppClosedWakeAndAssistantTest {

    @Before
    fun setUp() {
        WakeWordDiagnostics.clearForTesting()
    }

    @Test
    fun externalActiveAsrClearAllowsImmediateWakeCaptureResumeAfterHangUp() = runBlocking {
        var fakeWakeRunning = false
        var startCount = 0
        var stopAwaitCompleted = false

        val control = object : JarvisAudioSessionManager.WakeEngineControl {
            override fun isRunning(): Boolean = fakeWakeRunning
            override fun start(): Boolean {
                startCount++
                fakeWakeRunning = true
                return true
            }

            override fun stop(reason: String) {
                fakeWakeRunning = false
            }

            override suspend fun stopAndAwait(reason: String) {
                delay(25L)
                fakeWakeRunning = false
                stopAwaitCompleted = true
            }
        }

        val manager = JarvisAudioSessionManager(handoffDelayMs = 0L, resumeDelayMs = 0L)
        manager.attachWakeControl(control)

        // Start passive standby wake capture
        assertTrue(manager.startWakeWordCapture(control))
        assertEquals(MicrophoneOwner.OFFLINE_WAKE_WORD, manager.owner.value)

        // Simulate System Assist / Wake Word handoff: must await hardware AudioRecord release
        manager.stopWakeWordCapture("system_assist_session")
        assertTrue("stopAndAwait must finish before launching active ASR", stopAwaitCompleted)
        assertFalse(fakeWakeRunning)
        assertEquals(MicrophoneOwner.NONE, manager.owner.value)

        // Simulate JarvisConversationService owning mic externally
        manager.markActiveAsrStarted()
        assertEquals(MicrophoneOwner.ACTIVE_ASR, manager.owner.value)

        // While ACTIVE_ASR holds mic, standby wake cannot steal it
        assertFalse(manager.startWakeWordCapture(control))

        // Simulate notifyVoiceSessionEnded clearing ownership synchronously BEFORE JarvisWakeWordService runs
        manager.clearActiveAsrOwnershipOnStop()
        assertEquals(MicrophoneOwner.NONE, manager.owner.value)

        // Standby wake listener must immediately resume without MICROPHONE_UNAVAILABLE race
        assertTrue(manager.startWakeWordCapture(control))
        assertEquals(MicrophoneOwner.OFFLINE_WAKE_WORD, manager.owner.value)
        assertEquals(2, startCount)
    }

    @Test
    fun recoveryManagerExhaustsCleanlyAndResetsOnWakeRecovery() = runBlocking {
        val recovery = WakeWordServiceRecoveryManager(
            maxRetryAttempts = 3,
            baseDelayMs = 5L,
            maxDelayMs = 20L
        )
        var exhaustedReason: String? = null

        val scheduled1 = recovery.scheduleRecovery(
            scope = this,
            reason = "background_fgs_retry",
            onAttemptRecovery = { true },
            onExhausted = { exhaustedReason = it }
        )
        assertTrue(scheduled1)
        delay(30L)
        assertEquals(null, exhaustedReason)
        assertEquals(0, recovery.currentAttemptCount())

        // Simulate max retries exhaustion cleanly without infinite loop
        repeat(3) {
            recovery.nextBackoffDelayMs()
        }
        val overflow = recovery.scheduleRecovery(
            scope = this,
            reason = "hal_blocked",
            onAttemptRecovery = { true },
            onExhausted = { exhaustedReason = it }
        )
        assertFalse(overflow)
        assertEquals("hal_blocked", exhaustedReason)
    }

    @Test
    fun wakePhraseMatcherHandlesColdWakeAndRepeatedTriggerDebounce() {
        val adapter = ExistingOfflineWakeWordAdapter(
            debounceWindowMs = 2000L,
            standbyCooldownMs = 500L
        )
        val wakeJson = """
            {
              "text": "hey jarvis",
              "result": [
                {"word": "hey", "conf": 0.91},
                {"word": "jarvis", "conf": 0.93}
              ]
            }
        """.trimIndent()

        // Standby cooldown right after closing active session rejects immediate self-loopback
        adapter.markStandbyActivated(nowMs = 10_000L)
        val blockedDuringCooldown = adapter.evaluateHypothesisJson(wakeJson, nowMs = 10_200L)
        assertFalse(blockedDuringCooldown.accepted)
        assertEquals("standby_cooldown", blockedDuringCooldown.rejectionReason)

        // After cooldown passes, saying "Hey Jarvis" wakes immediately
        val accepted = adapter.evaluateHypothesisJson(wakeJson, nowMs = 11_000L)
        assertTrue(accepted.accepted)
        assertEquals("hey jarvis", accepted.phrase)

        // Second call within debounce window is ignored; after debounce window it triggers again
        val debounced = adapter.evaluateHypothesisJson(wakeJson, nowMs = 12_000L)
        assertFalse(debounced.accepted)
        assertEquals("debounced_duplicate", debounced.rejectionReason)

        val secondWake = adapter.evaluateHypothesisJson(wakeJson, nowMs = 13_500L)
        assertTrue(secondWake.accepted)
    }

    @Test
    fun lowVoicePreampBoostsQuietSpeechWithoutClipping() {
        // Generate a very quiet 16kHz PCM16 sine-like frame (~amplitude 12 out of 32767 -> RMS ~0.0024 normalized)
        val sampleCount = 640
        val quietPcm = ByteArray(sampleCount * 2)
        for (i in 0 until sampleCount) {
            val s = (12.0 * kotlin.math.sin(2.0 * Math.PI * 220.0 * i / 16000.0)).toInt()
            quietPcm[i * 2] = (s and 0xFF).toByte()
            quietPcm[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
        }

        val rawRms = com.jarvis.assistant.audio.AudioUtils.calculateRmsNormalized(quietPcm, quietPcm.size)
        assertTrue("Expected raw low-voice RMS below old 0.0045f gate, got $rawRms", rawRms in 0.001f..0.0045f)

        val gain = com.jarvis.assistant.audio.AudioUtils.computeAdaptivePreampGain(rawRms, noiseFloor = 0.0008f)
        assertTrue("Expected strong adaptive boost >= 4.0x for soft voice, got $gain", gain >= 4.0f)

        val boosted = com.jarvis.assistant.audio.AudioUtils.boostLowVoicePcm(quietPcm, quietPcm.size, gain)
        val boostedRms = com.jarvis.assistant.audio.AudioUtils.calculateRmsNormalized(boosted, boosted.size)
        assertTrue("Expected boosted RMS cleanly above raw ($boostedRms > ${rawRms * 3.5f})", boostedRms > rawRms * 3.5f)
    }

    @Test
    fun lowVoiceWakeAdapterAcceptsSoftHeyJarvisAndRejectsStandaloneJarvis() {
        val adapter = ExistingOfflineWakeWordAdapter(
            debounceWindowMs = 1500L,
            standbyCooldownMs = 0L
        )

        // Quiet "hey jarvis" with soft confidence (0.41 / 0.45) should wake reliably
        val softHeyJarvis = """
            {
              "text": "hey jarvis",
              "result": [
                {"word": "hey", "conf": 0.41},
                {"word": "jarvis", "conf": 0.45}
              ]
            }
        """.trimIndent()
        val rSoftMulti = adapter.evaluateHypothesisJson(softHeyJarvis, nowMs = 5_000L)
        assertTrue("Soft multi-word 'hey jarvis' should be accepted", rSoftMulti.accepted)
        assertEquals("hey jarvis", rSoftMulti.phrase)

        // Standalone "jarvis" without "hey" must be rejected even at high confidence
        val standaloneHighConf = """
            {
              "text": "jarvis",
              "result": [
                {"word": "jarvis", "conf": 0.95}
              ]
            }
        """.trimIndent()
        val standaloneRejected = adapter.evaluateHypothesisJson(standaloneHighConf, nowMs = 8_000L)
        assertFalse("Standalone 'jarvis' must be strictly rejected", standaloneRejected.accepted)
        assertEquals("not_wake_phrase", standaloneRejected.rejectionReason)

        val tooWeakNoise = """
            {
              "text": "hey jarvis",
              "result": [
                {"word": "hey", "conf": 0.22},
                {"word": "jarvis", "conf": 0.30}
              ]
            }
        """.trimIndent()
        assertFalse(adapter.evaluateHypothesisJson(tooWeakNoise, nowMs = 11_000L).accepted)

        // Quick partial-finalized multi-word closed-grammar output missing "result" array should succeed cleanly
        val quickMultiWithoutResult = """{"text": "hey jarvis"}"""
        val rQuick = adapter.evaluateHypothesisJson(quickMultiWithoutResult, nowMs = 14_000L)
        assertTrue("Multi-word closed-grammar 'hey jarvis' without result metadata should accept", rQuick.accepted)
        assertEquals("hey jarvis", rQuick.phrase)

        // Single-word without metadata should be rejected
        val singleWithoutResult = """{"text": "jarvis"}"""
        val singleRejected = adapter.evaluateHypothesisJson(singleWithoutResult, nowMs = 17_000L)
        assertFalse(singleRejected.accepted)
        assertEquals("missing_word_confidence", singleRejected.rejectionReason)

        // Closed-grammar verified "hey jarvis" output wakes immediately
        val closedGrammarHeyJarvis = """{"text": "hey jarvis", "closed_grammar_verified": true}"""
        val heyVerified = adapter.evaluateHypothesisJson(closedGrammarHeyJarvis, nowMs = 20_000L)
        assertTrue("Closed-grammar verified 'hey jarvis' should accept", heyVerified.accepted)
        assertEquals("hey jarvis", heyVerified.phrase)
    }

    @Test
    fun handoffStartingPreventsWatchdogFromRestartingWakeCaptureMidTransition() = runBlocking {
        var fakeWakeRunning = false
        val control = object : JarvisAudioSessionManager.WakeEngineControl {
            override fun isRunning(): Boolean = fakeWakeRunning
            override fun start(): Boolean {
                fakeWakeRunning = true
                return true
            }
            override fun stop(reason: String) {
                fakeWakeRunning = false
            }
        }
        val manager = JarvisAudioSessionManager(handoffDelayMs = 0L, resumeDelayMs = 0L)
        manager.attachWakeControl(control)

        manager.markHandoffToActiveAsrStarting()
        assertEquals(MicrophoneOwner.HANDOFF_TO_ACTIVE_ASR, manager.owner.value)
        assertFalse("Watchdog cannot grab mic during wake-to-ASR handoff", manager.startWakeWordCapture(control))

        manager.clearActiveAsrOwnershipOnStop()
        assertEquals(MicrophoneOwner.NONE, manager.owner.value)
        assertTrue(manager.startWakeWordCapture(control))
    }
}
