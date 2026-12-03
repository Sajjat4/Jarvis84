package com.jarvis.assistant.audio

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PcmWakeWordCrowdGatingTest {

    @Test
    fun `crowd noise floor adapts above old 0_015 freeze threshold without permanent gating lockup`() {
        val gate = PcmWakeWordEngine.WakeCrowdNoiseGate(
            sensitivity = WakeSensitivity.NORMAL,
            hangoverMs = PcmWakeWordEngine.SPEECH_HANGOVER_MS,
            maxBurstMs = PcmWakeWordEngine.MAX_SPEECH_BURST_MS
        )

        var now = 1_000L
        var inBurst = false
        var lastVoice = 0L

        // Feed steady noisy crowd background (~0.030 RMS, above old 0.015 freeze cap)
        repeat(60) {
            val step = gate.evaluate(
                rms = 0.030f,
                nowMs = now,
                inSpeechBurst = inBurst,
                lastVoiceAtMs = lastVoice
            )
            if (step.isSpeechFrame) {
                lastVoice = now
                if (!inBurst) inBurst = true
            }
            if (step.shouldEndBurstBySilence || step.shouldForceResetBurst) {
                inBurst = false
                gate.resetBurstTiming()
            }
            now += 40L
        }

        assertTrue(
            "Expected adaptive noise floor to rise cleanly in 0.030 crowd (>0.015), was ${gate.noiseFloor}",
            gate.noiseFloor > 0.015f
        )
        val quietStep = gate.evaluate(
            rms = gate.noiseFloor,
            nowMs = now,
            inSpeechBurst = false,
            lastVoiceAtMs = 0L
        )
        assertTrue(
            "Expected dynamic gate threshold to scale up with crowd noise (>0.025), was ${quietStep.gateThreshold}",
            quietStep.gateThreshold > 0.025f
        )
    }

    @Test
    fun `continuous speech burst forces bounded reset after MAX_SPEECH_BURST_MS so Vosk never wedges`() {
        val gate = PcmWakeWordEngine.WakeCrowdNoiseGate(
            sensitivity = WakeSensitivity.NORMAL,
            hangoverMs = 500L,
            maxBurstMs = 3_200L
        )

        var now = 10_000L
        val start = gate.evaluate(rms = 0.08f, nowMs = now, inSpeechBurst = false, lastVoiceAtMs = 0L)
        assertTrue(start.isSpeechFrame)
        assertFalse(start.shouldForceResetBurst)

        now += 2_000L
        val mid = gate.evaluate(rms = 0.08f, nowMs = now, inSpeechBurst = true, lastVoiceAtMs = now - 40L)
        assertFalse(mid.shouldForceResetBurst)

        now += 1_250L // total 3250ms >= 3200ms MAX_SPEECH_BURST_MS
        val end = gate.evaluate(rms = 0.08f, nowMs = now, inSpeechBurst = true, lastVoiceAtMs = now - 40L)
        assertTrue("Expected forced burst reset after 3200ms in noisy multi-speaker chatter", end.shouldForceResetBurst)
    }

    @Test
    fun `short silence hangover closes speech burst cleanly`() {
        val gate = PcmWakeWordEngine.WakeCrowdNoiseGate(
            sensitivity = WakeSensitivity.NORMAL,
            hangoverMs = 500L,
            maxBurstMs = 3_200L
        )

        val t0 = 5_000L
        gate.evaluate(rms = 0.08f, nowMs = t0, inSpeechBurst = false, lastVoiceAtMs = 0L)
        val beforeHangover = gate.evaluate(rms = 0.001f, nowMs = t0 + 300L, inSpeechBurst = true, lastVoiceAtMs = t0)
        assertFalse(beforeHangover.shouldEndBurstBySilence)

        val afterHangover = gate.evaluate(rms = 0.001f, nowMs = t0 + 520L, inSpeechBurst = true, lastVoiceAtMs = t0)
        assertTrue(afterHangover.shouldEndBurstBySilence)
    }
}
