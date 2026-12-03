package com.jarvis.assistant.orb

import android.webkit.JavascriptInterface
import android.webkit.WebView
import org.json.JSONObject

/**
 * Safe bidirectional bridge between native Kotlin LivingOrbController and orb.html WebGL/Canvas2D engine.
 * Caches pending state across WebView loads and throttles audio frame updates.
 */
class LivingOrbWebViewBridge(
    private val webView: WebView,
    private val callbacks: Callbacks
) {
    interface Callbacks {
        fun onMainOrbTapped() = Unit
        fun onMainOrbLongPressed() = Unit
        fun onSatelliteTapped(presetId: String, sourceId: String?) = Unit
        fun onSourceNodeTapped(sourceId: String) = Unit
        fun onConnectionTapped(sourceId: String) = Unit
        fun onRendererFallback(reason: String) = Unit
        fun onEngineReady() = Unit
    }

    @Volatile
    private var isEngineReady = false

    @Volatile
    private var lastRenderState: LivingOrbRenderState? = null

    @Volatile
    private var lastPushedStateJson: String? = null

    @Volatile
    private var lastThemeKey: String = "light"

    @Volatile
    private var lastCustomHex: String? = null

    @Volatile
    private var lastPushedThemeSig: String? = null

    @Volatile
    private var lastAudioPushMs: Long = 0L

    @Volatile
    var audioThrottleMs: Long = 33L

    @Volatile
    private var lastKnowledgeJson: String? = null

    @Volatile
    private var lastPushedKnowledgeJson: String? = null

    @Volatile
    private var lastVisible: Boolean? = null

    @Volatile
    private var lastLegacyOrbState: String? = null

    @Volatile
    private var lastPushedAudioWasZero: Boolean = true

    fun attachJsInterface() {
        webView.addJavascriptInterface(object {
            @JavascriptInterface
            fun onEngineReady() {
                webView.post {
                    isEngineReady = true
                    pushPendingState()
                    callbacks.onEngineReady()
                }
            }

            @JavascriptInterface
            fun onMainOrbTapped() {
                webView.post { callbacks.onMainOrbTapped() }
            }

            @JavascriptInterface
            fun onMainOrbLongPressed() {
                webView.post { callbacks.onMainOrbLongPressed() }
            }

            @JavascriptInterface
            fun onSatelliteTapped(presetId: String, sourceId: String?) {
                webView.post { callbacks.onSatelliteTapped(presetId, sourceId?.takeIf { it.isNotBlank() }) }
            }

            @JavascriptInterface
            fun onSourceNodeTapped(sourceId: String) {
                webView.post { callbacks.onSourceNodeTapped(sourceId) }
            }

            @JavascriptInterface
            fun onConnectionTapped(sourceId: String) {
                webView.post { callbacks.onConnectionTapped(sourceId) }
            }

            @JavascriptInterface
            fun onRendererFallback(reason: String) {
                webView.post { callbacks.onRendererFallback(reason) }
            }
        }, "LivingOrbNative")
    }

    fun markPageFinished() {
        isEngineReady = true
        pushPendingState()
    }

    fun pushState(state: LivingOrbRenderState, force: Boolean = false) {
        lastRenderState = state
        if (!isEngineReady) return
        val payload = LivingOrbController.stateToJson(state).toString()
        if (!force && lastPushedStateJson == payload) return
        lastPushedStateJson = payload
        val quoted = JSONObject.quote(payload)
        webView.post {
            webView.evaluateJavascript(
                "window.LivingOrbEngine && window.LivingOrbEngine.applyStatePayload($quoted);",
                null
            )
        }
    }

    fun pushTheme(themeKey: String, customHex: String?, force: Boolean = false) {
        lastThemeKey = themeKey
        lastCustomHex = customHex
        if (!isEngineReady) return
        val sig = "$themeKey|${customHex.orEmpty()}"
        if (!force && lastPushedThemeSig == sig) return
        lastPushedThemeSig = sig
        webView.post {
            if (themeKey == "custom" && !customHex.isNullOrBlank()) {
                val safeHex = JSONObject.quote(customHex)
                webView.evaluateJavascript("window.JarvisOrb && window.JarvisOrb.setBackground($safeHex);", null)
            } else {
                val mapped = when (themeKey) {
                    "dark" -> "dark"
                    "red" -> "red"
                    "sunset" -> "sunset"
                    else -> "light"
                }
                webView.evaluateJavascript("window.JarvisOrb && window.JarvisOrb.setTheme('$mapped');", null)
            }
        }
    }

    fun pushLegacyOrbState(stateName: String) {
        if (lastLegacyOrbState == stateName && isEngineReady) return
        lastLegacyOrbState = stateName
        if (!isEngineReady) return
        val quoted = JSONObject.quote(stateName)
        webView.post {
            webView.evaluateJavascript("window.JarvisOrb && window.JarvisOrb.setState($quoted);", null)
        }
    }

    fun pushAudio(amp: Float, bass: Float, high: Float, mid: Float = (bass + high) * 0.5f, isRealAudioActive: Boolean = true) {
        if (!isEngineReady) return
        val clampedAmp = amp.coerceIn(0f, 1f)
        val isZeroFrame = clampedAmp <= 0.01f
        if (isZeroFrame && lastPushedAudioWasZero) return
        val now = System.currentTimeMillis()
        if (!isZeroFrame && now - lastAudioPushMs < audioThrottleMs) return
        lastAudioPushMs = now
        lastPushedAudioWasZero = isZeroFrame
        val cAmp = if (isZeroFrame) 0f else clampedAmp
        val cBass = if (isZeroFrame) 0f else bass.coerceIn(0f, 1f)
        val cHigh = if (isZeroFrame) 0f else high.coerceIn(0f, 1f)
        val cMid = if (isZeroFrame) 0f else mid.coerceIn(0f, 1f)
        webView.post {
            webView.evaluateJavascript(
                "window.LivingOrbEngine ? window.LivingOrbEngine.setAudioSpectrum($cAmp,$cBass,$cMid,$cHigh,$isRealAudioActive) : (window.JarvisOrb && window.JarvisOrb.setExternalAudio($cAmp,$cBass,$cHigh));",
                null
            )
        }
    }

    fun setVisible(visible: Boolean, force: Boolean = false) {
        if (!force && lastVisible == visible && isEngineReady) return
        lastVisible = visible
        if (!isEngineReady) return
        webView.post {
            webView.evaluateJavascript(
                "window.LivingOrbEngine && window.LivingOrbEngine.setRenderActive($visible);",
                null
            )
        }
    }

    fun previewPreset(preset: OrbPreset, custom: OrbCustomization = OrbCustomization()) {
        if (!isEngineReady) return
        val obj = JSONObject().apply {
            put("id", preset.id)
            put("name", preset.name)
            put("mode", preset.visualSpec.mode.id)
            put("deepHex", preset.visualSpec.deepHex)
            put("primaryHex", custom.customPrimaryHex.ifBlank { preset.visualSpec.primaryHex })
            put("accentHex", custom.customAccentHex.ifBlank { preset.visualSpec.accentHex })
            put("secondaryHex", preset.visualSpec.secondaryHex)
            put("ringCount", preset.visualSpec.ringCount)
            put("deformationAmp", preset.visualSpec.deformationAmp.toDouble())
            put("rotationFactor", preset.visualSpec.rotationFactor.toDouble())
            put("additiveGlow", preset.visualSpec.additiveGlow)
            put("hasWireframe", preset.visualSpec.hasWireframe)
            put("hasMembrane", preset.visualSpec.hasMembrane)
            put("speedMult", custom.speedMultiplier.toDouble())
            put("densityMult", custom.particleDensity.toDouble())
            put("glowMult", custom.glowIntensity.toDouble())
        }
        val quoted = JSONObject.quote(obj.toString())
        webView.post {
            webView.evaluateJavascript(
                "window.LivingOrbEngine && window.LivingOrbEngine.previewMainPreset($quoted);",
                null
            )
        }
    }

    fun pushKnowledgeGraph(jsonPayload: String, force: Boolean = false) {
        lastKnowledgeJson = jsonPayload
        if (!isEngineReady) return
        if (!force && lastPushedKnowledgeJson == jsonPayload) return
        lastPushedKnowledgeJson = jsonPayload
        val quoted = JSONObject.quote(jsonPayload)
        webView.post {
            webView.evaluateJavascript(
                "window.JarvisOrb && window.JarvisOrb.updateKnowledgeGraph($quoted);",
                null
            )
        }
    }

    private fun pushPendingState() {
        pushTheme(lastThemeKey, lastCustomHex, force = true)
        lastRenderState?.let { pushState(it, force = true) }
        lastKnowledgeJson?.let { pushKnowledgeGraph(it, force = true) }
        lastVisible?.let { setVisible(it, force = true) }
    }
}
