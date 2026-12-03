package com.jarvis.assistant

import android.app.Application
import android.view.KeyEvent
import com.jarvis.assistant.audio.AudioFocusPolicy
import com.jarvis.assistant.audio.MediaClassTutorState
import com.jarvis.assistant.automation.DomActionExecutor
import com.jarvis.assistant.automation.youtube.YouTubeController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MediaTutorDomAndAudioFocusTest {

    @Test
    fun `audio focus policy coexists with external media instead of stealing duck focus`() {
        assertFalse(
            "External YouTube/media audio must never be paused or muted by transient duck focus",
            AudioFocusPolicy.shouldRequestDuckFocus(externalMediaPlaying = true, pausedForClassTutor = false)
        )
        assertFalse(
            AudioFocusPolicy.shouldRequestDuckFocus(externalMediaPlaying = false, pausedForClassTutor = false)
        )
    }

    @Test
    fun `media class tutor state pauses on video question and resumes once after explanation ends`() {
        val state = MediaClassTutorState()
        assertTrue(
            state.shouldAutoPauseForQuestion(
                screenShareActive = true,
                externalMediaPlaying = true,
                utterance = "এখানে কী বোঝানো হচ্ছে?"
            )
        )
        assertFalse(
            "Must NOT auto-pause if Screen Share is off",
            state.shouldAutoPauseForQuestion(
                screenShareActive = false,
                externalMediaPlaying = true,
                utterance = "এখানে কী বোঝানো হচ্ছে?"
            )
        )
        assertFalse(
            "Must NOT auto-pause if user gives explicit pause command",
            state.shouldAutoPauseForQuestion(
                screenShareActive = true,
                externalMediaPlaying = true,
                utterance = "ভিডিও থামাও"
            )
        )

        state.markMediaPausedForQuestion(1_000L)
        assertTrue(state.isPausedForQuestion)
        // Must wait while JARVIS is still speaking
        assertFalse(state.consumePendingResumeIfFinished(assistantAudioActive = true))
        assertTrue(state.isPausedForQuestion)

        // Resumes once when speech finishes
        assertTrue(state.consumePendingResumeIfFinished(assistantAudioActive = false))
        assertFalse(state.isPausedForQuestion)
        // Subsequent turns must stay quiet without spurious resume
        assertFalse(state.consumePendingResumeIfFinished(assistantAudioActive = false))
    }

    @Test
    fun `youtube controller dispatches idempotent MEDIA_PAUSE and MEDIA_PLAY key events`() {
        val ctx = RuntimeEnvironment.getApplication()
        assertEquals(KeyEvent.KEYCODE_MEDIA_PAUSE, YouTubeController.resolveMediaKeyCode("pause"))
        assertEquals(KeyEvent.KEYCODE_MEDIA_PLAY, YouTubeController.resolveMediaKeyCode("play"))
        assertEquals(KeyEvent.KEYCODE_MEDIA_PLAY, YouTubeController.resolveMediaKeyCode("resume"))
        assertEquals(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, YouTubeController.resolveMediaKeyCode("toggle"))

        assertTrue(YouTubeController.sendMediaKey(ctx, "pause"))
        assertTrue(YouTubeController.sendMediaKey(ctx, "play"))
    }

    @Test
    fun `dom viewport chunk parser handles quoted evaluateJavascript JSON cleanly`() {
        val raw = "\"{\\\"url\\\":\\\"https://example.com/article\\\",\\\"title\\\":\\\"Physics Lesson\\\",\\\"visibleText\\\":\\\"Newton's first law states inertia.\\\",\\\"scrollTopPx\\\":420,\\\"maxScrollPx\\\":1600,\\\"atBottom\\\":false}\""
        val chunk = DomActionExecutor.parseViewportReadChunkJson(raw)
        assertEquals("https://example.com/article", chunk.url)
        assertEquals("Physics Lesson", chunk.title)
        assertEquals("Newton's first law states inertia.", chunk.visibleText)
        assertEquals(420, chunk.scrollTopPx)
        assertEquals(1600, chunk.maxScrollPx)
        assertFalse(chunk.atBottom)

        val emptyChunk = DomActionExecutor.parseViewportReadChunkJson("null")
        assertEquals("", emptyChunk.visibleText)
        assertFalse(emptyChunk.atBottom)
    }
}
