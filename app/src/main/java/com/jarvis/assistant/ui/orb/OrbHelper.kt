package com.jarvis.assistant.ui.orb

import android.annotation.SuppressLint
import android.graphics.Color
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewClientCompat
import com.jarvis.assistant.automation.knowledge.KnowledgeGraphSnapshot
import com.jarvis.assistant.automation.knowledge.LivingOrbState
import com.jarvis.assistant.data.model.ConversationState
import org.json.JSONObject

/**
 * Authoritative controller managing the embedded 3D Living Orb WebView (`orb.html?embedded=1`),
 * synchronizing voice states, themes, 30Hz audio frequency reactive modulation, interruption shockwaves,
 * and Visual Knowledge Graph snapshots cleanly while preserving 3D drag gestures and tap callbacks.
 */
class OrbHelper(
    private val webView: WebView,
    private val listener: OrbControllerListener? = null
) {

    interface OrbControllerListener {
        fun onOrbTapped()
        fun onOrbLongPressed()
    }

    private var isLoaded = false
    private var pendingStateKey: String? = null
    private var pendingAudioLevel: Float? = null
    private var pendingThemeKey: String? = null
    private var pendingCustomHex: String? = null
    private var pendingKnowledgeJson: String? = null
    private var lastAudioPushTimeMs = 0L
    private var lastKnowledgeJson: String? = null
    @Volatile private var lastRenderActive: Boolean? = null
    @Volatile private var lastPushedStateKey: String? = null
    @Volatile private var lastPushedThemeSig: String? = null
    @Volatile private var lastPushedAudioWasZero: Boolean = true
    @Volatile private var lastPushedAmp: Float = -1f
    @Volatile private var lastPushedBass: Float = -1f
    @Volatile private var lastPushedHigh: Float = -1f

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    fun setup(initialThemeKey: String = "light", initialCustomHex: String? = null) {
        pendingThemeKey = initialThemeKey
        pendingCustomHex = initialCustomHex

        webView.setBackgroundColor(Color.TRANSPARENT)
        webView.setLayerType(View.LAYER_TYPE_HARDWARE, null)
        webView.alpha = 0f

        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(webView.context.applicationContext))
            .build()

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            @Suppress("DEPRECATION")
            allowFileAccessFromFileURLs = false
            @Suppress("DEPRECATION")
            allowUniversalAccessFromFileURLs = false
            cacheMode = WebSettings.LOAD_DEFAULT
        }

        webView.webViewClient = object : WebViewClientCompat() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest
            ): WebResourceResponse? = assetLoader.shouldInterceptRequest(request.url)

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                isLoaded = true
                webView.animate().alpha(1f).setDuration(220L).start()

                setTheme(pendingThemeKey ?: "light", pendingCustomHex)
                pendingStateKey?.let { key ->
                    setStateKey(key, pendingAudioLevel)
                }
                pendingKnowledgeJson?.let { json ->
                    evalKnowledgeJson(json)
                }
                setRenderActive(lastRenderActive ?: true)
            }

            override fun onRenderProcessGone(
                view: WebView?,
                detail: android.webkit.RenderProcessGoneDetail?
            ): Boolean {
                android.util.Log.w(
                    "JarvisOrbWebView",
                    "WebView render process exited (didCrash=${detail?.didCrash()}); keeping native orb fallback visible"
                )
                isLoaded = false
                webView.alpha = 0f
                return true
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(message: ConsoleMessage?): Boolean {
                android.util.Log.d("JarvisOrbWebView", "${message?.message()} -- line ${message?.lineNumber()}")
                return true
            }
        }

        val gestureDetector = GestureDetector(
            webView.context,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    listener?.onOrbTapped()
                    return true
                }

                override fun onLongPress(e: MotionEvent) {
                    listener?.onOrbLongPressed()
                }
            }
        )

        webView.setOnTouchListener { v, event ->
            gestureDetector.onTouchEvent(event)
            v.onTouchEvent(event)
        }

        webView.loadUrl("https://appassets.androidplatform.net/assets/orb.html?embedded=1")
    }

    fun updateState(state: ConversationState, audioLevel: Float = 0f) {
        setStateKey(state.orbKey, audioLevel)
    }

    fun updateLivingState(state: LivingOrbState, audioLevel: Float? = null) {
        setStateKey(state.orbKey, audioLevel)
    }

    fun setStateKey(stateKey: String, audioLevel: Float? = null) {
        pendingStateKey = stateKey
        pendingAudioLevel = audioLevel
        if (!isLoaded) return
        if (audioLevel == null && stateKey == lastPushedStateKey) return
        lastPushedStateKey = stateKey

        val quotedKey = JSONObject.quote(stateKey)
        val js = if (audioLevel != null) {
            val clamped = audioLevel.coerceIn(0f, 1f)
            "window.JarvisOrb && window.JarvisOrb.setState($quotedKey, $clamped);"
        } else {
            "window.JarvisOrb && window.JarvisOrb.setState($quotedKey);"
        }
        webView.post {
            webView.evaluateJavascript(js, null)
        }
    }

    fun setTheme(themeKey: String, customHex: String?) {
        pendingThemeKey = themeKey
        pendingCustomHex = customHex
        if (!isLoaded) return
        val sig = "$themeKey|${customHex.orEmpty()}"
        if (sig == lastPushedThemeSig) return
        lastPushedThemeSig = sig

        webView.post {
            if (themeKey == "custom" && !customHex.isNullOrBlank()) {
                val quotedHex = JSONObject.quote(customHex)
                webView.evaluateJavascript("window.JarvisOrb && window.JarvisOrb.setBackground($quotedHex);", null)
            } else {
                val mapped = when (themeKey) {
                    "dark" -> "dark"
                    "red" -> "red"
                    "sunset" -> "sunset"
                    else -> "light"
                }
                val quotedTheme = JSONObject.quote(mapped)
                webView.evaluateJavascript("window.JarvisOrb && window.JarvisOrb.setTheme($quotedTheme);", null)
            }
        }
    }

    fun pushAudioFrequency(amp: Float, bass: Float, high: Float) {
        if (!isLoaded || lastRenderActive == false) return
        val clampedAmp = amp.coerceIn(0f, 1f)
        val isZeroFrame = clampedAmp <= 0.01f
        if (isZeroFrame && lastPushedAudioWasZero) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (!isZeroFrame && now - lastAudioPushTimeMs < 48L) return
        val cAmp = if (isZeroFrame) 0f else clampedAmp
        val cBass = if (isZeroFrame) 0f else bass.coerceIn(0f, 1f)
        val cHigh = if (isZeroFrame) 0f else high.coerceIn(0f, 1f)
        if (!isZeroFrame &&
            kotlin.math.abs(cAmp - lastPushedAmp) < 0.02f &&
            kotlin.math.abs(cBass - lastPushedBass) < 0.03f &&
            kotlin.math.abs(cHigh - lastPushedHigh) < 0.03f
        ) {
            return
        }
        lastAudioPushTimeMs = now
        lastPushedAudioWasZero = isZeroFrame
        lastPushedAmp = cAmp
        lastPushedBass = cBass
        lastPushedHigh = cHigh
        val js = "window.JarvisOrb && window.JarvisOrb.setExternalAudio($cAmp, $cBass, $cHigh);"
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            webView.evaluateJavascript(js, null)
        } else {
            webView.post {
                webView.evaluateJavascript(js, null)
            }
        }
    }

    fun updateKnowledgeGraph(snapshot: KnowledgeGraphSnapshot) {
        val json = snapshot.toJsonString()
        if (json == lastKnowledgeJson && isLoaded) return
        lastKnowledgeJson = json
        pendingKnowledgeJson = json
        if (!isLoaded) return
        evalKnowledgeJson(json)
    }

    fun triggerInterruption() {
        if (!isLoaded) return
        webView.post {
            webView.evaluateJavascript(
                "window.JarvisOrb && window.JarvisOrb.triggerInterruption();",
                null
            )
        }
    }

    fun setRenderActive(active: Boolean) {
        if (lastRenderActive == active && isLoaded) return
        lastRenderActive = active
        if (!isLoaded) return
        webView.post {
            webView.evaluateJavascript(
                "window.LivingOrbEngine && window.LivingOrbEngine.setRenderActive($active);",
                null
            )
        }
    }

    fun onResume() {
        webView.onResume()
        webView.resumeTimers()
        setRenderActive(true)
    }

    fun onPause() {
        // Pause only the lightweight WebGL animation loop via JS instead of calling WebView.onPause(),
        // which suspends Chromium timers/rendering globally across other WebViews (such as TaskProgressOverlay).
        setRenderActive(false)
    }

    fun destroy() {
        isLoaded = false
        lastRenderActive = false
        runCatching {
            webView.setOnTouchListener(null)
            webView.stopLoading()
            webView.loadUrl("about:blank")
            webView.clearHistory()
            webView.removeAllViews()
            (webView.parent as? ViewGroup)?.removeView(webView)
            webView.destroy()
        }
    }

    private fun evalKnowledgeJson(json: String) {
        val quoted = JSONObject.quote(json)
        webView.post {
            webView.evaluateJavascript(
                "window.JarvisOrb && window.JarvisOrb.updateKnowledgeGraph($quoted);",
                null
            )
        }
    }
}
