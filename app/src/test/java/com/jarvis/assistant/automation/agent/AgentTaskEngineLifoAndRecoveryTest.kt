package com.jarvis.assistant.automation.agent

import com.jarvis.assistant.automation.command.StandbyAndCloseCommandMatcher
import com.jarvis.assistant.automation.intelligence.BanglaIntentResolution
import com.jarvis.assistant.automation.intelligence.BanglaIntentResolver
import com.jarvis.assistant.automation.intelligence.ConversationContextManager
import com.jarvis.assistant.ui.home.HomeGreetingFormatter
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AgentTaskEngineLifoAndRecoveryTest {

    @Before
    fun setUp() {
        AgentTaskEngine.resetForSession()
    }

    @After
    fun tearDown() {
        AgentTaskEngine.resetForSession()
    }

    @Test
    fun lifoStackPushesAndResumesPriorTaskInOrder() {
        val first = AgentTaskEngine.begin("Open Instagram and like post")
        assertEquals(first.taskId, AgentTaskEngine.current()?.taskId)
        assertFalse(AgentTaskEngine.hasPausedTasks())

        val paused = AgentTaskEngine.pushActiveTask("Interrupted by WhatsApp command")
        assertNotNull(paused)
        assertTrue(AgentTaskEngine.hasPausedTasks())
        assertEquals(1, AgentTaskEngine.pausedStackDepth.value)
        assertNull(AgentTaskEngine.current())

        val second = AgentTaskEngine.begin("Open WhatsApp")
        assertEquals(second.taskId, AgentTaskEngine.current()?.taskId)

        // Finish or cancel second task, then pop previous task
        AgentTaskEngine.requestCancellation()
        val resumed = AgentTaskEngine.popAndResumeTask()
        assertNotNull(resumed)
        assertEquals(first.taskId, AgentTaskEngine.current()?.taskId)
        assertEquals("Open Instagram and like post", AgentTaskEngine.current()?.originalGoal)
        assertFalse(AgentTaskEngine.hasPausedTasks())
    }

    @Test
    fun softUnverifiedStepDoesNotPrematurelyBlockTask() {
        AgentTaskEngine.begin("Open YouTube and search")
        // Repeated soft unverified transitions (no "FAILED" / "could not" / "blocked") keep task runnable
        repeat(6) {
            AgentTaskEngine.recordVerifiedStep("open_app", "Navigated screen transition", verified = false)
        }
        val state = AgentTaskEngine.current()?.status
        assertTrue(state != AgentTaskEngine.State.BLOCKED)

        // 5 hard failures do trigger BLOCKED safety guard
        repeat(5) {
            AgentTaskEngine.recordVerifiedStep("open_app", "FAILED: could not launch target", verified = false)
        }
        assertEquals(AgentTaskEngine.State.BLOCKED, AgentTaskEngine.current()?.status)
    }

    @Test
    fun lifoStackPreservesCentralTaskIdAndGoogleFlowMetadata() {
        AgentTaskEngine.begin("Generate cinematic trailer in Google Flow")
        val paused = AgentTaskEngine.pushActiveTask(
            reason = "User interrupted with Q&A",
            centralTaskId = "central-42",
            wasGoogleFlowTask = true,
            flowPromptVerified = true,
            lastVerifiedFlowPrompt = "A neon cyberpunk skyline in rain",
            flowGenerationVerified = false
        )
        assertNotNull(paused)
        assertEquals("central-42", paused?.centralTaskId)
        assertTrue(paused?.wasGoogleFlowTask == true)
        assertTrue(paused?.flowPromptVerified == true)
        assertEquals("A neon cyberpunk skyline in rain", paused?.lastVerifiedFlowPrompt)

        val popped = AgentTaskEngine.popAndResumeTask()
        assertNotNull(popped)
        assertEquals("central-42", popped?.centralTaskId)
        assertTrue(popped?.wasGoogleFlowTask == true)
        assertTrue(popped?.flowPromptVerified == true)
        assertEquals("A neon cyberpunk skyline in rain", popped?.lastVerifiedFlowPrompt)
        assertFalse(popped?.flowGenerationVerified == true)
    }

    @Test
    fun homeGreetingFormatterFormatsNameAndSubtitleCleanly() {
        assertEquals("Welcome back, Sajjat Hossain", HomeGreetingFormatter.formatGreeting(9, "Sajjat Hossain"))
        assertEquals("Welcome back, Sajjat", HomeGreetingFormatter.formatGreeting(20, ""))
        assertTrue(HomeGreetingFormatter.getGreetingSubtitle(9).contains("Good morning"))
        assertTrue(HomeGreetingFormatter.getGreetingSubtitle(22).contains("Night watch"))
        assertEquals("Good morning,\nSajjat Hossain", HomeGreetingFormatter.formatTimeGreetingHeader(9, "Sajjat Hossain"))
        assertEquals("Good afternoon,\nSajjat Hossain", HomeGreetingFormatter.formatTimeGreetingHeader(14, "Sajjat Hossain"))
        assertEquals("Good evening,\nSajjat Hossain", HomeGreetingFormatter.formatTimeGreetingHeader(19, "Sajjat Hossain"))
        assertEquals("Good night,\nSajjat", HomeGreetingFormatter.formatTimeGreetingHeader(23, ""))
        assertTrue(HomeGreetingFormatter.getCompanionStatusSubtitle(9).contains("Morning"))
        assertEquals("DAWN", HomeGreetingFormatter.getPhaseBadgeLabel(6))
        assertEquals("MORNING", HomeGreetingFormatter.getPhaseBadgeLabel(9))
        assertEquals("NOON", HomeGreetingFormatter.getPhaseBadgeLabel(12))
        assertEquals("AFTERNOON", HomeGreetingFormatter.getPhaseBadgeLabel(15))
        assertEquals("EVENING", HomeGreetingFormatter.getPhaseBadgeLabel(19))
        assertEquals("NIGHT", HomeGreetingFormatter.getPhaseBadgeLabel(23))
        assertTrue(HomeGreetingFormatter.getCompanionStatusSubtitle(12).contains("Noon"))
        val cal = java.util.Calendar.getInstance().apply {
            set(java.util.Calendar.HOUR_OF_DAY, 15)
            set(java.util.Calendar.MINUTE, 5)
        }
        assertTrue(HomeGreetingFormatter.formatLiveClock(cal, java.util.Locale.US).contains("3:05"))
        assertTrue(HomeGreetingFormatter.buildInteractiveBriefing(cal, "Sajjat Hossain", "28°C, Clear").contains("Good afternoon, Sajjat"))
    }

    @Test
    fun trivialAndConversationalGoalsAreNotPushedOntoLifoStack() {
        AgentTaskEngine.begin("Complete open_app automation task")
        assertNull(AgentTaskEngine.pushActiveTask("Accidental noise"))
        assertFalse(AgentTaskEngine.hasPausedTasks())

        AgentTaskEngine.begin("which option is correct here")
        assertNull(AgentTaskEngine.pushActiveTask("Noise interrupt"))
        assertFalse(AgentTaskEngine.hasPausedTasks())
    }

    @Test
    fun persistentFocusPreventsCrossAppAutoBounceFromMessengerBackToChrome() {
        // User was previously doing something in Chrome, then asked to open Messenger
        AgentTaskEngine.begin("Research Android docs on Chrome")
        AgentTaskEngine.pushActiveTask("Interrupted to switch app")

        // Opening Messenger establishes Persistent Focus in com.facebook.orca
        AgentTaskEngine.notifyForegroundAppSwitch("com.facebook.orca")
        assertEquals("com.facebook.orca", AgentTaskEngine.getPersistentForegroundTarget())

        // Confirmed Decision 2: Cross-app paused Chrome task stays preserved on stack,
        // and must NOT auto-resume and bounce back to Chrome without explicit user resume
        assertTrue(AgentTaskEngine.hasPausedTasks())
        assertFalse(AgentTaskEngine.canAutoResumePausedTask("com.facebook.orca"))
        assertTrue(AgentTaskEngine.canAutoResumePausedTask("com.facebook.orca", explicitUserResume = true))

        // Even if another cross-app task is on stack while Persistent Focus is in Messenger, auto-resume stays blocked
        AgentTaskEngine.begin("Check Gmail")
        AgentTaskEngine.pushActiveTask("Temporary pause")
        assertFalse(AgentTaskEngine.canAutoResumePausedTask("com.facebook.orca"))

        // Only explicit clearing restores normal behavior
        AgentTaskEngine.clearPersistentForegroundTarget()
        assertNull(AgentTaskEngine.getPersistentForegroundTarget())
    }

    @Test
    fun banglaExplicitReturnAndHomePhrasesResolveCorrectly() {
        val ctx = ConversationContextManager()
        ctx.setActiveTarget("Chrome", "com.android.chrome")
        ctx.setActiveTarget("Messenger", "com.facebook.orca")

        val returnPrev = BanglaIntentResolver.resolve("আগের জায়গায় ফেরো", ctx)
        assertTrue(returnPrev is BanglaIntentResolution.SwitchToPreviousTarget)
        assertEquals(
            "com.android.chrome",
            (returnPrev as BanglaIntentResolution.SwitchToPreviousTarget).resolvedTarget?.packageName
        )

        val returnChrome = BanglaIntentResolver.resolve("ক্রোমে ফিরে যাও", ctx)
        assertTrue(returnChrome is BanglaIntentResolution.SwitchToPreviousTarget)

        assertTrue(StandbyAndCloseCommandMatcher.isExplicitStandbyOrMinimizeCommand("হোমে ফিরে যাও"))
    }
}
