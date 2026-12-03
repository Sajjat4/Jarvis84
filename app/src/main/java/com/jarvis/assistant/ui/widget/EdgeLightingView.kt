package com.jarvis.assistant.ui.widget

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.data.model.ConversationState
import com.jarvis.assistant.util.ThemeManager
import kotlin.math.sin

/**
 * Ultra-smooth, hardware-accelerated continuous perimeter RGB luminous edge lighting view.
 *
 * Flawlessly hugs the physical screen perimeter (top, right, bottom, left) with rounded bezels.
 * Renders an ultra-slim base border line that blends seamlessly into the screen edge,
 * accompanied by a smooth glowing luminous "snake/comet" stream traveling along the 4-sided perimeter.
 *
 * Fully reactive to theme colors, voice amplitude, and custom user settings:
 * thickness, glow depth, brightness, speed, and corner radius.
 * Zero object allocations in onDraw() ensures negligible CPU and battery drain.
 */
class EdgeLightingView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density
    private fun dp(v: Int): Float = v * density

    // Color palette for RGB dynamic flow
    private var colorPalette: IntArray = intArrayOf(
        Color.parseColor("#00F0FF"), // Cyan
        Color.parseColor("#7928CA"), // Purple
        Color.parseColor("#FF007F"), // Magenta / Pink
        Color.parseColor("#00FF87"), // Neon Emerald
        Color.parseColor("#00F0FF")  // Cyan loop
    )

    // Reusable Paths & Geometry
    private val perimeterBounds = RectF()
    private val perimeterPath = Path()
    private val cometSegmentPath = Path()
    private val cometGlowSegmentPath = Path()
    private val pathMeasure = PathMeasure()
    private var totalPerimeterLength = 0f

    // Reusable Paints (Pre-allocated for Zero GC in onDraw)
    private val baseBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }

    private val cometGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    private val cometCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    private val flashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.WHITE
    }

    private var cachedSweepShader: SweepGradient? = null
    private val shaderMatrix = Matrix()
    private var safeInsetTopPx: Float = 0f
    private var safeInsetLeftPx: Float = 0f
    private var safeInsetRightPx: Float = 0f
    private var safeInsetBottomPx: Float = 0f

    // Animation & State
    private var phase: Float = 0f
    private var flowAnimator: ValueAnimator? = null
    private var targetAudioLevel: Float = 0f
    private var smoothedAudioLevel: Float = 0f
    private var currentState: ConversationState = ConversationState.IDLE

    // Notification Sweep
    private var isNotificationPulsing = false
    private var notificationSweepProgress = 0f
    private var notificationPulseAnimator: ValueAnimator? = null

    init {
        setLayerType(LAYER_TYPE_HARDWARE, null)
        setWillNotDraw(false)
        refreshPaletteFromTheme()
    }

    fun refreshPaletteFromTheme() {
        val prefs = try { JarvisApp.instance.preferences } catch (_: Exception) { null }
        val themeKey = prefs?.appTheme ?: "sunset"
        val customHex = prefs?.customThemeColor
        val baseColors = ThemeManager.getEdgeLightingColors(themeKey, customHex)
        if (baseColors.isNotEmpty()) {
            val list = baseColors.toMutableList()
            if (list.size >= 2 && list.first() != list.last()) {
                list.add(list.first())
            }
            colorPalette = list.toIntArray()
        }
        cachedSweepShader = null
        updateShaders()
        invalidate()
    }

    fun setSafeInsets(top: Int, left: Int, right: Int, bottom: Int) {
        val t = top.coerceAtLeast(0).toFloat()
        val l = left.coerceAtLeast(0).toFloat()
        val r = right.coerceAtLeast(0).toFloat()
        val b = bottom.coerceAtLeast(0).toFloat()
        if (t != safeInsetTopPx || l != safeInsetLeftPx || r != safeInsetRightPx || b != safeInsetBottomPx) {
            safeInsetTopPx = t
            safeInsetLeftPx = l
            safeInsetRightPx = r
            safeInsetBottomPx = b
            if (width > 0 && height > 0) {
                rebuildPerimeterPath(width.toFloat(), height.toFloat())
                invalidate()
            }
        }
    }

    fun setPalette(colors: IntArray) {
        if (colors.isNotEmpty()) {
            colorPalette = colors
            cachedSweepShader = null
            updateShaders()
            invalidate()
        }
    }

    fun updateAudioLevel(level: Float) {
        targetAudioLevel = level.coerceIn(0f, 1f)
        if (flowAnimator?.isRunning != true) {
            postInvalidateOnAnimation()
        }
    }

    fun updateState(state: ConversationState) {
        if (currentState == state) return
        currentState = state
        if (flowAnimator?.isRunning != true) {
            postInvalidateOnAnimation()
        }
    }

    fun triggerNotificationPulse() {
        notificationPulseAnimator?.cancel()
        isNotificationPulsing = true
        notificationPulseAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1100L
            interpolator = LinearInterpolator()
            addUpdateListener { va ->
                notificationSweepProgress = va.animatedValue as Float
                postInvalidateOnAnimation()
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    isNotificationPulsing = false
                    postInvalidateOnAnimation()
                }
            })
            start()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        startFlowAnimation()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        stopFlowAnimation()
        notificationPulseAnimator?.cancel()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE) {
            startFlowAnimation()
        } else {
            stopFlowAnimation()
        }
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE) {
            startFlowAnimation()
        } else {
            stopFlowAnimation()
        }
    }

    fun restartFlowWithNewSettings() {
        stopFlowAnimation()
        startFlowAnimation()
    }

    private fun startFlowAnimation() {
        if (flowAnimator?.isRunning == true) return
        val prefs = try { JarvisApp.instance.preferences } catch (_: Exception) { null }
        val animDuration = prefs?.edgeLightingSpeedMs?.toLong() ?: 3200L

        flowAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = animDuration
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.RESTART
            interpolator = LinearInterpolator()
            addUpdateListener { va ->
                phase = va.animatedFraction
                updateShaders()
                postInvalidateOnAnimation()
            }
            start()
        }
    }

    private fun stopFlowAnimation() {
        flowAnimator?.cancel()
        flowAnimator = null
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        cachedSweepShader = null
        rebuildPerimeterPath(w.toFloat(), h.toFloat())
        updateShaders()
    }

    private fun rebuildPerimeterPath(w: Float, h: Float) {
        if (w <= 0 || h <= 0) return

        val prefs = try { JarvisApp.instance.preferences } catch (_: Exception) { null }
        val borderWidthDp = (prefs?.edgeLightingWidthDp ?: 2).toFloat()
        val borderWidthPx = dp(borderWidthDp)
        val glowDepthDp = (prefs?.edgeLightingGlowDepthDp ?: 6).toFloat()
        val glowPadPx = (dp(glowDepthDp) * 0.55f).coerceAtLeast(dp(2f))
        val cornerRadiusDp = (prefs?.edgeLightingCornerRadiusDp ?: 28).toFloat()
        val cornerRadiusPx = dp(cornerRadiusDp)

        // Inset enough so outer side glow & top edge are cleanly visible and never clipped at screen bezels
        val edgeInsetX = (borderWidthPx / 2f) + glowPadPx
        val topInset = maxOf(edgeInsetX, safeInsetTopPx.coerceAtMost(dp(12f)))
        val bottomInset = maxOf(edgeInsetX, safeInsetBottomPx.coerceAtMost(dp(8f)))
        perimeterBounds.set(
            maxOf(edgeInsetX, safeInsetLeftPx + edgeInsetX),
            topInset,
            w - maxOf(edgeInsetX, safeInsetRightPx + edgeInsetX),
            h - bottomInset
        )

        perimeterPath.reset()
        perimeterPath.addRoundRect(
            perimeterBounds,
            cornerRadiusPx,
            cornerRadiusPx,
            Path.Direction.CW
        )

        pathMeasure.setPath(perimeterPath, true)
        totalPerimeterLength = pathMeasure.length
    }

    private fun updateShaders() {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0 || h <= 0 || colorPalette.isEmpty()) return

        val sweep = cachedSweepShader ?: SweepGradient(
            w / 2f,
            h / 2f,
            colorPalette,
            null
        ).also {
            cachedSweepShader = it
            baseBorderPaint.shader = it
            cometGlowPaint.shader = it
            cometCorePaint.shader = it
        }

        shaderMatrix.reset()
        shaderMatrix.setRotate(phase * 360f, w / 2f, h / 2f)
        sweep.setLocalMatrix(shaderMatrix)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0 || h <= 0 || totalPerimeterLength <= 0) return

        // Smooth audio responsiveness
        smoothedAudioLevel += (targetAudioLevel - smoothedAudioLevel) * 0.25f

        val prefs = try { JarvisApp.instance.preferences } catch (_: Exception) { null }
        val borderWidthDp = (prefs?.edgeLightingWidthDp ?: 2).toFloat()
        val baseBorderWidthPx = dp(borderWidthDp)
        val glowDepthDp = (prefs?.edgeLightingGlowDepthDp ?: 6).toFloat()
        val userBrightness = prefs?.edgeLightingBrightness ?: 0.90f
        val voicePulseEnabled = prefs?.isEdgeLightingVoicePulse ?: true

        // State-dependent breathing alpha boost
        val stateAlphaFactor = when (currentState) {
            ConversationState.LISTENING -> 1.0f
            ConversationState.SPEAKING -> 0.95f
            ConversationState.ACKNOWLEDGING -> 0.92f
            ConversationState.THINKING -> 0.85f
            ConversationState.IDLE -> 0.70f
        }

        val audioBoost = if (voicePulseEnabled) smoothedAudioLevel * 0.35f else 0f
        val breathing = if (currentState == ConversationState.LISTENING || currentState == ConversationState.SPEAKING) {
            (sin(System.currentTimeMillis() / 200.0) * 0.08).toFloat()
        } else {
            0f
        }

        val effectiveAlpha = (userBrightness * stateAlphaFactor + audioBoost + breathing).coerceIn(0.15f, 1.0f)
        val masterAlphaInt = (effectiveAlpha * 255).toInt().coerceIn(0, 255)

        // 1. Draw Subtle Ultra-Thin Perimeter Base Line
        // Hugs phone border permanently with a delicate ambient glow
        baseBorderPaint.strokeWidth = baseBorderWidthPx
        baseBorderPaint.alpha = (masterAlphaInt * 0.32f).toInt()
        canvas.drawPath(perimeterPath, baseBorderPaint)

        // 2. Extract Moving Comet Stream along the exact perimeter
        // Length of glowing beam is ~35% of total screen perimeter
        val cometLength = totalPerimeterLength * 0.35f
        val startDistance = (phase * totalPerimeterLength) % totalPerimeterLength
        val endDistance = startDistance + cometLength

        cometSegmentPath.reset()
        if (endDistance <= totalPerimeterLength) {
            pathMeasure.getSegment(startDistance, endDistance, cometSegmentPath, true)
        } else {
            // Wraps around perimeter seamlessly
            pathMeasure.getSegment(startDistance, totalPerimeterLength, cometSegmentPath, true)
            pathMeasure.getSegment(0f, endDistance - totalPerimeterLength, cometSegmentPath, true)
        }

        // 3. Draw Outer Soft Luminous Glow for the traveling beam
        val glowWidthPx = dp(glowDepthDp) + (if (voicePulseEnabled) smoothedAudioLevel * dp(4) else 0f)
        cometGlowPaint.strokeWidth = baseBorderWidthPx + glowWidthPx
        cometGlowPaint.alpha = (masterAlphaInt * 0.50f).toInt()
        canvas.drawPath(cometSegmentPath, cometGlowPaint)

        // 4. Draw Core Vivid Beam along the border line
        cometCorePaint.strokeWidth = baseBorderWidthPx * 1.35f
        cometCorePaint.alpha = masterAlphaInt
        canvas.drawPath(cometSegmentPath, cometCorePaint)

        // 5. Draw Notification Pulse Sweep (full luminous perimeter flash)
        if (isNotificationPulsing) {
            val sweepAlpha = ((1f - notificationSweepProgress) * 220).toInt().coerceIn(0, 255)
            flashPaint.strokeWidth = baseBorderWidthPx * 2.5f
            flashPaint.alpha = sweepAlpha
            canvas.drawPath(perimeterPath, flashPaint)
        }
    }
}
