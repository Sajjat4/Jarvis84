package com.jarvis.assistant.ui.agent

import android.animation.AnimatorSet
import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.content.ComponentCallbacks
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.res.ResourcesCompat
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.R
import com.jarvis.assistant.automation.knowledge.KnowledgeGraphController
import com.jarvis.assistant.automation.knowledge.LivingOrbState
import com.jarvis.assistant.automation.knowledge.SourceNode
import com.jarvis.assistant.automation.session.AvatarState
import com.jarvis.assistant.automation.session.SessionStateManager
import com.jarvis.assistant.automation.session.VoiceSessionState
import com.jarvis.assistant.automation.state.CentralTaskState
import com.jarvis.assistant.automation.state.CentralTaskStateManager
import com.jarvis.assistant.automation.state.TaskExecutionState
import com.jarvis.assistant.ui.home.MainActivity

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.math.sin

/**
 * WindowManager-based Fixed Dynamic Island Voice Controller.
 * Anchored permanently at the TOP CENTER of the display, aligned directly
 * below the Android front camera punch hole cutout.
 */
class FloatingVoiceController(private val context: Context) {
    companion object {
        @Volatile
        private var activeRef: java.lang.ref.WeakReference<FloatingVoiceController>? = null

        fun setAutomationPassThrough(active: Boolean) {
            activeRef?.get()?.applyAutomationPassThrough(active)
        }

        fun resetPassThrough() {
            activeRef?.get()?.forceResetPassThrough()
        }

        fun forceHideActive() {
            activeRef?.get()?.hide()
        }

        fun hasActiveOverlay(): Boolean = activeRef?.get()?.attached == true

        fun pulseForHighlight() {
            activeRef?.get()?.triggerStartingOrMarkingPulse()
        }

        /**
         * Returns the live screen center (0..1000 normalized) of the Dynamic Island's 60 FPS Orb
         * so highlighter tethers & node cursors emerge directly from the visible Orb.
         */
        fun getOrbScreenNormalizedCenter(context: Context): Pair<Float, Float>? {
            val ctrl = activeRef?.get() ?: return null
            if (!ctrl.attached) return null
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
                val targetView = if (ctrl.livingParticleOrb.width > 0 && ctrl.livingParticleOrb.height > 0) {
                    ctrl.livingParticleOrb
                } else {
                    ctrl.root
                }
                targetView.getLocationOnScreen(loc)
                val w = targetView.width.takeIf { it > 0 } ?: return null
                val h = targetView.height.takeIf { it > 0 } ?: return null
                val cx = ((loc[0] + w * 0.5f) / realW) * 1000f
                val cy = ((loc[1] + h * 0.5f) / realH) * 1000f
                cx.coerceIn(30f, 970f) to cy.coerceIn(12f, 970f)
            } catch (_: Exception) {
                null
            }
        }

        fun getOrbRawCenterPx(context: Context): Pair<Float, Float>? {
            val ctrl = activeRef?.get() ?: return null
            if (!ctrl.attached) return null
            return try {
                val loc = IntArray(2)
                val targetView = if (ctrl.livingParticleOrb.width > 0 && ctrl.livingParticleOrb.height > 0) {
                    ctrl.livingParticleOrb
                } else {
                    ctrl.root
                }
                targetView.getLocationOnScreen(loc)
                val w = targetView.width.takeIf { it > 0 } ?: return null
                val h = targetView.height.takeIf { it > 0 } ?: return null
                (loc[0] + w * 0.5f) to (loc[1] + h * 0.5f)
            } catch (_: Exception) {
                null
            }
        }
    }

    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var attached = false
    private var isExpanded = false
    private var automationPassThrough = false
    private var automationPassThroughDepth = 0
    private var currentColor = Color.parseColor("#38BDF8")
    private var currentBaseAccentColor = Color.parseColor("#38BDF8")
    private var currentBgColor = DynamicIslandVisualPolicy.COLOR_OLED_BLACK
    private var colorAnimator: ValueAnimator? = null
    private var bgColorAnimator: ValueAnimator? = null
    private var sizeAnimator: ValueAnimator? = null
    private var pulseAnimator: ValueAnimator? = null
    private var observerScope: CoroutineScope? = null
    private var lastActionClickAt = 0L
    private var lastAppliedExpanded: Boolean? = null
    private var lastTargetWidth = -1
    private var lastTargetHeight = -1
    private var configCallbacksRegistered = false

    private val configCallbacks = object : ComponentCallbacks {
        override fun onConfigurationChanged(newConfig: Configuration) {
            mainHandler.post {
                if (!attached) return@post
                lastAppliedExpanded = null
                lastTargetWidth = -1
                lastTargetHeight = -1
                applyExpandedView(isExpanded)
            }
        }

        override fun onLowMemory() = Unit
    }

    private val jakartaTypeface: Typeface by lazy {
        try {
            ResourcesCompat.getFont(context, R.font.noto_sans_bengali)
                ?: ResourcesCompat.getFont(context, R.font.plus_jakarta_sans)
                ?: Typeface.SANS_SERIF
        } catch (_: Exception) {
            Typeface.SANS_SERIF
        }
    }
    private val jakartaBoldTypeface: Typeface by lazy {
        Typeface.create(jakartaTypeface, Typeface.BOLD)
    }

    private fun allowActionClick(): Boolean {
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastActionClickAt < 120L) return false
        lastActionClickAt = now
        return true
    }

    private val autoCollapseRunnable = Runnable {
        if (isExpanded) {
            setExpanded(false)
        }
    }

    private val root = FrameLayout(context).apply {
        setBackgroundColor(Color.TRANSPARENT)
        clipChildren = false
        clipToPadding = false
    }

    private fun specularRimColor(accent: Int): Int {
        val r = ((Color.red(accent) * 0.55f) + (255 * 0.45f)).toInt().coerceIn(0, 255)
        val g = ((Color.green(accent) * 0.55f) + (255 * 0.45f)).toInt().coerceIn(0, 255)
        val b = ((Color.blue(accent) * 0.55f) + (255 * 0.45f)).toInt().coerceIn(0, 255)
        return Color.argb(170, r, g, b)
    }

    // Apple Dynamic Island Capsule Background (OLED Jet Black with refined translucent specular stroke)
    private val islandBackground = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(25).toFloat()
        setColor(Color.parseColor("#000000"))
        setStroke(dp(1.2f), specularRimColor(currentColor))
    }

    // Master Container
    private val islandContainer = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        background = islandBackground
        elevation = dp(20).toFloat()
        setPadding(dp(12), dp(6), dp(12), dp(8))
    }

    // Top Row: Avatar Badge + State Dot + Label + Waveform
    private val topRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(44)
        )
    }

    // 60 FPS 3D Particle Living Orb inside the Dynamic Island Voice Controller
    private val livingParticleOrb = ParticleOrbView(context).apply {
        contentDescription = context.getString(R.string.desc_smart_pointer)
        layoutParams = LinearLayout.LayoutParams(dp(38), dp(38)).apply {
            marginStart = dp(1)
            marginEnd = dp(8)
        }
    }

    // Compact Task Status Pill shown when an automation task is active or in terminal hold
    private val tvCompactTaskStatus = TextView(context).apply {
        text = ""
        textSize = 11f
        typeface = jakartaBoldTypeface
        letterSpacing = 0.01f
        setTextColor(Color.parseColor("#F1F5F9"))
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
        visibility = View.GONE
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f).apply {
            marginEnd = dp(6)
        }
    }

    // Expanding Spacer
    private val centerSpacer = View(context).apply {
        layoutParams = LinearLayout.LayoutParams(0, dp(1), 1.0f)
    }

    // Compact Screen Share Active Badge
    private val ivScreenShareCompact = ImageView(context).apply {
        layoutParams = LinearLayout.LayoutParams(dp(14), dp(14)).apply {
            marginEnd = dp(5)
        }
        setImageResource(R.drawable.ic_screen_share)
        imageTintList = ColorStateList.valueOf(Color.parseColor("#10B981"))
        visibility = View.GONE
        contentDescription = context.getString(R.string.island_sharing)
    }

    // Right Multi-Bar Audio Waveform (5 reactive bars)
    private val waveBars = (1..5).map { createWaveBar() }

    private val waveContainer = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setLayerType(View.LAYER_TYPE_HARDWARE, null)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(16)).apply {
            marginEnd = dp(6)
        }
        waveBars.forEach { addView(it) }
    }

    // Expanded Controls Section
    private val expandedSection = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        visibility = View.VISIBLE
        isClickable = true
        layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        )
    }

    // Responsive scrollable drawer wrapper so landscape / fullscreen / small screens never clip buttons
    private val expandedScrollContainer = ScrollView(context).apply {
        visibility = View.GONE
        isFillViewport = false
        isVerticalScrollBarEnabled = false
        overScrollMode = View.OVER_SCROLL_NEVER
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            0,
            1.0f
        ).apply {
            topMargin = dp(4)
        }
        addView(expandedSection)
    }

    // Expanded Task Details Card Section (Frosted dark surface)
    private val taskDetailCard = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        visibility = View.GONE
        setPadding(dp(10), dp(8), dp(10), dp(8))
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(16).toFloat()
            setColor(Color.parseColor("#12141B"))
            setStroke(dp(1), Color.parseColor("#262A36"))
        }
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            bottomMargin = dp(8)
        }
    }

    private val tvExpandedTaskHeader = TextView(context).apply {
        textSize = 11.5f
        typeface = jakartaBoldTypeface
        setTextColor(Color.parseColor("#F8FAFC"))
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
    }

    private val tvExpandedTaskMeta = TextView(context).apply {
        textSize = 10f
        typeface = jakartaTypeface
        setTextColor(Color.parseColor("#A1A8B8"))
        maxLines = 2
        ellipsize = android.text.TextUtils.TruncateAt.END
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(3) }
    }

    private val expandedTaskProgressBar = android.widget.ProgressBar(
        context,
        null,
        android.R.attr.progressBarStyleHorizontal
    ).apply {
        max = 100
        progress = 0
        progressTintList = ColorStateList.valueOf(Color.parseColor("#38BDF8"))
        progressBackgroundTintList = ColorStateList.valueOf(Color.parseColor("#222734"))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(3.5f)
        ).apply { topMargin = dp(6) }
    }

    // Compact Knowledge Graph Node Indicator inside Expanded Island (data-driven, max 12 active nodes)
    private val tvExpandedKnowledgeLine = TextView(context).apply {
        text = ""
        textSize = 10f
        typeface = jakartaTypeface
        setTextColor(Color.parseColor("#93C5FD"))
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
        visibility = View.GONE
        setPadding(dp(8), dp(4), dp(8), dp(4))
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(10).toFloat()
            setColor(Color.parseColor("#131B2E"))
            setStroke(dp(0.8f), Color.parseColor("#2A3B63"))
        }
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            bottomMargin = dp(6)
        }
    }

    // Subtle hairline divider between top row and actions
    private val expandedDivider = View(context).apply {
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(0.75f)).apply {
            bottomMargin = dp(7)
        }
        setBackgroundColor(Color.parseColor("#232836"))
    }

    // Action Buttons 2-Row Grid (3x2 layout, >=48dp touch targets per button)
    private val actionButtonsRowTop = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            bottomMargin = dp(8)
        }
    }

    private val actionButtonsRowBottom = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
    }

    private fun makeGlassActionTileBackground(strokeHex: String = "#1F2937"): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(14).toFloat()
            setColor(Color.parseColor("#0D121D"))
            setStroke(dp(0.8f), Color.parseColor(strokeHex))
        }

    private fun makeTileLabel(initialText: String, colorHex: String = "#CBD5E1"): TextView =
        TextView(context).apply {
            text = initialText
            textSize = 9.5f
            typeface = jakartaTypeface
            setTextColor(Color.parseColor(colorHex))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
            isClickable = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(4)
            }
        }

    private fun buildActionTile(
        iconView: ImageView,
        labelView: TextView,
        desc: String,
        strokeHex: String = "#1F2937",
        marginEndDp: Int = 6
    ): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        minimumWidth = dp(48)
        minimumHeight = dp(62)
        setPadding(dp(4), dp(6), dp(4), dp(6))
        background = makeGlassActionTileBackground(strokeHex)
        contentDescription = desc
        layoutParams = LinearLayout.LayoutParams(0, dp(62), 1.0f).apply {
            if (marginEndDp > 0) marginEnd = dp(marginEndDp)
        }
        addView(iconView)
        addView(labelView)
    }

    // Button 1: Pause / Resume
    private val btnPauseResumeIcon = ImageView(context).apply {
        layoutParams = LinearLayout.LayoutParams(dp(34), dp(34))
        setPadding(dp(8), dp(8), dp(8), dp(8))
        background = makeAppleGlassCircleButton(accentColor = Color.WHITE, active = false)
        setImageResource(R.drawable.ic_voice_pause)
        imageTintList = ColorStateList.valueOf(Color.WHITE)
        contentDescription = context.getString(R.string.island_pause)
    }
    private val tvPauseLabel = makeTileLabel(context.getString(R.string.island_pause))
    private val pauseButtonGroup = buildActionTile(
        iconView = btnPauseResumeIcon,
        labelView = tvPauseLabel,
        desc = context.getString(R.string.island_pause)
    ).apply {
        setOnClickListener {
            if (!allowActionClick()) return@setOnClickListener
            it.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
            val paused = SessionStateManager.togglePauseResume()
            updatePauseButtonState(paused)
            resetAutoCollapse()
        }
    }

    // Button 2: Screen Share Toggle
    private val btnScreenShareIcon = ImageView(context).apply {
        layoutParams = LinearLayout.LayoutParams(dp(34), dp(34))
        setPadding(dp(8), dp(8), dp(8), dp(8))
        background = makeAppleGlassCircleButton(accentColor = Color.parseColor("#38BDF8"), active = false)
        setImageResource(R.drawable.ic_screen_share)
        imageTintList = ColorStateList.valueOf(Color.parseColor("#E2E8F0"))
        contentDescription = context.getString(R.string.island_screen_share)
    }
    private val tvScreenShareLabel = makeTileLabel(context.getString(R.string.island_screen_share))
    private val screenShareButtonGroup = buildActionTile(
        iconView = btnScreenShareIcon,
        labelView = tvScreenShareLabel,
        desc = context.getString(R.string.island_screen_share)
    ).apply {
        setOnClickListener {
            if (!allowActionClick()) return@setOnClickListener
            it.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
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

    // Button 3: Vision Camera
    private val btnCameraGlass = ImageView(context).apply {
        layoutParams = LinearLayout.LayoutParams(dp(34), dp(34))
        setPadding(dp(8), dp(8), dp(8), dp(8))
        background = makeAppleGlassCircleButton(accentColor = Color.parseColor("#38BDF8"), active = false)
        setImageResource(R.drawable.ic_camera)
        imageTintList = ColorStateList.valueOf(Color.parseColor("#38BDF8"))
        contentDescription = context.getString(R.string.desc_vision_camera)
    }
    private val tvCameraLabel = makeTileLabel("Camera", "#93C5FD")
    private val cameraButtonGroup = buildActionTile(
        iconView = btnCameraGlass,
        labelView = tvCameraLabel,
        desc = context.getString(R.string.desc_vision_camera),
        marginEndDp = 0
    ).apply {
        setOnClickListener {
            if (!allowActionClick()) return@setOnClickListener
            it.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
            setExpanded(false)
            com.jarvis.assistant.vision.camera.VisionCameraActivity.start(context)
        }
    }

    // Button 4: Stop Active Automation
    private val btnStopAutoIcon = ImageView(context).apply {
        layoutParams = LinearLayout.LayoutParams(dp(34), dp(34))
        setPadding(dp(8), dp(8), dp(8), dp(8))
        background = makeAppleGlassCircleButton(accentColor = Color.parseColor("#F59E0B"), active = false)
        setImageResource(R.drawable.ic_stop_automation)
        imageTintList = ColorStateList.valueOf(Color.parseColor("#F59E0B"))
        contentDescription = context.getString(R.string.island_stop_auto)
    }
    private val tvStopAutoLabel = makeTileLabel(context.getString(R.string.island_stop_auto), "#FCD34D")
    private val stopAutomationButtonGroup = buildActionTile(
        iconView = btnStopAutoIcon,
        labelView = tvStopAutoLabel,
        desc = context.getString(R.string.island_stop_auto)
    ).apply {
        alpha = 0.45f
        isEnabled = false
        setOnClickListener {
            if (!allowActionClick()) return@setOnClickListener
            it.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
            com.jarvis.assistant.background.JarvisConversationService.cancelActiveTaskFromOverlay()
            updateStopAutomationState(false)
            resetAutoCollapse()
        }
    }

    // Button 5: Open JARVIS
    private val btnMoreIcon = ImageView(context).apply {
        layoutParams = LinearLayout.LayoutParams(dp(34), dp(34))
        setPadding(dp(8), dp(8), dp(8), dp(8))
        background = makeAppleGlassCircleButton(accentColor = Color.WHITE, active = false)
        setImageResource(R.drawable.ic_more_dots)
        imageTintList = ColorStateList.valueOf(Color.WHITE)
        contentDescription = context.getString(R.string.island_more)
    }
    private val tvMoreLabel = makeTileLabel(context.getString(R.string.island_more))
    private val moreButtonGroup = buildActionTile(
        iconView = btnMoreIcon,
        labelView = tvMoreLabel,
        desc = context.getString(R.string.island_more)
    ).apply {
        setOnClickListener {
            if (!allowActionClick()) return@setOnClickListener
            openMainActivity()
        }
    }

    // Button 6: End Conversation
    private val btnEndIcon = ImageView(context).apply {
        layoutParams = LinearLayout.LayoutParams(dp(34), dp(34))
        setPadding(dp(8), dp(8), dp(8), dp(8))
        background = makeAppleGlassCircleButton(accentColor = Color.parseColor("#EF4444"), active = true)
        setImageResource(R.drawable.ic_voice_hangup)
        imageTintList = ColorStateList.valueOf(Color.WHITE)
        contentDescription = context.getString(R.string.island_end_call)
    }
    private val tvEndLabel = makeTileLabel(context.getString(R.string.island_end_call), "#FCA5A5")
    private val endButtonGroup = buildActionTile(
        iconView = btnEndIcon,
        labelView = tvEndLabel,
        desc = context.getString(R.string.island_end_call),
        strokeHex = "#4C1D24",
        marginEndDp = 0
    ).apply {
        setOnClickListener {
            if (!allowActionClick()) return@setOnClickListener
            it.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            SessionStateManager.requestHangUp()
            hide()
        }
    }

    // Subtitle Footer kept hidden for clean icon-only Apple glass layout
    private val tvFooterSubtitle = TextView(context).apply {
        text = ""
        textSize = 9f
        typeface = jakartaTypeface
        visibility = View.GONE
        layoutParams = LinearLayout.LayoutParams(0, 0)
    }

    // WindowManager LayoutParams: Strictly locked at TOP CENTER, aligned below the camera
    private val params = WindowManager.LayoutParams(
        dp(JarvisApp.instance.preferences.dynamicIslandWidthDp),
        dp(JarvisApp.instance.preferences.dynamicIslandHeightDp),
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        x = 0
        y = getTopCameraCutoutOffset()
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
    }

    init {
        // Assemble Top Row (60 FPS Living Particle Orb + compact task status + spacer + share badge + reactive waveform)
        topRow.addView(livingParticleOrb)
        topRow.addView(tvCompactTaskStatus)
        topRow.addView(centerSpacer)
        topRow.addView(ivScreenShareCompact)
        topRow.addView(waveContainer)

        // Assemble Task Detail Card
        taskDetailCard.addView(tvExpandedTaskHeader)
        taskDetailCard.addView(tvExpandedTaskMeta)
        taskDetailCard.addView(expandedTaskProgressBar)

        // Assemble 2-Row Expanded Actions (3x2 balanced grid)
        actionButtonsRowTop.addView(pauseButtonGroup)
        actionButtonsRowTop.addView(screenShareButtonGroup)
        actionButtonsRowTop.addView(cameraButtonGroup)

        actionButtonsRowBottom.addView(stopAutomationButtonGroup)
        actionButtonsRowBottom.addView(moreButtonGroup)
        actionButtonsRowBottom.addView(endButtonGroup)

        expandedSection.addView(expandedDivider)
        expandedSection.addView(tvExpandedKnowledgeLine)
        expandedSection.addView(taskDetailCard)
        expandedSection.addView(actionButtonsRowTop)
        expandedSection.addView(actionButtonsRowBottom)
        expandedSection.addView(tvFooterSubtitle)

        // Assemble Island Container
        islandContainer.addView(topRow)
        islandContainer.addView(expandedScrollContainer)

        root.addView(
            islandContainer,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            )
        )

        // Tap anywhere on the compact top capsule (orb or status bar) to toggle expansion cleanly in-place
        val onToggleExpandClick = View.OnClickListener {
            if (!allowActionClick()) return@OnClickListener
            livingParticleOrb.triggerSpin360()
            livingParticleOrb.triggerRippleWave()
            toggleExpanded()
        }
        tvCompactTaskStatus.isClickable = false
        centerSpacer.isClickable = false
        ivScreenShareCompact.isClickable = false
        waveContainer.isClickable = false
        livingParticleOrb.setOnClickListener(onToggleExpandClick)
        topRow.setOnClickListener(onToggleExpandClick)
        islandContainer.setOnClickListener {
            if (!isExpanded) {
                onToggleExpandClick.onClick(it)
            }
        }

        // Click and Hold (Long Press): Hang up voice session or open AI app with haptic feedback
        val onHoldListener = View.OnLongClickListener {
            it.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            val currentState = SessionStateManager.voiceState.value
            if (currentState != VoiceSessionState.IDLE && currentState != VoiceSessionState.ENDED) {
                SessionStateManager.requestHangUp()
                hide()
            } else {
                openMainActivity()
            }
            true
        }
        topRow.setOnLongClickListener(onHoldListener)
        livingParticleOrb.setOnLongClickListener(onHoldListener)

        startAmbientPulse()
    }

    fun show(): Boolean {
        if (!Settings.canDrawOverlays(context)) return false
        if (attached && (root.parent == null || !root.isAttachedToWindow)) {
            attached = false
        }
        if (attached) {
            root.animate().cancel()
            root.alpha = 1f
            root.scaleX = 1f
            root.scaleY = 1f
            if (root.visibility != View.VISIBLE) {
                root.visibility = View.VISIBLE
            }
            refreshAppearance()
            applyNetworkErrorStylingIfNeeded()
            return true
        }

        return try {
            if (root.parent != null) {
                try { windowManager.removeViewImmediate(root) } catch (_: Exception) {
                    try { windowManager.removeView(root) } catch (_: Exception) {}
                }
            }
            root.animate().cancel()
            root.alpha = 1f
            root.scaleX = 1f
            root.scaleY = 1f
            activeRef = java.lang.ref.WeakReference(this)
            lastAppliedExpanded = null
            lastTargetWidth = -1
            lastTargetHeight = -1
            root.visibility = View.VISIBLE
            applyExpandedView(isExpanded)
            params.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            params.x = 0
            params.y = getTopCameraCutoutOffset()
            windowManager.addView(root, params)
            attached = true
            pushOrbOriginToTeachingCoordinator()
            registerConfigCallbacks()
            refreshAppearance()
            startObservers()
            updateState(SessionStateManager.voiceState.value)
            updateLivingOrbState(SessionStateManager.livingOrbState.value)
            renderKnowledgeContext(KnowledgeGraphController.activeNodes.value)
            applyNetworkErrorStylingIfNeeded()
            // Crisp Dynamic Island entrance & starting-mode pulse whenever attached directly
            if (!JarvisApp.instance.preferences.isReduceMotionEnabled) {
                root.alpha = 0f
                root.scaleX = 0.86f
                root.scaleY = 0.86f
                root.animate()
                    .alpha(1f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(240L)
                    .setInterpolator(PathInterpolator(0.22f, 1f, 0.36f, 1f))
                    .start()
                livingParticleOrb.triggerRippleWave()
            }
            true
        } catch (e: Exception) {
            android.util.Log.w("FloatingVoiceController", "Failed to show Dynamic Island overlay: ${e.message}")
            com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logError(
                action = "dynamic_island_attach_failed",
                detail = e.message ?: "WindowManager.addView failed"
            )
            attached = false
            false
        }
    }

    private fun registerConfigCallbacks() {
        if (!configCallbacksRegistered) {
            runCatching {
                context.applicationContext.registerComponentCallbacks(configCallbacks)
                configCallbacksRegistered = true
            }
        }
    }

    private fun unregisterConfigCallbacks() {
        if (configCallbacksRegistered) {
            runCatching {
                context.applicationContext.unregisterComponentCallbacks(configCallbacks)
            }
            configCallbacksRegistered = false
        }
    }

    private val passThroughWatchdogRunnable = Runnable {
        if (automationPassThroughDepth > 0 || automationPassThrough) {
            android.util.Log.w("FloatingVoiceController", "Pass-through watchdog resetting stuck FLAG_NOT_TOUCHABLE (depth=$automationPassThroughDepth)")
            forceResetPassThrough()
        }
    }

    fun forceResetPassThrough() {
        val block = {
            mainHandler.removeCallbacks(passThroughWatchdogRunnable)
            mainHandler.removeCallbacks(passThroughWatchdogRunnable)
        automationPassThroughDepth = 0
            automationPassThrough = false
            val baseFlags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
            if (params.flags != baseFlags) {
                params.flags = baseFlags
                if (attached) {
                    try { windowManager.updateViewLayout(root, params) } catch (_: Exception) {}
                }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    fun applyAutomationPassThrough(active: Boolean) {
        val applyBlock = {
            if (active) {
                automationPassThroughDepth++
                mainHandler.removeCallbacks(passThroughWatchdogRunnable)
                mainHandler.postDelayed(passThroughWatchdogRunnable, 6_000L)
            } else {
                automationPassThroughDepth = (automationPassThroughDepth - 1).coerceAtLeast(0)
                if (automationPassThroughDepth == 0) {
                    mainHandler.removeCallbacks(passThroughWatchdogRunnable)
                }
            }
            val effectiveActive = automationPassThroughDepth > 0
            automationPassThrough = effectiveActive
            if (effectiveActive && isExpanded) {
                setExpanded(false)
            }
            val baseFlags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
            val nextFlags = if (effectiveActive) baseFlags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE else baseFlags
            if (params.flags != nextFlags) {
                params.flags = nextFlags
                if (attached) {
                    try { windowManager.updateViewLayout(root, params) } catch (_: Exception) {}
                }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            applyBlock()
        } else {
            mainHandler.post(applyBlock)
        }
    }

    fun refreshAppearance() {
        val prefs = JarvisApp.instance.preferences
        livingParticleOrb.reduceMotion = prefs.isReduceMotionEnabled
        livingParticleOrb.invalidate()
        applyExpandedView(isExpanded)
    }

    fun hide() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { hide() }
            return
        }
        if (activeRef?.get() === this) {
            activeRef = null
        }
        unregisterConfigCallbacks()
        observerScope?.cancel()
        observerScope = null
        automationPassThroughDepth = 0
        automationPassThrough = false
        params.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        mainHandler.removeCallbacks(autoCollapseRunnable)
        root.animate().cancel()
        colorAnimator?.cancel()
        colorAnimator = null
        bgColorAnimator?.cancel()
        bgColorAnimator = null
        sizeAnimator?.cancel()
        sizeAnimator = null
        pulseAnimator?.cancel()
        pulseAnimator = null
        root.alpha = 1f
        root.scaleX = 1f
        root.scaleY = 1f
        if (attached || root.parent != null) {
            try {
                root.visibility = View.GONE
                windowManager.removeViewImmediate(root)
            } catch (_: Exception) {
                try { windowManager.removeView(root) } catch (_: Exception) {}
            }
            attached = false
        }
        isExpanded = false
        lastAppliedExpanded = null
        lastTargetWidth = -1
        lastTargetHeight = -1
        applyExpandedView(false)
    }

    private fun startObservers() {
        observerScope?.cancel()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        observerScope = scope
        scope.launch {
            com.jarvis.assistant.vision.ScreenCaptureManager.getInstance().isSharing.collect { sharing ->
                updateScreenShareButtonState(sharing)
            }
        }
        scope.launch {
            com.jarvis.assistant.automation.agent.AgentTaskEngine.taskState.collect { snapshot ->
                val active = snapshot != null && snapshot.currentStatus in listOf("RUNNING", "VERIFYING_COMPLETION", "WAITING_USER_INPUT")
                updateStopAutomationState(active || CentralTaskStateManager.activeTask.value?.state?.isActiveWork == true)
            }
        }
        scope.launch {
            CentralTaskStateManager.events.collect { event ->
                if (!attached) return@collect
                val mappedAvatar = AvatarState.fromTaskExecutionState(event.state, SessionStateManager.voiceState.value)
                livingParticleOrb.triggerRippleWave()
                applyAccentAndNetworkStyle(mappedAvatar.primaryColor, event.state)
            }
        }
        scope.launch {
            SessionStateManager.lastWakeEvent.collect { wakeEvent ->
                if (!attached || wakeEvent == null) return@collect
                livingParticleOrb.setOrbState(LivingOrbState.LISTENING)
                livingParticleOrb.triggerRippleWave()
                applyAccentAndNetworkStyle(AvatarState.LISTENING.primaryColor, CentralTaskStateManager.activeTask.value?.state)
            }
        }
        scope.launch {
            SessionStateManager.livingOrbState.collect { orbState ->
                if (!attached) return@collect
                updateLivingOrbState(orbState)
            }
        }
        scope.launch {
            KnowledgeGraphController.activeNodes.collect { nodes ->
                if (!attached) return@collect
                renderKnowledgeContext(nodes)
            }
        }
        scope.launch {
            CentralTaskStateManager.dashboardMetrics.collect {
                if (!attached) return@collect
                syncWithCentralTask(CentralTaskStateManager.activeTask.value, SessionStateManager.voiceState.value)
            }
        }
        scope.launch {
            com.jarvis.assistant.automation.network.NetworkRecoveryManager.networkStatus.collect {
                if (!attached) return@collect
                applyNetworkErrorStylingIfNeeded()
            }
        }
        scope.launch {
            SessionStateManager.connectionStatus.collect {
                if (!attached) return@collect
                applyNetworkErrorStylingIfNeeded()
            }
        }
    }

    fun isShowing(): Boolean = attached

    fun syncWithCentralTask(task: CentralTaskState?, voiceState: VoiceSessionState) {
        val metrics = CentralTaskStateManager.dashboardMetrics.value
        val overallRateLabel = if (metrics.eligibleCompletedCount > 0) {
            String.format(
                java.util.Locale.US,
                "সাফল্য %.0f%% (%d/%d)",
                metrics.successRatePercent,
                metrics.verifiedSuccessCount,
                metrics.eligibleCompletedCount
            )
        } else {
            ""
        }

        if (task != null && task.shouldDisplayInOverlay()) {
            val avatarState = AvatarState.fromTaskExecutionState(task.state, voiceState)
            val isPaused = voiceState == VoiceSessionState.PAUSED || task.state == TaskExecutionState.WAITING_FOR_NETWORK
            updatePauseButtonState(isPaused)
            updateStopAutomationState(task.state.isActiveWork)

            val prefs = JarvisApp.instance.preferences
            livingParticleOrb.reduceMotion = prefs.isReduceMotionEnabled
            val orbMappedState = when (task.state) {
                TaskExecutionState.FAILED -> LivingOrbState.ERROR
                TaskExecutionState.INITIALIZING,
                TaskExecutionState.EXECUTING,
                TaskExecutionState.VERIFYING,
                TaskExecutionState.PLANNING -> LivingOrbState.PROCESSING
                else -> SessionStateManager.livingOrbState.value
            }
            livingParticleOrb.setOrbState(orbMappedState)
            if (task.state == TaskExecutionState.INITIALIZING || task.state == TaskExecutionState.PLANNING) {
                livingParticleOrb.triggerRippleWave()
            }

            // Compact task badge next to avatar (100% Bengali)
            tvCompactTaskStatus.visibility = View.VISIBLE
            centerSpacer.visibility = View.GONE
            val agentSnap = com.jarvis.assistant.automation.agent.AgentTaskEngine.taskState.value
            val rateSuffix = if (metrics.eligibleCompletedCount > 0) {
                " · ${metrics.successRatePercent.toInt()}%"
            } else {
                ""
            }
            val badgeText = when (task.state) {
                TaskExecutionState.SUCCESS -> "নিশ্চিত ✓$rateSuffix"
                TaskExecutionState.FAILED -> "ব্যর্থ !$rateSuffix"
                TaskExecutionState.WAITING_FOR_NETWORK -> "নেট অপেক্ষা"
                TaskExecutionState.RETRYING -> "চেষ্টা ${task.retryCount}"
                TaskExecutionState.VERIFYING -> "যাচাই হচ্ছে"
                TaskExecutionState.PLANNING -> "পরিকল্পনা"
                else -> {
                    val vCount = agentSnap?.verifiedActionCount ?: 0
                    if (vCount > 0) "${task.progressPercent}% · ${vCount}✓" else "${task.progressPercent}%"
                }
            }
            tvCompactTaskStatus.text = badgeText
            tvCompactTaskStatus.setTextColor(avatarState.primaryColor)

            // Expanded task detail card
            taskDetailCard.visibility = View.VISIBLE
            tvExpandedTaskHeader.text = task.command.ifBlank { task.intent }
            val stepDetail = task.evidenceSummary.ifBlank { task.currentStep }
            val ratePart = if (overallRateLabel.isNotBlank()) " • $overallRateLabel" else ""
            tvExpandedTaskMeta.text = "${task.progressPercent}%$ratePart\n$stepDetail"
            expandedTaskProgressBar.progress = task.progressPercent.coerceIn(0, 100)
            expandedTaskProgressBar.progressTintList = ColorStateList.valueOf(avatarState.primaryColor)

            applyAccentAndNetworkStyle(avatarState.primaryColor, task.state)
            applyExpandedView(isExpanded)
        } else {
            tvCompactTaskStatus.visibility = View.GONE
            centerSpacer.visibility = View.VISIBLE
            taskDetailCard.visibility = View.GONE
            updateState(voiceState)
            applyExpandedView(isExpanded)
        }
    }

    /**
     * Updates the 60 FPS Particle Orb state machine, pause button, and Apple capsule specular rim.
     */
    fun updateState(state: VoiceSessionState) {
        val avatarState = AvatarState.fromVoiceSessionState(state)
        val isPaused = state == VoiceSessionState.PAUSED
        updatePauseButtonState(isPaused)

        val prefs = JarvisApp.instance.preferences
        livingParticleOrb.reduceMotion = prefs.isReduceMotionEnabled
        livingParticleOrb.setVoiceSessionState(state)

        // Trigger SoundPool micro-interaction based on state
        val grokBotState = com.jarvis.assistant.ui.grok.GrokBotDrawingEngine.GrokBotState.fromAvatarState(avatarState)
        com.jarvis.assistant.ui.grok.GrokBotSoundManager.getInstance(context).playSoundForState(grokBotState)

        // Apple-refined state-gated specular rim color (overridden gracefully to soft red on network loss)
        applyAccentAndNetworkStyle(avatarState.primaryColor, CentralTaskStateManager.activeTask.value?.state)
    }

    fun updateLivingOrbState(state: LivingOrbState) {
        livingParticleOrb.setOrbState(state)
    }

    fun triggerStartingOrMarkingPulse() {
        val runBlock = {
            if (attached) {
                livingParticleOrb.setOrbState(LivingOrbState.PROCESSING)
                livingParticleOrb.triggerRippleWave()
                livingParticleOrb.triggerSpin360()
                if (!JarvisApp.instance.preferences.isReduceMotionEnabled) {
                    pulseAnimator?.cancel()
                    root.animate().cancel()
                    root.scaleX = 1.07f
                    root.scaleY = 1.07f
                    root.animate()
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(260L)
                        .setInterpolator(DecelerateInterpolator())
                        .start()
                }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            runBlock()
        } else {
            mainHandler.post(runBlock)
        }
    }

    private fun renderKnowledgeContext(nodes: List<SourceNode>) {
        val activeOnly = nodes.filter {
            it.status == com.jarvis.assistant.automation.knowledge.SourceStatus.FETCHING ||
                it.status == com.jarvis.assistant.automation.knowledge.SourceStatus.ACTIVE ||
                it.status == com.jarvis.assistant.automation.knowledge.SourceStatus.DONE ||
                it.status == com.jarvis.assistant.automation.knowledge.SourceStatus.ERROR
        }
        if (activeOnly.isEmpty()) {
            tvExpandedKnowledgeLine.visibility = View.GONE
        } else {
            val summary = activeOnly.take(3).joinToString("  •  ") { "[${it.category.wireTag}] ${it.title}" }
            tvExpandedKnowledgeLine.text = "${activeOnly.size} সক্রিয়: $summary"
            tvExpandedKnowledgeLine.visibility = View.VISIBLE
        }
        if (isExpanded) {
            applyExpandedView(true)
        }
    }

    /**
     * Responds to audio levels with coherent traveling sine-wave bar animation and 60 FPS particle orb modulation.
     */
    fun updateAudioLevel(level: Float) {
        updateAudioSpectrum(level, level * 0.85f, level * 0.70f)
    }

    fun updateAudioSpectrum(level: Float, bass: Float, high: Float) {
        if (!attached) return
        val clamped = level.coerceIn(0f, 1f)
        livingParticleOrb.updateAudioSpectrum(clamped, bass, high)

        // Coherent fluid traveling wave across the 5 bars using GPU-composited scaleY (zero requestLayout passes)
        if (waveContainer.visibility == View.VISIBLE) {
            val tSec = android.os.SystemClock.uptimeMillis() * 0.009f
            val maxBarH = 14.0f
            waveBars.forEachIndexed { index, bar ->
                val bandBoost = if (index <= 1) bass * 0.25f else if (index >= 3) high * 0.25f else clamped * 0.2f
                val wave = 0.5f + 0.5f * sin(tSec - index * 0.85f)
                val effective = (clamped + bandBoost).coerceIn(0f, 1.15f)
                val targetDp = 3.0f + (effective * 11.0f * waveBarWeights[index] * (0.45f + 0.55f * wave))
                bar.scaleY = (targetDp / maxBarH).coerceIn(0.20f, 1.08f)
            }
        }
    }

    private val waveBarWeights = floatArrayOf(0.65f, 0.92f, 1.18f, 0.92f, 0.65f)

    private fun toggleExpanded() {
        setExpanded(!isExpanded)
    }

    private fun setExpanded(expanded: Boolean) {
        if (isExpanded == expanded) return
        isExpanded = expanded
        applyExpandedView(expanded)

        mainHandler.removeCallbacks(autoCollapseRunnable)
        if (isExpanded) {
            mainHandler.postDelayed(autoCollapseRunnable, 7000L)
        }
    }

    private fun resetAutoCollapse() {
        mainHandler.removeCallbacks(autoCollapseRunnable)
        if (isExpanded) {
            mainHandler.postDelayed(autoCollapseRunnable, 7000L)
        }
    }

    private fun applyExpandedView(expanded: Boolean) {
        val prefs = JarvisApp.instance.preferences
        val maxAvailableWidth = (context.resources.displayMetrics.widthPixels - dp(20)).coerceAtLeast(dp(220))
        val compactWidthDp = prefs.dynamicIslandWidthDp.coerceIn(116, 260)
        val compactHeightDp = prefs.dynamicIslandHeightDp.coerceIn(36, 72)

        val orbSizePx = dp((compactHeightDp - 6).coerceIn(28, 58))
        (livingParticleOrb.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            if (lp.width != orbSizePx || lp.height != orbSizePx) {
                lp.width = orbSizePx
                lp.height = orbSizePx
                livingParticleOrb.layoutParams = lp
            }
        }
        val topRowH = dp((compactHeightDp - 4).coerceAtLeast(32))
        (topRow.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            if (lp.height != topRowH) {
                lp.height = topRowH
                topRow.layoutParams = lp
            }
        }

        val topOffsetPx = getTopCameraCutoutOffset()
        val maxAvailableHeight = (context.resources.displayMetrics.heightPixels - topOffsetPx - dp(16)).coerceAtLeast(dp(116))
        val targetWidth: Int
        val targetHeight: Int
        val targetCornerRadius: Float
        if (expanded) {
            expandedScrollContainer.visibility = View.VISIBLE
            expandedSection.visibility = View.VISIBLE
            waveContainer.visibility = View.GONE
            targetWidth = minOf(dp(maxOf(304, compactWidthDp)), maxAvailableWidth)
            val detailExtraDp = if (taskDetailCard.visibility == View.VISIBLE) 70 else 0
            val kgExtraDp = if (tvExpandedKnowledgeLine.visibility == View.VISIBLE) 32 else 0
            // 2-row 3x2 labeled tile grid needs 152dp (2x 62dp rows + 8dp gap + divider + padding)
            val desiredExpandedPx = dp((compactHeightDp + 152 + detailExtraDp + kgExtraDp).coerceAtLeast(196))
            targetHeight = minOf(desiredExpandedPx, maxAvailableHeight)
            targetCornerRadius = dp(26).toFloat()
        } else {
            expandedScrollContainer.visibility = View.GONE
            expandedSection.visibility = View.GONE
            waveContainer.visibility = View.VISIBLE
            targetWidth = minOf(dp(if (tvCompactTaskStatus.visibility == View.VISIBLE) maxOf(192, compactWidthDp) else compactWidthDp), maxAvailableWidth)
            targetHeight = minOf(dp(compactHeightDp), maxAvailableHeight)
            targetCornerRadius = dp(compactHeightDp / 2f).toFloat()
        }

        // Skip redundant re-layout / cancellation when already targeting this exact geometry
        if (attached &&
            lastAppliedExpanded == expanded &&
            lastTargetWidth == targetWidth &&
            lastTargetHeight == targetHeight
        ) {
            return
        }

        lastAppliedExpanded = expanded
        lastTargetWidth = targetWidth
        lastTargetHeight = targetHeight

        sizeAnimator?.cancel()
        sizeAnimator = null
        params.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        params.x = 0
        params.y = getTopCameraCutoutOffset()

        val startW = params.width.coerceAtLeast(dp(116))
        val startH = params.height.coerceAtLeast(dp(36))
        val startRadius = (startH / 2f).coerceAtMost(dp(26).toFloat())

        if (!attached || prefs.isReduceMotionEnabled || (startW == targetWidth && startH == targetHeight)) {
            params.width = targetWidth
            params.height = targetHeight
            islandBackground.cornerRadius = targetCornerRadius
            try {
                if (attached) windowManager.updateViewLayout(root, params)
            } catch (_: Exception) {}
            pushOrbOriginToTeachingCoordinator()
            return
        }

        sizeAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 250L
            interpolator = PathInterpolator(0.22f, 1f, 0.36f, 1f)
            addUpdateListener { va ->
                val f = va.animatedValue as Float
                params.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                params.x = 0
                params.y = getTopCameraCutoutOffset()
                params.width = (startW + (targetWidth - startW) * f).toInt()
                params.height = (startH + (targetHeight - startH) * f).toInt()
                islandBackground.cornerRadius = startRadius + (targetCornerRadius - startRadius) * f
                if (attached) {
                    try { windowManager.updateViewLayout(root, params) } catch (_: Exception) {}
                }
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    pushOrbOriginToTeachingCoordinator()
                }
            })
            start()
        }
    }

    private fun pushOrbOriginToTeachingCoordinator() {
        root.post {
            val raw = getOrbRawCenterPx(context) ?: return@post
            com.jarvis.assistant.teaching.TeachingOverlayCoordinator.focusEngine.updateOrbOriginFromWindow(
                androidx.compose.ui.geometry.Offset(raw.first, raw.second)
            )
        }
    }

    private fun applyAccentAndNetworkStyle(defaultAccent: Int, taskState: TaskExecutionState? = CentralTaskStateManager.activeTask.value?.state) {
        currentBaseAccentColor = defaultAccent
        val offlineStatus = com.jarvis.assistant.offline.OfflineBrainRouter.brainStatus.value
        val offlineActiveNow = com.jarvis.assistant.offline.OfflineBrainRouter.shouldRouteToOffline(context)
        val offlineModelShort = offlineStatus.activeLlmTitle.substringBefore('(').trim()
        val style = DynamicIslandVisualPolicy.resolveStyle(
            networkStatus = com.jarvis.assistant.automation.network.NetworkRecoveryManager.networkStatus.value,
            connectionStatus = SessionStateManager.connectionStatus.value,
            taskState = taskState,
            defaultBorderColor = currentBaseAccentColor,
            isOfflineBrainActive = offlineActiveNow,
            activeOfflineModelLabel = offlineModelShort
        )
        animateBackgroundColor(style.backgroundColor)
        animateBorderColor(style.borderColor)

        val hasVisibleTask = CentralTaskStateManager.activeTask.value?.shouldDisplayInOverlay() == true
        if (!hasVisibleTask) {
            if (style.isOfflineBrain && !style.statusHint.isNullOrBlank()) {
                tvCompactTaskStatus.text = style.statusHint
                tvCompactTaskStatus.setTextColor(DynamicIslandVisualPolicy.COLOR_OFFLINE_BRAIN_TEXT)
                tvCompactTaskStatus.visibility = View.VISIBLE
                centerSpacer.visibility = View.GONE
            } else if (style.isNetworkError && !style.statusHint.isNullOrBlank()) {
                tvCompactTaskStatus.text = style.statusHint
                tvCompactTaskStatus.setTextColor(DynamicIslandVisualPolicy.COLOR_NETWORK_ERROR_TEXT)
                tvCompactTaskStatus.visibility = View.VISIBLE
                centerSpacer.visibility = View.GONE
            } else {
                tvCompactTaskStatus.visibility = View.GONE
                centerSpacer.visibility = View.VISIBLE
            }
            applyExpandedView(isExpanded)
        }
    }

    private fun applyNetworkErrorStylingIfNeeded() {
        applyAccentAndNetworkStyle(
            defaultAccent = currentBaseAccentColor,
            taskState = CentralTaskStateManager.activeTask.value?.state
        )
    }

    private fun animateBackgroundColor(targetBgColor: Int) {
        if (currentBgColor == targetBgColor) return
        bgColorAnimator?.cancel()
        if (!attached || JarvisApp.instance.preferences.isReduceMotionEnabled) {
            currentBgColor = targetBgColor
            islandBackground.setColor(targetBgColor)
            return
        }
        val animator = ValueAnimator.ofObject(ArgbEvaluator(), currentBgColor, targetBgColor).apply {
            duration = 260L
            interpolator = DecelerateInterpolator()
            addUpdateListener { va ->
                val c = va.animatedValue as Int
                currentBgColor = c
                islandBackground.setColor(c)
            }
        }
        bgColorAnimator = animator
        animator.start()
    }

    private fun animateBorderColor(targetColor: Int) {
        if (currentColor == targetColor) return
        colorAnimator?.cancel()
        if (!attached || JarvisApp.instance.preferences.isReduceMotionEnabled) {
            currentColor = targetColor
            islandBackground.setStroke(dp(1.2f), specularRimColor(targetColor))
            waveBars.forEach { it.backgroundTintList = ColorStateList.valueOf(targetColor) }
            return
        }
        val animator = ValueAnimator.ofObject(ArgbEvaluator(), currentColor, targetColor).apply {
            duration = 240L
            interpolator = DecelerateInterpolator()
            addUpdateListener { va ->
                val c = va.animatedValue as Int
                currentColor = c
                islandBackground.setStroke(dp(1.2f), specularRimColor(c))
                waveBars.forEach { it.backgroundTintList = ColorStateList.valueOf(c) }
            }
        }
        colorAnimator = animator
        animator.start()
    }

    private fun startAmbientPulse() {
        // ParticleOrbView drives its own 60 FPS Choreographer loop cleanly
    }

    private fun updatePauseButtonState(isPaused: Boolean) {
        if (isPaused) {
            btnPauseResumeIcon.setImageResource(R.drawable.ic_voice_play)
            btnPauseResumeIcon.background = makeAppleGlassCircleButton(Color.parseColor("#10B981"), active = true)
            btnPauseResumeIcon.imageTintList = ColorStateList.valueOf(Color.parseColor("#6EE7B7"))
            val desc = context.getString(R.string.island_resume)
            btnPauseResumeIcon.contentDescription = desc
            pauseButtonGroup.contentDescription = desc
            tvPauseLabel.text = desc
        } else {
            btnPauseResumeIcon.setImageResource(R.drawable.ic_voice_pause)
            btnPauseResumeIcon.background = makeAppleGlassCircleButton(Color.WHITE, active = false)
            btnPauseResumeIcon.imageTintList = ColorStateList.valueOf(Color.WHITE)
            val desc = context.getString(R.string.island_pause)
            btnPauseResumeIcon.contentDescription = desc
            pauseButtonGroup.contentDescription = desc
            tvPauseLabel.text = desc
        }
    }

    private fun updateScreenShareButtonState(isSharing: Boolean) {
        if (isSharing) {
            btnScreenShareIcon.background = makeAppleGlassCircleButton(Color.parseColor("#10B981"), active = true)
            btnScreenShareIcon.imageTintList = ColorStateList.valueOf(Color.parseColor("#6EE7B7"))
            val desc = context.getString(R.string.island_sharing)
            btnScreenShareIcon.contentDescription = desc
            screenShareButtonGroup.contentDescription = desc
            tvScreenShareLabel.text = desc
            ivScreenShareCompact.visibility = View.VISIBLE
        } else {
            btnScreenShareIcon.background = makeAppleGlassCircleButton(Color.parseColor("#38BDF8"), active = false)
            btnScreenShareIcon.imageTintList = ColorStateList.valueOf(Color.parseColor("#E2E8F0"))
            val desc = context.getString(R.string.island_screen_share)
            btnScreenShareIcon.contentDescription = desc
            screenShareButtonGroup.contentDescription = desc
            tvScreenShareLabel.text = desc
            ivScreenShareCompact.visibility = View.GONE
        }
    }

    private fun updateStopAutomationState(isActive: Boolean) {
        stopAutomationButtonGroup.isEnabled = isActive
        stopAutomationButtonGroup.alpha = if (isActive) 1.0f else 0.45f
        if (isActive) {
            btnStopAutoIcon.background = makeAppleGlassCircleButton(Color.parseColor("#F59E0B"), active = true)
            btnStopAutoIcon.imageTintList = ColorStateList.valueOf(Color.parseColor("#FDE68A"))
        } else {
            btnStopAutoIcon.background = makeAppleGlassCircleButton(Color.parseColor("#F59E0B"), active = false)
            btnStopAutoIcon.imageTintList = ColorStateList.valueOf(Color.parseColor("#F59E0B"))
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
        val barHeightPx = dp(14f)
        return View(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(2.4f), barHeightPx).apply {
                marginStart = dp(1.5f)
                marginEnd = dp(1.5f)
            }
            pivotY = barHeightPx * 0.5f
            scaleY = 0.28f
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(2f).toFloat()
                setColor(currentColor)
            }
        }
    }

    private fun makeAppleGlassCircleButton(accentColor: Int, active: Boolean): RippleDrawable {
        val fillColor = if (active) {
            Color.argb(82, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor))
        } else {
            Color.argb(40, 255, 255, 255)
        }
        val strokeColor = if (active) {
            Color.argb(170, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor))
        } else {
            Color.argb(95, 255, 255, 255)
        }
        val shape = GradientDrawable().apply {
            this.shape = GradientDrawable.OVAL
            setColor(fillColor)
            setStroke(dp(1), strokeColor)
        }
        return RippleDrawable(
            ColorStateList.valueOf(Color.argb(72, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor))),
            shape,
            null
        )
    }

    /**
     * Resolves the top offset so the Dynamic Island rests right below / around
     * the front camera punch hole cutout.
     */
    private fun getTopCameraCutoutOffset(): Int {
        val isLandscape = context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        var statusBarHeight = 0
        var topCutoutHeight = 0
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            try {
                val windowInsets = windowManager.currentWindowMetrics.windowInsets
                statusBarHeight = windowInsets
                    .getInsetsIgnoringVisibility(android.view.WindowInsets.Type.statusBars()).top
                topCutoutHeight = windowInsets.displayCutout?.safeInsetTop ?: 0
            } catch (_: Exception) {}
        }
        if (isLandscape && topCutoutHeight <= 0) {
            return dp(6)
        }
        val effectiveTop = maxOf(statusBarHeight, topCutoutHeight).let {
            if (it <= 0) dp(24) else it
        }
        return (effectiveTop / 3).coerceAtLeast(if (isLandscape) dp(6) else dp(10))
    }

    private fun dp(value: Number): Int = (value.toFloat() * context.resources.displayMetrics.density).toInt()
}
