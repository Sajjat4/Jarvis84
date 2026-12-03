package com.jarvis.assistant.ui.widget

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.view.animation.OvershootInterpolator
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.R
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Theme-adaptive iridescent "Butterfly Effect" overlay for premium Jarvis buttons and glass cards.
 * Draws symmetrical fluttering wing-glow gradients at rest and a luminous wing-bloom burst +
 * tactile spring bounce when pressed, without intercepting clicks or ripples.
 */
object ButterflyButtonEffect {

    enum class Style {
        HERO_CTA,
        GLASS_CARD
    }

    enum class Palette {
        THEME_DEFAULT,
        OBSIDIAN_AMBER
    }

    private const val TAG_ATTACHED = 0x4A564246 // "JVBF"
    private const val IDLE_FRAME_INTERVAL_MS = 64L
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    @Volatile
    private var globalScrollActive = false
    @Volatile
    private var sessionIdlePaused = false
    @Volatile
    private var lastScrollNotifyMs = 0L
    private val clearScrollPauseRunnable = Runnable { globalScrollActive = false }

    fun isScrollPaused(): Boolean = globalScrollActive

    fun notifyScrollActivity() {
        val wasActive = globalScrollActive
        globalScrollActive = true
        val now = android.os.SystemClock.elapsedRealtime()
        if (!wasActive || now - lastScrollNotifyMs >= 80L) {
            lastScrollNotifyMs = now
            mainHandler.removeCallbacks(clearScrollPauseRunnable)
            mainHandler.postDelayed(clearScrollPauseRunnable, 650L)
        }
    }

    fun setSessionIdlePaused(paused: Boolean) {
        sessionIdlePaused = paused
    }

    fun attach(
        view: View,
        style: Style = Style.HERO_CTA,
        cornerRadiusDp: Float = 24f,
        palette: Palette = Palette.THEME_DEFAULT
    ) {
        if (view.getTag(TAG_ATTACHED) == true) return
        view.setTag(TAG_ATTACHED, true)

        val context = view.context
        val reduceMotion = try {
            JarvisApp.instance.preferences.isReduceMotionEnabled
        } catch (_: Exception) {
            false
        }

        val density = context.resources.displayMetrics.density
        val radiusPx = cornerRadiusDp * density
        val accent1: Int
        val accent2: Int
        val accent3: Int
        val specular: Int
        if (palette == Palette.OBSIDIAN_AMBER) {
            if (style == Style.HERO_CTA) {
                accent1 = Color.parseColor("#2563EB")
                accent2 = Color.parseColor("#38BDF8")
                accent3 = Color.parseColor("#818CF8")
                specular = Color.parseColor("#E0F2FE")
            } else {
                // Restrained cool liquid-glass sheen without heavy white rims
                accent1 = Color.parseColor("#18FFFFFF")
                accent2 = Color.parseColor("#10FFFFFF")
                accent3 = Color.parseColor("#20FFFFFF")
                specular = Color.parseColor("#38FFFFFF")
            }
        } else {
            accent1 = resolveThemeColor(context, R.attr.themeAccent1, Color.parseColor("#2F6BFF"))
            accent2 = resolveThemeColor(context, R.attr.themeAccent2, Color.parseColor("#8B5CF6"))
            accent3 = resolveThemeColor(context, R.attr.themeAccent3, Color.parseColor("#06B6D4"))
            specular = resolveThemeColor(context, R.attr.themeGlassSpecular, Color.WHITE)
        }

        val drawable = ButterflyAuraDrawable(
            style = style,
            cornerRadiusPx = radiusPx,
            accent1 = accent1,
            accent2 = accent2,
            accent3 = accent3,
            specular = specular,
            reduceMotion = reduceMotion
        )

        view.foreground = drawable

        var lastIdleFrameMs = 0L
        val idleAnimator: ValueAnimator? = if (!reduceMotion) {
            ValueAnimator.ofFloat(0f, 1f).apply {
                duration = if (style == Style.HERO_CTA) 3400L else 4800L
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.RESTART
                interpolator = LinearInterpolator()
                addUpdateListener { anim ->
                    if (globalScrollActive || sessionIdlePaused) return@addUpdateListener
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (now - lastIdleFrameMs < IDLE_FRAME_INTERVAL_MS) return@addUpdateListener
                    if (view.isAttachedToWindow && view.isShown && view.windowVisibility == View.VISIBLE) {
                        lastIdleFrameMs = now
                        drawable.setIdlePhase(anim.animatedValue as Float)
                    }
                }
            }
        } else {
            null
        }

        var burstAnimator: ValueAnimator? = null

        fun triggerWingBloom() {
            if (reduceMotion) return
            burstAnimator?.cancel()
            burstAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = if (style == Style.HERO_CTA) 540L else 420L
                interpolator = DecelerateInterpolator(1.6f)
                addUpdateListener { anim ->
                    drawable.setBurstProgress(anim.animatedValue as Float)
                }
                start()
            }
        }

        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (!reduceMotion) {
                        v.animate().cancel()
                        v.animate()
                            .scaleX(if (style == Style.HERO_CTA) 0.965f else 0.98f)
                            .scaleY(if (style == Style.HERO_CTA) 0.965f else 0.98f)
                            .setDuration(110L)
                            .setInterpolator(DecelerateInterpolator())
                            .start()
                    }
                    drawable.setPressedTouch(event.x, event.y)
                    triggerWingBloom()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!reduceMotion) {
                        v.animate().cancel()
                        v.animate()
                            .scaleX(1f)
                            .scaleY(1f)
                            .setDuration(240L)
                            .setInterpolator(OvershootInterpolator(1.6f))
                            .start()
                    }
                }
            }
            false
        }

        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                if (idleAnimator != null && !idleAnimator.isStarted) {
                    idleAnimator.start()
                }
            }

            override fun onViewDetachedFromWindow(v: View) {
                idleAnimator?.cancel()
                burstAnimator?.cancel()
            }
        })

        if (view.isAttachedToWindow && idleAnimator != null && !idleAnimator.isStarted) {
            idleAnimator.start()
        }
    }

    private fun resolveThemeColor(context: Context, attr: Int, fallback: Int): Int {
        val tv = TypedValue()
        return if (context.theme.resolveAttribute(attr, tv, true) && tv.data != 0) {
            tv.data
        } else {
            fallback
        }
    }

    private class ButterflyAuraDrawable(
        private val style: Style,
        private val cornerRadiusPx: Float,
        private val accent1: Int,
        private val accent2: Int,
        private val accent3: Int,
        private val specular: Int,
        private val reduceMotion: Boolean
    ) : Drawable() {

        private var idlePhase: Float = 0.25f
        private var burstProgress: Float = 1f
        private var touchX: Float = -1f
        private var touchY: Float = -1f

        private val boundsRectF = RectF()
        private val clipPath = Path()
        private val wingPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.style = Paint.Style.STROKE
        }
        private val motePaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.style = Paint.Style.STROKE
            this.strokeWidth = 2.2f
        }
        private val shaderMatrix = Matrix()

        private var leftWingShader: RadialGradient? = null
        private var rightWingShader: RadialGradient? = null
        private var lastW = 0
        private var lastH = 0

        fun setIdlePhase(phase: Float) {
            idlePhase = phase
            invalidateSelf()
        }

        fun setBurstProgress(progress: Float) {
            burstProgress = progress
            invalidateSelf()
        }

        fun setPressedTouch(x: Float, y: Float) {
            touchX = x
            touchY = y
        }

        override fun onBoundsChange(bounds: Rect) {
            super.onBoundsChange(bounds)
            boundsRectF.set(bounds)
            val radius = minOf(cornerRadiusPx, boundsRectF.height() / 2f)
            clipPath.reset()
            clipPath.addRoundRect(boundsRectF, radius, radius, Path.Direction.CW)

            val w = bounds.width()
            val h = bounds.height()
            if (w > 0 && h > 0 && (w != lastW || h != lastH)) {
                lastW = w
                lastH = h
                val wingRadius = maxOf(w, h) * 0.52f
                val alpha1 = if (style == Style.HERO_CTA) 108 else 52
                val alpha2 = if (style == Style.HERO_CTA) 64 else 28
                leftWingShader = RadialGradient(
                    0f, 0f, wingRadius,
                    intArrayOf(
                        withAlpha(specular, alpha1),
                        withAlpha(accent3, alpha2),
                        Color.TRANSPARENT
                    ),
                    floatArrayOf(0f, 0.45f, 1f),
                    Shader.TileMode.CLAMP
                )
                rightWingShader = RadialGradient(
                    0f, 0f, wingRadius,
                    intArrayOf(
                        withAlpha(accent2, alpha1),
                        withAlpha(accent1, alpha2),
                        Color.TRANSPARENT
                    ),
                    floatArrayOf(0f, 0.48f, 1f),
                    Shader.TileMode.CLAMP
                )
            }
        }

        override fun draw(canvas: Canvas) {
            val w = boundsRectF.width()
            val h = boundsRectF.height()
            if (w <= 0f || h <= 0f) return

            val saveCount = canvas.save()
            canvas.clipPath(clipPath)

            // 1. Symmetrical Butterfly Wing Sheen (sweeps gently across left & right lobes)
            val angle = idlePhase * (2f * PI.toFloat())
            val flutter = 0.5f + 0.5f * sin(angle)
            val sweepX = cos(angle) * (w * 0.14f)
            val wingYOffset = sin(angle * 2f) * (h * 0.10f)

            leftWingShader?.let { shader ->
                val lx = boundsRectF.left + w * 0.28f + sweepX
                val ly = boundsRectF.centerY() - wingYOffset
                shaderMatrix.reset()
                shaderMatrix.setScale(1.15f, 0.72f)
                shaderMatrix.postTranslate(lx, ly)
                shader.setLocalMatrix(shaderMatrix)
                wingPaint.shader = shader
                wingPaint.alpha = (160 + 95 * flutter).toInt().coerceIn(0, 255)
                canvas.drawRect(boundsRectF, wingPaint)
            }

            rightWingShader?.let { shader ->
                val rx = boundsRectF.right - w * 0.28f - sweepX
                val ry = boundsRectF.centerY() + wingYOffset
                shaderMatrix.reset()
                shaderMatrix.setScale(1.15f, 0.72f)
                shaderMatrix.postTranslate(rx, ry)
                shader.setLocalMatrix(shaderMatrix)
                wingPaint.shader = shader
                wingPaint.alpha = (150 + 95 * (1f - flutter)).toInt().coerceIn(0, 255)
                canvas.drawRect(boundsRectF, wingPaint)
            }

            // 2. Iridescent top glass rim highlight
            val rimRadius = minOf(cornerRadiusPx, h / 2f)
            rimPaint.color = withAlpha(
                specular,
                if (style == Style.HERO_CTA) (95 + 50 * flutter).toInt() else (45 + 25 * flutter).toInt()
            )
            canvas.drawRoundRect(
                boundsRectF.left + 1f,
                boundsRectF.top + 1f,
                boundsRectF.right - 1f,
                boundsRectF.bottom - 1f,
                rimRadius,
                rimRadius,
                rimPaint
            )

            // 3. Butterfly Wing-Bloom Burst on press (expanding symmetrical wing arcs + sparkle motes)
            if (!reduceMotion && burstProgress in 0.001f..0.999f) {
                val inv = 1f - burstProgress
                val cx = if (touchX >= 0f) touchX.coerceIn(w * 0.2f, w * 0.8f) else boundsRectF.centerX()
                val cy = if (touchY >= 0f) touchY.coerceIn(h * 0.2f, h * 0.8f) else boundsRectF.centerY()
                val spreadX = (w * 0.42f) * burstProgress
                val wingR = (h * 0.42f) + (h * 0.55f) * burstProgress

                arcPaint.strokeWidth = (3.2f * inv).coerceAtLeast(0.8f)
                arcPaint.color = withAlpha(specular, (190 * inv).toInt())
                canvas.drawCircle(cx - spreadX, cy, wingR, arcPaint)
                arcPaint.color = withAlpha(accent3, (175 * inv).toInt())
                canvas.drawCircle(cx + spreadX, cy, wingR, arcPaint)

                // Shimmering butterfly motes
                val moteCount = if (style == Style.HERO_CTA) 6 else 4
                for (i in 0 until moteCount) {
                    val side = if (i % 2 == 0) -1f else 1f
                    val frac = (i / 2 + 1) / ((moteCount / 2) + 1f)
                    val mx = cx + side * spreadX * (0.65f + frac * 0.7f)
                    val my = cy + sin((frac * PI).toFloat() + burstProgress * 3f) * (h * 0.34f) * (if (i % 4 < 2) -1f else 1f)
                    motePaint.color = withAlpha(if (i % 2 == 0) specular else accent2, (215 * inv).toInt())
                    canvas.drawCircle(mx, my, (2.6f * inv + 0.6f) * (boundsRectF.height() / 120f).coerceIn(0.8f, 1.5f), motePaint)
                }
            }

            canvas.restoreToCount(saveCount)
        }

        override fun setAlpha(alpha: Int) {
            wingPaint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            wingPaint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

        private fun withAlpha(color: Int, alpha: Int): Int {
            return Color.argb(
                alpha.coerceIn(0, 255),
                Color.red(color),
                Color.green(color),
                Color.blue(color)
            )
        }
    }
}
