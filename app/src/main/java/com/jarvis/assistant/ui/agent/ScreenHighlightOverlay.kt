package com.jarvis.assistant.ui.agent

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import com.jarvis.assistant.vision.HighlightGeometryPolicy
import com.jarvis.assistant.vision.HighlightGeometryPolicy.MarkStatus
import kotlin.math.abs

/**
 * Click-through floating visual highlighter overlay for Screen Share reading/teaching & MCQ mode.
 * Draws a glowing curved laser tether emerging directly from JARVIS's live Orb/Node down to:
 *  - IMPORTANT_YELLOW: animated yellow marker highlight & stylus pointer moving left-to-right
 *  - MCQ_WRONG_RED_CROSS: subtle crimson tint + animated red 'X' cross on incorrect options
 *  - MCQ_CORRECT_GREEN_BLUE_TICK: smooth green highlighter sweep + crisp royal-blue '✓' tick
 *
 * Uses physical display metrics + view screen offset so coordinates captured by MediaProjection
 * and Accessibility render with zero cutout/status-bar drift.
 */
object ScreenHighlightOverlay {

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var activeView: HighlightCanvasView? = null
    @Volatile
    private var windowManagerRef: WindowManager? = null
    @Volatile
    private var dismissRunnable: Runnable? = null

    fun showPlan(context: Context, plan: HighlightGeometryPolicy.HighlightPlan): Boolean {
        // Screen highlighting feature disabled so overlays never linger or obstruct screen interaction.
        clear()
        return false
    }

    fun clear() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            clearInternal()
        } else {
            mainHandler.post { clearInternal() }
        }
    }

    private fun clearInternal() {
        dismissRunnable?.let { mainHandler.removeCallbacks(it) }
        dismissRunnable = null
        val view = activeView
        val wm = windowManagerRef
        activeView = null
        if (view != null) {
            view.stopAnimations()
            if (wm != null) {
                runCatching { wm.removeViewImmediate(view) }
                    .onFailure { runCatching { wm.removeView(view) } }
            }
        }
    }

    private class HighlightCanvasView(
        context: Context,
        private val wm: WindowManager,
        private val plan: HighlightGeometryPolicy.HighlightPlan
    ) : View(context) {

        private var elapsedMs = 0L
        private var overlayAlpha = 1f
        private var sweepAnimator: ValueAnimator? = null
        private var fadeAnimator: ValueAnimator? = null
        private val viewLoc = IntArray(2)

        // Yellow (important)
        private val yellowGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(66, 255, 204, 0)
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val yellowMarkerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(122, 255, 238, 28)
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val yellowAccentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(235, 255, 214, 10)
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }

        // Green highlight (MCQ correct option fill)
        private val greenGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(72, 34, 197, 94)
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val greenMarkerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(126, 34, 197, 94)
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val greenAccentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(235, 22, 163, 74)
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }

        // Red subtle wash + bold Cross (MCQ wrong options)
        private val redGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(46, 239, 68, 68)
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        private val redMarkerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(78, 239, 68, 68)
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        private val redCrossBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(225, 220, 38, 38)
            style = Paint.Style.FILL
        }
        private val redCrossRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(235, 254, 202, 202)
            style = Paint.Style.STROKE
        }
        private val redCrossStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

        // Proper Blue Tick badge (MCQ correct option tick in vivid blue)
        private val blueTickHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(125, 37, 99, 235)
            style = Paint.Style.FILL
        }
        private val blueTickBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(37, 99, 235) // Crisp royal blue (#2563EB)
            style = Paint.Style.FILL
        }
        private val blueTickRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(125, 211, 252) // Electric sky trim (#7DD3FC)
            style = Paint.Style.STROKE
        }
        private val blueTickCheckPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

        private val boxFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
        }
        private val boxBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
        }

        private val tetherGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        private val tetherCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        private val orbOriginRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(220, 56, 189, 248)
            style = Paint.Style.FILL
        }
        private val cursorHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(145, 255, 230, 0)
            style = Paint.Style.FILL
        }
        private val cursorCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(255, 255, 252, 215)
            style = Paint.Style.FILL
        }
        private val pointerFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        private val pointerStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(15, 23, 42)
            style = Paint.Style.STROKE
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
        }
        private val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(222, 17, 21, 30)
            style = Paint.Style.FILL
        }
        private val badgeBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(230, 255, 214, 10)
            style = Paint.Style.STROKE
            strokeWidth = 2.2f
        }
        private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(255, 238, 120)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }

        private val tetherPath = Path()
        private val pointerPath = Path()
        private val tickPath = Path()
        private val interpolator = DecelerateInterpolator(1.35f)

        init {
            setLayerType(LAYER_TYPE_HARDWARE, null)
            isClickable = false
            isFocusable = false
        }

        fun startHighlightAnimation() {
            val totalSweep = plan.totalSweepDurationMs.coerceAtLeast(320L)
            sweepAnimator = ValueAnimator.ofFloat(0f, totalSweep.toFloat()).apply {
                duration = totalSweep
                addUpdateListener { anim ->
                    elapsedMs = (anim.animatedValue as Float).toLong()
                    invalidate()
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        elapsedMs = totalSweep
                        invalidate()
                        mainHandler.postDelayed({ startFadeOut() }, plan.holdDurationMs)
                    }
                })
                start()
            }
        }

        private fun startFadeOut() {
            fadeAnimator = ValueAnimator.ofFloat(1f, 0f).apply {
                duration = plan.fadeOutDurationMs
                addUpdateListener { anim ->
                    overlayAlpha = anim.animatedValue as Float
                    invalidate()
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        clear()
                    }
                })
                start()
            }
        }

        fun stopAnimations() {
            sweepAnimator?.cancel()
            sweepAnimator = null
            fadeAnimator?.cancel()
            fadeAnimator = null
        }

        private fun resolvePhysicalDisplaySize(fallbackW: Float, fallbackH: Float): Pair<Float, Float> {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val b = wm.maximumWindowMetrics.bounds
                    if (b.width() > 0 && b.height() > 0) {
                        return b.width().toFloat() to b.height().toFloat()
                    }
                }
                val dm = DisplayMetrics()
                @Suppress("DEPRECATION")
                wm.defaultDisplay.getRealMetrics(dm)
                if (dm.widthPixels > 0 && dm.heightPixels > 0) {
                    return dm.widthPixels.toFloat() to dm.heightPixels.toFloat()
                }
            } catch (_: Exception) {}
            return fallbackW to fallbackH
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return

            // Align canvas space strictly with physical full-screen coordinates (0..realW, 0..realH)
            // even if a manufacturer cutout or status inset shifts the overlay window origin slightly.
            getLocationOnScreen(viewLoc)
            val (realW, realH) = resolvePhysicalDisplaySize(w, h)
            val offsetX = viewLoc[0].toFloat()
            val offsetY = viewLoc[1].toFloat()
            fun mapX(norm: Float): Float = (norm / 1000f) * realW - offsetX
            fun mapY(norm: Float): Float = (norm / 1000f) * realH - offsetY

            val a = overlayAlpha.coerceIn(0f, 1f)
            yellowGlowPaint.alpha = (66 * a).toInt()
            yellowMarkerPaint.alpha = (128 * a).toInt()
            yellowAccentPaint.alpha = (235 * a).toInt()
            greenGlowPaint.alpha = (72 * a).toInt()
            greenMarkerPaint.alpha = (132 * a).toInt()
            greenAccentPaint.alpha = (235 * a).toInt()
            redGlowPaint.alpha = (46 * a).toInt()
            redMarkerPaint.alpha = (80 * a).toInt()
            redCrossBgPaint.alpha = (228 * a).toInt()
            redCrossRingPaint.alpha = (235 * a).toInt()
            redCrossStrokePaint.alpha = (255 * a).toInt()
            blueTickHaloPaint.alpha = (128 * a).toInt()
            blueTickBgPaint.alpha = (245 * a).toInt()
            blueTickRimPaint.alpha = (240 * a).toInt()
            blueTickCheckPaint.alpha = (255 * a).toInt()
            orbOriginRingPaint.alpha = (220 * a).toInt()
            cursorHaloPaint.alpha = (145 * a).toInt()
            cursorCorePaint.alpha = (255 * a).toInt()
            pointerFillPaint.alpha = (255 * a).toInt()
            pointerStrokePaint.alpha = (240 * a).toInt()
            badgeBgPaint.alpha = (222 * a).toInt()

            var activeCursorX: Float? = null
            var activeCursorY: Float? = null
            var activeStatus: MarkStatus = MarkStatus.IMPORTANT_YELLOW
            var lastReachedX: Float? = null
            var lastReachedY: Float? = null
            var lastReachedStatus: MarkStatus = MarkStatus.IMPORTANT_YELLOW
            var firstAnchorX = realW * 0.5f - offsetX
            var firstAnchorY = realH * 0.25f - offsetY

            // 1. Optional compact region highlight box
            plan.box?.let { b ->
                val rect = RectF(
                    mapX(b.leftNorm),
                    mapY(b.topNorm),
                    mapX(b.rightNorm),
                    mapY(b.bottomNorm)
                )
                firstAnchorX = rect.centerX()
                firstAnchorY = rect.top
                val boxProgress = (elapsedMs.toFloat() / 420f).coerceIn(0f, 1f)
                val eased = interpolator.getInterpolation(boxProgress)
                val animatedRect = RectF(
                    rect.left,
                    rect.top,
                    rect.left + rect.width() * eased,
                    rect.bottom
                )
                val radius = (realH * 0.01f).coerceIn(8f, 18f)
                when (b.markStatus) {
                    MarkStatus.MCQ_CORRECT_GREEN_BLUE_TICK -> {
                        boxFillPaint.color = Color.argb((60 * a).toInt(), 34, 197, 94)
                        boxBorderPaint.color = Color.argb((235 * a).toInt(), 34, 197, 94)
                    }
                    MarkStatus.MCQ_WRONG_RED_CROSS -> {
                        boxFillPaint.color = Color.argb((54 * a).toInt(), 239, 68, 68)
                        boxBorderPaint.color = Color.argb((225 * a).toInt(), 239, 68, 68)
                    }
                    MarkStatus.IMPORTANT_YELLOW -> {
                        boxFillPaint.color = Color.argb((56 * a).toInt(), 255, 214, 10)
                        boxBorderPaint.color = Color.argb((235 * a).toInt(), 255, 214, 10)
                    }
                }
                val innerStroke = (realW * 0.0055f).coerceIn(3f, 7f)
                boxFillPaint.strokeWidth = innerStroke * 2.1f
                boxBorderPaint.strokeWidth = innerStroke
                canvas.drawRoundRect(animatedRect, radius, radius, boxFillPaint)
                canvas.drawRoundRect(animatedRect, radius, radius, boxBorderPaint)

                if (b.markStatus == MarkStatus.MCQ_WRONG_RED_CROSS && eased > 0.25f) {
                    val stampP = ((eased - 0.25f) / 0.75f).coerceIn(0f, 1f)
                    drawRedCrossBadge(
                        canvas = canvas,
                        cx = rect.right - (realW * 0.036f).coerceIn(18f, 34f),
                        cy = rect.centerY(),
                        radius = (minOf(realW, realH) * 0.026f).coerceIn(14f, 24f),
                        progress = stampP
                    )
                } else if (b.markStatus == MarkStatus.MCQ_CORRECT_GREEN_BLUE_TICK && eased > 0.25f) {
                    val stampP = ((eased - 0.25f) / 0.75f).coerceIn(0f, 1f)
                    drawBlueTickBadge(
                        canvas = canvas,
                        cx = rect.right - (realW * 0.036f).coerceIn(18f, 34f),
                        cy = rect.centerY(),
                        radius = (minOf(realW, realH) * 0.030f).coerceIn(16f, 28f),
                        progress = stampP
                    )
                }

                lastReachedX = animatedRect.right
                lastReachedY = animatedRect.centerY()
                lastReachedStatus = b.markStatus
                if (boxProgress < 1f) {
                    activeCursorX = animatedRect.right
                    activeCursorY = animatedRect.centerY()
                    activeStatus = b.markStatus
                }
            }

            // 2. Animated left-to-right sequential highlighter / MCQ marker strokes
            plan.lines.forEachIndexed { idx, line ->
                val sx = mapX(line.startXNorm)
                val sy = mapY(line.startYNorm)
                val ex = mapX(line.endXNorm)
                val ey = mapY(line.endYNorm)

                if (idx == 0) {
                    firstAnchorX = (sx + ex) * 0.5f
                    firstAnchorY = minOf(sy, ey) - (line.strokeThicknessNorm / 1000f) * realH * 0.6f
                }

                if (elapsedMs < line.startDelayMs) return@forEachIndexed
                val rawProgress = ((elapsedMs - line.startDelayMs).toFloat() / line.sweepDurationMs.toFloat())
                    .coerceIn(0f, 1f)
                val progress = interpolator.getInterpolation(rawProgress)
                if (progress <= 0.01f) return@forEachIndexed

                val curX = sx + (ex - sx) * progress
                val curY = sy + (ey - sy) * progress

                val bandWidth = ((line.strokeThicknessNorm / 1000f) * realH).coerceIn(18f, 70f)
                val underlineOffset = bandWidth * 0.46f
                val topBracketOffset = bandWidth * 0.44f
                when (line.markStatus) {
                    MarkStatus.IMPORTANT_YELLOW -> {
                        yellowGlowPaint.strokeWidth = (bandWidth * 0.34f).coerceIn(6f, 14f)
                        yellowMarkerPaint.strokeWidth = (bandWidth * 0.12f).coerceIn(2f, 4f)
                        yellowAccentPaint.strokeWidth = (bandWidth * 0.16f).coerceIn(3f, 6f)
                        canvas.drawLine(sx, sy + underlineOffset, curX, curY + underlineOffset, yellowGlowPaint)
                        canvas.drawLine(sx, sy + underlineOffset, curX, curY + underlineOffset, yellowAccentPaint)
                        canvas.drawLine(sx, sy - topBracketOffset, sx + (curX - sx) * 0.12f, sy - topBracketOffset, yellowMarkerPaint)
                    }
                    MarkStatus.MCQ_WRONG_RED_CROSS -> {
                        redGlowPaint.strokeWidth = (bandWidth * 0.30f).coerceIn(5f, 12f)
                        redMarkerPaint.strokeWidth = (bandWidth * 0.15f).coerceIn(2.8f, 5.5f)
                        canvas.drawLine(sx, sy + underlineOffset, curX, curY + underlineOffset, redGlowPaint)
                        canvas.drawLine(sx, sy + underlineOffset, curX, curY + underlineOffset, redMarkerPaint)
                        if (progress > 0.3f) {
                            val crossP = ((progress - 0.3f) / 0.7f).coerceIn(0f, 1f)
                            val badgeR = (minOf(realW, realH) * 0.025f).coerceIn(13f, 23f)
                            val badgeX = (ex + badgeR * 1.35f).coerceAtMost(w - badgeR - 14f)
                            drawRedCrossBadge(canvas, badgeX, ey, badgeR, crossP)
                        }
                    }
                    MarkStatus.MCQ_CORRECT_GREEN_BLUE_TICK -> {
                        greenGlowPaint.strokeWidth = (bandWidth * 0.36f).coerceIn(6f, 14f)
                        greenMarkerPaint.strokeWidth = (bandWidth * 0.12f).coerceIn(2f, 4f)
                        greenAccentPaint.strokeWidth = (bandWidth * 0.17f).coerceIn(3.2f, 6f)
                        canvas.drawLine(sx, sy + underlineOffset, curX, curY + underlineOffset, greenGlowPaint)
                        canvas.drawLine(sx, sy + underlineOffset, curX, curY + underlineOffset, greenAccentPaint)
                        canvas.drawLine(sx, sy - topBracketOffset, sx + (curX - sx) * 0.12f, sy - topBracketOffset, greenMarkerPaint)
                        if (progress > 0.3f) {
                            val tickP = ((progress - 0.3f) / 0.7f).coerceIn(0f, 1f)
                            val badgeR = (minOf(realW, realH) * 0.029f).coerceIn(15f, 27f)
                            val badgeX = (ex + badgeR * 1.4f).coerceAtMost(w - badgeR - 14f)
                            drawBlueTickBadge(canvas, badgeX, ey, badgeR, tickP)
                        }
                    }
                }

                lastReachedX = curX
                lastReachedY = curY
                lastReachedStatus = line.markStatus
                if (rawProgress < 1f) {
                    activeCursorX = curX
                    activeCursorY = curY
                    activeStatus = line.markStatus
                }
            }

            // 3. Curved glowing Orb-to-target laser tether + interactive pointing node/cursor emerging from live Orb
            val cx = activeCursorX ?: lastReachedX
            val cy = activeCursorY ?: lastReachedY
            val cursorStatus = if (activeCursorX != null) activeStatus else lastReachedStatus
            if (cx != null && cy != null) {
                if (plan.showOrbTether) {
                    val originX = mapX(plan.orbOriginXNorm)
                    val originY = mapY(plan.orbOriginYNorm)
                    val ctrlX = originX + (cx - originX) * 0.35f
                    val ctrlY = minOf(originY, cy) + abs(cy - originY) * 0.22f
                    tetherPath.reset()
                    tetherPath.moveTo(originX, originY)
                    tetherPath.quadTo(ctrlX, ctrlY, cx, cy)

                    val (endGlowRgb, endCoreRgb) = when (cursorStatus) {
                        MarkStatus.MCQ_WRONG_RED_CROSS ->
                            Color.argb((125 * a).toInt(), 239, 68, 68) to Color.argb((235 * a).toInt(), 254, 202, 202)
                        MarkStatus.MCQ_CORRECT_GREEN_BLUE_TICK ->
                            Color.argb((130 * a).toInt(), 34, 197, 94) to Color.argb((240 * a).toInt(), 56, 189, 248)
                        MarkStatus.IMPORTANT_YELLOW ->
                            Color.argb((125 * a).toInt(), 255, 214, 10) to Color.argb((235 * a).toInt(), 255, 245, 160)
                    }

                    val minDim = minOf(realW, realH)
                    tetherGlowPaint.strokeWidth = (minDim * 0.010f).coerceIn(5f, 11f)
                    tetherGlowPaint.shader = LinearGradient(
                        originX, originY, cx, cy,
                        Color.argb((115 * a).toInt(), 56, 189, 248),
                        endGlowRgb,
                        Shader.TileMode.CLAMP
                    )
                    tetherCorePaint.strokeWidth = (minDim * 0.0038f).coerceIn(2.2f, 4.5f)
                    tetherCorePaint.shader = LinearGradient(
                        originX, originY, cx, cy,
                        Color.argb((225 * a).toInt(), 125, 211, 252),
                        endCoreRgb,
                        Shader.TileMode.CLAMP
                    )
                    canvas.drawPath(tetherPath, tetherGlowPaint)
                    canvas.drawPath(tetherPath, tetherCorePaint)
                    canvas.drawCircle(originX, originY, (minDim * 0.011f).coerceIn(5f, 10f), orbOriginRingPaint)
                }

                when (cursorStatus) {
                    MarkStatus.MCQ_WRONG_RED_CROSS -> {
                        cursorHaloPaint.color = Color.argb((130 * a).toInt(), 239, 68, 68)
                        cursorCorePaint.color = Color.argb((245 * a).toInt(), 254, 226, 226)
                    }
                    MarkStatus.MCQ_CORRECT_GREEN_BLUE_TICK -> {
                        cursorHaloPaint.color = Color.argb((140 * a).toInt(), 37, 99, 235)
                        cursorCorePaint.color = Color.argb((255 * a).toInt(), 186, 230, 253)
                    }
                    MarkStatus.IMPORTANT_YELLOW -> {
                        cursorHaloPaint.color = Color.argb((145 * a).toInt(), 255, 230, 0)
                        cursorCorePaint.color = Color.argb((255 * a).toInt(), 255, 252, 215)
                    }
                }

                val r = (minOf(realW, realH) * 0.022f).coerceIn(10f, 22f)
                canvas.drawCircle(cx, cy, r * 1.55f, cursorHaloPaint)
                canvas.drawCircle(cx, cy, r * 0.52f, cursorCorePaint)

                if (plan.showPointerCursor) {
                    val s = (minOf(realW, realH) * 0.036f).coerceIn(18f, 34f)
                    pointerPath.reset()
                    pointerPath.moveTo(cx, cy)
                    pointerPath.lineTo(cx + s * 0.14f, cy + s * 1.02f)
                    pointerPath.lineTo(cx + s * 0.44f, cy + s * 0.78f)
                    pointerPath.lineTo(cx + s * 0.70f, cy + s * 1.18f)
                    pointerPath.lineTo(cx + s * 0.90f, cy + s * 1.07f)
                    pointerPath.lineTo(cx + s * 0.64f, cy + s * 0.67f)
                    pointerPath.lineTo(cx + s * 0.96f, cy + s * 0.56f)
                    pointerPath.close()

                    pointerStrokePaint.strokeWidth = (s * 0.12f).coerceIn(2.2f, 4f)
                    canvas.drawPath(pointerPath, pointerFillPaint)
                    canvas.drawPath(pointerPath, pointerStrokePaint)
                }
            }

            // 4. Optional sleek floating caption pill cleanly positioned above the highlighted line
            if (plan.caption.isNotBlank()) {
                val hasCorrectOption = plan.lines.any { it.markStatus == MarkStatus.MCQ_CORRECT_GREEN_BLUE_TICK } ||
                    plan.box?.markStatus == MarkStatus.MCQ_CORRECT_GREEN_BLUE_TICK
                val borderRgb = if (hasCorrectOption) Color.rgb(37, 99, 235) else Color.rgb(255, 214, 10)
                val textRgb = if (hasCorrectOption) Color.rgb(134, 239, 172) else Color.rgb(255, 238, 120)
                badgeBorderPaint.color = borderRgb
                badgeBorderPaint.alpha = (232 * a).toInt()
                badgeTextPaint.color = textRgb
                badgeTextPaint.alpha = (255 * a).toInt()

                val textPx = (minOf(realW, realH) / 30f).coerceIn(22f, 38f)
                badgeTextPaint.textSize = textPx
                val textW = badgeTextPaint.measureText(plan.caption)
                val padX = 22f
                val padY = 14f
                val pillW = textW + padX * 2f
                val pillH = textPx + padY * 2f
                val pillLeft = (firstAnchorX - pillW * 0.5f).coerceIn(18f, (w - pillW - 18f).coerceAtLeast(18f))
                val candidateTop = firstAnchorY - pillH - 18f
                val pillTop = if (candidateTop >= 42f) candidateTop else (firstAnchorY + 48f).coerceAtMost(h - pillH - 24f)
                val pillRect = RectF(pillLeft, pillTop, pillLeft + pillW, pillTop + pillH)
                val corner = pillH * 0.48f
                canvas.drawRoundRect(pillRect, corner, corner, badgeBgPaint)
                canvas.drawRoundRect(pillRect, corner, corner, badgeBorderPaint)
                canvas.drawText(
                    plan.caption,
                    pillRect.left + padX,
                    pillRect.bottom - padY - 2f,
                    badgeTextPaint
                )
            }
        }

        private fun drawRedCrossBadge(canvas: Canvas, cx: Float, cy: Float, radius: Float, progress: Float) {
            val scale = (0.4f + 0.6f * progress).coerceIn(0.4f, 1f)
            val r = radius * scale
            canvas.drawCircle(cx, cy, r, redCrossBgPaint)
            redCrossRingPaint.strokeWidth = (r * 0.14f).coerceIn(2f, 4f)
            canvas.drawCircle(cx, cy, r, redCrossRingPaint)

            val leg = r * 0.46f
            redCrossStrokePaint.strokeWidth = (r * 0.24f).coerceIn(3f, 6f)
            val leg1P = (progress * 2f).coerceIn(0f, 1f)
            if (leg1P > 0.02f) {
                canvas.drawLine(
                    cx - leg,
                    cy - leg,
                    cx - leg + (leg * 2f) * leg1P,
                    cy - leg + (leg * 2f) * leg1P,
                    redCrossStrokePaint
                )
            }
            if (progress > 0.5f) {
                val leg2P = ((progress - 0.5f) * 2f).coerceIn(0f, 1f)
                canvas.drawLine(
                    cx + leg,
                    cy - leg,
                    cx + leg - (leg * 2f) * leg2P,
                    cy - leg + (leg * 2f) * leg2P,
                    redCrossStrokePaint
                )
            }
        }

        private fun drawBlueTickBadge(canvas: Canvas, cx: Float, cy: Float, radius: Float, progress: Float) {
            val scale = (0.45f + 0.55f * progress).coerceIn(0.45f, 1f)
            val r = radius * scale
            canvas.drawCircle(cx, cy, r * 1.28f, blueTickHaloPaint)
            canvas.drawCircle(cx, cy, r, blueTickBgPaint)
            blueTickRimPaint.strokeWidth = (r * 0.14f).coerceIn(2f, 4.2f)
            canvas.drawCircle(cx, cy, r, blueTickRimPaint)

            // Draw animated two-stroke crisp white check inside the vivid royal-blue badge
            val x1 = cx - r * 0.45f
            val y1 = cy + r * 0.02f
            val x2 = cx - r * 0.10f
            val y2 = cy + r * 0.38f
            val x3 = cx + r * 0.48f
            val y3 = cy - r * 0.34f

            blueTickCheckPaint.strokeWidth = (r * 0.26f).coerceIn(3.2f, 6.5f)
            tickPath.reset()
            tickPath.moveTo(x1, y1)
            if (progress <= 0.42f) {
                val p1 = (progress / 0.42f).coerceIn(0f, 1f)
                tickPath.lineTo(x1 + (x2 - x1) * p1, y1 + (y2 - y1) * p1)
            } else {
                tickPath.lineTo(x2, y2)
                val p2 = ((progress - 0.42f) / 0.58f).coerceIn(0f, 1f)
                tickPath.lineTo(x2 + (x3 - x2) * p2, y2 + (y3 - y2) * p2)
            }
            canvas.drawPath(tickPath, blueTickCheckPaint)
        }
    }
}
