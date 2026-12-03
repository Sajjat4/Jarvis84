package com.jarvis.assistant.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioPlayerDrainTest {

    @Test
    fun `never finishes playback early while PCM frames remain unplayed in AudioTrack buffer`() {
        // Suppose 600ms (14,400 frames at 24kHz) of the final word are still inside AudioTrack buffer
        // after turnComplete arrived and 10 empty polls (200ms) already elapsed.
        val remaining = AudioDrainPolicy.remainingFrames(totalFramesWritten = 48_000L, playedFrames = 33_600L)
        assertEquals(14_400L, remaining)

        // Previously AudioPlayer paused & flushed at silenceCycles=10 (200ms), cutting off the last word!
        assertFalse(
            AudioDrainPolicy.shouldFinishPlayback(
                isTurnComplete = true,
                silenceCycles = 10,
                headCaughtUpCycles = 0,
                remainingFrames = remaining,
                drainWaitElapsedMs = 200L,
                cursorStalledMs = 0L
            )
        )
        // Even at 1000ms elapsed, as long as the hardware cursor is still advancing, never chop the tail
        assertFalse(
            AudioDrainPolicy.shouldFinishPlayback(
                isTurnComplete = true,
                silenceCycles = 50,
                headCaughtUpCycles = 0,
                remainingFrames = 4_800L,
                drainWaitElapsedMs = 1_000L,
                cursorStalledMs = 0L
            )
        )
    }

    @Test
    fun `finishes cleanly only after playback cursor reaches end of tail padding plus HAL grace cycles`() {
        // Cursor caught up (remaining == 0), wait 3 grace cycles (60ms) before pausing/flushing
        assertFalse(
            AudioDrainPolicy.shouldFinishPlayback(
                isTurnComplete = true,
                silenceCycles = 20,
                headCaughtUpCycles = 2,
                remainingFrames = 0L,
                drainWaitElapsedMs = 640L,
                cursorStalledMs = 0L
            )
        )
        assertTrue(
            AudioDrainPolicy.shouldFinishPlayback(
                isTurnComplete = true,
                silenceCycles = 21,
                headCaughtUpCycles = AudioDrainPolicy.POST_DRAIN_GRACE_CYCLES,
                remainingFrames = 0L,
                drainWaitElapsedMs = 660L,
                cursorStalledMs = 20L
            )
        )
    }

    @Test
    fun `fallback timeout unlocks if hardware cursor genuinely stalls past drain deadline`() {
        assertTrue(
            AudioDrainPolicy.shouldFinishPlayback(
                isTurnComplete = true,
                silenceCycles = 95,
                headCaughtUpCycles = 0,
                remainingFrames = 240L,
                drainWaitElapsedMs = AudioDrainPolicy.TURN_COMPLETE_FALLBACK_TIMEOUT_MS,
                cursorStalledMs = 400L
            )
        )
    }
}
