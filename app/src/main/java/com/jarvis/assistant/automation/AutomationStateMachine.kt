package com.jarvis.assistant.automation

import com.jarvis.assistant.handover.CaptchaDetectionResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class BrowserAutomationState {
    IDLE,
    NAVIGATING,
    WAITING_TIMER,
    HANDLING_AD,
    HANDOVER_REQUIRED,
    USER_CONTROL,
    RESUMING,
    COMPLETED,
    FAILED
}

data class VirtualCursorState(
    val visible: Boolean = false,
    val xPx: Float = 0f,
    val yPx: Float = 0f,
    val isClicking: Boolean = false,
    val actionLabel: String = ""
)

data class SmartPasswordCardRequest(
    val origin: String,
    val displayDomain: String,
    val prefilledEmail: String,
    val hasSavedVaultEntry: Boolean
)

data class BrowserAutomationUiState(
    val state: BrowserAutomationState = BrowserAutomationState.IDLE,
    val currentUrl: String = "",
    val pageTitle: String = "",
    val loadProgress: Int = 0,
    val statusMessage: String = "Ready",
    val activeGoal: String = "",
    val isAutomationActive: Boolean = false,
    val isPausedByUser: Boolean = false,
    val isBackgroundServiceActive: Boolean = false,
    val dataSaverEnabled: Boolean = true,
    val cursor: VirtualCursorState = VirtualCursorState(),
    val captcha: CaptchaDetectionResult? = null,
    val passwordCard: SmartPasswordCardRequest? = null,
    val remainingTimerSec: Int? = null,
    val blockedAdCount: Int = 0,
    val retryCount: Int = 0,
    val canGoBack: Boolean = false,
    val lastVoiceFeedback: String = "",
    val errorMessage: String? = null,
    val updatedAtMs: Long = System.currentTimeMillis()
)

/**
 * Deterministic StateFlow-backed finite state machine for JARVIS Smart Browser workflows.
 */
class AutomationStateMachine(
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    private val _uiState = MutableStateFlow(BrowserAutomationUiState())
    val uiState: StateFlow<BrowserAutomationUiState> = _uiState.asStateFlow()

    private val visitedUrlHistory = ArrayDeque<String>()

    val current: BrowserAutomationUiState
        get() = _uiState.value

    fun startWorkflow(url: String, goal: String) {
        _uiState.update { prev ->
            prev.copy(
                state = BrowserAutomationState.NAVIGATING,
                currentUrl = url,
                activeGoal = goal.trim(),
                isAutomationActive = true,
                isPausedByUser = false,
                statusMessage = "Navigating to page...",
                captcha = null,
                passwordCard = null,
                remainingTimerSec = null,
                errorMessage = null,
                retryCount = 0,
                cursor = prev.cursor.copy(visible = false, isClicking = false, actionLabel = ""),
                updatedAtMs = clock()
            )
        }
    }

    fun transitionTo(
        newState: BrowserAutomationState,
        statusMessage: String? = null,
        remainingTimerSec: Int? = null,
        errorMessage: String? = null,
        captcha: CaptchaDetectionResult? = _uiState.value.captcha,
        passwordCard: SmartPasswordCardRequest? = _uiState.value.passwordCard
    ) {
        _uiState.update { prev ->
            val resolvedActive = when (newState) {
                BrowserAutomationState.IDLE,
                BrowserAutomationState.COMPLETED,
                BrowserAutomationState.FAILED -> false
                else -> prev.isAutomationActive
            }
            val resolvedCursor = when (newState) {
                BrowserAutomationState.HANDOVER_REQUIRED,
                BrowserAutomationState.USER_CONTROL,
                BrowserAutomationState.COMPLETED,
                BrowserAutomationState.FAILED,
                BrowserAutomationState.IDLE -> prev.cursor.copy(visible = false, isClicking = false)
                else -> prev.cursor
            }
            prev.copy(
                state = newState,
                statusMessage = statusMessage ?: defaultMessageFor(newState, remainingTimerSec),
                remainingTimerSec = remainingTimerSec,
                errorMessage = errorMessage,
                captcha = if (newState == BrowserAutomationState.NAVIGATING ||
                    newState == BrowserAutomationState.RESUMING ||
                    newState == BrowserAutomationState.COMPLETED
                ) null else captcha,
                passwordCard = if (newState == BrowserAutomationState.RESUMING ||
                    newState == BrowserAutomationState.COMPLETED ||
                    newState == BrowserAutomationState.IDLE
                ) null else passwordCard,
                isAutomationActive = resolvedActive,
                isPausedByUser = newState == BrowserAutomationState.USER_CONTROL ||
                    newState == BrowserAutomationState.HANDOVER_REQUIRED,
                cursor = resolvedCursor,
                updatedAtMs = clock()
            )
        }
    }

    fun updatePageMetadata(url: String, title: String? = null, canGoBack: Boolean? = null) {
        val cleanUrl = url.trim()
        if (cleanUrl.isNotEmpty() && visitedUrlHistory.lastOrNull() != cleanUrl) {
            visitedUrlHistory.addLast(cleanUrl)
            while (visitedUrlHistory.size > 40) {
                visitedUrlHistory.removeFirst()
            }
        }
        _uiState.update { prev ->
            prev.copy(
                currentUrl = cleanUrl.ifEmpty { prev.currentUrl },
                pageTitle = title?.takeIf { it.isNotBlank() } ?: prev.pageTitle,
                canGoBack = canGoBack ?: prev.canGoBack,
                updatedAtMs = clock()
            )
        }
    }

    fun updateLoadProgress(progress: Int) {
        _uiState.update { prev ->
            prev.copy(
                loadProgress = progress.coerceIn(0, 100),
                updatedAtMs = clock()
            )
        }
    }

    fun updateCursor(
        visible: Boolean,
        xPx: Float = _uiState.value.cursor.xPx,
        yPx: Float = _uiState.value.cursor.yPx,
        isClicking: Boolean = false,
        actionLabel: String = ""
    ) {
        _uiState.update { prev ->
            prev.copy(
                cursor = VirtualCursorState(
                    visible = visible,
                    xPx = xPx,
                    yPx = yPx,
                    isClicking = isClicking,
                    actionLabel = actionLabel
                ),
                updatedAtMs = clock()
            )
        }
    }

    fun showPasswordCard(request: SmartPasswordCardRequest) {
        _uiState.update { prev ->
            prev.copy(
                state = BrowserAutomationState.HANDOVER_REQUIRED,
                passwordCard = request,
                isPausedByUser = true,
                statusMessage = "Enter credentials for ${request.displayDomain}",
                cursor = prev.cursor.copy(visible = false, isClicking = false),
                updatedAtMs = clock()
            )
        }
    }

    fun dismissPasswordCard(reason: String = "Manual control active") {
        _uiState.update { prev ->
            prev.copy(
                passwordCard = null,
                state = if (prev.isAutomationActive) BrowserAutomationState.USER_CONTROL else BrowserAutomationState.IDLE,
                statusMessage = reason,
                updatedAtMs = clock()
            )
        }
    }

    fun incrementBlockedAds(countDelta: Int = 1) {
        if (countDelta <= 0) return
        _uiState.update { prev ->
            prev.copy(
                blockedAdCount = prev.blockedAdCount + countDelta,
                updatedAtMs = clock()
            )
        }
    }

    fun recordRetry(attempt: Int, reason: String) {
        _uiState.update { prev ->
            prev.copy(
                retryCount = attempt,
                state = BrowserAutomationState.NAVIGATING,
                statusMessage = "Retrying ($attempt): $reason",
                updatedAtMs = clock()
            )
        }
    }

    fun setServiceRunning(running: Boolean) {
        _uiState.update { prev ->
            prev.copy(isBackgroundServiceActive = running)
        }
    }

    fun setDataSaverEnabled(enabled: Boolean) {
        _uiState.update { prev ->
            prev.copy(dataSaverEnabled = enabled)
        }
    }

    fun setLastVoiceFeedback(text: String) {
        _uiState.update { prev ->
            prev.copy(lastVoiceFeedback = text)
        }
    }

    fun resetToIdle(statusMessage: String = "Ready") {
        _uiState.update { prev ->
            prev.copy(
                state = BrowserAutomationState.IDLE,
                isAutomationActive = false,
                isPausedByUser = false,
                statusMessage = statusMessage,
                captcha = null,
                passwordCard = null,
                remainingTimerSec = null,
                errorMessage = null,
                cursor = VirtualCursorState(visible = false),
                updatedAtMs = clock()
            )
        }
    }

    fun recentUrlTrail(): List<String> = visitedUrlHistory.toList()

    private fun defaultMessageFor(state: BrowserAutomationState, timerSec: Int?): String =
        when (state) {
            BrowserAutomationState.IDLE -> "Ready"
            BrowserAutomationState.NAVIGATING -> "Loading page..."
            BrowserAutomationState.WAITING_TIMER ->
                if (timerSec != null && timerSec > 0) "Waiting timer (${timerSec}s)..." else "Waiting timer..."
            BrowserAutomationState.HANDLING_AD -> "Handling ad / pop-up..."
            BrowserAutomationState.HANDOVER_REQUIRED -> "Paused — user input needed"
            BrowserAutomationState.USER_CONTROL -> "User control active"
            BrowserAutomationState.RESUMING -> "Resuming automation..."
            BrowserAutomationState.COMPLETED -> "Workflow completed"
            BrowserAutomationState.FAILED -> "Automation failed"
        }
}
