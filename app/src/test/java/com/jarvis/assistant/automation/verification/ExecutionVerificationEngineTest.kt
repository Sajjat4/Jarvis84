package com.jarvis.assistant.automation.verification

import com.jarvis.assistant.automation.state.CentralTaskStateManager
import com.jarvis.assistant.automation.state.TaskExecutionState
import com.jarvis.assistant.automation.state.VerificationOutcome
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ExecutionVerificationEngineTest {

    @Before
    fun setUp() {
        CentralTaskStateManager.resetForTests()
    }

    @After
    fun tearDown() {
        CentralTaskStateManager.resetForTests()
    }

    @Test
    fun `pre-condition failure aborts execution and records verified failure`() = runBlocking {
        var executed = false
        val result = ExecutionVerificationEngine.runVerifiedPipeline(
            command = "Download APK",
            intent = "DOWNLOAD_APK",
            preConditionCheck = {
                PreConditionResult(false, "wifi_only_policy", "Wi-Fi Only Downloads enabled")
            },
            executeAction = {
                executed = true
                "done"
            },
            postConditionCheck = {
                PostConditionResult(VerificationOutcome.VERIFIED_SUCCESS, "file", "OK")
            }
        )

        assertFalse(executed)
        assertEquals(VerificationOutcome.VERIFIED_FAILURE, result.outcome)
        assertEquals(TaskExecutionState.FAILED, CentralTaskStateManager.activeTask.value?.state)
    }

    @Test
    fun `unknown post condition resolves to verification timeout and never success`() = runBlocking {
        val result = ExecutionVerificationEngine.runVerifiedPipeline(
            command = "Click submit",
            intent = "CLICK_UI",
            verificationRetries = 2,
            retryIntervalMs = 10L,
            preConditionCheck = { PreConditionResult(true, "a11y", "Ready") },
            executeAction = { true },
            postConditionCheck = {
                PostConditionResult(VerificationOutcome.UNKNOWN, "ui_diff", "Hierarchy unavailable")
            }
        )

        assertFalse(result.isVerifiedSuccess)
        assertEquals(VerificationOutcome.VERIFICATION_TIMEOUT, result.outcome)
        assertEquals(TaskExecutionState.FAILED, CentralTaskStateManager.activeTask.value?.state)
    }

    @Test
    fun `event driven verification retries pass on second observation`() = runBlocking {
        var checkAttempt = 0
        val result = ExecutionVerificationEngine.runVerifiedPipeline(
            command = "Open Spotify",
            intent = "OPEN_APP",
            verificationRetries = 3,
            retryIntervalMs = 10L,
            preConditionCheck = { PreConditionResult(true, "installed", "Spotify installed") },
            executeAction = { "Launched" },
            postConditionCheck = {
                checkAttempt++
                if (checkAttempt == 1) {
                    PostConditionResult(VerificationOutcome.UNKNOWN, "fg", "Transitioning...")
                } else {
                    PostConditionResult(VerificationOutcome.VERIFIED_SUCCESS, "fg", "com.spotify.music active")
                }
            }
        )

        assertTrue(result.isVerifiedSuccess)
        assertEquals(2, checkAttempt)
        assertEquals(TaskExecutionState.SUCCESS, CentralTaskStateManager.activeTask.value?.state)
    }

    @Test
    fun `dashboard metrics calculate verified success rate excluding cancelled and deduplicated`(): Unit = runBlocking {
        // 1 Verified Success
        ExecutionVerificationEngine.runVerifiedPipeline(
            taskId = "t1",
            command = "Open YouTube",
            intent = "OPEN_APP",
            preConditionCheck = { PreConditionResult(true, "ok", "ok") },
            executeAction = { "ok" },
            postConditionCheck = { PostConditionResult(VerificationOutcome.VERIFIED_SUCCESS, "fg", "youtube") }
        )
        // 1 Verified Failure
        ExecutionVerificationEngine.runVerifiedPipeline(
            taskId = "t2",
            command = "Open UnknownApp",
            intent = "OPEN_APP",
            preConditionCheck = { PreConditionResult(false, "not_installed", "missing") },
            executeAction = { "fail" },
            postConditionCheck = { PostConditionResult(VerificationOutcome.VERIFIED_FAILURE, "fg", "fail") }
        )
        // 1 Cancelled + 1 Deduplicated (both excluded from eligible denominator)
        val t3 = CentralTaskStateManager.startTask("Cancel me", "OPEN_APP", taskId = "t3")
        CentralTaskStateManager.cancelTask(t3.taskId)
        CentralTaskStateManager.recordDeduplicatedCommandExcluded("Open YouTube", "OPEN_APP")

        val metrics = CentralTaskStateManager.dashboardMetrics.value
        assertEquals(1, metrics.verifiedSuccessCount)
        assertEquals(1, metrics.verifiedFailureCount)
        assertEquals(1, metrics.cancelledExcludedCount)
        assertEquals(1, metrics.deduplicatedExcludedCount)
        assertEquals(2, metrics.eligibleCompletedCount)
        assertEquals(50.0f, metrics.successRatePercent, 0.01f)
    }
}
