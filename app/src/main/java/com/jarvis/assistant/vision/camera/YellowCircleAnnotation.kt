package com.jarvis.assistant.vision.camera

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Ephemeral semi-transparent yellow circle annotation drawn by the user over any
 * item on the live Vision Camera screen to ask about or inspect that exact region.
 *
 * Visually renders in transparent yellow (`#FFE600` fill ~28% alpha + crisp yellow border),
 * smoothly auto-fades after ~2.8–3.3s, while preserving normalized query context briefly
 * so immediate voice follow-ups ("এটা কী?", "ওইটা কী?") stay grounded on the circled target.
 */
data class YellowCircleAnnotation(
    val id: String,
    val strokePointsNorm: List<Pair<Float, Float>>,
    val centerXNorm: Float,
    val centerYNorm: Float,
    val radiusXNorm: Float,
    val radiusYNorm: Float,
    val leftNorm: Float,
    val topNorm: Float,
    val rightNorm: Float,
    val bottomNorm: Float,
    val createdAtMs: Long = System.currentTimeMillis(),
    val fadeDelayMs: Long = DEFAULT_FADE_DELAY_MS,
    val fadeDurationMs: Long = DEFAULT_FADE_DURATION_MS,
    val questionText: String = "",
    val targetHintLabel: String = ""
) {
    companion object {
        const val DEFAULT_FADE_DELAY_MS = 2_800L
        const val DEFAULT_FADE_DURATION_MS = 550L
        const val CONTEXT_RETENTION_TTL_MS = 10_000L
    }

    fun isVisualVisible(nowMs: Long = System.currentTimeMillis()): Boolean {
        return nowMs < createdAtMs + fadeDelayMs + fadeDurationMs
    }

    fun visualAlpha(nowMs: Long = System.currentTimeMillis()): Float {
        val elapsed = (nowMs - createdAtMs).coerceAtLeast(0L)
        if (elapsed <= fadeDelayMs) return 1f
        val fadeElapsed = (elapsed - fadeDelayMs).toFloat()
        return (1f - fadeElapsed / fadeDurationMs.coerceAtLeast(1L).toFloat()).coerceIn(0f, 1f)
    }

    fun isContextActive(nowMs: Long = System.currentTimeMillis()): Boolean {
        return nowMs < createdAtMs + CONTEXT_RETENTION_TTL_MS
    }

    fun focusHintPrompt(): String {
        val l = "%.3f".format(leftNorm)
        val t = "%.3f".format(topNorm)
        val r = "%.3f".format(rightNorm)
        val b = "%.3f".format(bottomNorm)
        val cx = "%.3f".format(centerXNorm)
        val cy = "%.3f".format(centerYNorm)
        val q = questionText.trim()
        return buildString {
            append(
                "USER CIRCLED TARGET REGION IN YELLOW: normalized box [$l, $t, $r, $b] (center $cx, $cy). " +
                    "Identify the exact object, person, hand, text, or detail inside this yellow circle, " +
                    "emit a tight shape-accurate mark right on that target, and describe specifically what it is in concise Bengali."
            )
            if (targetHintLabel.isNotBlank()) {
                append(" Previously nearby tracked target: '$targetHintLabel'.")
            }
            if (q.isNotBlank()) {
                append(" User question: \"$q\"")
            }
        }
    }
}

/**
 * Pure geometry helpers mapping freehand screen strokes into normalized camera viewport space
 * and grounding circled regions to existing tracked marks.
 */
object YellowCircleGestureMath {

    fun previewPixelToNormalized(
        px: Float,
        py: Float,
        metrics: CameraPreviewMetrics
    ): Pair<Float, Float>? {
        if (metrics.previewWidthPx <= 0f || metrics.previewHeightPx <= 0f) return null
        val (effW, effH) = CameraTransformMath.effectiveImageDimensions(metrics, applyRotation = false)
        val scale = CameraTransformMath.computePreviewScale(
            previewW = metrics.previewWidthPx,
            previewH = metrics.previewHeightPx,
            imageW = effW,
            imageH = effH,
            scaleMode = metrics.scaleMode
        )
        val scaledW = (effW * scale).coerceAtLeast(1f)
        val scaledH = (effH * scale).coerceAtLeast(1f)
        val offsetX = (metrics.previewWidthPx - scaledW) * 0.5f
        val offsetY = (metrics.previewHeightPx - scaledH) * 0.5f

        val mx = ((px - offsetX) / scaledW).coerceIn(0f, 1f)
        val ny = ((py - offsetY) / scaledH).coerceIn(0f, 1f)
        val nx = if (metrics.isFrontCamera) (1f - mx).coerceIn(0f, 1f) else mx
        return nx to ny
    }

    fun fromPreviewStroke(
        strokePointsPx: List<Pair<Float, Float>>,
        metrics: CameraPreviewMetrics,
        id: String = "yc_${System.currentTimeMillis()}",
        nowMs: Long = System.currentTimeMillis(),
        minSpanDp: Float = 24f,
        fadeDelayMs: Long = YellowCircleAnnotation.DEFAULT_FADE_DELAY_MS,
        fadeDurationMs: Long = YellowCircleAnnotation.DEFAULT_FADE_DURATION_MS
    ): YellowCircleAnnotation? {
        if (strokePointsPx.size < 4 || metrics.previewWidthPx <= 0f || metrics.previewHeightPx <= 0f) {
            return null
        }
        val minPx = minSpanDp * metrics.density.coerceAtLeast(1f)
        var minPxX = Float.MAX_VALUE
        var maxPxX = -Float.MAX_VALUE
        var minPxY = Float.MAX_VALUE
        var maxPxY = -Float.MAX_VALUE
        for ((x, y) in strokePointsPx) {
            if (x < minPxX) minPxX = x
            if (x > maxPxX) maxPxX = x
            if (y < minPxY) minPxY = y
            if (y > maxPxY) maxPxY = y
        }
        if ((maxPxX - minPxX) < minPx && (maxPxY - minPxY) < minPx) {
            return null
        }

        // Subsample evenly up to 48 points to keep contour smooth and memory light
        val normAll = strokePointsPx.mapNotNull { (px, py) ->
            previewPixelToNormalized(px, py, metrics)
        }
        if (normAll.size < 4) return null

        val sampled = if (normAll.size <= 48) {
            normAll
        } else {
            val step = (normAll.size - 1) / 47f
            (0 until 48).map { i -> normAll[(i * step).toInt().coerceIn(0, normAll.lastIndex)] }
        }

        val left = sampled.minOf { it.first }.coerceIn(0f, 0.98f)
        val top = sampled.minOf { it.second }.coerceIn(0f, 0.98f)
        val right = sampled.maxOf { it.first }.coerceIn((left + 0.02f).coerceAtMost(1f), 1f)
        val bottom = sampled.maxOf { it.second }.coerceIn((top + 0.02f).coerceAtMost(1f), 1f)

        val cx = ((left + right) * 0.5f).coerceIn(0.01f, 0.99f)
        val cy = ((top + bottom) * 0.5f).coerceIn(0.01f, 0.99f)
        val rx = ((right - left) * 0.5f).coerceIn(0.015f, 0.48f)
        val ry = ((bottom - top) * 0.5f).coerceIn(0.015f, 0.48f)

        return YellowCircleAnnotation(
            id = id,
            strokePointsNorm = sampled,
            centerXNorm = cx,
            centerYNorm = cy,
            radiusXNorm = rx,
            radiusYNorm = ry,
            leftNorm = left,
            topNorm = top,
            rightNorm = right,
            bottomNorm = bottom,
            createdAtMs = nowMs,
            fadeDelayMs = fadeDelayMs,
            fadeDurationMs = fadeDurationMs
        )
    }

    /**
     * Finds the tracked mark best enclosed by or closest to [annotation].
     */
    fun findEnclosedOrNearestMark(
        annotation: YellowCircleAnnotation,
        marks: List<VisionMark>
    ): VisionMark? {
        if (marks.isEmpty()) return null
        val circleArea = annotation.radiusXNorm * annotation.radiusYNorm * 4f
        return marks
            .mapNotNull { mark ->
                val iou = ObjectIdentityManager.computeIoU(
                    annotation.leftNorm, annotation.topNorm, annotation.rightNorm, annotation.bottomNorm,
                    mark.leftNorm, mark.topNorm, mark.rightNorm, mark.bottomNorm
                )
                val insideCenter = mark.centerXNorm in annotation.leftNorm..annotation.rightNorm &&
                    mark.centerYNorm in annotation.topNorm..annotation.bottomNorm
                val dist = hypot(
                    mark.centerXNorm - annotation.centerXNorm,
                    mark.centerYNorm - annotation.centerYNorm
                )
                val maxAcceptDist = max(0.18f, max(annotation.radiusXNorm, annotation.radiusYNorm) * 1.45f)
                if (iou <= 0f && !insideCenter && dist > maxAcceptDist) {
                    null
                } else {
                    val markArea = mark.widthNorm * mark.heightNorm
                    val sizeMatch = (min(circleArea, markArea) / max(circleArea, markArea).coerceAtLeast(1e-5f))
                        .coerceIn(0f, 1f)
                    val score = iou * 2.0f +
                        (if (insideCenter) 1.15f else 0f) +
                        sizeMatch * 0.45f -
                        dist * 1.3f
                    mark to score
                }
            }
            .maxByOrNull { it.second }
            ?.first
    }
}
