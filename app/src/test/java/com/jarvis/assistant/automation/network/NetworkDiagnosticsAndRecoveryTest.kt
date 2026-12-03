package com.jarvis.assistant.automation.network

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.EOFException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

class NetworkDiagnosticsAndRecoveryTest {

    @Before
    fun setUp() {
        NetworkRecoveryManager.resetForTests()
    }

    @After
    fun tearDown() {
        NetworkRecoveryManager.resetForTests()
    }

    @Test
    fun `general internet working with slow gemini endpoint is NOT misclassified as offline`() {
        val assessment = NetworkDiagnosticsClassifier.evaluateAssessment(
            hasDeviceTransport = true,
            isValidatedByOs = true,
            isCaptivePortal = false,
            isWifi = true,
            isCellular = false,
            mobileDataAllowed = true,
            generalInternetReachable = true,
            geminiEndpointReachable = false,
            previousStatus = NetworkStatus.ONLINE,
            networkGeneration = 1L
        )

        assertEquals(NetworkStatus.ONLINE, assessment.status)
        assertEquals(NetworkFailureKind.API_ENDPOINT_UNREACHABLE, assessment.failureKind)
        assertTrue(assessment.hasGeneralInternet)
        assertTrue(assessment.canAttemptCloudRequests)
    }

    @Test
    fun `restoring from offline or reconnecting transitions cleanly to RESTORED`() {
        val restored = NetworkDiagnosticsClassifier.evaluateAssessment(
            hasDeviceTransport = true,
            isValidatedByOs = false,
            isCaptivePortal = false,
            isWifi = true,
            isCellular = false,
            mobileDataAllowed = true,
            generalInternetReachable = true,
            geminiEndpointReachable = true,
            previousStatus = NetworkStatus.OFFLINE,
            networkGeneration = 2L
        )

        assertEquals(NetworkStatus.RESTORED, restored.status)
        assertEquals(NetworkFailureKind.NONE, restored.failureKind)
        assertTrue(restored.hasGeneralInternet)
    }

    @Test
    fun `captive portal wifi is classified accurately instead of generic net problem`() {
        val assessment = NetworkDiagnosticsClassifier.evaluateAssessment(
            hasDeviceTransport = true,
            isValidatedByOs = false,
            isCaptivePortal = true,
            isWifi = true,
            isCellular = false,
            mobileDataAllowed = true,
            generalInternetReachable = false,
            geminiEndpointReachable = false,
            previousStatus = NetworkStatus.ONLINE,
            networkGeneration = 1L
        )

        assertEquals(NetworkStatus.UNSTABLE, assessment.status)
        assertEquals(NetworkFailureKind.CAPTIVE_PORTAL, assessment.failureKind)
        assertFalse(assessment.canAttemptCloudRequests)

        val diag = NetworkDiagnosticsClassifier.classifyOperationFailure(
            assessment = assessment,
            throwable = ConnectException("Captive redirect"),
            retryAttempt = 0
        )
        assertEquals("CAPTIVE_PORTAL", diag.errorCode)
        assertTrue(diag.shouldShowErrorCard)
        assertFalse(diag.shouldAutoRetry)
    }

    @Test
    fun `single transient timeout or stream reset does not lock error UI while internet is healthy`() {
        val healthy = NetworkDiagnosticsClassifier.evaluateAssessment(
            hasDeviceTransport = true,
            isValidatedByOs = true,
            isCaptivePortal = false,
            isWifi = true,
            isCellular = false,
            mobileDataAllowed = true,
            generalInternetReachable = true,
            geminiEndpointReachable = true,
            previousStatus = NetworkStatus.ONLINE,
            networkGeneration = 1L
        )

        val firstTimeout = NetworkDiagnosticsClassifier.classifyOperationFailure(
            assessment = healthy,
            throwable = SocketTimeoutException("Read timed out"),
            retryAttempt = 0
        )
        assertEquals(NetworkFailureKind.API_TIMEOUT, firstTimeout.kind)
        assertTrue(firstTimeout.isTransient)
        assertTrue(firstTimeout.shouldAutoRetry)
        assertFalse(firstTimeout.shouldShowErrorCard)

        val firstStreamDrop = NetworkDiagnosticsClassifier.classifyOperationFailure(
            assessment = healthy,
            throwable = EOFException("Stream reset"),
            retryAttempt = 1
        )
        assertEquals(NetworkFailureKind.STREAM_DISCONNECTED, firstStreamDrop.kind)
        assertTrue(firstStreamDrop.isTransient)
        assertTrue(firstStreamDrop.shouldAutoRetry)
        assertFalse(firstStreamDrop.shouldShowErrorCard)

        val persistentTimeout = NetworkDiagnosticsClassifier.classifyOperationFailure(
            assessment = healthy,
            throwable = UnknownHostException("generativelanguage.googleapis.com"),
            retryAttempt = 2
        )
        assertEquals(NetworkFailureKind.API_ENDPOINT_UNREACHABLE, persistentTimeout.kind)
        assertEquals("API_ENDPOINT_UNREACHABLE", persistentTimeout.errorCode)
        assertTrue(persistentTimeout.shouldShowErrorCard)
        assertTrue(persistentTimeout.userMessage.contains("General internet is working"))
    }

    @Test
    fun `network permission allows RECONNECTING state so handoff reconnects are never deadlocked`() {
        NetworkRecoveryManager.simulateStatusForTests(NetworkStatus.RECONNECTING, isWifi = true)
        assertTrue(NetworkRecoveryManager.isNetworkCurrentlyPermitted())

        NetworkRecoveryManager.simulateStatusForTests(NetworkStatus.OFFLINE, isWifi = false)
        assertFalse(NetworkRecoveryManager.isNetworkCurrentlyPermitted())
    }

    @Test
    fun `registered connection pool callbacks fire on manual resume and pool eviction`() {
        var resetCount = 0
        NetworkRecoveryManager.registerConnectionPoolReset("test_pool") {
            resetCount++
        }
        NetworkRecoveryManager.evictAllRegisteredPools()
        assertEquals(1, resetCount)

        NetworkRecoveryManager.triggerManualResumeCheck()
        assertEquals(2, resetCount)
    }
}
