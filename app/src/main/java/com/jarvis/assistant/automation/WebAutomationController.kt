package com.jarvis.assistant.automation

import android.content.Context
import android.webkit.WebView
import com.jarvis.assistant.automation.voice.VoiceResponseType
import com.jarvis.assistant.handover.CaptchaDetector
import com.jarvis.assistant.handover.TakeoverResumeManager
import com.jarvis.assistant.handover.UserHandoverManager
import com.jarvis.assistant.security.CredentialAutofillManager
import com.jarvis.assistant.security.CredentialVault
import com.jarvis.assistant.security.DomainValidator
import com.jarvis.assistant.security.LoginHandlingDecision
import com.jarvis.assistant.service.BrowserAutomationService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference

/**
 * Central coordinator binding WebView DOM execution, StateMachine transitions, AdNavigationHandler,
 * TimerDetector, Captcha/Handover flow, SmartPasswordCard credential flow, and BrowserAutomationService.
 */
class WebAutomationController private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val stateMachine = AutomationStateMachine()
    val uiState: StateFlow<BrowserAutomationUiState> = stateMachine.uiState

    val adNavigationHandler = AdNavigationHandler()
    val credentialVault = CredentialVault(appContext)
    val credentialAutofillManager = CredentialAutofillManager(appContext, credentialVault)
    private val voiceAnnouncer = BrowserVoiceAnnouncer(appContext)
    private val handoverManager = UserHandoverManager(stateMachine, voiceAnnouncer)
    private val takeoverResumeManager = TakeoverResumeManager(stateMachine, voiceAnnouncer, handoverManager)

    private var webViewRef: WeakReference<WebView>? = null
    private var persistentWebView: com.jarvis.assistant.browser.JarvisWebView? = null
    private var automationJob: Job? = null
    private var pageTimeoutJob: Job? = null

    @Volatile
    private var dismissedPasswordOriginForTurn: String? = null

    @Volatile
    private var lastClickedSignature: String? = null

    @Volatile
    private var lastClickedAtMs: Long = 0L

    fun acquireHostWebView(
        onRenderProcessRecovered: (() -> Unit)? = null
    ): com.jarvis.assistant.browser.JarvisWebView {
        val existing = persistentWebView
        if (existing != null) {
            (existing.parent as? android.view.ViewGroup)?.removeView(existing)
            existing.updateRenderCrashCallback(onRenderProcessRecovered)
            existing.onResume()
            existing.resumeTimers()
            attachWebView(existing)
            return existing
        }
        val created = com.jarvis.assistant.browser.JarvisWebView(appContext).apply {
            bindController(
                automationController = this@WebAutomationController,
                onRenderProcessRecovered = onRenderProcessRecovered
            )
        }
        persistentWebView = created
        attachWebView(created)
        return created
    }

    fun resetPersistentWebViewOnCrash() {
        val crashed = persistentWebView
        persistentWebView = null
        if (webViewRef?.get() === crashed) {
            webViewRef = null
        }
    }

    fun ensureWebViewTimersAwake() {
        val wv = webViewRef?.get() ?: persistentWebView ?: return
        runCatching {
            wv.onResume()
            wv.resumeTimers()
        }
    }

    private fun ensureActiveWebView(): WebView {
        val existing = webViewRef?.get() ?: persistentWebView
        if (existing != null) {
            ensureOffscreenLayoutIfUnmeasured(existing)
            return existing
        }
        val created = acquireHostWebView()
        ensureOffscreenLayoutIfUnmeasured(created)
        return created
    }

    private fun ensureOffscreenLayoutIfUnmeasured(webView: WebView) {
        if (webView.width > 0 && webView.height > 0) return
        val dm = appContext.resources.displayMetrics
        val targetW = dm.widthPixels.coerceAtLeast(1080)
        val targetH = dm.heightPixels.coerceAtLeast(1920)
        runCatching {
            webView.measure(
                android.view.View.MeasureSpec.makeMeasureSpec(targetW, android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(targetH, android.view.View.MeasureSpec.EXACTLY)
            )
            webView.layout(0, 0, targetW, targetH)
        }
    }

    fun attachWebView(webView: WebView?) {
        webViewRef = if (webView != null) WeakReference(webView) else null
        if (webView is com.jarvis.assistant.browser.JarvisWebView) {
            persistentWebView = webView
        }
        if (webView != null) {
            val current = stateMachine.current
            if (current.isAutomationActive &&
                current.state != BrowserAutomationState.USER_CONTROL &&
                current.state != BrowserAutomationState.HANDOVER_REQUIRED &&
                automationJob?.isActive != true
            ) {
                scheduleAutomationTick(delayMs = 450L)
            }
        }
    }

    fun onHostWindowDetached(webView: WebView) {
        val st = stateMachine.current
        val keepAliveForBackground = st.isAutomationActive ||
            st.state == BrowserAutomationState.HANDOVER_REQUIRED ||
            st.state == BrowserAutomationState.USER_CONTROL ||
            st.passwordCard != null
        if (keepAliveForBackground) {
            // Keep strong persistentWebView & timers alive while minimized or screen-locked
            ensureWebViewTimersAwake()
            return
        }
        detachWebView(webView)
    }

    fun detachWebView(webView: WebView) {
        val st = stateMachine.current
        if (st.isAutomationActive || st.passwordCard != null || st.state == BrowserAutomationState.HANDOVER_REQUIRED) {
            ensureWebViewTimersAwake()
            return
        }
        if (webViewRef?.get() === webView) {
            webViewRef = null
        }
        if (persistentWebView === webView && webView.parent == null) {
            persistentWebView = null
        }
    }

    fun startAutomation(url: String, goal: String = "") {
        val safeUrl = DomainValidator.normalizeUserInputToUrl(url)
        dismissedPasswordOriginForTurn = null
        lastClickedSignature = null
        handoverManager.clearAnnouncementDedupe()
        stateMachine.startWorkflow(safeUrl, goal)
        BrowserAutomationService.start(appContext)

        val webView = ensureActiveWebView()
        ensureWebViewTimersAwake()
        if (webView.url != safeUrl) {
            webView.loadUrl(safeUrl)
        }
        startPageLoadWatchdog(safeUrl)
        scheduleAutomationTick(delayMs = 800L)
    }

    fun navigateToUrl(rawInput: String, autoStartAutomation: Boolean = false) {
        val url = DomainValidator.normalizeUserInputToUrl(rawInput)
        dismissedPasswordOriginForTurn = null
        stateMachine.updatePageMetadata(url = url)
        if (autoStartAutomation) {
            startAutomation(url, stateMachine.current.activeGoal)
        } else {
            val webView = webViewRef?.get() ?: persistentWebView
            webView?.loadUrl(url)
            if (stateMachine.current.isAutomationActive) {
                stateMachine.transitionTo(
                    BrowserAutomationState.NAVIGATING,
                    statusMessage = "Loading ${DomainValidator.extractDisplayDomain(url)}..."
                )
                startPageLoadWatchdog(url)
            }
        }
    }

    fun onUserTouchInterrupt() {
        val st = stateMachine.current
        if (!st.isAutomationActive) return
        if (st.state == BrowserAutomationState.USER_CONTROL ||
            st.state == BrowserAutomationState.HANDOVER_REQUIRED ||
            st.passwordCard != null
        ) {
            return
        }
        pauseForManualControl("Paused — you're in control (tap Done to resume)")
    }

    fun pauseForManualControl(reason: String = "Paused by user") {
        automationJob?.cancel()
        pageTimeoutJob?.cancel()
        stateMachine.transitionTo(
            BrowserAutomationState.USER_CONTROL,
            statusMessage = reason
        )
    }

    fun resumeAutomation() {
        val current = stateMachine.current
        val targetUrl = current.currentUrl.ifBlank { webViewRef?.get()?.url.orEmpty() }
        if (targetUrl.isBlank()) return
        dismissedPasswordOriginForTurn = null
        stateMachine.startWorkflow(targetUrl, current.activeGoal)
        BrowserAutomationService.start(appContext)
        scheduleAutomationTick(delayMs = 350L)
    }

    fun onUserDoneWithHandover() {
        takeoverResumeManager.resumeFromUserControl {
            dismissedPasswordOriginForTurn = null
            lastClickedSignature = null
            if (!stateMachine.current.isAutomationActive) {
                val url = webViewRef?.get()?.url ?: stateMachine.current.currentUrl
                stateMachine.startWorkflow(url, stateMachine.current.activeGoal)
            } else {
                stateMachine.transitionTo(
                    BrowserAutomationState.NAVIGATING,
                    statusMessage = "Inspecting current page..."
                )
            }
            BrowserAutomationService.start(appContext)
            scheduleAutomationTick(delayMs = 350L)
        }
    }

    fun stopAutomation(reason: String = "Automation stopped") {
        automationJob?.cancel()
        pageTimeoutJob?.cancel()
        handoverManager.clearAnnouncementDedupe()
        stateMachine.resetToIdle(reason)
        BrowserAutomationService.stop(appContext)
        val orphan = persistentWebView
        if (orphan != null && orphan.parent == null) {
            persistentWebView = null
            if (webViewRef?.get() === orphan) webViewRef = null
            runCatching { orphan.destroy() }
        }
    }

    fun toggleDataSaver(enabled: Boolean) {
        stateMachine.setDataSaverEnabled(enabled)
    }

    fun onPageStarted(url: String) {
        pageTimeoutJob?.cancel()
        adNavigationHandler.recordNavigation(url)
        stateMachine.updatePageMetadata(
            url = url,
            canGoBack = webViewRef?.get()?.canGoBack() ?: false
        )
        if (stateMachine.current.isAutomationActive &&
            stateMachine.current.state != BrowserAutomationState.USER_CONTROL &&
            stateMachine.current.state != BrowserAutomationState.HANDOVER_REQUIRED
        ) {
            stateMachine.transitionTo(
                BrowserAutomationState.NAVIGATING,
                statusMessage = "Loading ${DomainValidator.extractDisplayDomain(url)}..."
            )
            startPageLoadWatchdog(url)
        }
    }

    fun onPageFinished(url: String, title: String?, canGoBack: Boolean) {
        pageTimeoutJob?.cancel()
        adNavigationHandler.recordNavigation(url)
        stateMachine.updatePageMetadata(url = url, title = title, canGoBack = canGoBack)
        stateMachine.updateLoadProgress(100)

        val st = stateMachine.current
        if (st.isAutomationActive &&
            st.state != BrowserAutomationState.USER_CONTROL &&
            st.state != BrowserAutomationState.HANDOVER_REQUIRED
        ) {
            scheduleAutomationTick(delayMs = 450L)
        }
    }

    fun onProgressChanged(progress: Int) {
        stateMachine.updateLoadProgress(progress)
    }

    fun onNavigationBlockedAsAd(blockedUrl: String) {
        stateMachine.incrementBlockedAds(1)
        val st = stateMachine.current
        if (st.isAutomationActive &&
            st.state != BrowserAutomationState.USER_CONTROL &&
            st.state != BrowserAutomationState.HANDOVER_REQUIRED
        ) {
            stateMachine.transitionTo(
                BrowserAutomationState.HANDLING_AD,
                statusMessage = "Blocked ad redirect (${DomainValidator.extractDisplayDomain(blockedUrl)})"
            )
            scheduleAutomationTick(delayMs = 600L)
        }
    }

    fun onPageLoadError(failingUrl: String, description: String) {
        pageTimeoutJob?.cancel()
        val st = stateMachine.current
        if (!st.isAutomationActive) {
            stateMachine.transitionTo(
                BrowserAutomationState.FAILED,
                statusMessage = "Load failed: $description",
                errorMessage = description
            )
            return
        }

        val nextRetry = st.retryCount + 1
        if (nextRetry <= MAX_NETWORK_RETRIES) {
            stateMachine.recordRetry(nextRetry, description.take(40))
            scope.launch {
                val backoffMs = 1500L * nextRetry
                delay(backoffMs)
                if (!stateMachine.current.isAutomationActive) return@launch
                val wv = webViewRef?.get() ?: return@launch
                val target = failingUrl.takeIf { DomainValidator.isSafeHttpUrl(it) }
                    ?: stateMachine.current.currentUrl
                if (DomainValidator.isSafeHttpUrl(target)) {
                    wv.loadUrl(target)
                    startPageLoadWatchdog(target)
                }
            }
        } else {
            stateMachine.transitionTo(
                BrowserAutomationState.FAILED,
                statusMessage = "Network error after $MAX_NETWORK_RETRIES retries",
                errorMessage = description
            )
            BrowserAutomationService.stop(appContext)
        }
    }

    fun onServiceRunningChanged(running: Boolean) {
        stateMachine.setServiceRunning(running)
    }

    fun navigateBackSafely(webView: WebView): Boolean {
        val currentUrl = webView.url
        val safeTarget = adNavigationHandler.findSafeBackTarget(currentUrl)
        if (safeTarget != null && adNavigationHandler.isKnownAdUrl(currentUrl)) {
            webView.loadUrl(safeTarget)
            return true
        }
        if (webView.canGoBack()) {
            webView.goBack()
            return true
        }
        return false
    }

    fun submitSmartPasswordCard(
        email: String,
        password: String,
        saveToVault: Boolean,
        onError: (String) -> Unit
    ) {
        val request = stateMachine.current.passwordCard ?: return
        val webView = webViewRef?.get()
        if (webView == null) {
            onError("Browser view unavailable")
            return
        }

        // Required immediate voice confirmation upon Smart Password Card submission
        val ackText = "Ami peye gechi"
        voiceAnnouncer.speak(
            text = ackText,
            type = VoiceResponseType.ACKNOWLEDGEMENT,
            taskId = "smart_password_submit"
        )
        stateMachine.setLastVoiceFeedback(ackText)

        credentialAutofillManager.submitUserConfirmedCredentials(
            webView = webView,
            expectedOrigin = request.origin,
            email = email,
            password = password,
            saveToVault = saveToVault
        ) { success, message ->
            if (success) {
                dismissedPasswordOriginForTurn = request.origin
                takeoverResumeManager.resumeFromUserControl(
                    reason = "Credentials submitted — continuing...",
                    announceVoice = false
                ) {
                    if (!stateMachine.current.isAutomationActive) {
                        stateMachine.startWorkflow(
                            webView.url ?: request.origin,
                            stateMachine.current.activeGoal
                        )
                    } else {
                        stateMachine.transitionTo(
                            BrowserAutomationState.NAVIGATING,
                            statusMessage = "Submitting login & verifying page..."
                        )
                    }
                    scheduleAutomationTick(delayMs = 1200L)
                }
            } else {
                onError(message)
            }
        }
    }

    fun dismissSmartPasswordCardToManual() {
        dismissedPasswordOriginForTurn = stateMachine.current.passwordCard?.origin
        stateMachine.dismissPasswordCard("Manual sign-in active — tap Done to resume")
    }

    private fun startPageLoadWatchdog(expectedUrl: String) {
        pageTimeoutJob?.cancel()
        pageTimeoutJob = scope.launch {
            delay(PAGE_LOAD_TIMEOUT_MS)
            val st = stateMachine.current
            if (st.isAutomationActive &&
                st.state == BrowserAutomationState.NAVIGATING &&
                st.loadProgress < 90
            ) {
                onPageLoadError(expectedUrl, "Page load timed out")
            }
        }
    }

    private fun scheduleAutomationTick(delayMs: Long) {
        automationJob?.cancel()
        automationJob = scope.launch {
            delay(delayMs)
            if (!isActive) return@launch
            executeInspectionStep()
        }
    }

    private fun executeInspectionStep() {
        val st = stateMachine.current
        if (!st.isAutomationActive ||
            st.state == BrowserAutomationState.USER_CONTROL ||
            st.state == BrowserAutomationState.HANDOVER_REQUIRED
        ) {
            return
        }

        val webView = ensureActiveWebView()
        ensureWebViewTimersAwake()
        val liveUrl = webView.url ?: st.currentUrl

        DomActionExecutor.inspectPage(webView) { snapshot ->
            val currentSt = stateMachine.current
            if (!currentSt.isAutomationActive ||
                currentSt.state == BrowserAutomationState.USER_CONTROL ||
                currentSt.state == BrowserAutomationState.HANDOVER_REQUIRED
            ) {
                return@inspectPage
            }

            val resolvedUrl = snapshot.url.ifBlank { liveUrl }
            stateMachine.updatePageMetadata(
                url = resolvedUrl,
                title = snapshot.title,
                canGoBack = webView.canGoBack()
            )

            // 1. Check Captcha / Human Verification / Google OAuth FIRST
            val captcha = CaptchaDetector.detect(resolvedUrl, snapshot)
            if (captcha.detected) {
                handoverManager.beginCaptchaHandover(captcha, resolvedUrl)
                return@inspectPage
            }

            // 2. Check Login / Password Form & Google OAuth precedence
            val currentOrigin = DomainValidator.extractOrigin(resolvedUrl)
            when (val loginDecision = credentialAutofillManager.evaluateLoginPage(resolvedUrl, snapshot)) {
                is LoginHandlingDecision.HandoverGoogleOAuth -> {
                    handoverManager.beginOAuthHandover(loginDecision.buttonLabel, resolvedUrl)
                    return@inspectPage
                }
                is LoginHandlingDecision.ShowSmartPasswordCard -> {
                    if (currentOrigin != dismissedPasswordOriginForTurn) {
                        credentialAutofillManager.requestSystemAutofill(webView)
                        stateMachine.showPasswordCard(
                            SmartPasswordCardRequest(
                                origin = loginDecision.origin,
                                displayDomain = loginDecision.displayDomain,
                                prefilledEmail = loginDecision.prefilledEmail,
                                hasSavedVaultEntry = loginDecision.hasSavedVaultEntry
                            )
                        )
                        return@inspectPage
                    }
                }
                LoginHandlingDecision.NoLoginForm -> Unit
            }

            // 3. Check Countdown / Disabled Wait Buttons
            val timer = TimerDetector.detectFromDom(snapshot)
            val dm = appContext.resources.displayMetrics
            val viewW = webView.width.takeIf { it > 0 } ?: dm.widthPixels.coerceAtLeast(1080)
            val viewH = webView.height.takeIf { it > 0 } ?: dm.heightPixels.coerceAtLeast(1920)
            if (timer.hasActiveTimer) {
                val mappedPoint = timer.targetRect?.let {
                    ElementCoordinateMapper.mapCssRectToViewPixels(
                        domRect = it,
                        viewWidthPx = viewW,
                        viewHeightPx = viewH
                    )
                }
                if (mappedPoint != null) {
                    stateMachine.updateCursor(
                        visible = true,
                        xPx = mappedPoint.centerX,
                        yPx = mappedPoint.centerY,
                        isClicking = false,
                        actionLabel = "Waiting (${timer.remainingSeconds}s)"
                    )
                }
                stateMachine.transitionTo(
                    newState = BrowserAutomationState.WAITING_TIMER,
                    statusMessage = "Waiting timer (${timer.remainingSeconds}s)...",
                    remainingTimerSec = timer.remainingSeconds
                )
                scheduleAutomationTick(delayMs = 1100L)
                return@inspectPage
            }

            // 4. Find best actionable button (Skip Ad / Close / Continue / Consent)
            val candidate = snapshot.actionCandidates.firstOrNull { cand ->
                val sig = "${cand.category}:${cand.text}:${cand.selector}"
                !(sig == lastClickedSignature && (System.currentTimeMillis() - lastClickedAtMs) < 3500L)
            }

            if (candidate != null) {
                val targetState = if (candidate.category == "skip_ad" || candidate.category == "close_overlay") {
                    BrowserAutomationState.HANDLING_AD
                } else {
                    BrowserAutomationState.NAVIGATING
                }
                stateMachine.transitionTo(
                    newState = targetState,
                    statusMessage = "Finding button: ${candidate.text.ifBlank { candidate.category }}"
                )
                performAnimatedCursorClick(webView, candidate)
            } else {
                // Nothing to click right now: keep calm status and re-check lightly if goal active
                stateMachine.updateCursor(visible = false)
                stateMachine.transitionTo(
                    newState = BrowserAutomationState.NAVIGATING,
                    statusMessage = "Monitoring page..."
                )
                scheduleAutomationTick(delayMs = 1600L)
            }
        }
    }

    private fun performAnimatedCursorClick(webView: WebView, candidate: DomActionCandidate) {
        DomActionExecutor.scrollElementIntoView(webView, candidate.selector) { refreshedRect ->
            val rect = refreshedRect ?: candidate.rect
            val dm = appContext.resources.displayMetrics
            val viewW = webView.width.takeIf { it > 0 } ?: dm.widthPixels.coerceAtLeast(1080)
            val viewH = webView.height.takeIf { it > 0 } ?: dm.heightPixels.coerceAtLeast(1920)
            val mapped = ElementCoordinateMapper.mapCssRectToViewPixels(
                domRect = rect,
                viewWidthPx = viewW,
                viewHeightPx = viewH
            )
            stateMachine.updateCursor(
                visible = true,
                xPx = mapped.centerX,
                yPx = mapped.centerY,
                isClicking = false,
                actionLabel = candidate.text.ifBlank { "Tap" }.take(24)
            )

            scope.launch {
                // Allow spring animation to reach target smoothly
                delay(380L)
                if (!stateMachine.current.isAutomationActive) return@launch

                stateMachine.updateCursor(
                    visible = true,
                    xPx = mapped.centerX,
                    yPx = mapped.centerY,
                    isClicking = true,
                    actionLabel = candidate.text.ifBlank { "Clicking" }.take(24)
                )

                lastClickedSignature = "${candidate.category}:${candidate.text}:${candidate.selector}"
                lastClickedAtMs = System.currentTimeMillis()

                DomActionExecutor.clickCandidate(webView, candidate) { clicked ->
                    if (clicked && (candidate.category == "skip_ad" || candidate.category == "close_overlay")) {
                        stateMachine.incrementBlockedAds(1)
                    }
                    scope.launch {
                        delay(280L)
                        stateMachine.updateCursor(
                            visible = false,
                            xPx = mapped.centerX,
                            yPx = mapped.centerY,
                            isClicking = false
                        )
                        scheduleAutomationTick(delayMs = 1200L)
                    }
                }
            }
        }
    }

    fun cleanVisibleAds(onComplete: (Int) -> Unit = {}) {
        val webView = webViewRef?.get() ?: persistentWebView ?: run {
            onComplete(0)
            return
        }
        DomActionExecutor.cleanAdsAndPopups(webView) { hidden ->
            if (hidden > 0) {
                stateMachine.incrementBlockedAds(hidden)
            }
            onComplete(hidden)
        }
    }

    fun readVisibleViewportChunk(onResult: (DomActionExecutor.ViewportReadChunk) -> Unit) {
        val webView = webViewRef?.get() ?: persistentWebView ?: run {
            onResult(DomActionExecutor.ViewportReadChunk())
            return
        }
        DomActionExecutor.extractVisibleViewportText(webView, onResult)
    }

    fun scrollNextViewportAndRead(
        viewportFraction: Float = 0.82f,
        onResult: (DomActionExecutor.ViewportReadChunk) -> Unit
    ) {
        val webView = webViewRef?.get() ?: persistentWebView ?: run {
            onResult(DomActionExecutor.ViewportReadChunk(atBottom = true))
            return
        }
        DomActionExecutor.scrollViewportStep(webView, viewportFraction, onResult)
    }

    fun release() {
        automationJob?.cancel()
        pageTimeoutJob?.cancel()
        voiceAnnouncer.release()
    }

    companion object {
        private const val MAX_NETWORK_RETRIES = 3
        private const val PAGE_LOAD_TIMEOUT_MS = 22_000L

        @Volatile
        private var instance: WebAutomationController? = null

        fun getInstance(context: Context): WebAutomationController {
            return instance ?: synchronized(this) {
                instance ?: WebAutomationController(context.applicationContext).also { instance = it }
            }
        }
    }
}
