package com.jarvis.assistant.vision

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import kotlin.math.abs

/**
 * Pure coordinate mapping, visual tap deduplication, pixel-diff verification,
 * and 0-1000 coordinate calibration grid annotation for Screen Share vision mode.
 */
object VisualCoordinateMapper {

    const val DUPLICATE_RADIUS_NORM = 35
    const val TAP_HISTORY_MAX = 8
    const val LAST_TAP_HIGHLIGHT_TTL_MS = 20_000L

    data class TapAttemptRecord(
        val normX: Int,
        val normY: Int,
        val targetName: String,
        val a11ySignatureHash: Long,
        val visualPixelSignature: Long,
        val timestampMs: Long,
        val verifiedChanged: Boolean
    )

    /**
     * Converts normalized 0..1000 coordinates into real display pixels with safety clamping.
     * Matches MediaProjection VirtualDisplay's full-screen coordinate space 1:1.
     */
    fun normalizedToPhysical(
        normX: Int,
        normY: Int,
        screenWidthPx: Int,
        screenHeightPx: Int,
        marginPx: Float = 2f
    ): Pair<Float, Float> {
        val safeW = screenWidthPx.coerceAtLeast(100)
        val safeH = screenHeightPx.coerceAtLeast(100)
        val clampedNormX = normX.coerceIn(0, 1000)
        val clampedNormY = normY.coerceIn(0, 1000)
        val maxX = (safeW - marginPx).coerceAtLeast(marginPx + 1f)
        val maxY = (safeH - marginPx).coerceAtLeast(marginPx + 1f)
        val px = ((clampedNormX / 1000f) * safeW).coerceIn(marginPx, maxX)
        val py = ((clampedNormY / 1000f) * safeH).coerceIn(marginPx, maxY)
        return px to py
    }

    /**
     * Returns true only when [bounds] looks like an individual clickable leaf control
     * rather than a large WebView, embedded video/canvas, launcher workspace, or container layout.
     */
    fun isSmallLeafControl(
        bounds: Rect,
        screenWidthPx: Int,
        screenHeightPx: Int,
        isGenericContainer: Boolean
    ): Boolean = isSmallLeafControlSize(
        widthPx = bounds.width(),
        heightPx = bounds.height(),
        screenWidthPx = screenWidthPx,
        screenHeightPx = screenHeightPx,
        isGenericContainer = isGenericContainer
    )

    fun isSmallLeafControlSize(
        widthPx: Int,
        heightPx: Int,
        screenWidthPx: Int,
        screenHeightPx: Int,
        isGenericContainer: Boolean
    ): Boolean {
        if (isGenericContainer) return false
        if (screenWidthPx <= 0 || screenHeightPx <= 0) return false
        if (widthPx <= 0 || heightPx <= 0) return false
        val screenArea = screenWidthPx.toLong() * screenHeightPx.toLong()
        val elementArea = widthPx.toLong() * heightPx.toLong()
        val areaRatio = elementArea.toDouble() / screenArea.toDouble()
        val widthRatio = widthPx.toDouble() / screenWidthPx.toDouble()
        val heightRatio = heightPx.toDouble() / screenHeightPx.toDouble()
        return areaRatio < 0.16 && widthRatio < 0.72 && heightRatio < 0.30
    }

    /**
     * Detects when a coordinate tap repeats almost the same spot as an earlier unverified tap
     * while neither the accessibility tree nor the visual pixels changed.
     */
    fun findDuplicateUnchangedTap(
        history: List<TapAttemptRecord>,
        candidateNormX: Int,
        candidateNormY: Int,
        currentA11yHash: Long,
        currentPixelSignature: Long,
        nowMs: Long = System.currentTimeMillis(),
        windowMs: Long = 25_000L
    ): TapAttemptRecord? {
        return history.lastOrNull { prev ->
            if (nowMs - prev.timestampMs > windowMs) return@lastOrNull false
            if (prev.verifiedChanged) return@lastOrNull false
            val sameA11y = prev.a11ySignatureHash != 0L && prev.a11ySignatureHash == currentA11yHash
            val samePixels = prev.visualPixelSignature == 0L || currentPixelSignature == 0L ||
                prev.visualPixelSignature == currentPixelSignature
            if (!sameA11y || !samePixels) return@lastOrNull false
            abs(prev.normX - candidateNormX) <= DUPLICATE_RADIUS_NORM &&
                abs(prev.normY - candidateNormY) <= DUPLICATE_RADIUS_NORM
        }
    }

    /**
     * Computes a fast structural hash of the raw bitmap pixels so UI changes on
     * WebGL canvases, games, and embedded virtual devices are detected even when
     * the Android Accessibility tree is unchanged.
     */
    fun computeFrameSignature(bitmap: Bitmap): Long {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return 0L
        val cols = 24
        val rows = 40
        val w = bitmap.width
        val h = bitmap.height
        var hash = 1125899906842597L
        for (r in 0 until rows) {
            val y = ((r + 0.5f) / rows * h).toInt().coerceIn(0, h - 1)
            for (c in 0 until cols) {
                val x = ((c + 0.5f) / cols * w).toInt().coerceIn(0, w - 1)
                val px = bitmap.getPixel(x, y)
                // Quantize RGB slightly to ignore minor H.264/WebRTC compression noise
                val qr = (Color.red(px) shr 3)
                val qg = (Color.green(px) shr 3)
                val qb = (Color.blue(px) shr 3)
                val q = (qr shl 10) or (qg shl 5) or qb
                hash = hash * 31L + q
            }
        }
        return hash
    }

    /**
     * Computes a localized pixel signature around a normalized (0..1000) tap point.
     */
    fun computeRegionSignature(
        bitmap: Bitmap,
        normX: Int,
        normY: Int,
        radiusFraction: Float = 0.08f
    ): Long {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return 0L
        val w = bitmap.width
        val h = bitmap.height
        val cx = (normX.coerceIn(0, 1000) / 1000f) * w
        val cy = (normY.coerceIn(0, 1000) / 1000f) * h
        val rx = (w * radiusFraction).coerceAtLeast(16f)
        val ry = (h * radiusFraction).coerceAtLeast(16f)
        val left = (cx - rx).toInt().coerceIn(0, w - 1)
        val right = (cx + rx).toInt().coerceIn(left, w - 1)
        val top = (cy - ry).toInt().coerceIn(0, h - 1)
        val bottom = (cy + ry).toInt().coerceIn(top, h - 1)
        var hash = -3750763034362895579L
        val stepX = ((right - left) / 10).coerceAtLeast(1)
        val stepY = ((bottom - top) / 10).coerceAtLeast(1)
        var y = top
        while (y <= bottom) {
            var x = left
            while (x <= right) {
                val px = bitmap.getPixel(x, y)
                val qr = (Color.red(px) shr 3)
                val qg = (Color.green(px) shr 3)
                val qb = (Color.blue(px) shr 3)
                val q = (qr shl 10) or (qg shl 5) or qb
                hash = (hash xor q.toLong()) * 1099511628211L
                x += stepX
            }
            y += stepY
        }
        return hash
    }

    /**
     * Draws a crisp, lightweight 0-1000 coordinate calibration grid (every 100 units)
     * plus an optional visual crosshair showing the most recent tap position.
     * Always returns a new annotated Bitmap copy; never mutates [source].
     */
    fun annotateBitmapWithCalibrationGrid(
        source: Bitmap,
        lastTapNormX: Int? = null,
        lastTapNormY: Int? = null,
        lastTapLabel: String? = null,
        lastTapChanged: Boolean? = null
    ): Bitmap {
        val out = source.copy(Bitmap.Config.ARGB_8888, true)
        val w = out.width.toFloat()
        val h = out.height.toFloat()
        val canvas = Canvas(out)

        val minorLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(82, 0, 229, 255)
            strokeWidth = (w / 450f).coerceIn(1f, 2f)
        }
        val majorLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(120, 255, 214, 10)
            strokeWidth = (w / 320f).coerceIn(1.5f, 3f)
        }
        val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(175, 10, 14, 24)
            style = Paint.Style.FILL
        }
        val textSizePx = (w / 38f).coerceIn(11f, 20f)
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(235, 224, 247, 250)
            textSize = textSizePx
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        }
        val majorTextPaint = Paint(textPaint).apply {
            color = Color.argb(245, 255, 224, 102)
        }

        // Draw 100..900 vertical X and horizontal Y lines with edge labels
        for (unit in 100..900 step 100) {
            val isMid = (unit == 500)
            val linePaint = if (isMid) majorLinePaint else minorLinePaint
            val labelPaint = if (isMid) majorTextPaint else textPaint
            val label = unit.toString()
            val textW = labelPaint.measureText(label)

            // Vertical X line + top/bottom edge tick badge
            val x = (unit / 1000f) * w
            canvas.drawLine(x, 0f, x, h, linePaint)
            val topRect = RectF(
                (x - textW / 2f - 4f).coerceIn(2f, w - textW - 10f),
                3f,
                (x + textW / 2f + 4f).coerceIn(textW + 10f, w - 2f),
                textSizePx + 9f
            )
            canvas.drawRoundRect(topRect, 4f, 4f, pillPaint)
            canvas.drawText(label, topRect.left + 4f, topRect.bottom - 3.5f, labelPaint)

            // Horizontal Y line + left edge tick badge
            val y = (unit / 1000f) * h
            canvas.drawLine(0f, y, w, y, linePaint)
            val leftRect = RectF(
                3f,
                (y - textSizePx / 2f - 3f).coerceIn(2f, h - textSizePx - 8f),
                textW + 11f,
                (y + textSizePx / 2f + 3f).coerceIn(textSizePx + 8f, h - 2f)
            )
            canvas.drawRoundRect(leftRect, 4f, 4f, pillPaint)
            canvas.drawText(label, leftRect.left + 4f, leftRect.bottom - 3.5f, labelPaint)
        }

        // Draw crosshair for the latest visual tap so the model sees exactly where it hit
        if (lastTapNormX != null && lastTapNormY != null &&
            lastTapNormX in 0..1000 && lastTapNormY in 0..1000
        ) {
            val tx = (lastTapNormX / 1000f) * w
            val ty = (lastTapNormY / 1000f) * h
            val ringColor = when (lastTapChanged) {
                true -> Color.argb(235, 34, 197, 94) // Green when verified change
                else -> Color.argb(245, 255, 59, 48) // Bright Red on unverified / missed tap
            }
            val radius = (w * 0.038f).coerceIn(14f, 32f)
            val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = ringColor
                style = Paint.Style.STROKE
                strokeWidth = (w / 140f).coerceIn(2.5f, 5f)
            }
            val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(190, 255, 255, 255)
                style = Paint.Style.STROKE
                strokeWidth = ringPaint.strokeWidth + 2f
            }
            canvas.drawCircle(tx, ty, radius, haloPaint)
            canvas.drawCircle(tx, ty, radius, ringPaint)
            canvas.drawLine(tx - radius * 1.4f, ty, tx + radius * 1.4f, ty, ringPaint)
            canvas.drawLine(tx, ty - radius * 1.4f, tx, ty + radius * 1.4f, ringPaint)

            val shortTarget = lastTapLabel?.trim()?.take(14).orEmpty()
            val tag = if (shortTarget.isNotBlank()) {
                "TAP($lastTapNormX,$lastTapNormY) $shortTarget"
            } else {
                "TAP($lastTapNormX,$lastTapNormY)"
            }
            val tagPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textSize = (w / 36f).coerceIn(11f, 21f)
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            }
            val tagW = tagPaint.measureText(tag)
            val boxW = tagW + 12f
            val boxH = tagPaint.textSize + 8f
            val boxLeft = (tx - boxW / 2f).coerceIn(4f, (w - boxW - 4f).coerceAtLeast(4f))
            val boxTop = if (ty > radius + boxH + 10f) ty - radius - boxH - 6f else ty + radius + 6f
            val tagBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = ringColor
                style = Paint.Style.FILL
            }
            val tagRect = RectF(boxLeft, boxTop, boxLeft + boxW, boxTop + boxH)
            canvas.drawRoundRect(tagRect, 6f, 6f, tagBgPaint)
            canvas.drawText(tag, tagRect.left + 6f, tagRect.bottom - 4f, tagPaint)
        }

        return out
    }

    /**
     * Draws unobtrusive 0-1000 coordinate ruler ticks ONLY along the outer top and left edges,
     * keeping the entire center reading area 100% free of crossbars so text/equations stay crystal clear
     * while giving accurate coordinates for visual line highlighting.
     */
    fun annotateBitmapWithBorderRuler(source: Bitmap): Bitmap {
        val out = source.copy(Bitmap.Config.ARGB_8888, true)
        val w = out.width.toFloat()
        val h = out.height.toFloat()
        val canvas = Canvas(out)

        val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(165, 10, 14, 24)
            style = Paint.Style.FILL
        }
        val textSizePx = (w / 42f).coerceIn(10f, 18f)
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(230, 255, 224, 102)
            textSize = textSizePx
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        }
        val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(175, 255, 214, 10)
            strokeWidth = (w / 400f).coerceIn(1.5f, 2.5f)
        }

        for (unit in 50..950 step 50) {
            val isMajor = unit % 100 == 0
            val label = unit.toString()
            val x = (unit / 1000f) * w
            val y = (unit / 1000f) * h

            if (isMajor) {
                val textW = textPaint.measureText(label)
                canvas.drawLine(x, 0f, x, 12f, tickPaint)
                val topRect = RectF(
                    (x - textW / 2f - 3f).coerceIn(2f, w - textW - 8f),
                    2f,
                    (x + textW / 2f + 3f).coerceIn(textW + 8f, w - 2f),
                    textSizePx + 7f
                )
                canvas.drawRoundRect(topRect, 3f, 3f, pillPaint)
                canvas.drawText(label, topRect.left + 3f, topRect.bottom - 3f, textPaint)

                canvas.drawLine(0f, y, 12f, y, tickPaint)
                canvas.drawLine(w - 10f, y, w, y, tickPaint)
                val leftRect = RectF(
                    2f,
                    (y - textSizePx / 2f - 2f).coerceIn(2f, h - textSizePx - 6f),
                    textW + 8f,
                    (y + textSizePx / 2f + 2f).coerceIn(textSizePx + 6f, h - 2f)
                )
                canvas.drawRoundRect(leftRect, 3f, 3f, pillPaint)
                canvas.drawText(label, leftRect.left + 3f, leftRect.bottom - 2.5f, textPaint)
            } else {
                // Fine 50-unit intermediate ticks for exact single-line vertical/horizontal precision
                canvas.drawLine(x, 0f, x, 7f, tickPaint)
                canvas.drawLine(0f, y, 16f, y, tickPaint)
                canvas.drawLine(w - 7f, y, w, y, tickPaint)
                val oldSize = textPaint.textSize
                textPaint.textSize = (oldSize * 0.78f).coerceAtLeast(9f)
                val minorW = textPaint.measureText(label)
                val minorRect = RectF(
                    18f,
                    (y - textPaint.textSize / 2f - 1.5f).coerceIn(2f, h - textPaint.textSize - 4f),
                    22f + minorW,
                    (y + textPaint.textSize / 2f + 1.5f).coerceIn(textPaint.textSize + 4f, h - 2f)
                )
                canvas.drawRoundRect(minorRect, 2.5f, 2.5f, pillPaint)
                canvas.drawText(label, minorRect.left + 2f, minorRect.bottom - 2f, textPaint)
                textPaint.textSize = oldSize
            }
        }
        return out
    }
}
