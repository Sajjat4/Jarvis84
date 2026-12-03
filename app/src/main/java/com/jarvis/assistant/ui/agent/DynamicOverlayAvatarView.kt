package com.jarvis.assistant.ui.agent

import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import android.view.animation.DecelerateInterpolator
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.audio.AvatarSoundEffectManager
import com.jarvis.assistant.automation.session.AvatarState
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random
import java.util.Locale

/**
 * 60+ FPS High-Performance Dynamic Overlay Avatar View.
 * Renders state-based animations, strict color-gated palettes, MetaMuse 3D character face,
 * particle physics, dynamic radial glow, and synchronized voice audio waveforms.
 */
class DynamicOverlayAvatarView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr), android.view.Choreographer.FrameCallback {

    private val argbEvaluator = ArgbEvaluator()

    var currentState: AvatarState = AvatarState.IDLE
        private set

    private var currentPrimaryColor: Int = AvatarState.IDLE.primaryColor
    private var targetPrimaryColor: Int = AvatarState.IDLE.primaryColor

    private var currentSecondaryColor: Int = AvatarState.IDLE.secondaryColor
    private var targetSecondaryColor: Int = AvatarState.IDLE.secondaryColor

    private var colorAnimator: ValueAnimator? = null
    private var spinAnimator: ValueAnimator? = null
    private var successPulseAnimator: ValueAnimator? = null
    private var failureShakeAnimator: ValueAnimator? = null
    private var successPulse = 0f
    private var failureShake = 0f
    private var spinProgress = 0f
    @Volatile private var currentAudioLevel = 0f
    private var smoothedAudioLevel = 0f
    private var activeSuccessVariation = 0
    private val handledAnimationEventIds = LinkedHashSet<String>()
    private val uiHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val returnToIdleRunnable = Runnable {
        if (currentState == AvatarState.SUCCESS || currentState == AvatarState.FAILED ||
            currentState == AvatarState.ERROR || currentState == AvatarState.WARNING
        ) {
            setState(AvatarState.IDLE, forceReplay = false)
        }
    }

    /** Vsync-driven loop state preventing recursive onDraw invalidation storms */
    private var isLoopRunning = false
    private var lastFrameNanos = 0L

    /** When true, renders only glow/particles/waveform/status behind transparent HTML overlay toys */
    var backgroundEffectsOnly: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    /** When true, renders a crisp static frame instead of 60fps continuous loop (used for unselected gallery cards) */
    var isStaticPreview: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                syncHardwareLayerType()
                if (value) stopLoop() else startLoop()
                invalidate()
            }
        }

    /** When true, ignores in-app avatarScalePercent and draws 1:1 to layout container bounds */
    var useContainerBoundsOnly: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    /** Live runtime scaling factor (adjusted smoothly via avatar size slider) */
    var avatarScaleFactor: Float = 1.0f
        set(value) {
            val clamped = value.coerceIn(0.5f, 1.5f)
            if (kotlin.math.abs(field - clamped) > 0.001f) {
                field = clamped
                invalidate()
            }
        }

    /** Explicit avatar style override (e.g., 'Droid', 'MetaMuse', 'Classic') */
    var customAvatarStyle: String? = null
        set(value) {
            if (field != value) {
                field = value
                lastPrefSyncMs = 0L
                invalidate()
            }
        }

    /** Hides floating text badge when embedded in compact surfaces like Dynamic Island */
    var suppressStatusBadge: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    var reduceMotion: Boolean? = null
        set(value) {
            if (field != value) {
                field = value
                lastPrefSyncMs = 0L
                invalidate()
            }
        }

    var colorTheme: String? = null
        set(value) {
            if (field != value) {
                field = value
                lastPrefSyncMs = 0L
                invalidate()
            }
        }

    var audioLevel: Float
        get() = currentAudioLevel
        set(value) {
            updateAudioLevel(value)
        }

    fun updateState(state: AvatarState) = setState(state)

    fun setAvatarStyle(style: String) {
        if (customAvatarStyle != style) {
            customAvatarStyle = style
            lastPrefSyncMs = 0L
            invalidate()
        }
    }

    // Particle system
    private class Particle(
        var angle: Float,
        var radius: Float,
        var speed: Float,
        var size: Float,
        var alpha: Float
    )
    private val particles = ArrayList<Particle>()
    private val particleCount = 14

    // Paints
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val particlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val waveformPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val statusPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
    }
    private val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(190, 8, 12, 22)
    }

    // MetaMuse Character Paints
    private val headPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val visorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val eyePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val eyeGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val mouthPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val badgeIndicatorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    private val earLeftPath = Path()
    private val earRightPath = Path()
    private val innerEarLeftPath = Path()
    private val innerEarRightPath = Path()

    private var startTime = SystemClock.uptimeMillis()
    private val density = context.resources.displayMetrics.density

    // Cached shaders & reusable geometry to eliminate per-frame allocations in onDraw()
    private var cachedGlowCx = -1f
    private var cachedGlowCy = -1f
    private var cachedGlowRadius = -1f
    private var cachedGlowPrimary = 0
    private var cachedGlowSecondary = 0
    private var cachedGlowShader: RadialGradient? = null

    private var cachedHeadTop = -1f
    private var cachedHeadBottom = -1f
    private var cachedHeadShader: LinearGradient? = null

    private var cachedDroidEarTop = Float.NaN
    private var cachedDroidEarBottom = Float.NaN
    private var cachedDroidEarShader: LinearGradient? = null

    private var cachedDroidHeadLeft = Float.NaN
    private var cachedDroidHeadTop = Float.NaN
    private var cachedDroidHeadRight = Float.NaN
    private var cachedDroidHeadBottom = Float.NaN
    private var cachedDroidHeadShader: LinearGradient? = null

    private var cachedDroidVisorTop = Float.NaN
    private var cachedDroidVisorBottom = Float.NaN
    private var cachedDroidVisorShader: LinearGradient? = null

    private val reusableRect = RectF()
    private val reusableRect2 = RectF()
    private val reusableRect3 = RectF()
    private val reusablePath = Path()
    private val reusablePath2 = Path()

    // Cached preference snapshot (refreshed lazily max every 250ms) to avoid per-frame SP reads & String ops
    private var lastPrefSyncMs = 0L
    private var cachedReduceMotion = false
    private var cachedColorTheme = ""
    private var cachedSpeedMultiplier = 1.0f
    private var cachedConfiguredScale = 1.0f
    private var cachedParticleEnabled = true
    private var cachedWaveformEnabled = true
    private var cachedShowStatusText = true
    private var cachedActiveStyle = "MetaMuse"
    private var cachedStyleLower = "metamuse"
    private var cachedIsGrokFamily = false

    // Cached status badge text measurement per state
    private var cachedBadgeState: AvatarState? = null
    private var cachedBadgeTextWidth = 0f

    companion object {
        private const val COLOR_BADGE_BG = 0xBE080C16.toInt()
        private const val COLOR_EAR_LIGHT = 0xFFE6EDF5.toInt()
        private const val COLOR_HEAD_SLATE_BOTTOM = 0xFFCBD5E1.toInt()
        private const val COLOR_HEAD_BORDER = 0xFF94A3B8.toInt()
        private const val COLOR_VISOR_DARK = 0xFF070B14.toInt()
        private const val COLOR_SUCCESS_GREEN = 0xFF00E676.toInt()
        private const val COLOR_PAUSED_AMBER = 0xFFFFB020.toInt()
        private const val COLOR_FAILED_RED = 0xFFFF1744.toInt()
        private const val COLOR_SLATE_900 = 0xFF0F172A.toInt()
        private const val COLOR_SLATE_800 = 0xFF1E293B.toInt()
        private const val COLOR_SLATE_700 = 0xFF334155.toInt()
        private const val COLOR_SLATE_500 = 0xFF64748B.toInt()
        private const val COLOR_BLUSH_PINK = 0xFFFF6B8B.toInt()
        private const val COLOR_CAT_EAR = 0xFFFFD199.toInt()
        private const val COLOR_CAT_HEAD = 0xFFFFA742.toInt()
        private const val COLOR_CAT_NOSE = 0xFFFF4081.toInt()
        private const val COLOR_GHOST_WHITE = 0xFFF1F5F9.toInt()
        private const val COLOR_ALIEN_GREEN = 0xFF84CC16.toInt()
        private const val COLOR_ALIEN_GLOW = 0xFFA3E635.toInt()
        private const val COLOR_FLOWER_GREEN = 0xFF34D399.toInt()
        private const val COLOR_SUN_YELLOW = 0xFFFDE047.toInt()
        private const val COLOR_STAR_GOLD = 0xFFFBBF24.toInt()
        private const val COLOR_CHEEK_RED = 0xFFF87171.toInt()
        private const val COLOR_CLOUD_SKY = 0xFFBAE6FD.toInt()
        private const val COLOR_DROP_CYAN = 0xFF06B6D4.toInt()
        private const val COLOR_BLOB_EMERALD = 0xFF10B981.toInt()
        private const val COLOR_BLOB_DARK = 0xFF064E3B.toInt()
        private const val COLOR_PILL_INDIGO = 0xFF818CF8.toInt()
        private const val COLOR_PUDDLE_PINK = 0xFFF472B6.toInt()
        private const val COLOR_TRIANGLE_PURPLE = 0xFFC084FC.toInt()
        private const val COLOR_CIRCLE_PURPLE = 0xFFA855F7.toInt()
        private const val COLOR_SQUARE_SKY = 0xFF38BDF8.toInt()
        private const val COLOR_DROID_SPEAKING = 0xFF34D399.toInt()
        private const val COLOR_DROID_FAILED = 0xFFEF4444.toInt()
        private const val COLOR_DROID_PAUSED = 0xFFF59E0B.toInt()
        private const val COLOR_DROID_EAR_TOP = 0xFF7DD3FC.toInt()
        private const val COLOR_DROID_EAR_BOTTOM = 0xFF0284C7.toInt()
        private const val COLOR_DROID_HEAD_TOP = 0xFFF0F9FF.toInt()
        private const val COLOR_DROID_HEAD_MID = 0xFFE0F2FE.toInt()
        private const val COLOR_DROID_BLUSH = 0xFFF43F5E.toInt()
        internal fun resolveTargetLayerType(staticPreview: Boolean): Int =
            if (staticPreview) LAYER_TYPE_NONE else LAYER_TYPE_HARDWARE

        internal fun integrateSmoothedAudio(current: Float, target: Float, dt: Float): Float {
            val k = 1f - kotlin.math.exp(-dt * if (target > current) 18f else 7f)
            return current + (target - current) * k
        }
    }

    init {
        badgeBgPaint.color = COLOR_BADGE_BG
        syncHardwareLayerType()
        // Initialize particle distribution
        for (i in 0 until particleCount) {
            particles.add(
                Particle(
                    angle = (i * (360f / particleCount)),
                    radius = dp(18f) + Random.nextFloat() * dp(16f),
                    speed = (0.7f + Random.nextFloat() * 1.1f) * (if (Random.nextBoolean()) 1 else -1),
                    size = dp(1.8f) + Random.nextFloat() * dp(2.2f),
                    alpha = 0.45f + Random.nextFloat() * 0.45f
                )
            )
        }
    }

    private fun syncHardwareLayerType() {
        val targetLayer = resolveTargetLayerType(isStaticPreview)
        if (layerType != targetLayer) {
            setLayerType(targetLayer, null)
        }
    }

    var isSoundEnabled: Boolean = true

    fun triggerAnimationEvent(
        eventId: String,
        newState: AvatarState,
        variationSeed: Int = 0
    ): Boolean {
        if (eventId.isNotBlank()) {
            if (!handledAnimationEventIds.add(eventId)) {
                return false
            }
            if (handledAnimationEventIds.size > 64) {
                handledAnimationEventIds.firstOrNull()?.let { handledAnimationEventIds.remove(it) }
            }
        }
        activeSuccessVariation = ((variationSeed % 3) + 3) % 3
        setState(newState, forceReplay = true)
        return true
    }

    fun setState(newState: AvatarState, forceReplay: Boolean = false) {
        if (currentState == newState && !forceReplay) return
        uiHandler.removeCallbacks(returnToIdleRunnable)
        currentState = newState

        targetPrimaryColor = newState.primaryColor
        targetSecondaryColor = newState.secondaryColor

        colorAnimator?.cancel()
        val fromPrim = currentPrimaryColor
        val toPrim = targetPrimaryColor
        val fromSec = currentSecondaryColor
        val toSec = targetSecondaryColor

        colorAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 160L
            interpolator = DecelerateInterpolator()
            addUpdateListener { va ->
                val fraction = va.animatedFraction
                currentPrimaryColor = argbEvaluator.evaluate(fraction, fromPrim, toPrim) as Int
                currentSecondaryColor = argbEvaluator.evaluate(fraction, fromSec, toSec) as Int
                invalidate()
            }
        }
        colorAnimator?.start()

        // Controlled one-shot effects & guaranteed auto-return to IDLE
        when (newState) {
            AvatarState.SUCCESS -> {
                triggerSuccessVariation(activeSuccessVariation)
                uiHandler.postDelayed(returnToIdleRunnable, 2500L)
            }
            AvatarState.FAILED, AvatarState.ERROR -> {
                triggerFailureShake()
                uiHandler.postDelayed(returnToIdleRunnable, 2800L)
            }
            AvatarState.WARNING -> {
                triggerFailureShake(durationMs = 280L)
                uiHandler.postDelayed(returnToIdleRunnable, 2200L)
            }
            else -> Unit
        }

        // Sound effect & Haptic feedback
        if (isSoundEnabled) {
            AvatarSoundEffectManager.playStateFeedback(context, newState)
        }
        invalidate()
    }

    fun updateAudioLevel(level: Float) {
        val clamped = level.coerceIn(0f, 1f)
        val delta = kotlin.math.abs(currentAudioLevel - clamped)
        currentAudioLevel = clamped
        // Choreographer loop integrates smoothedAudioLevel cleanly on vsync without redundant invalidations
        if (!isLoopRunning && !isStaticPreview && delta > 0.015f) {
            invalidate()
        }
    }

    fun triggerSpin360() {
        val reduced = reduceMotion ?: try {
            JarvisApp.instance.preferences.isReduceMotionEnabled
        } catch (_: Exception) {
            cachedReduceMotion
        }
        if (reduced) return
        spinAnimator?.cancel()
        spinAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 680L
            interpolator = DecelerateInterpolator()
            addUpdateListener { va ->
                spinProgress = va.animatedValue as Float
                invalidate()
            }
        }
        spinAnimator?.start()
    }

    private fun triggerSuccessVariation(variation: Int) {
        successPulseAnimator?.cancel()
        when (variation % 3) {
            1 -> {
                // Variation 1: Emerald Burst + Smooth 360 Celebratory Spin
                triggerSpin360()
                successPulseAnimator = ValueAnimator.ofFloat(1f, 0f).apply {
                    duration = 820L
                    interpolator = DecelerateInterpolator()
                    addUpdateListener { va ->
                        successPulse = va.animatedValue as Float
                        invalidate()
                    }
                }.also { it.start() }
            }
            2 -> {
                // Variation 2: Double Affirmative Cadence Pulse
                successPulseAnimator = ValueAnimator.ofFloat(0.2f, 1f, 0.35f, 0.9f, 0f).apply {
                    duration = 900L
                    interpolator = DecelerateInterpolator()
                    addUpdateListener { va ->
                        successPulse = va.animatedValue as Float
                        invalidate()
                    }
                }.also { it.start() }
            }
            else -> {
                // Variation 0: Crisp Radial Emerald Burst
                successPulseAnimator = ValueAnimator.ofFloat(1f, 0f).apply {
                    duration = 700L
                    interpolator = DecelerateInterpolator()
                    addUpdateListener { va ->
                        successPulse = va.animatedValue as Float
                        invalidate()
                    }
                }.also { it.start() }
            }
        }
    }

    private fun triggerFailureShake(durationMs: Long = 450L) {
        failureShakeAnimator?.cancel()
        failureShakeAnimator = ValueAnimator.ofFloat(1f, 0f).apply {
            duration = durationMs
            interpolator = DecelerateInterpolator()
            addUpdateListener { va ->
                failureShake = va.animatedValue as Float
                invalidate()
            }
        }.also { it.start() }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        syncHardwareLayerType()
        startLoop()
    }

    override fun onDetachedFromWindow() {
        stopLoop()
        uiHandler.removeCallbacks(returnToIdleRunnable)
        colorAnimator?.cancel()
        spinAnimator?.cancel()
        successPulseAnimator?.cancel()
        failureShakeAnimator?.cancel()
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE && windowVisibility == VISIBLE && isAttachedToWindow && !isStaticPreview) {
            startLoop()
        } else {
            stopLoop()
        }
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE && this.visibility == VISIBLE && isAttachedToWindow && !isStaticPreview) {
            startLoop()
        } else {
            stopLoop()
        }
    }

    private fun startLoop() {
        if (isLoopRunning || isStaticPreview || !isAttachedToWindow || visibility != VISIBLE || windowVisibility != VISIBLE) {
            return
        }
        isLoopRunning = true
        lastFrameNanos = 0L
        android.view.Choreographer.getInstance().postFrameCallback(this)
    }

    private fun stopLoop() {
        if (!isLoopRunning) return
        isLoopRunning = false
        android.view.Choreographer.getInstance().removeFrameCallback(this)
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!isLoopRunning) return
        val dt = if (lastFrameNanos == 0L) {
            1f / 60f
        } else {
            ((frameTimeNanos - lastFrameNanos) / 1_000_000_000f).coerceIn(0.001f, 0.05f)
        }
        lastFrameNanos = frameTimeNanos

        // Frame-rate-independent smoothing of high-frequency voice telemetry
        smoothedAudioLevel = integrateSmoothedAudio(smoothedAudioLevel, currentAudioLevel, dt)

        invalidate()
        android.view.Choreographer.getInstance().postFrameCallback(this)
    }

    private fun refreshCachedPreferencesIfNeeded(nowMs: Long) {
        if (nowMs - lastPrefSyncMs < 250L) return
        lastPrefSyncMs = nowMs
        val prefs = try { JarvisApp.instance.preferences } catch (_: Exception) { null }
        cachedReduceMotion = reduceMotion ?: prefs?.isReduceMotionEnabled ?: false
        cachedColorTheme = colorTheme ?: prefs?.avatarColorTheme.orEmpty()
        val animSpeed = prefs?.avatarAnimationSpeed ?: "Normal"
        cachedSpeedMultiplier = when (animSpeed) {
            "Slow" -> 0.55f
            "Fast" -> 1.75f
            else -> 1.0f
        } * (if (cachedReduceMotion) 0.35f else 1.0f)
        cachedConfiguredScale = if (suppressStatusBadge || useContainerBoundsOnly) 1.0f else ((prefs?.avatarScalePercent ?: 100) / 100f).coerceIn(0.5f, 1.5f)
        cachedParticleEnabled = prefs?.isParticleAnimationEnabled ?: true
        cachedWaveformEnabled = prefs?.isAudioWaveformEnabled ?: true
        cachedShowStatusText = prefs?.isShowStatusTextEnabled ?: true

        val resolvedStyle = customAvatarStyle?.takeIf { it.isNotBlank() } ?: run {
            val overlayAvatar = prefs?.taskOverlayAvatar.orEmpty()
            if (overlayAvatar.isNotBlank() &&
                !overlayAvatar.equals("metamuse", ignoreCase = true) &&
                !overlayAvatar.equals("none", ignoreCase = true)
            ) {
                overlayAvatar
            } else {
                prefs?.avatarStyle ?: "MetaMuse"
            }
        }
        if (cachedActiveStyle != resolvedStyle) {
            cachedActiveStyle = resolvedStyle
            cachedStyleLower = resolvedStyle.lowercase(Locale.ROOT).trim()
            cachedIsGrokFamily = com.jarvis.assistant.ui.grok.GrokBotDrawingEngine.isGrokFamilyStyle(resolvedStyle)
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val nowMs = SystemClock.uptimeMillis()
        refreshCachedPreferencesIfNeeded(nowMs)

        val cx = w / 2f
        val cy = h / 2f
        val elapsed = (nowMs - startTime) / 1000f

        val reduceMotionActive = cachedReduceMotion
        val activeColorTheme = cachedColorTheme
        val speedMultiplier = cachedSpeedMultiplier

        // State-based animation rate
        val stateRate = when (currentState) {
            AvatarState.IDLE -> 0.8f
            AvatarState.PAUSED, AvatarState.WAITING -> 0.55f
            AvatarState.THINKING, AvatarState.PLANNING, AvatarState.EXECUTING -> 2.2f
            AvatarState.SPEAKING, AvatarState.LISTENING -> 1.6f
            AvatarState.RECONNECTING -> 1.4f
            AvatarState.RETRYING, AvatarState.WARNING -> 2.0f
            AvatarState.FAILED, AvatarState.ERROR, AvatarState.ENDED -> 0.5f
            else -> 1.0f
        }

        val animTime = elapsed * speedMultiplier * stateRate

        // Fallback smoothing if static/non-looping invalidate occurs
        if (!isLoopRunning) {
            smoothedAudioLevel += (currentAudioLevel - smoothedAudioLevel) * 0.28f
        }

        // Resolve Color Theme tinting alongside semantic state color
        val themedPalette = com.jarvis.assistant.ui.grok.GrokBotDrawingEngine.resolveColorThemePalette(
            colorTheme = activeColorTheme,
            fallbackPrimary = currentPrimaryColor,
            fallbackSecondary = currentSecondaryColor,
            state = currentState
        )
        val effectPrimary = themedPalette.primaryColor
        val effectSecondary = themedPalette.secondaryColor

        val activeScale = if (useContainerBoundsOnly) 1.0f else (cachedConfiguredScale * avatarScaleFactor)

        canvas.save()
        canvas.scale(activeScale, activeScale, cx, cy)

        val shakeX = if (failureShake > 0.01f) (sin(animTime * 35.0).toFloat() * dp(4f) * failureShake) else 0f
        val drawCx = cx + shakeX
        val drawCy = cy

        val baseRadius = (minOf(w, h) * 0.36f).coerceAtLeast(dp(8f))
        val pulseScale = 1.0f + (sin(animTime * 2.8).toFloat() * 0.08f) + (smoothedAudioLevel * 0.30f) + (successPulse * 0.35f)
        val coreRadius = baseRadius * pulseScale
        val activeStyle = cachedActiveStyle

        // Background Radial Glow Aura (cached shader updated only on geometry/color change)
        val glowRadius = (coreRadius * 2.2f).coerceAtLeast(1f)
        if (cachedGlowShader == null ||
            kotlin.math.abs(cachedGlowCx - drawCx) > 0.5f ||
            kotlin.math.abs(cachedGlowCy - drawCy) > 0.5f ||
            kotlin.math.abs(cachedGlowRadius - glowRadius) > 1.5f ||
            cachedGlowPrimary != effectPrimary ||
            cachedGlowSecondary != effectSecondary
        ) {
            cachedGlowCx = drawCx
            cachedGlowCy = drawCy
            cachedGlowRadius = glowRadius
            cachedGlowPrimary = effectPrimary
            cachedGlowSecondary = effectSecondary
            cachedGlowShader = RadialGradient(
                drawCx, drawCy, glowRadius,
                intArrayOf(
                    Color.argb(145, Color.red(effectPrimary), Color.green(effectPrimary), Color.blue(effectPrimary)),
                    Color.argb(60, Color.red(effectSecondary), Color.green(effectSecondary), Color.blue(effectSecondary)),
                    Color.TRANSPARENT
                ),
                floatArrayOf(0f, 0.65f, 1f),
                Shader.TileMode.CLAMP
            )
        }
        glowPaint.shader = cachedGlowShader
        canvas.drawCircle(drawCx, drawCy, glowRadius, glowPaint)

        // Orbiting Particles (enabled for all avatar styles)
        if (cachedParticleEnabled) {
            drawParticles(canvas, drawCx, drawCy, coreRadius, animTime, reduceMotionActive, effectPrimary, effectSecondary)
        }

        // Reactive Audio Waveform (active during speech/listening or any detected voice energy)
        if (cachedWaveformEnabled && (currentState == AvatarState.LISTENING || currentState == AvatarState.SPEAKING || smoothedAudioLevel > 0.02f || backgroundEffectsOnly)) {
            drawAudioWaveform(canvas, drawCx, drawCy, coreRadius, animTime, effectPrimary, effectSecondary)
        }

        if (!backgroundEffectsOnly) {
            val keyframes = com.jarvis.assistant.ui.grok.GrokBotDrawingEngine.evaluateRoboticKeyframes(
                animTimeSec = elapsed * speedMultiplier,
                state = currentState,
                audioLevel = smoothedAudioLevel,
                reduceMotion = reduceMotionActive,
                manualSpinProgress = spinProgress
            )
            val scanTx = keyframes.scanOffsetRatio * coreRadius * 0.18f
            val nodTy = keyframes.nodOffsetRatio * coreRadius * 0.14f

            canvas.save()
            canvas.translate(scanTx, nodTy)
            canvas.rotate(keyframes.tiltDeg + keyframes.spinDeg, drawCx, drawCy)
            drawAvatarStyle(canvas, drawCx, drawCy, coreRadius, animTime, activeStyle, activeColorTheme)
            canvas.restore()
        }

        canvas.restore()

        if (!suppressStatusBadge && cachedShowStatusText) {
            drawStatusBadge(canvas, cx, h - dp(4f))
        }
    }

    private fun drawParticles(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        coreR: Float,
        time: Float,
        reduceMotion: Boolean,
        primaryTint: Int = currentPrimaryColor,
        secondaryTint: Int = currentSecondaryColor
    ) {
        val count = particles.size
        val isPixelStyle = cachedStyleLower == "pixel"
        val motionFactor = if (reduceMotion) 0.1f else 1.0f
        for (i in 0 until count) {
            val p = particles[i]
            val currentAngle = (p.angle + (time * 50f * p.speed * motionFactor)) % 360f
            val rad = currentAngle * 0.017453292f

            val r = (coreR * 1.15f) + (p.radius * 0.45f)
            val px = cx + cos(rad) * r
            val py = cy + sin(rad) * r

            val pColor = if (i and 1 == 0) primaryTint else secondaryTint
            particlePaint.color = pColor
            particlePaint.alpha = ((p.alpha * 255).toInt()).coerceIn(40, 240)

            if (isPixelStyle) {
                val half = p.size * 0.5f
                canvas.drawRect(px - half, py - half, px + half, py + half, particlePaint)
            } else {
                canvas.drawCircle(px, py, p.size, particlePaint)
            }
        }
    }

    private fun drawAudioWaveform(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        coreR: Float,
        time: Float,
        primaryTint: Int = currentPrimaryColor,
        secondaryTint: Int = currentSecondaryColor
    ) {
        val bars = 16
        val barRadius = coreR * 1.35f
        waveformPaint.strokeWidth = dp(2.2f)

        for (i in 0 until bars) {
            val angleDeg = (i * (360f / bars)) + (time * 20f)
            val rad = angleDeg * 0.017453292f
            val c = cos(rad)
            val s = sin(rad)

            val harmonic = sin(time * 6.0f + i * 0.8f) * 0.5f + 0.5f
            val barHeight = dp(2f) + (smoothedAudioLevel * dp(12f)) + (harmonic * dp(3f))

            val startX = cx + c * barRadius
            val startY = cy + s * barRadius
            val endR = barRadius + barHeight
            val endX = cx + c * endR
            val endY = cy + s * endR

            waveformPaint.color = if (i and 1 == 0) primaryTint else secondaryTint
            waveformPaint.alpha = ((140 + (smoothedAudioLevel * 115)).toInt()).coerceIn(60, 255)
            canvas.drawLine(startX, startY, endX, endY, waveformPaint)
        }
    }

    private fun drawAvatarStyle(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        radius: Float,
        time: Float,
        style: String,
        colorTheme: String = ""
    ) {
        if (cachedIsGrokFamily) {
            val grokState = com.jarvis.assistant.ui.grok.GrokBotDrawingEngine.GrokBotState.fromAvatarState(currentState)
            com.jarvis.assistant.ui.grok.GrokBotDrawingEngine.drawCuteOrGrokBot(
                canvas = canvas,
                cx = cx,
                cy = cy,
                radius = radius,
                state = grokState,
                animTime = time,
                audioLevel = smoothedAudioLevel,
                scaleFactor = 1.0f,
                avatarStyle = style,
                colorTheme = colorTheme
            )
            return
        }

        when (cachedStyleLower) {
            "droid", "robot" -> drawDroidAvatar(canvas, cx, cy, radius, time)
            "cat" -> drawCatAvatar(canvas, cx, cy, radius, time)
            "ghost" -> drawGhostAvatar(canvas, cx, cy, radius, time)
            "alien" -> drawAlienAvatar(canvas, cx, cy, radius, time)
            "flower" -> drawFlowerAvatar(canvas, cx, cy, radius, time)
            "star" -> drawStarAvatar(canvas, cx, cy, radius, time)
            "cloud" -> drawCloudAvatar(canvas, cx, cy, radius, time)
            "drop" -> drawDropAvatar(canvas, cx, cy, radius)
            "blob" -> drawBlobAvatar(canvas, cx, cy, radius, time)
            "mech" -> drawMechAvatar(canvas, cx, cy, radius, time)
            "pebble" -> drawPebbleAvatar(canvas, cx, cy, radius)
            "pill" -> drawPillAvatar(canvas, cx, cy, radius)
            "puddle" -> drawPuddleAvatar(canvas, cx, cy, radius)
            "hexagon" -> drawHexagonAvatar(canvas, cx, cy, radius)
            "triangle" -> drawTriangleAvatar(canvas, cx, cy, radius)
            "circle" -> drawCircleAvatar(canvas, cx, cy, radius)
            "square" -> drawSquareAvatar(canvas, cx, cy, radius)
            "neon" -> {
                ringPaint.strokeWidth = dp(3.2f)
                ringPaint.color = currentPrimaryColor
                canvas.drawCircle(cx, cy, radius * 0.95f, ringPaint)

                corePaint.color = currentSecondaryColor
                corePaint.alpha = 230
                canvas.drawCircle(cx, cy, radius * 0.55f, corePaint)

                corePaint.color = Color.WHITE
                corePaint.alpha = 245
                canvas.drawCircle(cx, cy, radius * 0.25f, corePaint)
            }
            "cosmic" -> {
                ringPaint.strokeWidth = dp(2.0f)
                ringPaint.color = currentSecondaryColor
                reusableRect.set(cx - radius * 0.88f, cy - radius * 0.88f, cx + radius * 0.88f, cy + radius * 0.88f)
                canvas.drawArc(reusableRect, time * 70f, 240f, false, ringPaint)

                corePaint.color = currentPrimaryColor
                corePaint.alpha = 210
                canvas.drawCircle(cx, cy, radius * 0.65f, corePaint)

                corePaint.color = Color.WHITE
                corePaint.alpha = 255
                canvas.drawCircle(cx, cy, radius * 0.22f, corePaint)
            }
            "minimal" -> {
                ringPaint.strokeWidth = dp(2.4f)
                ringPaint.color = currentPrimaryColor
                canvas.drawCircle(cx, cy, radius * 0.9f, ringPaint)

                ringPaint.strokeWidth = dp(1.8f)
                ringPaint.color = currentSecondaryColor
                canvas.drawCircle(cx, cy, radius * 0.6f, ringPaint)

                corePaint.color = currentPrimaryColor
                corePaint.alpha = 240
                canvas.drawCircle(cx, cy, radius * 0.28f, corePaint)
            }
            "pixel" -> {
                val step = dp(4f)
                val halfSteps = 4
                val halfSize = step * 0.42f
                for (x in -halfSteps..halfSteps) {
                    for (y in -halfSteps..halfSteps) {
                        val distSq = x * x + y * y
                        if (distSq <= 14) {
                            corePaint.color = if (distSq <= 4) currentSecondaryColor else currentPrimaryColor
                            val px = cx + x * step
                            val py = cy + y * step
                            canvas.drawRect(px - halfSize, py - halfSize, px + halfSize, py + halfSize, corePaint)
                        }
                    }
                }
            }
            "classic" -> {
                corePaint.color = currentPrimaryColor
                corePaint.alpha = 220
                canvas.drawCircle(cx, cy, radius * 0.72f, corePaint)

                ringPaint.strokeWidth = dp(2.6f)
                ringPaint.color = currentSecondaryColor
                reusableRect.set(cx - radius * 0.96f, cy - radius * 0.96f, cx + radius * 0.96f, cy + radius * 0.96f)
                canvas.drawArc(reusableRect, time * 45f, 270f, false, ringPaint)

                corePaint.color = Color.WHITE
                corePaint.alpha = 240
                canvas.drawCircle(cx, cy, radius * 0.28f, corePaint)
            }
            else -> {
                // "MetaMuse" - Official 3D Cyber-Cat Character Avatar (Default)
                drawMetaMuseAvatar(canvas, cx, cy, radius, time)
            }
        }
    }

    /**
     * Renders Adorable Cyber Cat Avatar:
     * - Pointy cute cat ears with soft pink inner pads
     * - Porcelain rounded head with whisker strokes
     * - Big sparkling anime eyes that blink and smile
     */
    private fun drawCatAvatar(canvas: Canvas, cx: Float, cy: Float, r: Float, time: Float) {
        val headY = cy + dp(2f)

        earLeftPath.reset()
        earLeftPath.moveTo(cx - r * 0.65f, headY - r * 0.15f)
        earLeftPath.lineTo(cx - r * 0.68f, headY - r * 0.78f)
        earLeftPath.lineTo(cx - r * 0.22f, headY - r * 0.45f)
        earLeftPath.close()

        earRightPath.reset()
        earRightPath.moveTo(cx + r * 0.65f, headY - r * 0.15f)
        earRightPath.lineTo(cx + r * 0.68f, headY - r * 0.78f)
        earRightPath.lineTo(cx + r * 0.22f, headY - r * 0.45f)
        earRightPath.close()

        headPaint.color = COLOR_CAT_EAR
        canvas.drawPath(earLeftPath, headPaint)
        canvas.drawPath(earRightPath, headPaint)

        accentPaint.color = COLOR_BLUSH_PINK
        innerEarLeftPath.reset()
        innerEarLeftPath.moveTo(cx - r * 0.58f, headY - r * 0.20f)
        innerEarLeftPath.lineTo(cx - r * 0.62f, headY - r * 0.68f)
        innerEarLeftPath.lineTo(cx - r * 0.28f, headY - r * 0.42f)
        innerEarLeftPath.close()

        innerEarRightPath.reset()
        innerEarRightPath.moveTo(cx + r * 0.58f, headY - r * 0.20f)
        innerEarRightPath.lineTo(cx + r * 0.62f, headY - r * 0.68f)
        innerEarRightPath.lineTo(cx + r * 0.28f, headY - r * 0.42f)
        innerEarRightPath.close()
        canvas.drawPath(innerEarLeftPath, accentPaint)
        canvas.drawPath(innerEarRightPath, accentPaint)

        headPaint.color = COLOR_CAT_HEAD
        canvas.drawCircle(cx, headY, r * 0.65f, headPaint)

        val blinkCycle = (time * 1.3f) % 4.0f
        val isBlinking = blinkCycle > 3.82f
        val eyeSpacing = r * 0.28f
        val eyeY = headY - dp(2f)
        val eyeR = dp(4f)

        if (isBlinking) {
            strokePaint.color = COLOR_SLATE_800
            strokePaint.strokeWidth = dp(2f)
            reusableRect.set(cx - eyeSpacing - eyeR, eyeY - eyeR, cx - eyeSpacing + eyeR, eyeY + eyeR)
            canvas.drawArc(reusableRect, 200f, 140f, false, strokePaint)
            reusableRect.set(cx + eyeSpacing - eyeR, eyeY - eyeR, cx + eyeSpacing + eyeR, eyeY + eyeR)
            canvas.drawArc(reusableRect, 200f, 140f, false, strokePaint)
        } else {
            eyePaint.color = COLOR_SLATE_800
            canvas.drawCircle(cx - eyeSpacing, eyeY, eyeR, eyePaint)
            canvas.drawCircle(cx + eyeSpacing, eyeY, eyeR, eyePaint)
            eyePaint.color = Color.WHITE
            canvas.drawCircle(cx - eyeSpacing - dp(1.2f), eyeY - dp(1.2f), dp(1.4f), eyePaint)
            canvas.drawCircle(cx + eyeSpacing - dp(1.2f), eyeY - dp(1.2f), dp(1.4f), eyePaint)
        }

        accentPaint.color = COLOR_CAT_NOSE
        canvas.drawCircle(cx, headY + dp(3.5f), dp(2.2f), accentPaint)

        strokePaint.color = COLOR_SLATE_500
        strokePaint.strokeWidth = dp(1.5f)
        canvas.drawLine(cx - r * 0.35f, headY + dp(2f), cx - r * 0.68f, headY, strokePaint)
        canvas.drawLine(cx - r * 0.35f, headY + dp(6f), cx - r * 0.68f, headY + dp(8f), strokePaint)
        canvas.drawLine(cx + r * 0.35f, headY + dp(2f), cx + r * 0.68f, headY, strokePaint)
        canvas.drawLine(cx + r * 0.35f, headY + dp(6f), cx + r * 0.68f, headY + dp(8f), strokePaint)

        mouthPaint.color = COLOR_SLATE_800
        mouthPaint.strokeWidth = dp(1.6f)
        reusableRect.set(cx - dp(5f), headY + dp(3.5f), cx, headY + dp(8.5f))
        canvas.drawArc(reusableRect, 20f, 140f, false, mouthPaint)
        reusableRect.set(cx, headY + dp(3.5f), cx + dp(5f), headY + dp(8.5f))
        canvas.drawArc(reusableRect, 20f, 140f, false, mouthPaint)
    }

    private fun drawGhostAvatar(canvas: Canvas, cx: Float, cy: Float, r: Float, time: Float) {
        val bob = sin(time * 3.2).toFloat() * dp(3.5f)
        val ghostY = cy + bob
        val ghostW = r * 0.68f
        val ghostH = r * 0.85f

        reusablePath.reset()
        reusablePath.moveTo(cx - ghostW, ghostY + ghostH * 0.2f)
        reusablePath.lineTo(cx - ghostW, ghostY - ghostH * 0.2f)
        reusableRect.set(cx - ghostW, ghostY - ghostH * 0.6f, cx + ghostW, ghostY + ghostH * 0.2f)
        reusablePath.arcTo(reusableRect, 180f, 180f, false)
        reusablePath.lineTo(cx + ghostW, ghostY + ghostH * 0.2f)

        val waveW = (ghostW * 2f) / 3f
        reusablePath.quadTo(cx + ghostW - waveW * 0.5f, ghostY + ghostH * 0.55f, cx + ghostW - waveW, ghostY + ghostH * 0.25f)
        reusablePath.quadTo(cx - waveW * 0.5f, ghostY + ghostH * 0.55f, cx - waveW, ghostY + ghostH * 0.25f)
        reusablePath.quadTo(cx - ghostW + waveW * 0.5f, ghostY + ghostH * 0.55f, cx - ghostW, ghostY + ghostH * 0.2f)
        reusablePath.close()

        headPaint.color = COLOR_GHOST_WHITE
        canvas.drawPath(reusablePath, headPaint)

        accentPaint.color = COLOR_BLUSH_PINK
        accentPaint.alpha = 180
        canvas.drawCircle(cx - ghostW * 0.45f, ghostY + dp(4f), dp(3.5f), accentPaint)
        canvas.drawCircle(cx + ghostW * 0.45f, ghostY + dp(4f), dp(3.5f), accentPaint)

        eyePaint.color = COLOR_SLATE_900
        val eyeY = ghostY - dp(2f)
        canvas.drawCircle(cx - dp(7f), eyeY, dp(3.8f), eyePaint)
        canvas.drawCircle(cx + dp(7f), eyeY, dp(3.8f), eyePaint)

        eyePaint.color = Color.WHITE
        canvas.drawCircle(cx - dp(8f), eyeY - dp(1.2f), dp(1.5f), eyePaint)
        canvas.drawCircle(cx + dp(6f), eyeY - dp(1.2f), dp(1.5f), eyePaint)

        mouthPaint.color = COLOR_SLATE_900
        mouthPaint.strokeWidth = dp(1.8f)
        reusableRect.set(cx - dp(4f), ghostY + dp(4f), cx + dp(4f), ghostY + dp(10f))
        canvas.drawArc(reusableRect, 20f, 140f, false, mouthPaint)
    }

    private fun drawAlienAvatar(canvas: Canvas, cx: Float, cy: Float, r: Float, time: Float) {
        val headY = cy + dp(2f)
        val antSway = sin(time * 3.5).toFloat() * dp(3f)
        strokePaint.strokeWidth = dp(2f)
        strokePaint.color = COLOR_ALIEN_GREEN
        canvas.drawLine(cx - r * 0.3f, headY - r * 0.55f, cx - r * 0.45f + antSway, headY - r * 0.95f, strokePaint)
        canvas.drawLine(cx + r * 0.3f, headY - r * 0.55f, cx + r * 0.45f + antSway, headY - r * 0.95f, strokePaint)

        accentPaint.color = COLOR_ALIEN_GLOW
        canvas.drawCircle(cx - r * 0.45f + antSway, headY - r * 0.95f, dp(4.5f), accentPaint)
        canvas.drawCircle(cx + r * 0.45f + antSway, headY - r * 0.95f, dp(4.5f), accentPaint)

        headPaint.color = COLOR_ALIEN_GREEN
        reusableRect.set(cx - r * 0.65f, headY - r * 0.65f, cx + r * 0.65f, headY + r * 0.60f)
        canvas.drawOval(reusableRect, headPaint)

        eyePaint.color = COLOR_SLATE_900
        val eyeW = r * 0.24f
        val eyeH = r * 0.32f
        canvas.save()
        canvas.rotate(-15f, cx - r * 0.28f, headY)
        reusableRect.set(cx - r * 0.28f - eyeW / 2f, headY - eyeH / 2f, cx - r * 0.28f + eyeW / 2f, headY + eyeH / 2f)
        canvas.drawOval(reusableRect, eyePaint)
        canvas.restore()

        canvas.save()
        canvas.rotate(15f, cx + r * 0.28f, headY)
        reusableRect.set(cx + r * 0.28f - eyeW / 2f, headY - eyeH / 2f, cx + r * 0.28f + eyeW / 2f, headY + eyeH / 2f)
        canvas.drawOval(reusableRect, eyePaint)
        canvas.restore()

        eyePaint.color = Color.WHITE
        canvas.drawCircle(cx - r * 0.25f, headY - dp(3f), dp(2.2f), eyePaint)
        canvas.drawCircle(cx + r * 0.25f, headY - dp(3f), dp(2.2f), eyePaint)

        mouthPaint.color = COLOR_SLATE_800
        mouthPaint.strokeWidth = dp(1.8f)
        reusableRect.set(cx - dp(4f), headY + dp(8f), cx + dp(4f), headY + dp(14f))
        canvas.drawArc(reusableRect, 20f, 140f, false, mouthPaint)
    }

    private fun drawFlowerAvatar(canvas: Canvas, cx: Float, cy: Float, r: Float, time: Float) {
        val petals = 6
        val petalDist = r * 0.44f
        val petalR = r * 0.32f

        headPaint.color = COLOR_FLOWER_GREEN
        for (i in 0 until petals) {
            val angle = i * (360f / petals) + (time * 12f)
            val rad = angle * 0.017453292f
            val px = cx + cos(rad) * petalDist
            val py = cy + sin(rad) * petalDist
            canvas.drawCircle(px, py, petalR, headPaint)
        }

        headPaint.color = COLOR_SUN_YELLOW
        canvas.drawCircle(cx, cy, r * 0.42f, headPaint)

        eyePaint.color = COLOR_SLATE_800
        canvas.drawCircle(cx - dp(5f), cy - dp(2f), dp(2.5f), eyePaint)
        canvas.drawCircle(cx + dp(5f), cy - dp(2f), dp(2.5f), eyePaint)

        mouthPaint.color = COLOR_SLATE_800
        mouthPaint.strokeWidth = dp(1.8f)
        reusableRect.set(cx - dp(4f), cy + dp(1f), cx + dp(4f), cy + dp(7f))
        canvas.drawArc(reusableRect, 20f, 140f, false, mouthPaint)
    }

    private fun drawStarAvatar(canvas: Canvas, cx: Float, cy: Float, r: Float, time: Float) {
        reusablePath.reset()
        val points = 5
        val outerR = r * 0.78f
        val innerR = outerR * 0.48f

        for (i in 0 until points * 2) {
            val angle = i * (Math.PI / points) - (Math.PI / 2) + (time * 0.25)
            val currR = if (i % 2 == 0) outerR else innerR
            val px = cx + (cos(angle) * currR).toFloat()
            val py = cy + (sin(angle) * currR).toFloat()
            if (i == 0) reusablePath.moveTo(px, py) else reusablePath.lineTo(px, py)
        }
        reusablePath.close()

        headPaint.color = COLOR_STAR_GOLD
        canvas.drawPath(reusablePath, headPaint)

        eyePaint.color = COLOR_SLATE_800
        canvas.drawCircle(cx - dp(5.5f), cy - dp(1f), dp(2.5f), eyePaint)
        canvas.drawCircle(cx + dp(5.5f), cy - dp(1f), dp(2.5f), eyePaint)

        eyePaint.color = Color.WHITE
        canvas.drawCircle(cx - dp(6.2f), cy - dp(1.8f), dp(1.0f), eyePaint)
        canvas.drawCircle(cx + dp(4.8f), cy - dp(1.8f), dp(1.0f), eyePaint)

        accentPaint.color = COLOR_CHEEK_RED
        accentPaint.alpha = 180
        canvas.drawCircle(cx - dp(8f), cy + dp(3.5f), dp(2.2f), accentPaint)
        canvas.drawCircle(cx + dp(8f), cy + dp(3.5f), dp(2.2f), accentPaint)

        mouthPaint.color = COLOR_SLATE_800
        mouthPaint.strokeWidth = dp(1.8f)
        reusableRect.set(cx - dp(4f), cy + dp(1.5f), cx + dp(4f), cy + dp(7.5f))
        canvas.drawArc(reusableRect, 20f, 140f, false, mouthPaint)
    }

    private fun drawCloudAvatar(canvas: Canvas, cx: Float, cy: Float, r: Float, time: Float) {
        val hover = sin(time * 2.8).toFloat() * dp(2f)
        val cloudY = cy + hover

        headPaint.color = COLOR_CLOUD_SKY
        canvas.drawCircle(cx - r * 0.35f, cloudY, r * 0.36f, headPaint)
        canvas.drawCircle(cx + r * 0.35f, cloudY, r * 0.36f, headPaint)
        canvas.drawCircle(cx, cloudY - r * 0.22f, r * 0.42f, headPaint)
        reusableRect.set(cx - r * 0.55f, cloudY - r * 0.1f, cx + r * 0.55f, cloudY + r * 0.38f)
        canvas.drawRoundRect(reusableRect, dp(10f), dp(10f), headPaint)

        eyePaint.color = COLOR_SLATE_900
        canvas.drawCircle(cx - dp(6f), cloudY, dp(2.6f), eyePaint)
        canvas.drawCircle(cx + dp(6f), cloudY, dp(2.6f), eyePaint)

        mouthPaint.color = COLOR_SLATE_900
        mouthPaint.strokeWidth = dp(1.8f)
        reusableRect.set(cx - dp(4f), cloudY + dp(2f), cx + dp(4f), cy + dp(8f))
        canvas.drawArc(reusableRect, 20f, 140f, false, mouthPaint)
    }

    private fun drawDropAvatar(canvas: Canvas, cx: Float, cy: Float, r: Float) {
        reusablePath.reset()
        reusablePath.moveTo(cx, cy - r * 0.78f)
        reusablePath.cubicTo(cx + r * 0.65f, cy, cx + r * 0.55f, cy + r * 0.65f, cx, cy + r * 0.65f)
        reusablePath.cubicTo(cx - r * 0.55f, cy + r * 0.65f, cx - r * 0.65f, cy, cx, cy - r * 0.78f)
        reusablePath.close()

        headPaint.color = COLOR_DROP_CYAN
        canvas.drawPath(reusablePath, headPaint)

        accentPaint.color = Color.WHITE
        accentPaint.alpha = 180
        canvas.drawCircle(cx - r * 0.22f, cy - r * 0.18f, dp(3.5f), accentPaint)

        eyePaint.color = Color.WHITE
        canvas.drawCircle(cx - dp(5.5f), cy + dp(4f), dp(2.6f), eyePaint)
        canvas.drawCircle(cx + dp(5.5f), cy + dp(4f), dp(2.6f), eyePaint)

        mouthPaint.color = Color.WHITE
        mouthPaint.strokeWidth = dp(1.8f)
        reusableRect.set(cx - dp(3.5f), cy + dp(7f), cx + dp(3.5f), cy + dp(12f))
        canvas.drawArc(reusableRect, 20f, 140f, false, mouthPaint)
    }

    private fun drawBlobAvatar(canvas: Canvas, cx: Float, cy: Float, r: Float, time: Float) {
        val squishX = 1.0f + sin(time * 4.0).toFloat() * 0.08f
        val squishY = 1.0f - sin(time * 4.0).toFloat() * 0.08f

        headPaint.color = COLOR_BLOB_EMERALD
        canvas.save()
        canvas.scale(squishX, squishY, cx, cy)
        reusableRect.set(cx - r * 0.68f, cy - r * 0.55f, cx + r * 0.68f, cy + r * 0.65f)
        canvas.drawRoundRect(reusableRect, r * 0.5f, r * 0.5f, headPaint)

        accentPaint.color = COLOR_BLUSH_PINK
        accentPaint.alpha = 160
        canvas.drawCircle(cx - r * 0.38f, cy + dp(4f), dp(3.2f), accentPaint)
        canvas.drawCircle(cx + r * 0.38f, cy + dp(4f), dp(3.2f), accentPaint)

        eyePaint.color = COLOR_BLOB_DARK
        canvas.drawCircle(cx - dp(6.5f), cy - dp(2f), dp(2.8f), eyePaint)
        canvas.drawCircle(cx + dp(6.5f), cy - dp(2f), dp(2.8f), eyePaint)

        mouthPaint.color = COLOR_BLOB_DARK
        mouthPaint.strokeWidth = dp(1.8f)
        reusableRect.set(cx - dp(4f), cy + dp(2f), cx + dp(4f), cy + dp(8f))
        canvas.drawArc(reusableRect, 20f, 140f, false, mouthPaint)
        canvas.restore()
    }

    private fun drawMechAvatar(canvas: Canvas, cx: Float, cy: Float, r: Float, time: Float) {
        val headY = cy + dp(1f)

        strokePaint.strokeWidth = dp(2.8f)
        strokePaint.color = COLOR_SLATE_500
        canvas.drawLine(cx - r * 0.55f, headY - r * 0.4f, cx - r * 0.70f, headY - r * 0.85f, strokePaint)
        canvas.drawLine(cx + r * 0.55f, headY - r * 0.4f, cx + r * 0.70f, headY - r * 0.85f, strokePaint)

        accentPaint.color = currentPrimaryColor
        canvas.drawCircle(cx - r * 0.70f, headY - r * 0.85f, dp(3.5f), accentPaint)
        canvas.drawCircle(cx + r * 0.70f, headY - r * 0.85f, dp(3.5f), accentPaint)

        headPaint.color = COLOR_SLATE_700
        reusableRect.set(cx - r * 0.65f, headY - r * 0.6f, cx + r * 0.65f, headY + r * 0.6f)
        canvas.drawRoundRect(reusableRect, dp(10f), dp(10f), headPaint)

        visorPaint.color = COLOR_SLATE_900
        reusableRect.set(cx - r * 0.52f, headY - r * 0.22f, cx + r * 0.52f, headY + r * 0.25f)
        canvas.drawRoundRect(reusableRect, dp(6f), dp(6f), visorPaint)

        val scanX = cx + sin(time * 5.0).toFloat() * (r * 0.32f)
        eyePaint.color = currentPrimaryColor
        reusableRect.set(scanX - dp(4f), headY - dp(3f), scanX + dp(4f), headY + dp(3f))
        canvas.drawRoundRect(reusableRect, dp(2f), dp(2f), eyePaint)
    }

    private fun drawPebbleAvatar(canvas: Canvas, cx: Float, cy: Float, r: Float) {
        headPaint.color = COLOR_ALIEN_GLOW
        reusableRect.set(cx - r * 0.65f, cy - r * 0.5f, cx + r * 0.65f, cy + r * 0.5f)
        canvas.drawRoundRect(reusableRect, r * 0.45f, r * 0.45f, headPaint)
        drawGenericFace(canvas, cx, cy)
    }

    private fun drawPillAvatar(canvas: Canvas, cx: Float, cy: Float, r: Float) {
        reusableRect.set(cx - r * 0.72f, cy - r * 0.38f, cx + r * 0.72f, cy + r * 0.38f)
        headPaint.color = COLOR_PILL_INDIGO
        canvas.drawRoundRect(reusableRect, r * 0.38f, r * 0.38f, headPaint)
        drawGenericFace(canvas, cx, cy)
    }

    private fun drawPuddleAvatar(canvas: Canvas, cx: Float, cy: Float, r: Float) {
        headPaint.color = COLOR_PUDDLE_PINK
        reusableRect.set(cx - r * 0.72f, cy - r * 0.45f, cx + r * 0.72f, cy + r * 0.45f)
        canvas.drawOval(reusableRect, headPaint)
        drawGenericFace(canvas, cx, cy)
    }

    private fun drawHexagonAvatar(canvas: Canvas, cx: Float, cy: Float, r: Float) {
        reusablePath.reset()
        val sides = 6
        for (i in 0 until sides) {
            val angle = i * (2 * Math.PI / sides) - (Math.PI / 2)
            val px = cx + (cos(angle) * r * 0.72f).toFloat()
            val py = cy + (sin(angle) * r * 0.72f).toFloat()
            if (i == 0) reusablePath.moveTo(px, py) else reusablePath.lineTo(px, py)
        }
        reusablePath.close()
        headPaint.color = currentPrimaryColor
        canvas.drawPath(reusablePath, headPaint)
        drawGenericFace(canvas, cx, cy)
    }

    private fun drawTriangleAvatar(canvas: Canvas, cx: Float, cy: Float, r: Float) {
        reusablePath.reset()
        val sides = 3
        for (i in 0 until sides) {
            val angle = i * (2 * Math.PI / sides) - (Math.PI / 2)
            val px = cx + (cos(angle) * r * 0.75f).toFloat()
            val py = cy + (sin(angle) * r * 0.75f).toFloat()
            if (i == 0) reusablePath.moveTo(px, py) else reusablePath.lineTo(px, py)
        }
        reusablePath.close()
        headPaint.color = COLOR_TRIANGLE_PURPLE
        canvas.drawPath(reusablePath, headPaint)
        drawGenericFace(canvas, cx, cy + dp(2f))
    }

    private fun drawCircleAvatar(canvas: Canvas, cx: Float, cy: Float, r: Float) {
        headPaint.color = COLOR_CIRCLE_PURPLE
        canvas.drawCircle(cx, cy, r * 0.65f, headPaint)
        drawGenericFace(canvas, cx, cy)
    }

    private fun drawSquareAvatar(canvas: Canvas, cx: Float, cy: Float, r: Float) {
        headPaint.color = COLOR_SQUARE_SKY
        reusableRect.set(cx - r * 0.55f, cy - r * 0.55f, cx + r * 0.55f, cy + r * 0.55f)
        canvas.drawRoundRect(reusableRect, dp(10f), dp(10f), headPaint)
        drawGenericFace(canvas, cx, cy)
    }

    private fun drawGenericFace(canvas: Canvas, cx: Float, cy: Float) {
        eyePaint.color = COLOR_SLATE_900
        canvas.drawCircle(cx - dp(5.5f), cy - dp(2f), dp(2.5f), eyePaint)
        canvas.drawCircle(cx + dp(5.5f), cy - dp(2f), dp(2.5f), eyePaint)
        mouthPaint.color = COLOR_SLATE_900
        mouthPaint.strokeWidth = dp(1.8f)
        reusableRect.set(cx - dp(3.5f), cy + dp(1f), cx + dp(3.5f), cy + dp(6.5f))
        canvas.drawArc(reusableRect, 20f, 140f, false, mouthPaint)
    }

    /**
     * Renders the Cute Material Droid Character with zero per-frame allocations.
     */
    private fun drawDroidAvatar(canvas: Canvas, cx: Float, cy: Float, r: Float, time: Float) {
        val headY = cy + r * 0.06f
        val halfW = r * 0.78f
        val halfH = r * 0.72f
        val headTop = headY - halfH
        val headBottom = headY + halfH
        val headCorner = r * 0.56f

        val eyeGlowColor = when (currentState) {
            AvatarState.SPEAKING -> COLOR_DROID_SPEAKING
            AvatarState.THINKING, AvatarState.EXECUTING, AvatarState.VERIFYING -> COLOR_STAR_GOLD
            AvatarState.FAILED -> COLOR_DROID_FAILED
            AvatarState.PAUSED -> COLOR_DROID_PAUSED
            AvatarState.LISTENING -> COLOR_SQUARE_SKY
            else -> currentPrimaryColor
        }

        // 1. Single Centered Top Antenna Stem + Glowing Orb Tip
        strokePaint.strokeWidth = maxOf(1.6f, r * 0.07f)
        strokePaint.color = COLOR_SQUARE_SKY
        strokePaint.strokeCap = Paint.Cap.ROUND
        val antBaseY = headTop + r * 0.02f
        val antTipY = headTop - r * 0.22f
        canvas.drawLine(cx, antBaseY, cx, antTipY, strokePaint)

        val tipR = maxOf(2f, r * 0.105f) + (smoothedAudioLevel * r * 0.055f)
        accentPaint.color = eyeGlowColor
        accentPaint.alpha = 95
        canvas.drawCircle(cx, antTipY, tipR * 1.75f, accentPaint)
        accentPaint.alpha = 255
        canvas.drawCircle(cx, antTipY, tipR, accentPaint)

        // 2. Left & Right Blue Headphone Ear Capsules (cached shader)
        val earW = r * 0.19f
        val earHalfH = r * 0.27f
        val earCy = headY + r * 0.02f
        val earTop = earCy - earHalfH
        val earBottom = earCy + earHalfH
        if (cachedDroidEarShader == null ||
            kotlin.math.abs(cachedDroidEarTop - earTop) > 1f ||
            kotlin.math.abs(cachedDroidEarBottom - earBottom) > 1f
        ) {
            cachedDroidEarTop = earTop
            cachedDroidEarBottom = earBottom
            cachedDroidEarShader = LinearGradient(
                0f, earTop, 0f, earBottom,
                COLOR_DROID_EAR_TOP, COLOR_DROID_EAR_BOTTOM,
                Shader.TileMode.CLAMP
            )
        }
        headPaint.shader = cachedDroidEarShader
        reusableRect.set(cx - halfW - earW * 0.65f, earTop, cx - halfW + earW * 0.35f, earBottom)
        canvas.drawRoundRect(reusableRect, earW * 0.5f, earW * 0.5f, headPaint)
        reusableRect.set(cx + halfW - earW * 0.35f, earTop, cx + halfW + earW * 0.65f, earBottom)
        canvas.drawRoundRect(reusableRect, earW * 0.5f, earW * 0.5f, headPaint)

        // 3. Main Droid Squircle Head (cached gradient) + Crisp White Border
        val headLeft = cx - halfW
        val headRight = cx + halfW
        if (cachedDroidHeadShader == null ||
            kotlin.math.abs(cachedDroidHeadLeft - headLeft) > 1f ||
            kotlin.math.abs(cachedDroidHeadTop - headTop) > 1f ||
            kotlin.math.abs(cachedDroidHeadRight - headRight) > 1f ||
            kotlin.math.abs(cachedDroidHeadBottom - headBottom) > 1f
        ) {
            cachedDroidHeadLeft = headLeft
            cachedDroidHeadTop = headTop
            cachedDroidHeadRight = headRight
            cachedDroidHeadBottom = headBottom
            cachedDroidHeadShader = LinearGradient(
                headLeft, headTop, headRight, headBottom,
                intArrayOf(COLOR_DROID_HEAD_TOP, COLOR_DROID_HEAD_MID, COLOR_CLOUD_SKY),
                floatArrayOf(0f, 0.6f, 1f),
                Shader.TileMode.CLAMP
            )
        }
        headPaint.shader = cachedDroidHeadShader
        reusableRect.set(headLeft, headTop, headRight, headBottom)
        canvas.drawRoundRect(reusableRect, headCorner, headCorner, headPaint)
        headPaint.shader = null

        strokePaint.strokeWidth = maxOf(1.1f, r * 0.055f)
        strokePaint.color = Color.WHITE
        canvas.drawRoundRect(reusableRect, headCorner, headCorner, strokePaint)

        // 4. High-Tech Dark Slate Visor Screen (cached gradient)
        val visorTop = headY - halfH * 0.58f
        val visorBottom = headY + halfH * 0.44f
        reusableRect.set(cx - halfW * 0.79f, visorTop, cx + halfW * 0.79f, visorBottom)
        val visorCorner = r * 0.30f
        if (cachedDroidVisorShader == null ||
            kotlin.math.abs(cachedDroidVisorTop - visorTop) > 1f ||
            kotlin.math.abs(cachedDroidVisorBottom - visorBottom) > 1f
        ) {
            cachedDroidVisorTop = visorTop
            cachedDroidVisorBottom = visorBottom
            cachedDroidVisorShader = LinearGradient(
                0f, visorTop, 0f, visorBottom,
                COLOR_SLATE_900, COLOR_SLATE_800,
                Shader.TileMode.CLAMP
            )
        }
        visorPaint.shader = cachedDroidVisorShader
        canvas.drawRoundRect(reusableRect, visorCorner, visorCorner, visorPaint)
        visorPaint.shader = null

        strokePaint.strokeWidth = maxOf(0.8f, r * 0.03f)
        strokePaint.color = Color.argb(115, 56, 189, 248)
        canvas.drawRoundRect(reusableRect, visorCorner, visorCorner, strokePaint)

        // 5. Cute Rosy Blush Dots under Eyes
        accentPaint.color = COLOR_DROID_BLUSH
        accentPaint.alpha = 90
        val blushR = r * 0.105f
        val blushY = headY + halfH * 0.14f
        canvas.drawCircle(cx - halfW * 0.48f, blushY, blushR, accentPaint)
        canvas.drawCircle(cx + halfW * 0.48f, blushY, blushR, accentPaint)
        accentPaint.alpha = 255

        // 6. Expressive Glowing Oval LED Eyes
        val eyeSpacing = halfW * 0.36f
        val eyeY = headY - halfH * 0.08f
        val baseEyeW = r * 0.145f
        val baseEyeH = r * 0.17f

        val blinkCycle = (time * 1.45f) % 4.2f
        val isBlinking = blinkCycle > 4.02f
        val eyeScaleY = if (isBlinking) 0.10f else 1.0f

        eyePaint.color = eyeGlowColor
        eyePaint.style = Paint.Style.FILL
        eyeGlowPaint.color = eyeGlowColor
        eyeGlowPaint.alpha = 115

        when (currentState) {
            AvatarState.SUCCESS -> {
                mouthPaint.color = eyeGlowColor
                mouthPaint.strokeWidth = maxOf(1.6f, r * 0.07f)
                reusableRect.set(cx - eyeSpacing - baseEyeW, eyeY - baseEyeH * 0.8f, cx - eyeSpacing + baseEyeW, eyeY + baseEyeH * 0.8f)
                canvas.drawArc(reusableRect, 185f, 170f, false, mouthPaint)
                reusableRect2.set(cx + eyeSpacing - baseEyeW, eyeY - baseEyeH * 0.8f, cx + eyeSpacing + baseEyeW, eyeY + baseEyeH * 0.8f)
                canvas.drawArc(reusableRect2, 185f, 170f, false, mouthPaint)
            }
            AvatarState.FAILED -> {
                reusableRect.set(cx - eyeSpacing - baseEyeW, eyeY - baseEyeH * 0.4f, cx - eyeSpacing + baseEyeW, eyeY + baseEyeH * 0.4f)
                canvas.drawRoundRect(reusableRect, r * 0.05f, r * 0.05f, eyePaint)
                reusableRect2.set(cx + eyeSpacing - baseEyeW, eyeY - baseEyeH * 0.4f, cx + eyeSpacing + baseEyeW, eyeY + baseEyeH * 0.4f)
                canvas.drawRoundRect(reusableRect2, r * 0.05f, r * 0.05f, eyePaint)
            }
            AvatarState.PAUSED -> {
                val hHalf = maxOf(1f, r * 0.035f)
                reusableRect.set(cx - eyeSpacing - baseEyeW * 1.1f, eyeY - hHalf, cx - eyeSpacing + baseEyeW * 1.1f, eyeY + hHalf)
                canvas.drawRoundRect(reusableRect, hHalf, hHalf, eyePaint)
                reusableRect2.set(cx + eyeSpacing - baseEyeW * 1.1f, eyeY - hHalf, cx + eyeSpacing + baseEyeW * 1.1f, eyeY + hHalf)
                canvas.drawRoundRect(reusableRect2, hHalf, hHalf, eyePaint)
            }
            else -> {
                val audioBoost = if (currentState == AvatarState.SPEAKING) smoothedAudioLevel * r * 0.07f else 0f
                val currentEyeH = maxOf(1f, baseEyeH * eyeScaleY + audioBoost)
                val pad = r * 0.055f

                reusableRect.set(cx - eyeSpacing - baseEyeW - pad, eyeY - currentEyeH - pad, cx - eyeSpacing + baseEyeW + pad, eyeY + currentEyeH + pad)
                canvas.drawOval(reusableRect, eyeGlowPaint)
                reusableRect2.set(cx + eyeSpacing - baseEyeW - pad, eyeY - currentEyeH - pad, cx + eyeSpacing + baseEyeW + pad, eyeY + currentEyeH + pad)
                canvas.drawOval(reusableRect2, eyeGlowPaint)

                reusableRect.set(cx - eyeSpacing - baseEyeW, eyeY - currentEyeH, cx - eyeSpacing + baseEyeW, eyeY + currentEyeH)
                canvas.drawOval(reusableRect, eyePaint)
                reusableRect2.set(cx + eyeSpacing - baseEyeW, eyeY - currentEyeH, cx + eyeSpacing + baseEyeW, eyeY + currentEyeH)
                canvas.drawOval(reusableRect2, eyePaint)

                if (!isBlinking) {
                    eyePaint.color = Color.WHITE
                    eyePaint.alpha = 240
                    val glintR = maxOf(1f, r * 0.045f)
                    val gazeDx = if (currentState == AvatarState.THINKING) sin(time * 3f) * r * 0.04f else r * 0.03f
                    val gazeDy = -r * 0.045f
                    canvas.drawCircle(cx - eyeSpacing + gazeDx, eyeY + gazeDy, glintR, eyePaint)
                    canvas.drawCircle(cx + eyeSpacing + gazeDx, eyeY + gazeDy, glintR, eyePaint)
                    eyePaint.alpha = 255
                }
            }
        }

        // 7. Reactive Glowing Mouth inside Visor
        mouthPaint.color = eyeGlowColor
        mouthPaint.alpha = 215
        mouthPaint.strokeWidth = maxOf(1.2f, r * 0.05f)
        val mouthY = headY + halfH * 0.18f
        val mouthHalfW = r * 0.15f
        if (currentState == AvatarState.THINKING || currentState == AvatarState.EXECUTING) {
            canvas.drawLine(cx - mouthHalfW, mouthY, cx + mouthHalfW, mouthY, mouthPaint)
        } else {
            val openBoost = if (currentState == AvatarState.SPEAKING) (r * 0.08f + smoothedAudioLevel * r * 0.10f) else r * 0.05f
            reusableRect.set(cx - mouthHalfW, mouthY - openBoost * 0.4f, cx + mouthHalfW, mouthY + openBoost)
            canvas.drawArc(reusableRect, 15f, 150f, false, mouthPaint)
        }
        mouthPaint.alpha = 255
    }

    /**
     * Renders the MetaMuse 3D Cyber-Cat Character with zero per-frame heap allocations.
     */
    private fun drawMetaMuseAvatar(canvas: Canvas, cx: Float, cy: Float, r: Float, time: Float) {
        val headY = cy + dp(1f)

        // 1. Cyber-Cat Outer Ears
        earLeftPath.reset()
        earLeftPath.moveTo(cx - r * 0.65f, headY - r * 0.25f)
        earLeftPath.lineTo(cx - r * 0.72f, headY - r * 0.85f)
        earLeftPath.lineTo(cx - r * 0.22f, headY - r * 0.55f)
        earLeftPath.close()

        earRightPath.reset()
        earRightPath.moveTo(cx + r * 0.65f, headY - r * 0.25f)
        earRightPath.lineTo(cx + r * 0.72f, headY - r * 0.85f)
        earRightPath.lineTo(cx + r * 0.22f, headY - r * 0.55f)
        earRightPath.close()

        headPaint.color = COLOR_EAR_LIGHT
        canvas.drawPath(earLeftPath, headPaint)
        canvas.drawPath(earRightPath, headPaint)

        // Glowing inner ear accent pads (tinted with Primary HEX)
        innerEarLeftPath.reset()
        innerEarLeftPath.moveTo(cx - r * 0.58f, headY - r * 0.32f)
        innerEarLeftPath.lineTo(cx - r * 0.64f, headY - r * 0.75f)
        innerEarLeftPath.lineTo(cx - r * 0.28f, headY - r * 0.52f)
        innerEarLeftPath.close()

        innerEarRightPath.reset()
        innerEarRightPath.moveTo(cx + r * 0.58f, headY - r * 0.32f)
        innerEarRightPath.lineTo(cx + r * 0.64f, headY - r * 0.75f)
        innerEarRightPath.lineTo(cx + r * 0.28f, headY - r * 0.52f)
        innerEarRightPath.close()

        accentPaint.color = currentPrimaryColor
        accentPaint.alpha = 210
        canvas.drawPath(innerEarLeftPath, accentPaint)
        canvas.drawPath(innerEarRightPath, accentPaint)

        // 2. Ceramic Head (Smooth rounded capsule / squircle with cached gradient)
        val topY = headY - r * 0.62f
        val bottomY = headY + r * 0.68f
        reusableRect.set(cx - r * 0.78f, topY, cx + r * 0.78f, bottomY)
        if (cachedHeadShader == null || kotlin.math.abs(cachedHeadTop - topY) > 1f || kotlin.math.abs(cachedHeadBottom - bottomY) > 1f) {
            cachedHeadTop = topY
            cachedHeadBottom = bottomY
            cachedHeadShader = LinearGradient(
                cx, topY, cx, bottomY,
                Color.WHITE, COLOR_HEAD_SLATE_BOTTOM,
                Shader.TileMode.CLAMP
            )
        }
        headPaint.shader = cachedHeadShader
        canvas.drawRoundRect(reusableRect, r * 0.48f, r * 0.48f, headPaint)
        headPaint.shader = null

        // Ceramic head border
        strokePaint.color = COLOR_HEAD_BORDER
        strokePaint.strokeWidth = dp(1.2f)
        canvas.drawRoundRect(reusableRect, r * 0.48f, r * 0.48f, strokePaint)

        // 3. Dark Curved Glass Visor Screen (zero per-frame RectF)
        val visorLeft = cx - r * 0.58f
        val visorTop = headY - r * 0.28f
        val visorRight = cx + r * 0.58f
        val visorBottom = headY + r * 0.25f
        reusableRect2.set(visorLeft, visorTop, visorRight, visorBottom)
        visorPaint.color = COLOR_VISOR_DARK
        canvas.drawRoundRect(reusableRect2, r * 0.26f, r * 0.26f, visorPaint)

        // Visor border rim
        strokePaint.color = Color.argb(120, Color.red(currentSecondaryColor), Color.green(currentSecondaryColor), Color.blue(currentSecondaryColor))
        strokePaint.strokeWidth = dp(1.4f)
        canvas.drawRoundRect(reusableRect2, r * 0.26f, r * 0.26f, strokePaint)

        // Visor top reflection arc
        strokePaint.color = Color.argb(60, 255, 255, 255)
        strokePaint.strokeWidth = dp(1.0f)
        reusableRect3.set(visorLeft + dp(4f), visorTop + dp(2f), visorRight - dp(4f), visorTop + dp(10f))
        canvas.drawArc(reusableRect3, 190f, 160f, false, strokePaint)

        // 4. Expressive LED Eyes inside Visor
        drawVisorEyes(canvas, cx, headY - r * 0.02f, r, time)

        // 5. Expressive Mouth below Visor
        drawCharacterMouth(canvas, cx, headY + r * 0.42f, r)

        // 6. Orbital Rings during Reconnecting or Executing
        if (currentState == AvatarState.RECONNECTING || currentState == AvatarState.EXECUTING) {
            ringPaint.strokeWidth = dp(1.8f)
            ringPaint.color = currentPrimaryColor
            reusableRect.set(cx - r * 1.15f, headY - r * 0.45f, cx + r * 1.15f, headY + r * 0.45f)
            canvas.save()
            canvas.rotate(time * 65f, cx, headY)
            canvas.drawOval(reusableRect, ringPaint)

            particlePaint.color = currentSecondaryColor
            particlePaint.alpha = 255
            canvas.drawCircle(cx + r * 1.15f, headY, dp(3f), particlePaint)
            canvas.restore()
        }

        // 7. Mini Status Corner Badge
        drawCornerBadge(canvas, cx + r * 0.65f, headY - r * 0.55f, dp(8f))
    }

    private fun drawVisorEyes(canvas: Canvas, cx: Float, eyeCenterY: Float, r: Float, time: Float) {
        val eyeSpacing = r * 0.28f
        val leftEyeX = cx - eyeSpacing
        val rightEyeX = cx + eyeSpacing

        val blinkPeriod = 4.0
        val blinkTime = time % blinkPeriod
        val isBlinking = blinkTime < 0.18

        eyePaint.color = currentPrimaryColor
        eyeGlowPaint.color = Color.WHITE

        when (currentState) {
            AvatarState.PAUSED, AvatarState.ENDED -> {
                strokePaint.color = currentPrimaryColor
                strokePaint.strokeWidth = dp(2.2f)
                val slitW = r * 0.12f
                canvas.drawLine(leftEyeX - slitW, eyeCenterY, leftEyeX + slitW, eyeCenterY, strokePaint)
                canvas.drawLine(rightEyeX - slitW, eyeCenterY, rightEyeX + slitW, eyeCenterY, strokePaint)
            }
            AvatarState.SUCCESS -> {
                strokePaint.color = currentPrimaryColor
                strokePaint.strokeWidth = dp(2.4f)
                reusableRect.set(leftEyeX - r * 0.11f, eyeCenterY - r * 0.10f, leftEyeX + r * 0.11f, eyeCenterY + r * 0.10f)
                reusableRect2.set(rightEyeX - r * 0.11f, eyeCenterY - r * 0.10f, rightEyeX + r * 0.11f, eyeCenterY + r * 0.10f)
                canvas.drawArc(reusableRect, 180f, 180f, false, strokePaint)
                canvas.drawArc(reusableRect2, 180f, 180f, false, strokePaint)
            }
            AvatarState.FAILED -> {
                strokePaint.color = currentPrimaryColor
                strokePaint.strokeWidth = dp(2.4f)
                val xW = r * 0.10f
                canvas.drawLine(leftEyeX - xW, eyeCenterY - xW, leftEyeX + xW, eyeCenterY + xW, strokePaint)
                canvas.drawLine(leftEyeX + xW, eyeCenterY - xW, leftEyeX - xW, eyeCenterY + xW, strokePaint)
                canvas.drawLine(rightEyeX - xW, eyeCenterY - xW, rightEyeX + xW, eyeCenterY + xW, strokePaint)
                canvas.drawLine(rightEyeX + xW, eyeCenterY - xW, rightEyeX - xW, eyeCenterY + xW, strokePaint)
            }
            AvatarState.THINKING -> {
                val gazeShift = sin(time * 6.0).toFloat() * (r * 0.08f)
                val eyeW = r * 0.13f
                val eyeH = r * 0.18f
                reusableRect.set(leftEyeX + gazeShift - eyeW, eyeCenterY - eyeH, leftEyeX + gazeShift + eyeW, eyeCenterY + eyeH)
                reusableRect2.set(rightEyeX + gazeShift - eyeW, eyeCenterY - eyeH, rightEyeX + gazeShift + eyeW, eyeCenterY + eyeH)
                canvas.drawRoundRect(reusableRect, eyeW, eyeW, eyePaint)
                canvas.drawRoundRect(reusableRect2, eyeW, eyeW, eyePaint)
                canvas.drawCircle(leftEyeX + gazeShift, eyeCenterY, eyeW * 0.45f, eyeGlowPaint)
                canvas.drawCircle(rightEyeX + gazeShift, eyeCenterY, eyeW * 0.45f, eyeGlowPaint)
            }
            else -> {
                val baseEyeW = r * 0.12f
                val baseEyeH = if (isBlinking) dp(1f) else (r * 0.20f + (smoothedAudioLevel * r * 0.08f))

                reusableRect.set(leftEyeX - baseEyeW, eyeCenterY - baseEyeH, leftEyeX + baseEyeW, eyeCenterY + baseEyeH)
                reusableRect2.set(rightEyeX - baseEyeW, eyeCenterY - baseEyeH, rightEyeX + baseEyeW, eyeCenterY + baseEyeH)

                canvas.drawRoundRect(reusableRect, baseEyeW, baseEyeW, eyePaint)
                canvas.drawRoundRect(reusableRect2, baseEyeW, baseEyeW, eyePaint)

                if (!isBlinking) {
                    canvas.drawCircle(leftEyeX, eyeCenterY - baseEyeH * 0.2f, baseEyeW * 0.45f, eyeGlowPaint)
                    canvas.drawCircle(rightEyeX, eyeCenterY - baseEyeH * 0.2f, baseEyeW * 0.45f, eyeGlowPaint)
                }
            }
        }
    }

    private fun drawCharacterMouth(canvas: Canvas, cx: Float, mouthY: Float, r: Float) {
        mouthPaint.color = currentPrimaryColor
        mouthPaint.strokeWidth = dp(1.8f)

        when {
            currentState == AvatarState.SPEAKING || smoothedAudioLevel > 0.08f -> {
                val mouthW = dp(4f) + (smoothedAudioLevel * dp(5f))
                val mouthH = dp(2f) + (smoothedAudioLevel * dp(7f))
                corePaint.color = currentPrimaryColor
                corePaint.alpha = 230
                reusableRect.set(cx - mouthW, mouthY - mouthH, cx + mouthW, mouthY + mouthH)
                canvas.drawOval(reusableRect, corePaint)
            }
            currentState == AvatarState.FAILED -> {
                reusableRect.set(cx - dp(5f), mouthY - dp(1f), cx + dp(5f), mouthY + dp(6f))
                canvas.drawArc(reusableRect, 180f, 180f, false, mouthPaint)
            }
            currentState == AvatarState.PAUSED || currentState == AvatarState.THINKING -> {
                canvas.drawLine(cx - dp(3.5f), mouthY, cx + dp(3.5f), mouthY, mouthPaint)
            }
            else -> {
                reusableRect.set(cx - dp(5.5f), mouthY - dp(5f), cx + dp(5.5f), mouthY + dp(3.5f))
                canvas.drawArc(reusableRect, 10f, 160f, false, mouthPaint)
            }
        }
    }

    private fun drawCornerBadge(canvas: Canvas, badgeX: Float, badgeY: Float, radius: Float) {
        when (currentState) {
            AvatarState.SUCCESS -> {
                badgeIndicatorPaint.color = COLOR_SUCCESS_GREEN
                canvas.drawCircle(badgeX, badgeY, radius, badgeIndicatorPaint)
                strokePaint.color = Color.WHITE
                strokePaint.strokeWidth = dp(1.6f)
                canvas.drawLine(badgeX - radius * 0.4f, badgeY, badgeX - radius * 0.1f, badgeY + radius * 0.35f, strokePaint)
                canvas.drawLine(badgeX - radius * 0.1f, badgeY + radius * 0.35f, badgeX + radius * 0.45f, badgeY - radius * 0.35f, strokePaint)
            }
            AvatarState.PAUSED -> {
                badgeIndicatorPaint.color = COLOR_PAUSED_AMBER
                canvas.drawCircle(badgeX, badgeY, radius, badgeIndicatorPaint)
                strokePaint.color = Color.WHITE
                strokePaint.strokeWidth = dp(1.5f)
                canvas.drawLine(badgeX - dp(1.8f), badgeY - dp(3f), badgeX - dp(1.8f), badgeY + dp(3f), strokePaint)
                canvas.drawLine(badgeX + dp(1.8f), badgeY - dp(3f), badgeX + dp(1.8f), badgeY + dp(3f), strokePaint)
            }
            AvatarState.FAILED -> {
                badgeIndicatorPaint.color = COLOR_FAILED_RED
                canvas.drawCircle(badgeX, badgeY, radius, badgeIndicatorPaint)
                strokePaint.color = Color.WHITE
                strokePaint.strokeWidth = dp(1.8f)
                canvas.drawLine(badgeX, badgeY - dp(3.5f), badgeX, badgeY + dp(1f), strokePaint)
                canvas.drawCircle(badgeX, badgeY + dp(3f), dp(0.9f), strokePaint)
            }
            else -> Unit
        }
    }

    private fun drawStatusBadge(canvas: Canvas, cx: Float, bottomY: Float) {
        val text = currentState.displayName
        statusPaint.textSize = dp(9.5f)
        statusPaint.color = currentPrimaryColor

        val textWidth = if (cachedBadgeState == currentState && cachedBadgeTextWidth > 0f) {
            cachedBadgeTextWidth
        } else {
            cachedBadgeState = currentState
            statusPaint.measureText(text).also { cachedBadgeTextWidth = it }
        }
        val badgeW = textWidth + dp(14f)
        val badgeH = dp(15f)
        reusableRect.set(cx - badgeW / 2f, bottomY - badgeH, cx + badgeW / 2f, bottomY)

        canvas.drawRoundRect(reusableRect, dp(7.5f), dp(7.5f), badgeBgPaint)
        canvas.drawText(text, cx, bottomY - dp(3.8f), statusPaint)
    }

    private fun dp(value: Float): Float = value * density
}
