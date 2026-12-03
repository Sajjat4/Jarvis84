package com.jarvis.assistant.browser

import android.annotation.SuppressLint
import android.view.View
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import com.jarvis.assistant.automation.AdNavigationHandler
import com.jarvis.assistant.security.DomainValidator
import java.io.ByteArrayInputStream
import java.util.Locale

/**
 * Configures Android's built-in System WebView for fast mobile automation, low-network resilience,
 * popup/multi-window control, and lightweight tracker/media filtering without breaking auth or captchas.
 */
object WebViewConfigurator {

    private val HEAVY_VIDEO_EXTENSIONS = listOf(".mp4", ".webm", ".mkv", ".mov", ".m4s", ".ts")

    @SuppressLint("SetJavaScriptEnabled")
    fun applySettings(webView: WebView, lowNetworkFallback: Boolean = false) {
        webView.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_YES

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            cacheMode = if (lowNetworkFallback) {
                WebSettings.LOAD_CACHE_ELSE_NETWORK
            } else {
                WebSettings.LOAD_DEFAULT
            }
            loadsImagesAutomatically = true
            useWideViewPort = true
            loadWithOverviewMode = true
            builtInZoomControls = true
            displayZoomControls = false
            setSupportZoom(true)
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = false
            allowFileAccess = false
            allowContentAccess = false
            mediaPlaybackRequiresUserGesture = true
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            setGeolocationEnabled(false)
        }
    }

    /**
     * Lightweight request filter: blocks ad beacons and off-origin heavy video bloat in Data Saver
     * mode while preserving UI scripts, OAuth flows, and captcha challenges.
     */
    fun maybeBlockResource(
        request: WebResourceRequest,
        pageUrl: String?,
        dataSaverEnabled: Boolean,
        adNavigationHandler: AdNavigationHandler
    ): WebResourceResponse? {
        val reqUrl = request.url?.toString()?.trim().orEmpty()
        if (reqUrl.isEmpty()) return null

        // Never interfere with main document HTML here (top-level handled by shouldOverrideUrlLoading)
        if (request.isForMainFrame) return null

        // Strictly preserve essential OAuth / Captcha / Google / Same-Origin resources
        if (DomainValidator.isEssentialAuthOrCaptchaHost(reqUrl)) {
            return null
        }

        if (adNavigationHandler.isKnownAdUrl(reqUrl)) {
            return emptyBlockedResponse()
        }

        if (dataSaverEnabled) {
            val lower = reqUrl.lowercase(Locale.ROOT).substringBefore('?').substringBefore('#')
            val isOffOrigin = !DomainValidator.isSameOriginOrSubdomain(pageUrl, reqUrl)
            if (isOffOrigin && HEAVY_VIDEO_EXTENSIONS.any { lower.endsWith(it) }) {
                return emptyBlockedResponse()
            }
        }

        return null
    }

    private fun emptyBlockedResponse(): WebResourceResponse =
        WebResourceResponse(
            "text/plain",
            "utf-8",
            204,
            "No Content",
            mapOf("Cache-Control" to "no-store"),
            ByteArrayInputStream(ByteArray(0))
        )
}
