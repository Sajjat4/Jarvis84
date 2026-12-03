package com.jarvis.assistant.automation.network

import com.jarvis.assistant.data.memory.PendingTaskEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkRecoveryAndPendingQueueTest {

    @Test
    fun `exponential backoff scales properly and caps at 120 seconds`() {
        assertEquals(5_000L, NetworkRecoveryManager.computeBackoffDelayMs(baseDelaySec = 5, retryCount = 0))
        assertEquals(10_000L, NetworkRecoveryManager.computeBackoffDelayMs(baseDelaySec = 5, retryCount = 1))
        assertEquals(20_000L, NetworkRecoveryManager.computeBackoffDelayMs(baseDelaySec = 5, retryCount = 2))
        assertEquals(40_000L, NetworkRecoveryManager.computeBackoffDelayMs(baseDelaySec = 5, retryCount = 3))
        assertEquals(120_000L, NetworkRecoveryManager.computeBackoffDelayMs(baseDelaySec = 60, retryCount = 4))
    }

    @Test
    fun `irreversible actions are blocked from silent auto-retry on network recovery`() {
        val whatsappPending = PendingTaskEntity(
            taskId = "wa_msg_1",
            command = "WhatsApp message to Rahat: Running 10 mins late",
            intent = "WhatsAppMessage",
            parametersJson = "{}",
            createdAt = 1000L,
            status = "AWAITING_CONFIRMATION",
            retryCount = 0,
            lastError = "Offline",
            isIrreversible = true,
            requiresWifi = false
        )
        val policy = NetworkRecoveryPolicy(
            autoRetryEnabled = true,
            resumePendingTasksEnabled = true,
            retryLimit = 3,
            retryDelaySec = 5,
            wifiOnlyDownloads = false,
            mobileDataAllowed = true
        )

        val eligibility = NetworkRecoveryManager.evaluateResumeEligibility(
            task = whatsappPending,
            policy = policy,
            isWifi = true,
            isCellularAllowedNow = true
        )
        assertFalse(eligibility.canAutoResume)
        assertEquals("irreversible_action_requires_user_confirmation", eligibility.reason)
    }

    @Test
    fun `resume eligibility enforces wifi only downloads, cellular permission, and retry limits`() {
        val downloadTask = PendingTaskEntity(
            taskId = "apk_1",
            command = "Download APK: Notion",
            intent = "DownloadApk",
            parametersJson = "{}",
            createdAt = 1000L,
            status = "WAITING_FOR_NETWORK",
            retryCount = 1,
            lastError = "Offline",
            isIrreversible = false,
            requiresWifi = true
        )

        val wifiPolicy = NetworkRecoveryPolicy(wifiOnlyDownloads = true, mobileDataAllowed = true, retryLimit = 3, retryDelaySec = 5)
        val cellularAttempt = NetworkRecoveryManager.evaluateResumeEligibility(
            task = downloadTask,
            policy = wifiPolicy,
            isWifi = false,
            isCellularAllowedNow = true
        )
        assertFalse(cellularAttempt.canAutoResume)
        assertEquals("waiting_for_wifi", cellularAttempt.reason)

        val wifiAttempt = NetworkRecoveryManager.evaluateResumeEligibility(
            task = downloadTask,
            policy = wifiPolicy,
            isWifi = true,
            isCellularAllowedNow = true
        )
        assertTrue(wifiAttempt.canAutoResume)
        assertEquals(10_000L, wifiAttempt.nextDelayMs)

        val exhaustedTask = downloadTask.copy(retryCount = 3)
        val retryLimitResult = NetworkRecoveryManager.evaluateResumeEligibility(
            task = exhaustedTask,
            policy = wifiPolicy,
            isWifi = true,
            isCellularAllowedNow = true
        )
        assertFalse(retryLimitResult.canAutoResume)
        assertEquals("retry_limit_exceeded", retryLimitResult.reason)
    }
}
