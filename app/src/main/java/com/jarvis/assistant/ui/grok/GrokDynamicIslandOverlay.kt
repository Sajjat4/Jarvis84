package com.jarvis.assistant.ui.grok

import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.jarvis.assistant.R
import com.jarvis.assistant.automation.session.AvatarState
import kotlinx.coroutines.launch
import com.jarvis.assistant.automation.session.SessionStateManager
import com.jarvis.assistant.automation.session.VoiceSessionState
import com.jarvis.assistant.ui.home.MainActivity

/**
 * Fixed Native Dynamic Island Overlay anchored directly at the top center
 * below / surrounding the Android front camera punch hole.
 *
 * Implements strict color gating, animated state orb, responsive audio waveform bars,
 * interactive expansion for pause/resume & hangup, and completely removes any
 * floating microphone icon clutter.
 */
class GrokDynamicIslandOverlay(private val context: Context) {
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var attached = false
    private var isExpanded = false
    private var currentColor = Color.parseColor("#00F0FF")
    private var colorAnimator: ValueAnimator? = null
    private var pulseAnimator: ValueAnimator? = null
    private var lastClickAt = 0L

    private fun allowTap(): Boolean {
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastClickAt < 250L) return false
        lastClickAt = now
        return true
    }

    private val collapseRunnable = Runnable {
        if (isExpanded) {
            setExpanded(false)
        }
    }

    private val root = FrameLayout(context).apply {
        setBackgroundColor(Color.TRANSPARENT)
        clipChildren = false
        clipToPadding = false
    }

    // Dynamic Island Jet Black Capsule Background
    private val islandBackground = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(18).toFloat()
        setColor(Color.parseColor("#050811"))
        setStroke(dp(1.8f), currentColor)
    }

    private val islandContainer = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = islandBackground
        elevation = dp(18).toFloat()
    }

    // Left Animated Expressive Avatar (synced with Overlay Avatar Settings)
    private val droidBot = com.jarvis.assistant.ui.agent.DynamicOverlayAvatarView(context).apply {
        isSoundEnabled = false
        suppressStatusBadge = true
        val prefs = com.jarvis.assistant.JarvisApp.instance.preferences
        setAvatarStyle(prefs.taskOverlayAvatar.ifBlank { prefs.avatarStyle })
        layoutParams = LinearLayout.LayoutParams(dp(34), dp(34)).apply {
            marginStart = dp(8)
            marginEnd = dp(6)
        }
    }

    // Hidden State Label (Dynamic Island conveys emotion purely via Droid bot face & colors, NO text labels)
    private val stateLabel = TextView(context).apply {
        visibility = View.GONE
    }

    // Right Mini Audio Waveform Visualizer (3 bars reacting to live speech)
    private val waveBar1 = createWaveBar()
    private val waveBar2 = createWaveBar()
    private val waveBar3 = createWaveBar()

    private val waveContainer = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setLayerType(View.LAYER_TYPE_HARDWARE, null)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(20)).apply {
            marginEnd = dp(10)
        }
        addView(waveBar1)
        addView(waveBar2)
        addView(waveBar3)
    }

    // Expanded Controls Layout
    private val expandedControls = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        visibility = View.GONE
        isClickable = true
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(4)
            marginEnd = dp(8)
        }
    }

    // Compact Screen Share Active Badge
    private val ivScreenShareCompact = ImageView(context).apply {
        layoutParams = LinearLayout.LayoutParams(dp(14), dp(14)).apply {
            marginEnd = dp(4)
        }
        setImageResource(R.drawable.ic_screen_share)
        imageTintList = ColorStateList.valueOf(Color.parseColor("#10B981"))
        visibility = View.GONE
        contentDescription = "Screen share active"
    }

    // Action 1: Pause / Resume
    private val btnPauseResume = ImageView(context).apply {
        layoutParams = LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginEnd = dp(6) }
        setPadding(dp(8), dp(8), dp(8), dp(8))
        background = makeMaterialCircleButton(Color.parseColor("#1E293B"))
        setImageResource(R.drawable.ic_voice_pause)
        imageTintList = ColorStateList.valueOf(Color.WHITE)
        contentDescription = "Pause or resume voice conversation"
        setOnClickListener {
            val paused = SessionStateManager.togglePauseResume()
            updatePauseButtonState(paused)
            resetAutoCollapse()
        }
    }

    // Action 2: Screen Share Toggle (Point 8)
    private val btnScreenShare = ImageView(context).apply {
        layoutParams = LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginEnd = dp(6) }
        setPadding(dp(8), dp(8), dp(8), dp(8))
        background = makeMaterialCircleButton(Color.parseColor("#1E293B"))
        setImageResource(R.drawable.ic_screen_share)
        imageTintList = ColorStateList.valueOf(Color.parseColor("#94A3B8"))
        contentDescription = "Screen Share Toggle"
        setOnClickListener {
            val scm = com.jarvis.assistant.vision.ScreenCaptureManager.getInstance()
            if (scm.isScreenShareActive()) {
                com.jarvis.assistant.background.JarvisConversationService.stopScreenCapture()
                updateScreenShareButtonState(false)
                resetAutoCollapse()
            } else {
                setExpanded(false)
                com.jarvis.assistant.vision.ScreenSharePromptActivity.start(context)
            }
        }
    }

    // Action 2b: Stop Active Automation
    private val btnStopAutomation = ImageView(context).apply {
        layoutParams = LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginEnd = dp(6) }
        setPadding(dp(8), dp(8), dp(8), dp(8))
        background = makeMaterialCircleButton(Color.parseColor("#1E293B"))
        setImageResource(R.drawable.ic_stop_automation)
        imageTintList = ColorStateList.valueOf(Color.parseColor("#F59E0B"))
        contentDescription = "Stop running automation"
        setOnClickListener {
            it.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
            com.jarvis.assistant.background.JarvisConversationService.cancelActiveTaskFromOverlay()
            updateStopAutomationButtonState(false)
            resetAutoCollapse()
        }
    }

    // Action 3: Hang Up
    private val btnHangUp = ImageView(context).apply {
        layoutParams = LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginEnd = dp(6) }
        setPadding(dp(8), dp(8), dp(8), dp(8))
        background = makeMaterialCircleButton(Color.parseColor("#DC2626"))
        setImageResource(R.drawable.ic_voice_hangup)
        imageTintList = ColorStateList.valueOf(Color.WHITE)
        contentDescription = "Hang up voice conversation"
        setOnClickListener {
            SessionStateManager.requestHangUp()
            hide()
        }
    }

    // Action 4: Open App
    private val btnOpenApp = ImageView(context).apply {
        layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
        setPadding(dp(8), dp(8), dp(8), dp(8))
        background = makeMaterialCircleButton(Color.parseColor("#0F172A"))
        setImageResource(R.drawable.ic_voice_expand)
        imageTintList = ColorStateList.valueOf(Color.parseColor("#38BDF8"))
        contentDescription = "Open JARVIS full screen"
        setOnClickListener {
            openMainActivity()
        }
    }

    // WindowManager LayoutParams: Fixed at TOP CENTER, anchored under camera notch
    private val params = WindowManager.LayoutParams(
        dp(146),
        dp(44),
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        x = 0 // Centered
        y = getCameraNotchOffset()
    }

    private val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate)

    init {
        expandedControls.addView(btnPauseResume)
        expandedControls.addView(btnScreenShare)
        expandedControls.addView(btnStopAutomation)
        expandedControls.addView(btnHangUp)
        expandedControls.addView(btnOpenApp)

        islandContainer.addView(droidBot)
        islandContainer.addView(ivScreenShareCompact)
        islandContainer.addView(waveContainer)
        islandContainer.addView(expandedControls)

        root.addView(
            islandContainer,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            )
        )

        islandContainer.setOnClickListener {
            if (!allowTap()) return@setOnClickListener
            droidBot.triggerSpin360()
            toggleExpanded()
        }

        startAmbientPulse()

        scope.launch {
            com.jarvis.assistant.vision.ScreenCaptureManager.getInstance().isSharing.collect { sharing ->
                updateScreenShareButtonState(sharing)
            }
        }
        scope.launch {
            com.jarvis.assistant.automation.agent.AgentTaskEngine.taskState.collect { snapshot ->
                val active = snapshot != null && snapshot.currentStatus in listOf("RUNNING", "VERIFYING_COMPLETION", "WAITING_USER_INPUT")
                updateStopAutomationButtonState(active)
            }
        }
    }

    fun show(): Boolean {
        if (!Settings.canDrawOverlays(context)) return false
        if (attached) {
            refreshAppearance()
            return true
        }

        return try {
            params.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            params.x = 0
            params.y = getCameraNotchOffset()
            windowManager.addView(root, params)
            attached = true
            refreshAppearance()
            updateFromSessionState(SessionStateManager.voiceState.value)
            true
        } catch (_: Exception) {
            attached = false
            false
        }
    }

    fun refreshAppearance() {
        val prefs = com.jarvis.assistant.JarvisApp.instance.preferences
        val selectedStyle = prefs.taskOverlayAvatar.ifBlank { prefs.avatarStyle }
        droidBot.setAvatarStyle(selectedStyle)
        droidBot.colorTheme = prefs.avatarColorTheme
        droidBot.reduceMotion = prefs.isReduceMotionEnabled
        droidBot.invalidate()
        applyExpandedView(isExpanded)
    }

    fun hide() {
        if (attached) {
            try {
                mainHandler.removeCallbacks(collapseRunnable)
                windowManager.removeView(root)
            } catch (_: Exception) {}
            attached = false
            isExpanded = false
            applyExpandedView(false)
        }
    }

    fun isShowing(): Boolean = attached

    fun updateFromSessionState(state: VoiceSessionState) {
        val avatarState = AvatarState.fromVoiceSessionState(state)
        updateFromAvatarState(avatarState, state == VoiceSessionState.PAUSED)
    }

    fun updateFromAvatarState(avatarState: AvatarState, isPausedOverride: Boolean? = null) {
        val isPaused = isPausedOverride ?: (avatarState == AvatarState.PAUSED)
        updatePauseButtonState(isPaused)

        // Droid Bot LED face, color theme & emotion update
        val prefs = com.jarvis.assistant.JarvisApp.instance.preferences
        droidBot.reduceMotion = prefs.isReduceMotionEnabled
        droidBot.colorTheme = prefs.avatarColorTheme
        droidBot.updateState(avatarState)

        // Trigger SoundPool micro-interaction based on state
        val grokBotState = GrokBotDrawingEngine.GrokBotState.fromAvatarState(avatarState)
        GrokBotSoundManager.getInstance(context).playSoundForState(grokBotState)

        // Strict Dynamic Island Color Gating matching Droid emotion
        val targetColor = when (avatarState) {
            AvatarState.SUCCESS -> Color.parseColor("#10B981") // Emerald Green
            AvatarState.FAILED -> Color.parseColor("#EF4444")  // Crimson Red
            AvatarState.SPEAKING -> Color.parseColor("#00FF66")// Neon Green
            AvatarState.LISTENING -> Color.parseColor("#00F0FF")// Electric Cyan
            AvatarState.THINKING, AvatarState.EXECUTING, AvatarState.VERIFYING -> Color.parseColor("#A855F7") // Cyber Purple
            AvatarState.PAUSED -> Color.parseColor("#F59E0B")  // Amber
            else -> Color.parseColor("#00D4FF")                // Calm Blue
        }
        animateBorderColor(targetColor)
    }

    fun updateAudioLevel(level: Float) {
        if (!attached) return
        val clamped = level.coerceIn(0f, 1f)

        // GPU-composited waveform bar scaling (zero measure/layout passes per audio frame)
        if (waveContainer.visibility == View.VISIBLE) {
            waveBar1.scaleY = ((4f + clamped * 12f) / 20f).coerceIn(0.20f, 1.0f)
            waveBar2.scaleY = ((4f + clamped * 16f) / 20f).coerceIn(0.20f, 1.0f)
            waveBar3.scaleY = ((4f + clamped * 10f) / 20f).coerceIn(0.20f, 1.0f)
        }

        droidBot.audioLevel = clamped
    }

    private fun toggleExpanded() {
        setExpanded(!isExpanded)
    }

    private fun setExpanded(expanded: Boolean) {
        if (isExpanded == expanded) return
        isExpanded = expanded
        applyExpandedView(expanded)

        mainHandler.removeCallbacks(collapseRunnable)
        if (isExpanded) {
            mainHandler.postDelayed(collapseRunnable, 6500L) // Auto collapse
        }
    }

    private fun resetAutoCollapse() {
        mainHandler.removeCallbacks(collapseRunnable)
        if (isExpanded) {
            mainHandler.postDelayed(collapseRunnable, 6500L)
        }
    }

    private fun applyExpandedView(expanded: Boolean) {
        val prefs = com.jarvis.assistant.JarvisApp.instance.preferences
        val maxAvailableWidth = (context.resources.displayMetrics.widthPixels - dp(20)).coerceAtLeast(dp(220))
        val compactWidthDp = prefs.dynamicIslandWidthDp.coerceIn(116, 260)
        val compactHeightDp = prefs.dynamicIslandHeightDp.coerceIn(36, 72)

        if (expanded) {
            expandedControls.visibility = View.VISIBLE
            waveContainer.visibility = View.GONE
            params.width = minOf(dp(maxOf(328, compactWidthDp)), maxAvailableWidth)
            params.height = dp(maxOf(52, compactHeightDp + 6))
            islandBackground.cornerRadius = dp(params.height / (2f * context.resources.displayMetrics.density)).toFloat()
            val avatarSizePx = dp((compactHeightDp - 4).coerceIn(30, 56))
            droidBot.layoutParams = (droidBot.layoutParams as LinearLayout.LayoutParams).apply {
                width = avatarSizePx
                height = avatarSizePx
                marginStart = dp(10)
                marginEnd = dp(8)
            }
        } else {
            expandedControls.visibility = View.GONE
            waveContainer.visibility = View.VISIBLE
            params.width = minOf(dp(compactWidthDp), maxAvailableWidth)
            params.height = dp(compactHeightDp)
            islandBackground.cornerRadius = dp(compactHeightDp / 2f).toFloat()
            val avatarSizePx = dp((compactHeightDp - 8).coerceIn(26, 56))
            droidBot.layoutParams = (droidBot.layoutParams as LinearLayout.LayoutParams).apply {
                width = avatarSizePx
                height = avatarSizePx
                marginStart = dp(8)
                marginEnd = dp(6)
            }
        }

        try {
            if (attached) {
                params.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                params.x = 0
                params.y = getCameraNotchOffset()
                windowManager.updateViewLayout(root, params)
            }
        } catch (_: Exception) {}
    }

    private fun animateBorderColor(targetColor: Int) {
        if (currentColor == targetColor) return
        colorAnimator?.cancel()
        val animator = ValueAnimator.ofObject(ArgbEvaluator(), currentColor, targetColor).apply {
            duration = 260L
            interpolator = DecelerateInterpolator()
            addUpdateListener { va ->
                val c = va.animatedValue as Int
                currentColor = c
                islandBackground.setStroke(dp(1.8f), c)
                waveBar1.backgroundTintList = ColorStateList.valueOf(c)
                waveBar2.backgroundTintList = ColorStateList.valueOf(c)
                waveBar3.backgroundTintList = ColorStateList.valueOf(c)
            }
        }
        colorAnimator = animator
        animator.start()
    }

    private fun startAmbientPulse() {
        // GrokBotCanvasView handles its internal 60 FPS physics-based continuous pulsing
    }

    private fun updatePauseButtonState(isPaused: Boolean) {
        if (isPaused) {
            btnPauseResume.setImageResource(R.drawable.ic_voice_play)
            btnPauseResume.imageTintList = ColorStateList.valueOf(Color.parseColor("#00E676"))
        } else {
            btnPauseResume.setImageResource(R.drawable.ic_voice_pause)
            btnPauseResume.imageTintList = ColorStateList.valueOf(Color.WHITE)
        }
    }

    private fun updateScreenShareButtonState(isSharing: Boolean) {
        if (isSharing) {
            btnScreenShare.background = makeMaterialCircleButton(Color.parseColor("#059669"))
            btnScreenShare.imageTintList = ColorStateList.valueOf(Color.WHITE)
            ivScreenShareCompact.visibility = View.VISIBLE
        } else {
            btnScreenShare.background = makeMaterialCircleButton(Color.parseColor("#1E293B"))
            btnScreenShare.imageTintList = ColorStateList.valueOf(Color.parseColor("#94A3B8"))
            ivScreenShareCompact.visibility = View.GONE
        }
    }

    private fun updateStopAutomationButtonState(isActive: Boolean) {
        if (isActive) {
            btnStopAutomation.background = makeMaterialCircleButton(Color.parseColor("#D97706"))
            btnStopAutomation.imageTintList = ColorStateList.valueOf(Color.WHITE)
        } else {
            btnStopAutomation.background = makeMaterialCircleButton(Color.parseColor("#1E293B"))
            btnStopAutomation.imageTintList = ColorStateList.valueOf(Color.parseColor("#94A3B8"))
        }
    }

    private fun openMainActivity() {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
        }
        context.startActivity(intent)
        setExpanded(false)
    }

    private fun createWaveBar(): View {
        val barHeightPx = dp(20f)
        return View(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(2.4f), barHeightPx).apply {
                marginStart = dp(1.8f)
                marginEnd = dp(1.8f)
            }
            pivotY = barHeightPx * 0.5f
            scaleY = 0.25f
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(2f).toFloat()
                setColor(currentColor)
            }
        }
    }

    private fun makeMaterialCircleButton(color: Int): RippleDrawable {
        val shape = GradientDrawable().apply {
            this.shape = GradientDrawable.OVAL
            setColor(color)
        }
        return RippleDrawable(ColorStateList.valueOf(Color.argb(80, 255, 255, 255)), shape, null)
    }

    /**
     * Resolves the top offset so the Dynamic Island fits seamlessly under / surrounding
     * the camera punch hole cutout at the top of the display.
     */
    private fun getCameraNotchOffset(): Int {
        var statusBarHeight = 0
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            try {
                val insets = windowManager.currentWindowMetrics.windowInsets
                    .getInsetsIgnoringVisibility(android.view.WindowInsets.Type.statusBars())
                statusBarHeight = insets.top
            } catch (_: Exception) {}
        }
        if (statusBarHeight <= 0) {
            statusBarHeight = dp(24)
        }
        // Anchored comfortably at the top camera punch hole line
        return (statusBarHeight / 3).coerceAtLeast(dp(10))
    }

    private fun dp(value: Number): Int = (value.toFloat() * context.resources.displayMetrics.density).toInt()
}
