package com.jarvis.assistant.ui.agent

import android.animation.ValueAnimator
import android.content.ComponentCallbacks
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.OvershootInterpolator
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewClientCompat
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.audio.BubbleSoundPlayer
import com.jarvis.assistant.automation.agent.AgentTaskSnapshot
import com.jarvis.assistant.automation.agent.TaskStepStatus
import com.jarvis.assistant.automation.session.AvatarState
import com.jarvis.assistant.automation.session.SessionStateManager
import com.jarvis.assistant.automation.state.CentralTaskStateManager
import com.jarvis.assistant.automation.state.TaskExecutionState
import com.jarvis.assistant.data.model.ConversationState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.random.Random

/**
 * Lively autonomous floating companion avatar & task HUD owned by the foreground service.
 * Supports autonomous floating, playful edge hops, bubble-pop sound FX, and Material 3 design.
 */
class TaskProgressOverlay(private val context: Context) {
    companion object {
        @Volatile
        private var activeRef: java.lang.ref.WeakReference<TaskProgressOverlay>? = null
        @Volatile
        private var latestInstanceRef: java.lang.ref.WeakReference<TaskProgressOverlay>? = null
        private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

        fun beginAutomationPassThrough(normX: Int? = null, normY: Int? = null) {
            FloatingVoiceController.setAutomationPassThrough(true)
            activeRef?.get()?.setAutomationPassThrough(true, normX, normY)
        }

        suspend fun beginAutomationPassThroughAwait(normX: Int? = null, normY: Int? = null) {
            val overlay = activeRef?.get()
            var needsDelay = false
            kotlinx.coroutines.withContext(Dispatchers.Main.immediate) {
                FloatingVoiceController.setAutomationPassThrough(true)
                val overlayChanged = overlay?.setAutomationPassThrough(true, normX, normY) == true
                needsDelay = overlayChanged || (FloatingVoiceController.hasActiveOverlay() && (overlay?.isAutomationPassThroughInitial() != false))
            }
            if (needsDelay) {
                delay(16L)
            }
        }

        fun endAutomationPassThrough() {
            FloatingVoiceController.setAutomationPassThrough(false)
            activeRef?.get()?.setAutomationPassThrough(false, null, null)
        }

        fun refreshIfAttached() {
            mainHandler.post {
                (activeRef?.get() ?: latestInstanceRef?.get())?.reloadAvatar()
            }
        }

        fun getOrbScreenNormalizedCenter(context: Context): Pair<Float, Float>? {
            val overlay = activeRef?.get() ?: return null
            if (!overlay.attached) return null
            return try {
                val wm = context.applicationContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                val (realW, realH) = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                    val b = wm.maximumWindowMetrics.bounds
                    b.width().toFloat() to b.height().toFloat()
                } else {
                    val dm = android.util.DisplayMetrics()
                    @Suppress("DEPRECATION")
                    wm.defaultDisplay.getRealMetrics(dm)
                    dm.widthPixels.toFloat() to dm.heightPixels.toFloat()
                }
                if (realW <= 0f || realH <= 0f) return null
                val loc = IntArray(2)
                overlay.root.getLocationOnScreen(loc)
                val w = overlay.root.width.takeIf { it > 0 } ?: return null
                val h = overlay.root.height.takeIf { it > 0 } ?: return null
                val cx = ((loc[0] + w * 0.5f) / realW) * 1000f
                val cy = ((loc[1] + h * 0.5f) / realH) * 1000f
                cx.coerceIn(30f, 970f) to cy.coerceIn(12f, 970f)
            } catch (_: Exception) {
                null
            }
        }
    }

    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val animScope = CoroutineScope(Dispatchers.Main.immediate)
    private var wanderingJob: Job? = null
    private var activeHopAnimator: ValueAnimator? = null
    private var centralEventsJob: Job? = null
    private var livingOrbStateJob: Job? = null
    private var livingOrbKnowledgeJob: Job? = null
    @Volatile
    private var automationPassThroughDepth = 0
    private var savedBeforeEvadePos: Triple<Int, Int, Int>? = null
    private var lastAppliedFlags = 0
    private var configCallbacksRegistered = false
    private val configCallbacks = object : ComponentCallbacks {
        override fun onConfigurationChanged(newConfig: Configuration) {
            if (!attached) return
            mainHandler.post {
                if (!attached) return@post
                lastLayoutSig = ""
                if (JarvisApp.instance.preferences.taskOverlayFreePosition) {
                    clampPosition()
                }
                applyMode()
            }
        }

        override fun onLowMemory() = Unit
    }

    private val assetLoader = WebViewAssetLoader.Builder()
        .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(context))
        .build()

    private val root = FrameLayout(context).apply {
        setBackgroundColor(Color.TRANSPARENT)
        clipChildren = false
        clipToPadding = false
    }

    private val pill = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(10), dp(7), dp(10), dp(7))
        background = GradientDrawable().apply {
            setColor(Color.argb(146, 8, 9, 12))
            cornerRadius = dp(13).toFloat()
            setStroke(dp(1), Color.argb(65, 225, 230, 238))
        }
        elevation = dp(12).toFloat()
    }

    private val header = TextView(context).apply {
        text = "JARVIS  ⋮⋮"
        setTextColor(Color.rgb(215, 220, 228))
        textSize = 10f
        typeface = android.graphics.Typeface.DEFAULT_BOLD
        setPadding(0, 0, 0, dp(5))
        contentDescription = "Drag JARVIS task overlay anywhere on screen"
    }

    private val title = label(11f, true).apply { maxLines = 1 }
    private val progressText = label(11f, true).apply {
        setTextColor(Color.rgb(190, 196, 206))
        textSize = 9f
        setPadding(0, dp(2), 0, 0)
    }
    private val stepRows = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val progress = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
        max = 100
        progressTintList = android.content.res.ColorStateList.valueOf(Color.rgb(8, 9, 12))
        progressBackgroundTintList = android.content.res.ColorStateList.valueOf(Color.argb(55, 230, 234, 240))
    }

    private val dynamicAvatar = DynamicOverlayAvatarView(context).apply {
        useContainerBoundsOnly = true
        layoutParams = FrameLayout.LayoutParams(dp(88), dp(88), Gravity.CENTER)
        visibility = View.VISIBLE
    }

    private var avatarWebView: WebView? = null
    private var livingOrbWebView: WebView? = null
    private var livingOrbBridge: com.jarvis.assistant.orb.LivingOrbWebViewBridge? = null
    private var isLivingOrbReady = false
    private var isLivingOrbFailed = false
    private var livingOrbRequestedAtMs = 0L
    private var livingOrbTimeoutJob: Job? = null

    fun warmUpLivingOrb() {
        val runWarmUp = {
            val prefs = JarvisApp.instance.preferences
            if (prefs.isTaskOverlayEnabled && prefs.isLivingOrbOverlayEnabled) {
                isLivingOrbFailed = false
                getOrCreateLivingOrbWebView()
            }
        }
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            runWarmUp()
        } else {
            mainHandler.post(runWarmUp)
        }
    }

    private fun getOrCreateLivingOrbWebView(): WebView {
        livingOrbWebView?.let { return it }
        livingOrbRequestedAtMs = android.os.SystemClock.elapsedRealtime()
        livingOrbTimeoutJob?.cancel()
        livingOrbTimeoutJob = animScope.launch {
            delay(7500L)
            if (!isLivingOrbReady && !isLivingOrbFailed) {
                val waitedMs = (android.os.SystemClock.elapsedRealtime() - livingOrbRequestedAtMs).coerceAtLeast(0L)
                isLivingOrbFailed = true
                com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logUiPerf(
                    action = "living_orb_init_timeout",
                    durationMs = waitedMs,
                    verified = false,
                    detail = "WebGL overlay did not signal ready within ${waitedMs}ms; showing native avatar fallback"
                )
                applyMode()
            }
        }
        return WebView(context).apply {
            setBackgroundColor(Color.TRANSPARENT)
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                cacheMode = WebSettings.LOAD_DEFAULT
                allowFileAccess = false
            }
            val bridge = com.jarvis.assistant.orb.LivingOrbWebViewBridge(
                this,
                object : com.jarvis.assistant.orb.LivingOrbWebViewBridge.Callbacks {
                    override fun onEngineReady() {
                        val wasAlreadyReady = isLivingOrbReady
                        isLivingOrbReady = true
                        isLivingOrbFailed = false
                        livingOrbTimeoutJob?.cancel()
                        if (!wasAlreadyReady && livingOrbRequestedAtMs > 0L) {
                            val elapsed = (android.os.SystemClock.elapsedRealtime() - livingOrbRequestedAtMs).coerceAtLeast(0L)
                            com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logUiPerf(
                                action = "living_orb_ready",
                                durationMs = elapsed,
                                verified = true,
                                detail = "Background 3D Living Orb ready in ${elapsed}ms"
                            )
                        }
                        val prefs = JarvisApp.instance.preferences
                        livingOrbBridge?.pushTheme(prefs.appTheme, prefs.customThemeColor)
                        livingOrbBridge?.pushState(com.jarvis.assistant.orb.LivingOrbCoordinator.controller.stateFlow.value)
                        livingOrbBridge?.pushKnowledgeGraph(com.jarvis.assistant.automation.knowledge.KnowledgeGraphManager.snapshot.value.toJsonString())
                        applyMode()
                    }

                    override fun onRendererFallback(reason: String) {
                        android.util.Log.w("TaskProgressOverlay", "LivingOrb overlay renderer fallback: $reason")
                        livingOrbTimeoutJob?.cancel()
                        isLivingOrbReady = false
                        isLivingOrbFailed = true
                        val elapsed = if (livingOrbRequestedAtMs > 0L) {
                            (android.os.SystemClock.elapsedRealtime() - livingOrbRequestedAtMs).coerceAtLeast(0L)
                        } else 0L
                        com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logUiPerf(
                            action = "living_orb_fallback",
                            durationMs = elapsed,
                            verified = false,
                            detail = "Renderer fallback: $reason"
                        )
                        applyMode()
                    }
                }
            ).apply {
                audioThrottleMs = 45L
            }
            bridge.attachJsInterface()
            livingOrbBridge = bridge

            webViewClient = object : WebViewClientCompat() {
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                    assetLoader.shouldInterceptRequest(request.url)

                override fun onReceivedError(
                    view: WebView,
                    request: WebResourceRequest,
                    error: androidx.webkit.WebResourceErrorCompat
                ) {
                    super.onReceivedError(view, request, error)
                    if (request.isForMainFrame) {
                        livingOrbTimeoutJob?.cancel()
                        isLivingOrbReady = false
                        isLivingOrbFailed = true
                        com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logUiPerf(
                            action = "living_orb_webview_error",
                            verified = false,
                            detail = "WebView main-frame error for orb.html"
                        )
                        applyMode()
                    }
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    isLivingOrbReady = true
                    livingOrbTimeoutJob?.cancel()
                    bridge.markPageFinished()
                    val prefs = JarvisApp.instance.preferences
                    bridge.pushTheme(prefs.appTheme, prefs.customThemeColor)
                    bridge.pushState(com.jarvis.assistant.orb.LivingOrbCoordinator.controller.stateFlow.value)
                    bridge.pushKnowledgeGraph(com.jarvis.assistant.automation.knowledge.KnowledgeGraphManager.snapshot.value.toJsonString())
                    val shouldShowOrb = attached && avatarMode && prefs.isLivingOrbOverlayEnabled
                    lastLivingOrbVisible = shouldShowOrb
                    bridge.setVisible(shouldShowOrb, force = true)
                    applyMode()
                }
            }
            visibility = View.GONE
            setOnTouchListener { _, event -> handleOverlayTouch(event) }
            val (initW, initH) = OverlayGeometryPolicy.computeLivingOrbBoxDp(
                JarvisApp.instance.preferences.backgroundOverlayScalePercent
            )
            root.addView(this, FrameLayout.LayoutParams(dp(initW), dp(initH), Gravity.CENTER))
            loadUrl("https://appassets.androidplatform.net/assets/orb.html?embedded=1&overlay=1")
        }.also { livingOrbWebView = it }
    }

    private fun getOrCreateWebView(): WebView {
        avatarWebView?.let { return it }
        return WebView(context).apply {
            setBackgroundColor(Color.TRANSPARENT)
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                cacheMode = WebSettings.LOAD_DEFAULT
                allowFileAccess = false
            }
            webViewClient = object : WebViewClientCompat() {
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                    assetLoader.shouldInterceptRequest(request.url)

                override fun onReceivedError(
                    view: WebView,
                    request: WebResourceRequest,
                    error: androidx.webkit.WebResourceErrorCompat
                ) {
                    super.onReceivedError(view, request, error)
                    if (request.isForMainFrame) {
                        handleHtmlAvatarLoadFailure()
                    }
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    if (view == null || url == null || url != loadedAvatarUrl) return
                    view.evaluateJavascript("Boolean(window.__avatarReady || window.setAvatarState)") { res ->
                        if (res?.contains("true", ignoreCase = true) == true) {
                            isHtmlAvatarReady = true
                            isHtmlAvatarFailed = false
                            htmlLoadTimeoutJob?.cancel()
                            applyMode()
                            updateState(lastKnownState)
                        } else {
                            handleHtmlAvatarLoadFailure()
                        }
                    }
                }
            }
            visibility = View.GONE
            setOnTouchListener { _, event -> handleOverlayTouch(event) }
            root.addView(this, FrameLayout.LayoutParams(dp(88), dp(88), Gravity.CENTER))
        }.also { avatarWebView = it }
    }

    private val params = WindowManager.LayoutParams(
        dp(OverlayGeometryPolicy.computeCompactAvatarBoxDp(OverlayGeometryPolicy.DEFAULT_BACKGROUND_SCALE_PERCENT)),
        dp(OverlayGeometryPolicy.computeCompactAvatarBoxDp(OverlayGeometryPolicy.DEFAULT_BACKGROUND_SCALE_PERCENT)),
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.RIGHT or Gravity.CENTER_VERTICAL
        x = dp(8)
        y = dp(90)
    }

    private val existingHtmlToys = setOf(
        "alien", "blob", "cat", "circle", "cloud", "droid", "drop",
        "flower", "gallery", "ghost", "hexagon", "mech", "pebble",
        "pill", "puddle", "square", "star", "triangle"
    )

    private var attached = false
    private var avatarMode = true
    private var loadedAvatar = ""
    private var loadedAvatarUrl = ""
    private var isHtmlAvatarReady = false
    private var isHtmlAvatarFailed = false
    private var htmlLoadTimeoutJob: Job? = null
    private var displayedTaskId: String? = null
    private var downRawX = 0f
    private var downRawY = 0f
    private var startX = 0
    private var startY = 0
    private var currentEdge = ""
    private var dragging = false
    private var lastTapAt = 0L
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var lastKnownState = ConversationState.IDLE
    private var currentAvatarState = AvatarState.IDLE
    private var audioJob: Job? = null
    private var lastLivingOrbThemeSig = ""
    private var lastLivingOrbVisible: Boolean? = null
    private var lastLivingOrbResumed = false
    private var lastLayoutSig = ""
    private var lastDynamicBoxPx = -1
    private var lastHtmlBoxPx = -1
    private var lastLivingBoxSig = ""
    private var latestSnapshot: AgentTaskSnapshot? = null
    private var pillNeedsSync = true

    internal fun isAutomationPassThroughInitial(): Boolean = automationPassThroughDepth <= 1

    private fun updateWindowLayoutIfNeeded(): Boolean {
        if (!attached) return false
        val sig = "$avatarMode|${params.width}|${params.height}|${params.gravity}|${params.x}|${params.y}|${params.flags}"
        if (lastLayoutSig == sig) return false
        lastLayoutSig = sig
        return try {
            windowManager.updateViewLayout(root, params)
            true
        } catch (_: Exception) {
            false
        }
    }

    init {
        latestInstanceRef = java.lang.ref.WeakReference(this)
        pill.visibility = View.GONE
        dynamicAvatar.visibility = View.GONE
        pill.addView(header)
        pill.addView(title, matchWrap())
        pill.addView(stepRows, matchWrap())
        pill.addView(progress, LinearLayout.LayoutParams(-1, dp(3)).apply { topMargin = dp(4); bottomMargin = dp(1) })
        pill.addView(progressText, matchWrap())
        root.addView(pill, FrameLayout.LayoutParams(-1, -2))
        root.addView(dynamicAvatar, FrameLayout.LayoutParams(dp(88), dp(88), Gravity.CENTER))
        pill.isClickable = true
        pill.setOnTouchListener { _, event -> handleOverlayTouch(event) }
        dynamicAvatar.setOnTouchListener { _, event -> handleOverlayTouch(event) }
    }

    fun updateState(state: ConversationState) {
        lastKnownState = state
        val avatarState = when (state) {
            ConversationState.LISTENING -> AvatarState.LISTENING
            ConversationState.ACKNOWLEDGING -> AvatarState.ACKNOWLEDGING
            ConversationState.THINKING -> AvatarState.THINKING
            ConversationState.SPEAKING -> AvatarState.SPEAKING
            ConversationState.IDLE -> {
                if (SessionStateManager.isPaused.value) AvatarState.PAUSED
                else AvatarState.IDLE
            }
        }
        setAvatarState(avatarState)
    }

    fun setAvatarState(state: AvatarState) {
        currentAvatarState = state
        dynamicAvatar.setState(state)
        val stateName = state.displayName.lowercase()
        val wv = avatarWebView
        if (attached && avatarMode && wv != null && wv.visibility == View.VISIBLE) {
            wv.evaluateJavascript("window.setAvatarState && window.setAvatarState('$stateName')", null)
        }
        val legacyOrbState = when (state) {
            AvatarState.LISTENING -> "listening"
            AvatarState.SPEAKING -> "speaking"
            AvatarState.ACKNOWLEDGING, AvatarState.THINKING, AvatarState.EXECUTING, AvatarState.VERIFYING, AvatarState.RETRYING -> "thinking"
            else -> "idle"
        }
        if (attached && avatarMode && JarvisApp.instance.preferences.isLivingOrbOverlayEnabled) {
            livingOrbBridge?.pushLegacyOrbState(legacyOrbState)
        }
    }

    private fun isSupportedHtmlAvatar(style: String): Boolean {
        val normalized = style.trim().lowercase(java.util.Locale.ROOT)
        return normalized in existingHtmlToys
    }

    private fun handleHtmlAvatarLoadFailure() {
        htmlLoadTimeoutJob?.cancel()
        isHtmlAvatarReady = false
        isHtmlAvatarFailed = true
        applyMode()
    }

    private fun loadSelectedAvatar(selectedAvatar: String) {
        val preferences = JarvisApp.instance.preferences
        dynamicAvatar.setAvatarStyle(selectedAvatar)
        dynamicAvatar.useContainerBoundsOnly = true
        dynamicAvatar.avatarScaleFactor = 1.0f

        if (isSupportedHtmlAvatar(selectedAvatar)) {
            val normalized = selectedAvatar.trim().lowercase(java.util.Locale.ROOT)
            val targetUrl = "https://appassets.androidplatform.net/assets/overlay-toys/$normalized.html"
            if (loadedAvatar.equals(selectedAvatar, ignoreCase = true) && loadedAvatarUrl == targetUrl && !isHtmlAvatarFailed) {
                return
            }
            loadedAvatar = selectedAvatar
            loadedAvatarUrl = targetUrl
            isHtmlAvatarReady = false
            isHtmlAvatarFailed = false
            htmlLoadTimeoutJob?.cancel()
            htmlLoadTimeoutJob = animScope.launch {
                delay(1200L)
                if (!isHtmlAvatarReady) {
                    handleHtmlAvatarLoadFailure()
                }
            }
            try {
                getOrCreateWebView().loadUrl(targetUrl)
            } catch (_: Exception) {
                handleHtmlAvatarLoadFailure()
            }
        } else {
            htmlLoadTimeoutJob?.cancel()
            loadedAvatar = selectedAvatar
            loadedAvatarUrl = ""
            isHtmlAvatarReady = false
            isHtmlAvatarFailed = false
        }
        dynamicAvatar.triggerSpin360()
        dynamicAvatar.invalidate()
    }

    fun reloadAvatar() {
        val preferences = JarvisApp.instance.preferences
        if (preferences.isLivingOrbOverlayEnabled) {
            lastLivingOrbThemeSig = "${preferences.appTheme}|${preferences.customThemeColor.orEmpty()}"
            livingOrbBridge?.pushTheme(preferences.appTheme, preferences.customThemeColor)
        } else {
            val selectedAvatar = preferences.taskOverlayAvatar.ifBlank { preferences.avatarStyle }
            loadSelectedAvatar(selectedAvatar)
        }
        if (!preferences.taskOverlayFreePosition || currentEdge != preferences.taskOverlayEdge) {
            applyEdge(preferences.taskOverlayEdge)
        }
        applyMode()
    }

    fun update(snapshot: AgentTaskSnapshot?, showIdleAvatar: Boolean = false): Boolean {
        if (JarvisApp.isAppForeground.value) {
            remove()
            return true
        }
        if (!Settings.canDrawOverlays(context)) {
            remove()
            return false
        }
        val preferences = JarvisApp.instance.preferences
        val hasCentralVisibleTask = CentralTaskStateManager.hasVisibleTask()
        val hasActiveTask = (snapshot != null && snapshot.currentStatus !in setOf("COMPLETED", "FAILED", "CANCELLED")) || hasCentralVisibleTask
        if (!hasActiveTask && !showIdleAvatar) {
            remove()
            displayedTaskId = null
            return true
        }
        if (!preferences.isTaskOverlayEnabled) {
            remove()
            return true
        }
        if (preferences.isLivingOrbOverlayEnabled) {
            isLivingOrbFailed = false
            val orbWv = getOrCreateLivingOrbWebView()
            if (!lastLivingOrbResumed) {
                try {
                    orbWv.onResume()
                    orbWv.resumeTimers()
                } catch (_: Exception) {}
                lastLivingOrbResumed = true
            }
            val themeSig = "${preferences.appTheme}|${preferences.customThemeColor.orEmpty()}"
            if (lastLivingOrbThemeSig != themeSig) {
                lastLivingOrbThemeSig = themeSig
                livingOrbBridge?.pushTheme(preferences.appTheme, preferences.customThemeColor)
            }
            if (!attached) {
                livingOrbBridge?.pushState(com.jarvis.assistant.orb.LivingOrbCoordinator.controller.stateFlow.value)
                livingOrbBridge?.pushKnowledgeGraph(com.jarvis.assistant.automation.knowledge.KnowledgeGraphManager.snapshot.value.toJsonString())
            }
        } else {
            val selectedAvatar = preferences.taskOverlayAvatar.ifBlank { preferences.avatarStyle }
            if (selectedAvatar != loadedAvatar) {
                loadSelectedAvatar(selectedAvatar)
            } else {
                dynamicAvatar.useContainerBoundsOnly = true
                dynamicAvatar.avatarScaleFactor = 1.0f
                dynamicAvatar.invalidate()
            }
        }
        val nextTaskId = snapshot?.taskId
        if (displayedTaskId != nextTaskId) {
            displayedTaskId = nextTaskId
            avatarMode = true
        }
        if (root.visibility != View.VISIBLE) {
            root.visibility = View.VISIBLE
        }
        activeRef = java.lang.ref.WeakReference(this)
        if (!attached) {
            try {
                applyMode()
                if (preferences.taskOverlayFreePosition && preferences.taskOverlayX >= 0 && preferences.taskOverlayY >= 0) {
                    params.gravity = Gravity.TOP or Gravity.LEFT
                    params.x = preferences.taskOverlayX
                    params.y = preferences.taskOverlayY
                    clampPosition()
                    currentEdge = preferences.taskOverlayEdge
                }
                syncTouchableFlags()
                windowManager.addView(root, params)
                attached = true
                if (!configCallbacksRegistered) {
                    try {
                        context.applicationContext.registerComponentCallbacks(configCallbacks)
                        configCallbacksRegistered = true
                    } catch (_: Exception) {}
                }
                startAutonomousWandering()
                audioJob?.cancel()
                audioJob = animScope.launch {
                    SessionStateManager.audioFrequency.collect { freq ->
                        if (attached && avatarMode) {
                            val prefsNow = JarvisApp.instance.preferences
                            val orbState = com.jarvis.assistant.orb.LivingOrbCoordinator.controller.stateFlow.value.voiceState
                            val isPaused = orbState == com.jarvis.assistant.orb.LivingOrbVoiceState.PAUSED
                            val effAmp = if (isPaused) 0f else freq.amplitude.coerceIn(0f, 1f)
                            val effBass = if (isPaused) 0f else freq.bass.coerceIn(0f, 1f)
                            val effMid = if (isPaused) 0f else freq.mid.coerceIn(0f, 1f)
                            val effHigh = if (isPaused) 0f else freq.high.coerceIn(0f, 1f)
                            if (prefsNow.isLivingOrbOverlayEnabled) {
                                livingOrbBridge?.pushAudio(effAmp, effBass, effHigh, effMid, !isPaused)
                            } else {
                                dynamicAvatar.updateAudioLevel(effAmp)
                                if (prefsNow.isAudioWaveformEnabled) {
                                    avatarWebView?.evaluateJavascript(
                                        "window.setAudioLevel && window.setAudioLevel($effAmp);",
                                        null
                                    )
                                }
                            }
                        }
                    }
                }
                livingOrbStateJob?.cancel()
                livingOrbStateJob = animScope.launch {
                    com.jarvis.assistant.orb.LivingOrbCoordinator.controller.stateFlow.collect { state ->
                        if (attached && JarvisApp.instance.preferences.isLivingOrbOverlayEnabled) {
                            livingOrbBridge?.pushState(state)
                        }
                    }
                }
                livingOrbKnowledgeJob?.cancel()
                livingOrbKnowledgeJob = animScope.launch {
                    com.jarvis.assistant.automation.knowledge.KnowledgeGraphManager.snapshot.collect { snap ->
                        if (attached && JarvisApp.instance.preferences.isLivingOrbOverlayEnabled) {
                            livingOrbBridge?.pushKnowledgeGraph(snap.toJsonString())
                        }
                    }
                }
                centralEventsJob?.cancel()
                centralEventsJob = animScope.launch {
                    CentralTaskStateManager.events.collect { event ->
                        if (attached) {
                            val mapped = AvatarState.fromTaskExecutionState(event.state, SessionStateManager.voiceState.value)
                            dynamicAvatar.triggerAnimationEvent(event.eventId, mapped, event.variationSeed)
                        }
                    }
                }
            } catch (_: Exception) {
                attached = false
                return false
            }
        }
        if (currentEdge != preferences.taskOverlayEdge) applyEdge(preferences.taskOverlayEdge)
        val centralTask = CentralTaskStateManager.activeTask.value
        if (snapshot == null && centralTask == null) renderIdle()
        else if (snapshot != null) render(snapshot)
        else if (centralTask != null) {
            val mapped = AvatarState.fromTaskExecutionState(centralTask.state, SessionStateManager.voiceState.value)
            dynamicAvatar.updateState(mapped)
        }
        applyMode()
        return true
    }

    fun remove() {
        if (activeRef?.get() === this) {
            activeRef = null
        }
        mainHandler.removeCallbacks(passThroughWatchdogRunnable)
        automationPassThroughDepth = 0
        savedBeforeEvadePos = null
        syncTouchableFlags()
        if (configCallbacksRegistered) {
            try { context.applicationContext.unregisterComponentCallbacks(configCallbacks) } catch (_: Exception) {}
            configCallbacksRegistered = false
        }
        stopAutonomousWandering()
        htmlLoadTimeoutJob?.cancel()
        htmlLoadTimeoutJob = null
        audioJob?.cancel()
        audioJob = null
        livingOrbStateJob?.cancel()
        livingOrbStateJob = null
        livingOrbKnowledgeJob?.cancel()
        livingOrbKnowledgeJob = null
        centralEventsJob?.cancel()
        centralEventsJob = null
        // Pause ONLY the JS WebGL render loop via bridge — never call WebView.onPause(),
        // which globally pauses Chromium timers/animations across HomeFragment's Living Orb too.
        lastLivingOrbVisible = false
        livingOrbBridge?.setVisible(false, force = true)
        lastLivingOrbResumed = false
        lastLayoutSig = ""
        activeHopAnimator?.cancel()
        activeHopAnimator = null
        root.visibility = View.GONE
        if (attached) {
            try { windowManager.removeViewImmediate(root) } catch (_: Exception) {
                try { windowManager.removeView(root) } catch (_: Exception) {}
            }
            attached = false
        }
    }

    fun destroy() {
        remove()
        livingOrbTimeoutJob?.cancel()
        livingOrbTimeoutJob = null
        animScope.cancel()
        livingOrbBridge = null
        destroyWebViewSafely(livingOrbWebView)
        livingOrbWebView = null
        destroyWebViewSafely(avatarWebView)
        avatarWebView = null
        if (latestInstanceRef?.get() === this) {
            latestInstanceRef = null
        }
    }

    private fun destroyWebViewSafely(wv: WebView?) {
        if (wv == null) return
        runCatching {
            wv.setOnTouchListener(null)
            wv.stopLoading()
            wv.loadUrl("about:blank")
            wv.clearHistory()
            wv.removeAllViews()
            (wv.parent as? android.view.ViewGroup)?.removeView(wv)
            wv.destroy()
        }
    }

    private val passThroughWatchdogRunnable = Runnable {
        if (automationPassThroughDepth > 0) {
            android.util.Log.w("TaskProgressOverlay", "Pass-through watchdog resetting stuck depth=$automationPassThroughDepth")
            automationPassThroughDepth = 0
            savedBeforeEvadePos?.let { (g, sx, sy) ->
                params.gravity = g
                params.x = sx
                params.y = sy
                savedBeforeEvadePos = null
            }
            syncTouchableFlags()
            updateWindowLayoutIfNeeded()
            FloatingVoiceController.resetPassThrough()
        }
    }

    fun setAutomationPassThrough(active: Boolean, normX: Int?, normY: Int?): Boolean {
        var layoutChanged = false
        val applyBlock = {
            if (active) {
                automationPassThroughDepth++
                mainHandler.removeCallbacks(passThroughWatchdogRunnable)
                mainHandler.postDelayed(passThroughWatchdogRunnable, 6_000L)
                activeHopAnimator?.cancel()
                if (!avatarMode) {
                    avatarMode = true
                    applyMode()
                }
                if (attached) {
                    val metrics = context.resources.displayMetrics
                    val loc = IntArray(2)
                    root.getLocationOnScreen(loc)
                    val w = root.width.takeIf { it > 0 } ?: params.width.coerceAtLeast(dp(64))
                    val h = root.height.takeIf { it > 0 } ?: params.height.coerceAtLeast(dp(64))
                    val overlaps = OverlayGeometryPolicy.doesTargetOverlapOverlay(
                        normX = normX,
                        normY = normY,
                        overlayX = loc[0],
                        overlayY = loc[1],
                        overlayWidth = w,
                        overlayHeight = h,
                        screenWidth = metrics.widthPixels,
                        screenHeight = metrics.heightPixels,
                        marginPx = dp(28)
                    )
                    if (overlaps) {
                        if (savedBeforeEvadePos == null) {
                            savedBeforeEvadePos = Triple(params.gravity, params.x, params.y)
                        }
                        val (evX, evY) = OverlayGeometryPolicy.computeEvadedPosition(
                            normX = normX,
                            normY = normY,
                            overlayWidth = w,
                            overlayHeight = h,
                            screenWidth = metrics.widthPixels,
                            screenHeight = metrics.heightPixels,
                            safeTopPx = dp(78),
                            safeBottomPx = dp(18),
                            edgeMarginPx = dp(8)
                        )
                        params.gravity = Gravity.TOP or Gravity.LEFT
                        params.x = evX
                        params.y = evY
                    }
                    syncTouchableFlags()
                    layoutChanged = updateWindowLayoutIfNeeded()
                }
            } else {
                automationPassThroughDepth = (automationPassThroughDepth - 1).coerceAtLeast(0)
                if (automationPassThroughDepth == 0) {
                    mainHandler.removeCallbacks(passThroughWatchdogRunnable)
                    savedBeforeEvadePos?.let { (g, sx, sy) ->
                        params.gravity = g
                        params.x = sx
                        params.y = sy
                        savedBeforeEvadePos = null
                    }
                    syncTouchableFlags()
                    layoutChanged = updateWindowLayoutIfNeeded()
                }
            }
        }
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            applyBlock()
        } else {
            mainHandler.post { applyBlock() }
        }
        return layoutChanged
    }

    private fun syncTouchableFlags() {
        val prefs = JarvisApp.instance.preferences
        val shouldPassThrough = OverlayGeometryPolicy.shouldBeNotTouchable(
            userPassThroughEnabled = prefs.isBackgroundOverlayPassThrough,
            automationPassThroughActive = automationPassThroughDepth > 0,
            isExpandedStatusCardVisible = !avatarMode
        )
        val baseFlags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        val nextFlags = if (shouldPassThrough) {
            baseFlags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        } else {
            baseFlags
        }
        params.flags = nextFlags
        lastAppliedFlags = nextFlags
    }

    private fun startAutonomousWandering() {
        wanderingJob?.cancel()
        wanderingJob = animScope.launch {
            while (isActive && attached) {
                val delayTime = 13000L + Random.nextLong(9000L) // Every 13-22 seconds
                delay(delayTime)
                val prefs = JarvisApp.instance.preferences
                if (attached && avatarMode && !dragging && automationPassThroughDepth == 0 && prefs.isTaskOverlayMovementEnabled && !prefs.isReduceMotionEnabled) {
                    triggerHopAnimation(isAutonomous = true)
                }
            }
        }
    }

    private fun stopAutonomousWandering() {
        wanderingJob?.cancel()
        wanderingJob = null
    }

    private fun triggerHopAnimation(isAutonomous: Boolean = false) {
        if (!attached || dragging) return
        if (activeHopAnimator?.isRunning == true) return

        val prefs = JarvisApp.instance.preferences
        // Only play playful bubble sound on explicit user tap when voice session is quiet (never interrupt speech/tasks)
        val voiceStateNow = SessionStateManager.voiceState.value
        val voiceActiveNow = voiceStateNow == com.jarvis.assistant.automation.session.VoiceSessionState.SPEAKING ||
            voiceStateNow == com.jarvis.assistant.automation.session.VoiceSessionState.LISTENING ||
            voiceStateNow == com.jarvis.assistant.automation.session.VoiceSessionState.ACKNOWLEDGING ||
            voiceStateNow == com.jarvis.assistant.automation.session.VoiceSessionState.THINKING
        if (!isAutonomous && !voiceActiveNow && prefs.isTaskOverlaySoundEnabled && !prefs.isSilentExecutionMode) {
            BubbleSoundPlayer.play(animScope)
        }

        // Trigger in-webview squash and stretch animation
        avatarWebView?.evaluateJavascript("window.triggerHop && window.triggerHop()", null)

        // Smooth window jump animation
        val baseY = params.y
        val hopHeight = dp(if (isAutonomous) 22 else 16)
        val metrics = context.resources.displayMetrics
        val minY = dp(24)
        val maxY = metrics.heightPixels - dp(100)

        val targetApexY = (baseY - hopHeight).coerceIn(minY, maxY)
        // If too close to top, jump downwards slightly instead
        val delta = if (baseY - hopHeight < minY) hopHeight else -hopHeight

        val animator = ValueAnimator.ofFloat(0f, 1f, 0f).apply {
            duration = 580L
            interpolator = OvershootInterpolator(1.15f)
            addUpdateListener { va ->
                if (!attached || dragging) {
                    cancel()
                    return@addUpdateListener
                }
                val fraction = va.animatedValue as Float
                params.y = (baseY + (delta * fraction).toInt()).coerceIn(minY, maxY)
                try {
                    windowManager.updateViewLayout(root, params)
                } catch (_: Exception) {}
            }
        }
        activeHopAnimator = animator
        animator.start()
    }

    private fun render(snapshot: AgentTaskSnapshot) {
        latestSnapshot = snapshot
        // Map task execution engine snapshot to AvatarState
        val isAnyRunning = snapshot.steps.any { it.status == TaskStepStatus.RUNNING || it.status == TaskStepStatus.WAITING_FOR_UI }
        val isAnyVerifying = snapshot.steps.any { it.status == TaskStepStatus.VERIFYING }
        val isAnyRecovering = snapshot.steps.any { it.status == TaskStepStatus.RECOVERING }
        val isAllCompleted = snapshot.steps.isNotEmpty() && snapshot.steps.all { it.status == TaskStepStatus.COMPLETED }
        val isAnyFailed = snapshot.steps.any { it.status == TaskStepStatus.FAILED }

        val taskAvatarState = when {
            isAllCompleted -> AvatarState.SUCCESS
            isAnyFailed -> AvatarState.FAILED
            isAnyRecovering -> AvatarState.RETRYING
            isAnyVerifying -> AvatarState.VERIFYING
            isAnyRunning -> AvatarState.EXECUTING
            else -> AvatarState.EXECUTING
        }
        setAvatarState(taskAvatarState)

        // Defer rebuilding pill child views while collapsed to avatarMode so automation ticks stay stall-free
        if (avatarMode) {
            pillNeedsSync = true
            return
        }
        pillNeedsSync = false
        progress.visibility = View.VISIBLE
        title.text = snapshot.originalGoal
        progress.progress = snapshot.progressPercentage.coerceIn(0, 100)
        val completed = snapshot.steps.count { it.status == TaskStepStatus.COMPLETED }
        val metrics = CentralTaskStateManager.dashboardMetrics.value
        val overallRate = if (metrics.eligibleCompletedCount > 0) {
            String.format(java.util.Locale.US, " · Rate %.0f%%", metrics.successRatePercent)
        } else {
            ""
        }
        val actionVerify = if (snapshot.totalActionCount > 0) {
            " · ${snapshot.verifiedActionCount}/${snapshot.totalActionCount}✓"
        } else {
            ""
        }
        progressText.text = "$completed/${snapshot.steps.size} steps (${snapshot.progressPercentage}%)$actionVerify$overallRate"
        stepRows.removeAllViews()
        val activeIndex = snapshot.steps.indexOfFirst { it.stepId == snapshot.currentStepId }.coerceAtLeast(0)
        val first = (activeIndex - 2).coerceAtLeast(0)
        snapshot.steps.drop(first).take(4).forEach { step ->
            val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            val active = step.status in setOf(TaskStepStatus.RUNNING, TaskStepStatus.VERIFYING, TaskStepStatus.WAITING_FOR_UI, TaskStepStatus.RECOVERING)
            val marker: View = if (active) {
                ProgressBar(context, null, android.R.attr.progressBarStyleSmall).apply {
                    isIndeterminate = true
                    indeterminateTintList = android.content.res.ColorStateList.valueOf(Color.rgb(205, 210, 218))
                }
            } else TextView(context).apply {
                text = if (step.status == TaskStepStatus.COMPLETED) "✓" else if (step.status in setOf(TaskStepStatus.FAILED, TaskStepStatus.BLOCKED)) "!" else "·"
                setTextColor(if (step.status == TaskStepStatus.COMPLETED) Color.rgb(175, 210, 188) else Color.rgb(165, 171, 181))
                textSize = 10f
                gravity = Gravity.CENTER
            }
            row.addView(marker, LinearLayout.LayoutParams(dp(12), dp(12)))
            row.addView(label(9f, active).apply {
                text = step.title
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                alpha = if (step.status == TaskStepStatus.COMPLETED) 0.72f else 1f
                setPadding(dp(5), 0, 0, 0)
            }, LinearLayout.LayoutParams(0, dp(14), 1f))
            stepRows.addView(row, LinearLayout.LayoutParams(-1, dp(15)))
        }
        updateWindowLayoutIfNeeded()
    }

    private fun renderIdle() {
        latestSnapshot = null
        val voiceState = SessionStateManager.voiceState.value
        setAvatarState(AvatarState.fromVoiceSessionState(voiceState))
        if (avatarMode) {
            pillNeedsSync = true
            return
        }
        pillNeedsSync = false
        val metrics = CentralTaskStateManager.dashboardMetrics.value
        title.text = "JARVIS"
        stepRows.removeAllViews()
        val rateLine = if (metrics.eligibleCompletedCount > 0) {
            String.format(
                java.util.Locale.US,
                "Success Rate: %.1f%% (%d/%d verified)",
                metrics.successRatePercent,
                metrics.verifiedSuccessCount,
                metrics.eligibleCompletedCount
            )
        } else {
            "Ready · Double-tap for task status"
        }
        stepRows.addView(label(9f, false).apply { text = rateLine }, matchWrap())
        progress.visibility = View.GONE
        progressText.text = "Double-tap for status"
        updateWindowLayoutIfNeeded()
    }

    private fun handleOverlayTouch(event: MotionEvent): Boolean {
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                activeHopAnimator?.cancel()
                downRawX = event.rawX
                downRawY = event.rawY
                val location = IntArray(2)
                root.getLocationOnScreen(location)
                startX = location[0]
                startY = location[1]
                dragging = false
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - downRawX
                val dy = event.rawY - downRawY
                if (dragging || kotlin.math.abs(dx) > touchSlop || kotlin.math.abs(dy) > touchSlop) {
                    dragging = true
                    params.gravity = Gravity.TOP or Gravity.LEFT
                    params.x = startX + dx.toInt()
                    params.y = startY + dy.toInt()
                    clampPosition()
                    updateWindowLayoutIfNeeded()
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (dragging) {
                    dragging = false
                    clampPosition()
                    val preferences = JarvisApp.instance.preferences
                    preferences.taskOverlayFreePosition = true
                    preferences.taskOverlayX = params.x
                    preferences.taskOverlayY = params.y
                    return true
                }
                val now = android.os.SystemClock.uptimeMillis()
                if (now - lastTapAt <= 360L) {
                    lastTapAt = 0L
                    toggleAvatarMode()
                    return true
                }
                lastTapAt = now
                // Playful bounce & bubble sound feedback on tap
                triggerHopAnimation(isAutonomous = false)
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                dragging = false
                return false
            }
        }
        return false
    }

    private fun applyEdge(edge: String) {
        currentEdge = edge
        when (edge) {
            "left" -> { params.gravity = Gravity.LEFT or Gravity.CENTER_VERTICAL; params.x = dp(8); params.y = 0 }
            "top" -> { params.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL; params.x = 0; params.y = dp(90) }
            "bottom" -> { params.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL; params.x = 0; params.y = dp(90) }
            else -> { params.gravity = Gravity.RIGHT or Gravity.CENTER_VERTICAL; params.x = dp(8); params.y = 0 }
        }
        updateWindowLayoutIfNeeded()
    }

    private fun toggleAvatarMode() {
        avatarMode = !avatarMode
        if (!avatarMode && pillNeedsSync) {
            val snap = latestSnapshot
            if (snap != null) render(snap) else renderIdle()
        }
        applyMode()
    }

    private fun applyMode() {
        val targetPillVis = if (avatarMode) View.GONE else View.VISIBLE
        if (pill.visibility != targetPillVis) pill.visibility = targetPillVis
        val prefs = JarvisApp.instance.preferences
        val selectedAvatar = prefs.taskOverlayAvatar.ifBlank { prefs.avatarStyle }
        val isHtmlAvatar = isSupportedHtmlAvatar(selectedAvatar)
        val bgScalePercent = OverlayGeometryPolicy.clampBackgroundScale(prefs.backgroundOverlayScalePercent)
        val useLivingOrb = prefs.isLivingOrbOverlayEnabled && !isLivingOrbFailed
        val (livingWdp, livingHdp) = OverlayGeometryPolicy.computeLivingOrbBoxDp(bgScalePercent)
        val compactDp = OverlayGeometryPolicy.computeCompactAvatarBoxDp(bgScalePercent)
        val avatarBoxW = if (useLivingOrb) dp(livingWdp) else dp(compactDp)
        val avatarBoxH = if (useLivingOrb) dp(livingHdp) else avatarBoxW

        dynamicAvatar.useContainerBoundsOnly = true
        dynamicAvatar.avatarScaleFactor = 1.0f

        val wv = avatarWebView
        if (avatarMode) {
            if (useLivingOrb) {
                val orbWv = getOrCreateLivingOrbWebView()
                val showLivingWebViewNow = isLivingOrbReady
                if (showLivingWebViewNow) {
                    if (orbWv.visibility != View.VISIBLE) orbWv.visibility = View.VISIBLE
                    if (!lastLivingOrbResumed) {
                        try {
                            orbWv.onResume()
                            orbWv.resumeTimers()
                        } catch (_: Exception) {}
                        lastLivingOrbResumed = true
                    }
                    val shouldPublishOrb = attached
                    if (shouldPublishOrb && lastLivingOrbVisible != true) {
                        lastLivingOrbVisible = true
                        livingOrbBridge?.setVisible(true, force = true)
                        livingOrbBridge?.pushState(com.jarvis.assistant.orb.LivingOrbCoordinator.controller.stateFlow.value)
                        livingOrbBridge?.pushKnowledgeGraph(com.jarvis.assistant.automation.knowledge.KnowledgeGraphManager.snapshot.value.toJsonString())
                    }
                } else {
                    if (orbWv.visibility != View.INVISIBLE) orbWv.visibility = View.INVISIBLE
                }
                // Suppress native overlay button while 3D Living Orb is selected and initializing (zero button flash!)
                if (dynamicAvatar.visibility != View.GONE) dynamicAvatar.visibility = View.GONE
                if (wv != null && wv.visibility != View.GONE) wv.visibility = View.GONE
                val livingSig = "$avatarBoxW|$avatarBoxH"
                if (lastLivingBoxSig != livingSig) {
                    lastLivingBoxSig = livingSig
                    (orbWv.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                        lp.width = avatarBoxW
                        lp.height = avatarBoxH
                        orbWv.layoutParams = lp
                    }
                    orbWv.requestLayout()
                    if (isLivingOrbReady) {
                        orbWv.post {
                            orbWv.evaluateJavascript("window.dispatchEvent(new Event('resize'));", null)
                        }
                    }
                }
            } else {
                if (livingOrbWebView?.visibility == View.VISIBLE) livingOrbWebView?.visibility = View.GONE
                if (lastLivingOrbVisible != false) {
                    lastLivingOrbVisible = false
                    livingOrbBridge?.setVisible(false)
                }
                if (isHtmlAvatar && isHtmlAvatarReady && !isHtmlAvatarFailed && wv != null) {
                    if (wv.visibility != View.VISIBLE) wv.visibility = View.VISIBLE
                    // Keep DynamicOverlayAvatarView active behind HTML toy for glow, particles, waveform & status badge!
                    val needsEffectsBackdrop = prefs.isParticleAnimationEnabled ||
                        prefs.isAudioWaveformEnabled ||
                        prefs.isShowStatusTextEnabled ||
                        prefs.avatarColorTheme.isNotBlank()
                    dynamicAvatar.backgroundEffectsOnly = true
                    val nextDynVis = if (needsEffectsBackdrop) View.VISIBLE else View.GONE
                    if (dynamicAvatar.visibility != nextDynVis) dynamicAvatar.visibility = nextDynVis
                } else {
                    // Loading or fallback state: show crisp native DynamicOverlayAvatarView with no blank gap
                    dynamicAvatar.backgroundEffectsOnly = false
                    if (dynamicAvatar.visibility != View.VISIBLE) dynamicAvatar.visibility = View.VISIBLE
                    if (wv != null && wv.visibility != View.GONE) wv.visibility = View.GONE
                }
            }
        } else {
            if (dynamicAvatar.visibility != View.GONE) dynamicAvatar.visibility = View.GONE
            if (wv != null && wv.visibility != View.GONE) wv.visibility = View.GONE
            if (livingOrbWebView?.visibility == View.VISIBLE) livingOrbWebView?.visibility = View.GONE
            if (lastLivingOrbVisible != false) {
                lastLivingOrbVisible = false
                livingOrbBridge?.setVisible(false)
            }
        }

        if (lastDynamicBoxPx != avatarBoxW) {
            lastDynamicBoxPx = avatarBoxW
            (dynamicAvatar.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                lp.width = avatarBoxW
                lp.height = avatarBoxW
                dynamicAvatar.layoutParams = lp
            }
        }
        val webPx = (avatarBoxW * 0.84f).toInt().coerceAtLeast(dp(36))
        if (wv != null && lastHtmlBoxPx != webPx) {
            lastHtmlBoxPx = webPx
            (wv.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                lp.width = webPx
                lp.height = webPx
                wv.layoutParams = lp
            }
        }

        syncTouchableFlags()
        val targetW = if (avatarMode) avatarBoxW else minOf(dp(236), context.resources.displayMetrics.widthPixels - dp(16))
        val targetH = if (avatarMode) avatarBoxH else WindowManager.LayoutParams.WRAP_CONTENT
        params.width = targetW
        params.height = targetH
        if (prefs.taskOverlayFreePosition) clampPosition()
        updateWindowLayoutIfNeeded()
    }

    private fun clampPosition() {
        val metrics = context.resources.displayMetrics
        val overlayWidth = root.width.takeIf { it > 0 } ?: params.width.takeIf { it > 0 } ?: dp(88)
        val overlayHeight = root.height.takeIf { it > 0 } ?: params.height.takeIf { it > 0 } ?: dp(88)
        params.gravity = Gravity.TOP or Gravity.LEFT
        params.x = params.x.coerceIn(dp(6), (metrics.widthPixels - overlayWidth - dp(6)).coerceAtLeast(dp(6)))
        val centerX = params.x + overlayWidth / 2f
        val inDynamicIslandZone = centerX > metrics.widthPixels * 0.22f && centerX < metrics.widthPixels * 0.78f
        val safeMinY = if (inDynamicIslandZone) dp(76) else dp(32)
        params.y = params.y.coerceIn(safeMinY, (metrics.heightPixels - overlayHeight - dp(12)).coerceAtLeast(safeMinY))
    }

    private fun label(size: Float, bold: Boolean) = TextView(context).apply {
        setTextColor(Color.rgb(226, 232, 240))
        textSize = size
        if (bold) typeface = android.graphics.Typeface.DEFAULT_BOLD
    }

    private fun matchWrap() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    private fun dp(value: Int) = (value * context.resources.displayMetrics.density).toInt()
}
