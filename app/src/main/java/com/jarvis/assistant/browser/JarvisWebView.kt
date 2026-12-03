package com.jarvis.assistant.browser

import android.content.Context
import android.graphics.Bitmap
import android.os.Message
import android.util.AttributeSet
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import com.jarvis.assistant.automation.NavigationDecision
import com.jarvis.assistant.automation.WebAutomationController
import com.jarvis.assistant.security.DomainValidator

/**
 * Integrated Android System WebView wired to WebViewConfigurator, BrowserSessionManager,
 * AdNavigationHandler, and WebAutomationController.
 */
class JarvisWebView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : WebView(context, attrs) {

    private var controller: WebAutomationController? = null
    private var renderCrashCallback: (() -> Unit)? = null
    private var isControllerBound = false

    fun updateRenderCrashCallback(callback: (() -> Unit)?) {
        renderCrashCallback = callback
    }

    fun bindController(
        automationController: WebAutomationController,
        onRenderProcessRecovered: (() -> Unit)? = null
    ) {
        this.controller = automationController
        this.renderCrashCallback = onRenderProcessRecovered
        if (isControllerBound) {
            automationController.attachWebView(this)
            return
        }
        isControllerBound = true
        WebViewConfigurator.applySettings(this)
        BrowserSessionManager.configurePersistentSession(this)

        webViewClient = object : WebViewClient() {

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                if (request == null) return null
                val blocked = WebViewConfigurator.maybeBlockResource(
                    request = request,
                    pageUrl = automationController.uiState.value.currentUrl,
                    dataSaverEnabled = automationController.uiState.value.dataSaverEnabled,
                    adNavigationHandler = automationController.adNavigationHandler
                )
                if (blocked != null) {
                    automationController.stateMachine.incrementBlockedAds(1)
                    return blocked
                }
                return super.shouldInterceptRequest(view, request)
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val req = request ?: return false
                val targetUrl = req.url?.toString().orEmpty()
                if (!req.isForMainFrame) return false

                val decision = automationController.adNavigationHandler.evaluateTopLevelNavigation(
                    currentUrl = view?.url ?: automationController.uiState.value.currentUrl,
                    targetUrl = targetUrl,
                    isRedirect = req.isRedirect,
                    hasUserGesture = req.hasGesture()
                )

                return when (decision) {
                    NavigationDecision.BLOCK_AD_REDIRECT -> {
                        automationController.onNavigationBlockedAsAd(targetUrl)
                        true
                    }
                    NavigationDecision.BLOCK_UNSAFE_SCHEME -> {
                        true
                    }
                    NavigationDecision.HANDOVER_OAUTH,
                    NavigationDecision.ALLOW -> false
                }
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                if (!url.isNullOrBlank()) {
                    automationController.onPageStarted(url)
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                BrowserSessionManager.flushCookies()
                if (view != null) {
                    com.jarvis.assistant.automation.DomActionExecutor.cleanAdsAndPopups(view) { hiddenCount ->
                        if (hiddenCount > 0) {
                            automationController.stateMachine.incrementBlockedAds(hiddenCount)
                        }
                    }
                }
                if (!url.isNullOrBlank()) {
                    automationController.onPageFinished(
                        url = url,
                        title = view?.title,
                        canGoBack = view?.canGoBack() ?: false
                    )
                }
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                super.onReceivedError(view, request, error)
                if (request?.isForMainFrame == true) {
                    val failingUrl = request.url?.toString().orEmpty()
                    val desc = error?.description?.toString().orEmpty().ifBlank { "Network error" }
                    WebViewConfigurator.applySettings(this@JarvisWebView, lowNetworkFallback = true)
                    automationController.onPageLoadError(failingUrl, desc)
                }
            }

            override fun onRenderProcessGone(
                view: WebView?,
                detail: RenderProcessGoneDetail?
            ): Boolean {
                renderCrashCallback?.invoke()
                return true
            }
        }

        webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                super.onProgressChanged(view, newProgress)
                automationController.onProgressChanged(newProgress)
            }

            override fun onReceivedTitle(view: WebView?, title: String?) {
                super.onReceivedTitle(view, title)
                if (!title.isNullOrBlank()) {
                    automationController.stateMachine.updatePageMetadata(
                        url = view?.url.orEmpty(),
                        title = title,
                        canGoBack = view?.canGoBack()
                    )
                }
            }

            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?
            ): Boolean {
                val hitUrl = view?.hitTestResult?.extra
                val currentUrl = view?.url
                val allow = automationController.adNavigationHandler.shouldAllowPopupWindow(
                    currentUrl = currentUrl,
                    targetHintUrl = hitUrl,
                    isUserGesture = isUserGesture
                )

                if (!allow || hitUrl == null || !DomainValidator.isSafeHttpUrl(hitUrl)) {
                    automationController.stateMachine.incrementBlockedAds(1)
                    return false
                }

                // Route legitimate popup (e.g., Google OAuth / same-origin dialog) cleanly inside this WebView
                view?.loadUrl(hitUrl)
                return false
            }
        }

        automationController.attachWebView(this)
    }

    override fun dispatchTouchEvent(ev: android.view.MotionEvent?): Boolean {
        if (ev?.actionMasked == android.view.MotionEvent.ACTION_DOWN) {
            controller?.onUserTouchInterrupt()
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onDetachedFromWindow() {
        controller?.onHostWindowDetached(this)
        BrowserSessionManager.flushCookies()
        super.onDetachedFromWindow()
    }
}
