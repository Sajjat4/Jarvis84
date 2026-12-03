package com.jarvis.assistant.automation.state

import com.jarvis.assistant.automation.session.AvatarState
import com.jarvis.assistant.background.VoiceSessionService
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class DynamicIslandLifecycleAndStateTest {

    private var clockMs = 1_000_000L

    @Before
    fun setUp() {
        CentralTaskStateManager.resetForTests()
        CentralTaskStateManager.setClockForTests { clockMs }
    }

    @After
    fun tearDown() {
        CentralTaskStateManager.resetForTests()
    }

    @Test
    fun `dynamic island displays when task runs in background even with voice session off`() {
        val task = CentralTaskStateManager.startTask(
            command = "Open YouTube and search AI",
            intent = "PLAY_YOUTUBE",
            taskId = "task_bg_1"
        )
        CentralTaskStateManager.updateState(task.taskId, TaskExecutionState.EXECUTING, progressPercent = 45)
        val activeSnapshot = CentralTaskStateManager.activeTask.value

        val visibleWhenBgAndSessionOff = VoiceSessionService.shouldShowDynamicIsland(
            sessionOn = false,
            isForeground = false,
            isDynamicIslandEnabled = true,
            isFloatingVoiceControlEnabled = false,
            activeTask = activeSnapshot,
            nowMs = clockMs
        )
        assertTrue(visibleWhenBgAndSessionOff)

        val visibleDuringScreenShare = VoiceSessionService.shouldShowDynamicIsland(
            sessionOn = true,
            isForeground = false,
            isDynamicIslandEnabled = false,
            isFloatingVoiceControlEnabled = true,
            activeTask = null,
            nowMs = clockMs,
            isScreenSharing = true
        )
        assertTrue(visibleDuringScreenShare)
    }

    @Test
    fun `stale task id cannot overwrite newer active task state`() {
        val oldTask = CentralTaskStateManager.startTask("Old Task", "OPEN_APP", taskId = "task_old")
        val newTask = CentralTaskStateManager.startTask("New Task", "OPEN_APP", taskId = "task_new")

        val staleAccepted = CentralTaskStateManager.updateState(
            taskId = oldTask.taskId,
            newState = TaskExecutionState.SUCCESS,
            progressPercent = 100
        )
        assertFalse(staleAccepted)
        assertEquals(newTask.taskId, CentralTaskStateManager.activeTask.value?.taskId)
        assertEquals(TaskExecutionState.INITIALIZING, CentralTaskStateManager.activeTask.value?.state)
    }

    @Test
    fun `unknown verification outcome never transitions to success and holds failure briefly`() {
        val task = CentralTaskStateManager.startTask("Check payment screen", "VERIFY_UI", taskId = "task_unknown")
        CentralTaskStateManager.updateState(task.taskId, TaskExecutionState.VERIFYING, progressPercent = 80)

        val resolved = CentralTaskStateManager.completeWithVerification(
            taskId = task.taskId,
            outcome = VerificationOutcome.UNKNOWN,
            summary = "Evidence missing"
        )

        assertNotNull(resolved)
        assertEquals(TaskExecutionState.FAILED, resolved?.state)
        assertTrue(CentralTaskStateManager.hasVisibleTask(nowMs = clockMs + 1000L))
        assertFalse(CentralTaskStateManager.hasVisibleTask(nowMs = clockMs + CentralTaskStateManager.FAILURE_TERMINAL_HOLD_MS + 100L))
    }

    @Test
    fun `restore from persistence recovers unfinished task without re-executing completed tasks`() {
        val completedTask = CentralTaskState(
            taskId = "done_1",
            command = "Open Chrome",
            intent = "OPEN_APP",
            state = TaskExecutionState.SUCCESS,
            progressPercent = 100,
            verificationOutcome = VerificationOutcome.VERIFIED_SUCCESS,
            updatedAtMs = clockMs - 5_000L
        )
        val cancelledTask = CentralTaskState(
            taskId = "cancel_1",
            command = "Old Task",
            intent = "OPEN_APP",
            state = TaskExecutionState.CANCELLED,
            updatedAtMs = clockMs - 3_000L
        )
        val unfinishedNetworkTask = CentralTaskState(
            taskId = "net_1",
            command = "Download APK",
            intent = "DOWNLOAD_APK",
            state = TaskExecutionState.EXECUTING,
            progressPercent = 30,
            requiresNetwork = true,
            updatedAtMs = clockMs - 1_000L
        )

        val restored = CentralTaskStateManager.restoreFromPersistence(
            savedTasks = listOf(completedTask, cancelledTask, unfinishedNetworkTask),
            pendingNetworkCount = 1
        )

        assertNotNull(restored)
        assertEquals("net_1", restored?.taskId)
        assertEquals(TaskExecutionState.WAITING_FOR_NETWORK, restored?.state)

        // Metrics should include completedTask and exclude cancelledTask from eligible denominator
        val metrics = CentralTaskStateManager.dashboardMetrics.value
        assertEquals(1, metrics.verifiedSuccessCount)
        assertEquals(1, metrics.cancelledExcludedCount)
        assertEquals(1, metrics.eligibleCompletedCount)
        assertEquals(100.0f, metrics.successRatePercent, 0.01f)

        // If only completed/cancelled tasks exist, restore returns null active task
        CentralTaskStateManager.resetForTests()
        val restoredCompletedOnly = CentralTaskStateManager.restoreFromPersistence(listOf(completedTask, cancelledTask))
        assertNull(restoredCompletedOnly)
    }

    @Test
    fun `all 11 task states map deterministically to avatar states`() {
        assertEquals(AvatarState.IDLE, AvatarState.fromTaskExecutionState(TaskExecutionState.IDLE))
        assertEquals(AvatarState.CONNECTING, AvatarState.fromTaskExecutionState(TaskExecutionState.INITIALIZING))
        assertEquals(AvatarState.LISTENING, AvatarState.fromTaskExecutionState(TaskExecutionState.LISTENING))
        assertEquals(AvatarState.PLANNING, AvatarState.fromTaskExecutionState(TaskExecutionState.PLANNING))
        assertEquals(AvatarState.EXECUTING, AvatarState.fromTaskExecutionState(TaskExecutionState.EXECUTING))
        assertEquals(AvatarState.VERIFYING, AvatarState.fromTaskExecutionState(TaskExecutionState.VERIFYING))
        assertEquals(AvatarState.SUCCESS, AvatarState.fromTaskExecutionState(TaskExecutionState.SUCCESS))
        assertEquals(AvatarState.FAILED, AvatarState.fromTaskExecutionState(TaskExecutionState.FAILED))
        assertEquals(AvatarState.RETRYING, AvatarState.fromTaskExecutionState(TaskExecutionState.RETRYING))
        assertEquals(AvatarState.WAITING, AvatarState.fromTaskExecutionState(TaskExecutionState.WAITING_FOR_NETWORK))
        assertEquals(AvatarState.WARNING, AvatarState.fromTaskExecutionState(TaskExecutionState.CANCELLED))
    }

    @Test
    fun `floating task overlay hides inside JARVIS app and activates when leaving app`() {
        // Inside JARVIS Home/Settings: never cover UI even when session or task is running
        assertFalse(
            com.jarvis.assistant.background.JarvisConversationService.shouldShowFloatingTaskOverlay(
                appForeground = true,
                sessionOn = true,
                isTaskOverlayEnabled = true,
                taskOverlayMode = "always",
                hasRunningTask = true
            )
        )

        // Leaving the app with an active voice session in "always" mode shows overlay automatically
        assertTrue(
            com.jarvis.assistant.background.JarvisConversationService.shouldShowFloatingTaskOverlay(
                appForeground = false,
                sessionOn = true,
                isTaskOverlayEnabled = true,
                taskOverlayMode = "always",
                hasRunningTask = false
            )
        )

        // "working" mode outside app only shows overlay when a task is actively running
        assertFalse(
            com.jarvis.assistant.background.JarvisConversationService.shouldShowFloatingTaskOverlay(
                appForeground = false,
                sessionOn = true,
                isTaskOverlayEnabled = true,
                taskOverlayMode = "working",
                hasRunningTask = false
            )
        )
        assertTrue(
            com.jarvis.assistant.background.JarvisConversationService.shouldShowFloatingTaskOverlay(
                appForeground = false,
                sessionOn = false,
                isTaskOverlayEnabled = true,
                taskOverlayMode = "working",
                hasRunningTask = true
            )
        )
    }

    @Test
    fun `stale stop command sequence cannot override newer dynamic island start command`() {
        VoiceSessionService.resetCommandSequencesForTests()
        assertTrue(VoiceSessionService.shouldIgnoreStaleStopCommand(stopSeq = 2L, latestStart = 3L))
        assertFalse(VoiceSessionService.shouldIgnoreStaleStopCommand(stopSeq = 3L, latestStart = 3L))
        assertFalse(VoiceSessionService.shouldIgnoreStaleStopCommand(stopSeq = 4L, latestStart = 3L))
        assertFalse(VoiceSessionService.shouldIgnoreStaleStopCommand(stopSeq = 0L, latestStart = 3L))
    }

    @Test
    fun `dynamic island visual policy switches to soft red on network errors and restores oled black when online`() {
        val defaultRim = 0xFF38BDF8.toInt()
        val offlineStyle = com.jarvis.assistant.ui.agent.DynamicIslandVisualPolicy.resolveStyle(
            networkStatus = com.jarvis.assistant.automation.network.NetworkStatus.OFFLINE,
            connectionStatus = "LIVE",
            taskState = null,
            defaultBorderColor = defaultRim
        )
        assertTrue(offlineStyle.isNetworkError)
        assertEquals(
            com.jarvis.assistant.ui.agent.DynamicIslandVisualPolicy.COLOR_NETWORK_ERROR_SOFT_RED_BG,
            offlineStyle.backgroundColor
        )
        assertEquals(
            com.jarvis.assistant.ui.agent.DynamicIslandVisualPolicy.COLOR_NETWORK_ERROR_RIM_RED,
            offlineStyle.borderColor
        )
        assertEquals("Offline", offlineStyle.statusHint)

        val unstableStyle = com.jarvis.assistant.ui.agent.DynamicIslandVisualPolicy.resolveStyle(
            networkStatus = com.jarvis.assistant.automation.network.NetworkStatus.UNSTABLE,
            connectionStatus = "LIVE",
            taskState = null,
            defaultBorderColor = defaultRim
        )
        assertTrue(unstableStyle.isNetworkError)
        assertEquals("Weak Net", unstableStyle.statusHint)

        val reconnectingStyle = com.jarvis.assistant.ui.agent.DynamicIslandVisualPolicy.resolveStyle(
            networkStatus = com.jarvis.assistant.automation.network.NetworkStatus.ONLINE,
            connectionStatus = "RECONNECTING...",
            taskState = null,
            defaultBorderColor = defaultRim
        )
        assertTrue(reconnectingStyle.isNetworkError)
        assertEquals("Reconnecting…", reconnectingStyle.statusHint)

        val waitingNetTaskStyle = com.jarvis.assistant.ui.agent.DynamicIslandVisualPolicy.resolveStyle(
            networkStatus = com.jarvis.assistant.automation.network.NetworkStatus.ONLINE,
            connectionStatus = "READY",
            taskState = TaskExecutionState.WAITING_FOR_NETWORK,
            defaultBorderColor = defaultRim
        )
        assertTrue(waitingNetTaskStyle.isNetworkError)

        val restoredStyle = com.jarvis.assistant.ui.agent.DynamicIslandVisualPolicy.resolveStyle(
            networkStatus = com.jarvis.assistant.automation.network.NetworkStatus.RESTORED,
            connectionStatus = "LIVE",
            taskState = TaskExecutionState.EXECUTING,
            defaultBorderColor = defaultRim
        )
        assertFalse(restoredStyle.isNetworkError)
        assertEquals(
            com.jarvis.assistant.ui.agent.DynamicIslandVisualPolicy.COLOR_OLED_BLACK,
            restoredStyle.backgroundColor
        )
        assertEquals(defaultRim, restoredStyle.borderColor)
        assertNull(restoredStyle.statusHint)
    }
}

