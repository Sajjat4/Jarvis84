package com.jarvis.assistant.ui.widget

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View

/**
 * Pure OLED Black atmospheric backdrop for Home.
 * Keeps the center & 3D Orb stage deep #000000 black so Orb particles pop with crisp contrast,
 * while casting subtle cosmic Cyan, Sapphire, and Indigo ambient edge glows strictly along the perimeter.
 */
class HomeAmbientGlowBackgroundView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val leftEdgeIndigoPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val topRightCornerCyanPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bottomRightCornerSapphirePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bottomLeftEdgeVioletPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return

        val wf = w.toFloat()
        val hf = h.toFloat()

        // Far-left outer edge midnight indigo whisper
        leftEdgeIndigoPaint.shader = RadialGradient(
            -wf * 0.14f, hf * 0.22f, wf * 0.58f,
            intArrayOf(
                Color.argb(38, 79, 70, 229),
                Color.argb(14, 99, 102, 241),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.45f, 1f),
            Shader.TileMode.CLAMP
        )

        // Top-right corner soft electric cyan-sapphire aura
        topRightCornerCyanPaint.shader = RadialGradient(
            wf * 1.08f, hf * 0.04f, wf * 0.58f,
            intArrayOf(
                Color.argb(42, 6, 182, 212),
                Color.argb(16, 37, 99, 235),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.48f, 1f),
            Shader.TileMode.CLAMP
        )

        // Bottom-right corner deep sapphire-cyan ambient echo behind the floating dock
        bottomRightCornerSapphirePaint.shader = RadialGradient(
            wf * 1.02f, hf * 0.96f, wf * 0.66f,
            intArrayOf(
                Color.argb(48, 37, 99, 235),
                Color.argb(20, 6, 182, 212),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.50f, 1f),
            Shader.TileMode.CLAMP
        )

        // Bottom-left subtle deep violet whisper
        bottomLeftEdgeVioletPaint.shader = RadialGradient(
            -wf * 0.06f, hf * 0.94f, wf * 0.50f,
            intArrayOf(
                Color.argb(34, 109, 40, 217),
                Color.argb(12, 79, 70, 229),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.50f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    override fun onDraw(canvas: Canvas) {
        val wf = width.toFloat()
        val hf = height.toFloat()
        if (wf <= 0f || hf <= 0f) return

        canvas.drawColor(Color.BLACK)

        canvas.drawRect(0f, 0f, wf, hf, leftEdgeIndigoPaint)
        canvas.drawRect(0f, 0f, wf, hf, topRightCornerCyanPaint)
        canvas.drawRect(0f, 0f, wf, hf, bottomRightCornerSapphirePaint)
        canvas.drawRect(0f, 0f, wf, hf, bottomLeftEdgeVioletPaint)
    }
}
