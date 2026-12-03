package com.jarvis.assistant.automation.network

import java.io.EOFException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Locale
import javax.net.ssl.SSLException

/**
 * Root-cause category for any connectivity check or network/stream failure.
 * Keeps real device-offline states cleanly separated from captive portals,
 * mobile-data policies, API server timeouts, and transient socket resets.
 */
enum class NetworkFailureKind {
    NONE,
    NO_DEVICE_NETWORK,
    CAPTIVE_PORTAL,
    MOBILE_DATA_RESTRICTED,
    GENERAL_INTERNET_UNREACHABLE,
    API_ENDPOINT_UNREACHABLE,
    API_TIMEOUT,
    STREAM_DISCONNECTED,
    SERVER_OR_RATE_ERROR,
    AUTH_OR_KEY_ERROR
}

data class ConnectivityAssessment(
    val status: NetworkStatus = NetworkStatus.ONLINE,
    val failureKind: NetworkFailureKind = NetworkFailureKind.NONE,
    val hasDeviceTransport: Boolean = true,
    val isValidatedByOs: Boolean = true,
    val isCaptivePortal: Boolean = false,
    val isWifi: Boolean = false,
    val isCellular: Boolean = false,
    val hasGeneralInternet: Boolean = true,
    val hasGeminiEndpoint: Boolean = true,
    val networkGeneration: Long = 0L,
    val detailMessage: String = "Online"
) {
    val canAttemptCloudRequests: Boolean
        get() = hasDeviceTransport &&
            !isCaptivePortal &&
            failureKind != NetworkFailureKind.MOBILE_DATA_RESTRICTED &&
            (hasGeneralInternet || isValidatedByOs || status == NetworkStatus.RECONNECTING || status == NetworkStatus.UNSTABLE)
}

data class FailureDiagnostic(
    val kind: NetworkFailureKind,
    val isTransient: Boolean,
    val shouldAutoRetry: Boolean,
    val shouldShowErrorCard: Boolean,
    val userTitle: String,
    val userMessage: String,
    val userMessageBn: String,
    val errorCode: String
)

/**
 * Pure Kotlin connectivity & error classifier.
 * Prevents labeling API timeouts or transient stream blips as "Net problem" / "No internet"
 * when device connectivity and general internet access are active.
 */
object NetworkDiagnosticsClassifier {

    fun evaluateAssessment(
        hasDeviceTransport: Boolean,
        isValidatedByOs: Boolean,
        isCaptivePortal: Boolean,
        isWifi: Boolean,
        isCellular: Boolean,
        mobileDataAllowed: Boolean,
        generalInternetReachable: Boolean,
        geminiEndpointReachable: Boolean,
        previousStatus: NetworkStatus,
        networkGeneration: Long
    ): ConnectivityAssessment {
        if (!hasDeviceTransport) {
            return ConnectivityAssessment(
                status = NetworkStatus.OFFLINE,
                failureKind = NetworkFailureKind.NO_DEVICE_NETWORK,
                hasDeviceTransport = false,
                isValidatedByOs = false,
                isCaptivePortal = false,
                isWifi = false,
                isCellular = false,
                hasGeneralInternet = false,
                hasGeminiEndpoint = false,
                networkGeneration = networkGeneration,
                detailMessage = "No active network transport"
            )
        }

        if (isCaptivePortal) {
            return ConnectivityAssessment(
                status = NetworkStatus.UNSTABLE,
                failureKind = NetworkFailureKind.CAPTIVE_PORTAL,
                hasDeviceTransport = true,
                isValidatedByOs = isValidatedByOs,
                isCaptivePortal = true,
                isWifi = isWifi,
                isCellular = isCellular,
                hasGeneralInternet = false,
                hasGeminiEndpoint = false,
                networkGeneration = networkGeneration,
                detailMessage = "Captive portal sign-in required on Wi-Fi"
            )
        }

        if (!isWifi && isCellular && !mobileDataAllowed) {
            return ConnectivityAssessment(
                status = NetworkStatus.UNSTABLE,
                failureKind = NetworkFailureKind.MOBILE_DATA_RESTRICTED,
                hasDeviceTransport = true,
                isValidatedByOs = isValidatedByOs,
                isCaptivePortal = false,
                isWifi = false,
                isCellular = true,
                hasGeneralInternet = generalInternetReachable || isValidatedByOs,
                hasGeminiEndpoint = geminiEndpointReachable,
                networkGeneration = networkGeneration,
                detailMessage = "Mobile data blocked by Jarvis network policy"
            )
        }

        val effectiveGeneralInternet = isValidatedByOs || generalInternetReachable || geminiEndpointReachable
        if (!effectiveGeneralInternet) {
            return ConnectivityAssessment(
                status = NetworkStatus.UNSTABLE,
                failureKind = NetworkFailureKind.GENERAL_INTERNET_UNREACHABLE,
                hasDeviceTransport = true,
                isValidatedByOs = false,
                isCaptivePortal = false,
                isWifi = isWifi,
                isCellular = isCellular,
                hasGeneralInternet = false,
                hasGeminiEndpoint = false,
                networkGeneration = networkGeneration,
                detailMessage = "Connected to local network without general internet reachability"
            )
        }

        val cameFromOutage = previousStatus in setOf(
            NetworkStatus.OFFLINE,
            NetworkStatus.UNSTABLE,
            NetworkStatus.RECONNECTING
        )
        val status = if (cameFromOutage) NetworkStatus.RESTORED else NetworkStatus.ONLINE
        val failureKind = if (geminiEndpointReachable) {
            NetworkFailureKind.NONE
        } else {
            // Device internet is working (e.g., YouTube/general sites reachable); only Gemini endpoint probe failed.
            NetworkFailureKind.API_ENDPOINT_UNREACHABLE
        }
        val detail = if (geminiEndpointReachable) {
            if (isWifi) "Online via Wi-Fi" else if (isCellular) "Online via Mobile Data" else "Online"
        } else {
            "Internet active; Gemini endpoint temporarily slow or unreachable"
        }

        return ConnectivityAssessment(
            status = status,
            failureKind = failureKind,
            hasDeviceTransport = true,
            isValidatedByOs = isValidatedByOs,
            isCaptivePortal = false,
            isWifi = isWifi,
            isCellular = isCellular,
            hasGeneralInternet = true,
            hasGeminiEndpoint = geminiEndpointReachable,
            networkGeneration = networkGeneration,
            detailMessage = detail
        )
    }

    fun classifyOperationFailure(
        assessment: ConnectivityAssessment,
        throwable: Throwable? = null,
        errorMessage: String? = null,
        httpCode: Int = 0,
        retryAttempt: Int = 0
    ): FailureDiagnostic {
        val msg = (errorMessage ?: throwable?.message ?: "").trim()
        val lower = msg.lowercase(Locale.ROOT)

        if (httpCode in listOf(400, 401, 403) ||
            lower.contains("api_key_invalid") ||
            lower.contains("api key not valid")
        ) {
            return FailureDiagnostic(
                kind = NetworkFailureKind.AUTH_OR_KEY_ERROR,
                isTransient = false,
                shouldAutoRetry = false,
                shouldShowErrorCard = true,
                userTitle = "API KEY INVALID",
                userMessage = "Gemini API key was rejected (HTTP $httpCode). Check Settings.",
                userMessageBn = "জেমিনি API কী গ্রহণ করা হয়নি — সেটিংস থেকে কী যাচাই করুন।",
                errorCode = "API_KEY_INVALID"
            )
        }

        if (httpCode == 429 || lower.contains("resource_exhausted") || lower.contains("quota")) {
            return FailureDiagnostic(
                kind = NetworkFailureKind.SERVER_OR_RATE_ERROR,
                isTransient = true,
                shouldAutoRetry = true,
                shouldShowErrorCard = retryAttempt >= 2,
                userTitle = "API RATE LIMIT",
                userMessage = "Gemini quota or rate limit reached. Retrying in background...",
                userMessageBn = "API রেট লিমিট হয়েছে — ব্যাকগ্রাউন্ডে আবার চেষ্টা করছি।",
                errorCode = "QUOTA_EXCEEDED"
            )
        }

        if (!assessment.hasDeviceTransport || assessment.failureKind == NetworkFailureKind.NO_DEVICE_NETWORK) {
            return FailureDiagnostic(
                kind = NetworkFailureKind.NO_DEVICE_NETWORK,
                isTransient = true,
                shouldAutoRetry = true,
                shouldShowErrorCard = true,
                userTitle = "NO INTERNET",
                userMessage = "Device network disconnected. Waiting to reconnect automatically.",
                userMessageBn = "ফোনে নেটওয়ার্ক নেই — নেট ফিরলেই স্বয়ংক্রিয়ভাবে যুক্ত হবে।",
                errorCode = "NETWORK_OFFLINE"
            )
        }

        if (assessment.isCaptivePortal || assessment.failureKind == NetworkFailureKind.CAPTIVE_PORTAL) {
            return FailureDiagnostic(
                kind = NetworkFailureKind.CAPTIVE_PORTAL,
                isTransient = false,
                shouldAutoRetry = false,
                shouldShowErrorCard = true,
                userTitle = "WI-FI SIGN-IN NEEDED",
                userMessage = "Connected Wi-Fi requires portal login before internet traffic works.",
                userMessageBn = "এই Wi-Fi নেটওয়ার্কে ইন্টারনেট চালাতে লগইন/সাইন-ইন প্রয়োজন।",
                errorCode = "CAPTIVE_PORTAL"
            )
        }

        if (assessment.failureKind == NetworkFailureKind.MOBILE_DATA_RESTRICTED) {
            return FailureDiagnostic(
                kind = NetworkFailureKind.MOBILE_DATA_RESTRICTED,
                isTransient = false,
                shouldAutoRetry = false,
                shouldShowErrorCard = true,
                userTitle = "MOBILE DATA DISABLED",
                userMessage = "Jarvis mobile data usage is disabled in Settings.",
                userMessageBn = "সেটিংসে মোবাইল ডাটা ব্যবহারের অনুমতি বন্ধ করা আছে।",
                errorCode = "MOBILE_DATA_RESTRICTED"
            )
        }

        if (httpCode in 500..599) {
            return FailureDiagnostic(
                kind = NetworkFailureKind.SERVER_OR_RATE_ERROR,
                isTransient = true,
                shouldAutoRetry = true,
                shouldShowErrorCard = retryAttempt >= 2,
                userTitle = "AI SERVICE BUSY",
                userMessage = "Gemini server returned HTTP $httpCode (your internet is active). Retrying...",
                userMessageBn = "জেমিনি সার্ভারে সাময়িক সমস্যা (আপনার ইন্টারনেট চালু আছে) — আবার চেষ্টা করছি।",
                errorCode = "SERVER_ERROR"
            )
        }

        val isTimeout = throwable is SocketTimeoutException ||
            throwable is InterruptedIOException ||
            lower.contains("timeout") ||
            lower.contains("timed out")

        if (isTimeout) {
            val generalUp = assessment.hasGeneralInternet || assessment.isValidatedByOs
            return FailureDiagnostic(
                kind = if (generalUp) NetworkFailureKind.API_TIMEOUT else NetworkFailureKind.GENERAL_INTERNET_UNREACHABLE,
                isTransient = true,
                shouldAutoRetry = true,
                shouldShowErrorCard = retryAttempt >= 2,
                userTitle = if (generalUp) "AI RESPONSE TIMEOUT" else "UNSTABLE NETWORK",
                userMessage = if (generalUp) {
                    "Gemini server response timed out (general internet is active). Retrying..."
                } else {
                    "Network connection timed out. Retrying automatically..."
                },
                userMessageBn = if (generalUp) {
                    "জেমিনি সার্ভার থেকে উত্তর আসতে দেরি হচ্ছে (আপনার ইন্টারনেট চালু আছে) — আবার চেষ্টা করছি।"
                } else {
                    "নেটওয়ার্ক ধীরগতির কারণে টাইমআউট হয়েছে — আবার চেষ্টা করছি।"
                },
                errorCode = if (generalUp) "API_TIMEOUT" else "CONNECTION_ERROR"
            )
        }

        val isConnectOrDns = throwable is UnknownHostException ||
            throwable is ConnectException ||
            throwable is NoRouteToHostException ||
            throwable is SSLException ||
            lower.contains("unable to resolve host") ||
            lower.contains("failed to connect") ||
            lower.contains("ssl")

        if (isConnectOrDns) {
            val generalUp = assessment.hasGeneralInternet || assessment.isValidatedByOs
            return FailureDiagnostic(
                kind = if (generalUp) NetworkFailureKind.API_ENDPOINT_UNREACHABLE else NetworkFailureKind.GENERAL_INTERNET_UNREACHABLE,
                isTransient = true,
                shouldAutoRetry = true,
                shouldShowErrorCard = retryAttempt >= 2,
                userTitle = if (generalUp) "GEMINI SERVICE UNREACHABLE" else "NETWORK UNSTABLE",
                userMessage = if (generalUp) {
                    "General internet is working, but Gemini endpoint could not be reached. Retrying..."
                } else {
                    "Unable to reach internet on current connection. Retrying..."
                },
                userMessageBn = if (generalUp) {
                    "ফোনে ইন্টারনেট চালু আছে, তবে জেমিনি সার্ভারে সংযোগ পেতে সমস্যা হচ্ছে — আবার চেষ্টা করছি।"
                } else {
                    "বর্তমান সংযোগে ইন্টারনেট পাওয়া যাচ্ছে না — আবার চেষ্টা করছি।"
                },
                errorCode = if (generalUp) "API_ENDPOINT_UNREACHABLE" else "CONNECTION_ERROR"
            )
        }

        val isStreamReset = throwable is EOFException ||
            throwable is SocketException ||
            lower.contains("socket") ||
            lower.contains("connection reset") ||
            lower.contains("broken pipe") ||
            lower.contains("abort") ||
            lower.contains("closed")

        if (isStreamReset || assessment.hasGeneralInternet || assessment.isValidatedByOs) {
            return FailureDiagnostic(
                kind = NetworkFailureKind.STREAM_DISCONNECTED,
                isTransient = true,
                shouldAutoRetry = true,
                shouldShowErrorCard = retryAttempt >= 2,
                userTitle = "RECONNECTING LIVE STREAM",
                userMessage = "Live AI stream interrupted (${msg.ifBlank { "transient drop" }}). Reconnecting...",
                userMessageBn = "লাইভ অডিও স্ট্রিম সাময়িকভাবে বিচ্ছিন্ন — আবার সংযোগ হচ্ছে...",
                errorCode = "CONNECTION_ERROR"
            )
        }

        return FailureDiagnostic(
            kind = NetworkFailureKind.GENERAL_INTERNET_UNREACHABLE,
            isTransient = true,
            shouldAutoRetry = true,
            shouldShowErrorCard = retryAttempt >= 2,
            userTitle = "CONNECTION RETRYING",
            userMessage = msg.ifBlank { "Network interruption detected. Retrying..." },
            userMessageBn = "সংযোগে সাময়িক সমস্যা — আবার চেষ্টা করছি।",
            errorCode = "CONNECTION_ERROR"
        )
    }
}
