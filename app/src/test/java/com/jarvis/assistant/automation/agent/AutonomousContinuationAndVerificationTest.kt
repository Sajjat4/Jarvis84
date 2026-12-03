package com.jarvis.assistant.automation.agent

import com.jarvis.assistant.automation.state.CentralTaskStateManager
import com.jarvis.assistant.automation.state.TaskExecutionState
import com.jarvis.assistant.automation.state.VerificationOutcome
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AutonomousContinuationAndVerificationTest {

    @Before
    fun setUp() {
        AgentTaskEngine.resetForSession()
        CentralTaskStateManager.resetForTests()
    }

    @After
    fun tearDown() {
        AgentTaskEngine.resetForSession()
        CentralTaskStateManager.resetForTests()
    }

    @Test
    fun sameTurnLateTranscriptionHydratesPlaceholderGoalWithoutInterruption() {
        val startedAt = 10_000L
        assertTrue(
            AutonomousTaskCoordinator.shouldHydrateSameTurnTranscript(
                isTaskRunning = true,
                currentGoal = "Complete open_app automation task",
                incomingTranscript = "Open Settings and turn on dark mode",
                taskStartedAtMs = startedAt,
                nowMs = startedAt + 600L,
                confirmedNewVadUtteranceSinceStart = false
            )
        )

        val merged = AutonomousTaskCoordinator.mergeStreamingGoal(
            existingGoal = "Complete open_app automation task",
            incomingChunk = "Open Settings and turn on dark mode"
        )
        assertEquals("Open Settings and turn on dark mode", merged)

        // True later command confirmed by VAD after start must NOT hydrate; it triggers LIFO interrupt
        assertFalse(
            AutonomousTaskCoordinator.shouldHydrateSameTurnTranscript(
                isTaskRunning = true,
                currentGoal = "Open Settings and turn on dark mode",
                incomingTranscript = "Open YouTube instead",
                taskStartedAtMs = startedAt,
                nowMs = startedAt + 6_500L,
                confirmedNewVadUtteranceSinceStart = true
            )
        )
    }

    @Test
    fun agentTaskEngineUpgradesPlaceholderGoalAndTracksActionSuccessRate() {
        AgentTaskEngine.begin("Complete open_app automation task", scope = "live_vision")
        val initial = AgentTaskEngine.current()!!
        assertEquals("Complete open_app automation task", initial.originalGoal)

        AgentTaskEngine.updateGoalIfPlaceholder("Open Chrome and search Kotlin coroutines")
        assertEquals("Open Chrome and search Kotlin coroutines", AgentTaskEngine.current()?.originalGoal)
        assertEquals(AgentTaskEngine.TaskScope.SEARCH_UNTIL_FOUND, AgentTaskEngine.current()?.taskScope)

        AgentTaskEngine.recordVerifiedStep("open_website", "Opened https://google.com in Chrome", verified = true)
        AgentTaskEngine.recordVerifiedStep("type_text", "Typed Kotlin coroutines and pressed enter", verified = true)
        AgentTaskEngine.recordVerifiedStep("click_ui_element", "Navigated cleanly", verified = false)

        val snap = AgentTaskEngine.taskState.value
        assertNotNull(snap)
        assertEquals(2, snap!!.verifiedActionCount)
        assertEquals(3, snap.totalActionCount)
        assertEquals((2f / 3f) * 100f, snap.actionSuccessRatePercent, 0.01f)
    }

    @Test
    fun midAppVerifiedActionAutoCompletesOpenStep() {
        AgentTaskEngine.begin("Turn on Dark theme in Settings", scope = "live_vision")
        AgentTaskEngine.recordVerifiedStep("click_ui_element", "Toggled Dark theme ON", verified = true)

        val snap = AgentTaskEngine.taskState.value!!
        assertTrue("Open or confirm the target app" in snap.completedSteps)
        assertTrue("Perform the requested action" in snap.completedSteps)
        assertEquals(1, snap.verifiedActionCount)
    }

    @Test
    fun followUpDetectionAndExpectedPackageSupportEnglishBengaliAndBanglish() {
        assertTrue(AutonomousTaskCoordinator.hasFollowUpWorkInGoal("সেটিংসে গিয়ে ডার্ক মোড চালু করো"))
        assertTrue(AutonomousTaskCoordinator.hasFollowUpWorkInGoal("Settings e giye dark mode chalu koro"))
        assertTrue(AutonomousTaskCoordinator.hasFollowUpWorkInGoal("Open Chrome and search Android"))
        assertFalse(AutonomousTaskCoordinator.hasFollowUpWorkInGoal("Open Settings"))

        assertEquals("settings", AutonomousTaskCoordinator.expectedPackageForTask("সেটিংসে গিয়ে ডার্ক মোড চালু করো"))
        assertEquals("youtube", AutonomousTaskCoordinator.expectedPackageForTask("ইউটিউবে গিয়ে গান চালাও"))
        assertEquals("chrome", AutonomousTaskCoordinator.expectedPackageForTask("ক্রোম খুলে github.com দেখাও"))
        assertEquals("telegram", AutonomousTaskCoordinator.expectedPackageForTask("Open Telegram and message Rahim"))
    }

    @Test
    fun verifyGoalCompletionSupportsBengaliCommandsAgainstEnglishUiAndRejectsMismatches() {
        val (ok, reason) = AutonomousTaskCoordinator.verifyGoalCompletion(
            goal = "সেটিংসে গিয়ে ডার্ক মোড চালু করো",
            foregroundPackage = "com.android.settings",
            expectedPackage = "settings",
            elementLabels = listOf("Display", "Dark theme", "Brightness level"),
            nonEditableLabels = listOf("Display", "Dark theme", "Brightness level"),
            screenSummary = "Display Dark theme enabled",
            verifiedActionsCount = 2,
            hasAnyCompletedStep = true,
            lastActionVerified = true
        )
        assertTrue("Expected Bengali goal to verify against English Settings UI, got: $reason", ok)

        // Wrong foreground package must be rejected
        val (wrongPkgOk, _) = AutonomousTaskCoordinator.verifyGoalCompletion(
            goal = "সেটিংসে গিয়ে ডার্ক মোড চালু করো",
            foregroundPackage = "com.instagram.android",
            expectedPackage = "settings",
            elementLabels = listOf("Feed", "Dark theme"),
            nonEditableLabels = listOf("Feed", "Dark theme"),
            screenSummary = "Instagram Feed",
            verifiedActionsCount = 2,
            hasAnyCompletedStep = true,
            lastActionVerified = true
        )
        assertFalse(wrongPkgOk)

        // Zero verified progress for multi-step goal must NOT report false success
        val (noProgressOk, _) = AutonomousTaskCoordinator.verifyGoalCompletion(
            goal = "সেটিংসে গিয়ে ডার্ক মোড চালু করো",
            foregroundPackage = "com.android.settings",
            expectedPackage = "settings",
            elementLabels = listOf("Display", "Dark theme"),
            nonEditableLabels = listOf("Display", "Dark theme"),
            screenSummary = "Display",
            verifiedActionsCount = 0,
            hasAnyCompletedStep = false,
            lastActionVerified = false
        )
        assertFalse(noProgressOk)
    }

    @Test
    fun continuationInstructionAnchorsFullGoalAndStepCounts() {
        val instruction = AutonomousTaskCoordinator.buildContinuationInstruction(
            goal = "সেটিংসে গিয়ে ডার্ক মোড চালু করো",
            stepCount = 1,
            verifiedActions = 1,
            lastAction = "open_app",
            lastResult = "Opened Settings",
            uiReadiness = "ready",
            observedScreen = "Display, Sound, Battery"
        )
        assertTrue(instruction.contains("USER GOAL: 'সেটিংসে গিয়ে ডার্ক মোড চালু করো'"))
        assertTrue(instruction.contains("Steps executed so far: 1 (verified: 1)"))
        assertTrue(instruction.contains("DO NOT PAUSE OR WAIT FOR USER TO SPEAK AGAIN"))
    }

    @Test
    fun centralTaskStateManagerHydratesPlaceholderAndComputesExactSuccessRate() {
        val task = CentralTaskStateManager.startTask(
            command = "Complete open_app automation task",
            intent = "AGENTIC_ACTION"
        )
        assertTrue(
            CentralTaskStateManager.updateCommandIfPlaceholder(
                task.taskId,
                "Open YouTube and search lo-fi beats"
            )
        )
        assertEquals("Open YouTube and search lo-fi beats", CentralTaskStateManager.activeTask.value?.command)

        CentralTaskStateManager.completeWithVerification(
            taskId = task.taskId,
            outcome = VerificationOutcome.VERIFIED_SUCCESS,
            summary = "Playback started"
        )

        val t2 = CentralTaskStateManager.startTask("Open Spotify and play track", "AGENTIC_ACTION")
        CentralTaskStateManager.completeWithVerification(
            taskId = t2.taskId,
            outcome = VerificationOutcome.VERIFIED_FAILURE,
            summary = "Track not found"
        )

        val t3 = CentralTaskStateManager.startTask("Cancelled task", "AGENTIC_ACTION")
        CentralTaskStateManager.cancelTask(t3.taskId)

        val metrics = CentralTaskStateManager.dashboardMetrics.value
        assertEquals(1, metrics.verifiedSuccessCount)
        assertEquals(2, metrics.eligibleCompletedCount)
        assertEquals(50f, metrics.successRatePercent, 0.01f)
        assertEquals(TaskExecutionState.FAILED, CentralTaskStateManager.recentTasks.value.first { it.taskId == t2.taskId }.state)
    }

    @Test
    fun minimizeAndCloseFromRecentsVerifyAgainstLauncherWithoutTargetPackageMismatch() {
        assertEquals(null, AutonomousTaskCoordinator.expectedPackageForTask("Minimize"))
        assertEquals(null, AutonomousTaskCoordinator.expectedPackageForTask("Close YouTube from minimize"))
        assertEquals(null, AutonomousTaskCoordinator.expectedPackageForTask("মিনিমাইজ থেকে YouTube বন্ধ করো"))

        val (minOk, minReason) = AutonomousTaskCoordinator.verifyGoalCompletion(
            goal = "Minimize",
            foregroundPackage = "com.miui.home",
            expectedPackage = null,
            elementLabels = listOf("Phone", "Messages"),
            nonEditableLabels = listOf("Phone", "Messages"),
            screenSummary = "Home screen",
            verifiedActionsCount = 1,
            hasAnyCompletedStep = true,
            lastActionVerified = true
        )
        assertTrue("Minimize should verify cleanly on com.miui.home, got: $minReason", minOk)

        val (closeOk, closeReason) = AutonomousTaskCoordinator.verifyGoalCompletion(
            goal = "Close YouTube from minimize",
            foregroundPackage = "com.miui.home",
            expectedPackage = null,
            elementLabels = listOf("Settings", "Chrome"),
            nonEditableLabels = listOf("Settings", "Chrome"),
            screenSummary = "Launcher home",
            verifiedActionsCount = 1,
            hasAnyCompletedStep = true,
            lastActionVerified = true
        )
        assertTrue("Close from minimize should verify cleanly on launcher/verified action, got: $closeReason", closeOk)
    }

    @Test
    fun verifyGoalCompletionConfirmsYouTubeShortsAndSystemMediaPlayback() {
        val (shortsOk, shortsReason) = AutonomousTaskCoordinator.verifyGoalCompletion(
            goal = "Play trending shorts on YouTube",
            foregroundPackage = "com.google.android.youtube",
            expectedPackage = "youtube",
            elementLabels = listOf("Like", "Dislike", "Comments", "Remix"),
            nonEditableLabels = listOf("Like", "Dislike", "Comments", "Remix"),
            screenSummary = "Shorts feed playing",
            verifiedActionsCount = 1,
            hasAnyCompletedStep = true,
            lastActionVerified = true,
            isSystemMediaPlaying = false
        )
        assertTrue("Expected YouTube Shorts controls to verify playback, got: $shortsReason", shortsOk)

        val (audioManagerOk, audioReason) = AutonomousTaskCoordinator.verifyGoalCompletion(
            goal = "Play lofi song on YouTube",
            foregroundPackage = "com.google.android.youtube",
            expectedPackage = "youtube",
            elementLabels = listOf("Home", "Subscriptions"),
            nonEditableLabels = listOf("Home", "Subscriptions"),
            screenSummary = "Miniplayer active",
            verifiedActionsCount = 1,
            hasAnyCompletedStep = true,
            lastActionVerified = true,
            isSystemMediaPlaying = true
        )
        assertTrue("Expected AudioManager active media playback to verify YouTube song, got: $audioReason", audioManagerOk)

        val (noPlaybackOk, _) = AutonomousTaskCoordinator.verifyGoalCompletion(
            goal = "Play lofi song on YouTube",
            foregroundPackage = "com.google.android.youtube",
            expectedPackage = "youtube",
            elementLabels = listOf("Home", "Subscriptions", "Search"),
            nonEditableLabels = listOf("Home", "Subscriptions", "Search"),
            screenSummary = "Home feed",
            verifiedActionsCount = 1,
            hasAnyCompletedStep = true,
            lastActionVerified = true,
            isSystemMediaPlaying = false
        )
        assertFalse(noPlaybackOk)
    }
}
