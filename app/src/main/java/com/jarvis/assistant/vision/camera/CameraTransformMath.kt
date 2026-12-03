package com.jarvis.assistant.vision.camera

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Pure Kotlin coordinate math converting normalized (0..1) model detection boxes
 * into preview pixels through the actual preview transform (rotation, DPI scale,
 * letterboxing / center-crop, and front-camera mirroring).
 */
object CameraTransformMath {

    data class PixelRect(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float
    ) {
        val width: Float get() = (right - left).coerceAtLeast(0f)
        val height: Float get() = (bottom - top).coerceAtLeast(0f)
        val centerX: Float get() = (left + right) * 0.5f
        val centerY: Float get() = (top + bottom) * 0.5f
    }

    /**
     * Rotates a normalized (0..1) point in camera sensor space clockwise by [rotationDegrees].
     */
    fun rotateNormalizedPoint(
        x: Float,
        y: Float,
        rotationDegrees: Int
    ): Pair<Float, Float> {
        val nx = x.coerceIn(0f, 1f)
        val ny = y.coerceIn(0f, 1f)
        val normRot = ((rotationDegrees % 360) + 360) % 360
        return when (normRot) {
            90 -> (1f - ny) to nx
            180 -> (1f - nx) to (1f - ny)
            270 -> ny to (1f - nx)
            else -> nx to ny
        }
    }

    /**
     * Maps a normalized box in Upright Display/Analyzed Image coordinates OR sensor coordinates
     * (specified by [applyRotation]) into actual [CameraPreviewMetrics] pixel coordinates.
     *
     * Note: When JPEG frames sent to the model are already upright (rotated according to ImageAnalysis
     * rotationDegrees), [applyRotation] should be false; when raw sensor boxes are supplied, pass true.
     */
    fun normalizedToPreviewPixels(
        leftNorm: Float,
        topNorm: Float,
        rightNorm: Float,
        bottomNorm: Float,
        metrics: CameraPreviewMetrics,
        applyRotation: Boolean = false,
        minTinySizeDp: Float = 18f
    ): PixelRect {
        if (metrics.previewWidthPx <= 0f || metrics.previewHeightPx <= 0f) {
            return PixelRect(0f, 0f, 0f, 0f)
        }

        val l0 = min(leftNorm, rightNorm).coerceIn(0f, 1f)
        val t0 = min(topNorm, bottomNorm).coerceIn(0f, 1f)
        val r0 = max(leftNorm, rightNorm).coerceIn(0f, 1f)
        val b0 = max(topNorm, bottomNorm).coerceIn(0f, 1f)

        val (rl, rt, rr, rb) = if (applyRotation && ((metrics.rotationDegrees % 360 + 360) % 360) != 0) {
            val p1 = rotateNormalizedPoint(l0, t0, metrics.rotationDegrees)
            val p2 = rotateNormalizedPoint(r0, b0, metrics.rotationDegrees)
            listOf(
                min(p1.first, p2.first),
                min(p1.second, p2.second),
                max(p1.first, p2.first),
                max(p1.second, p2.second)
            )
        } else {
            listOf(l0, t0, r0, b0)
        }

        val mirroredLeft = if (metrics.isFrontCamera) 1f - rr else rl
        val mirroredRight = if (metrics.isFrontCamera) 1f - rl else rr

        val (effImgW, effImgH) = effectiveImageDimensions(metrics, applyRotation)
        val scale = computePreviewScale(
            previewW = metrics.previewWidthPx,
            previewH = metrics.previewHeightPx,
            imageW = effImgW,
            imageH = effImgH,
            scaleMode = metrics.scaleMode
        )

        val scaledW = effImgW * scale
        val scaledH = effImgH * scale
        val offsetX = (metrics.previewWidthPx - scaledW) * 0.5f
        val offsetY = (metrics.previewHeightPx - scaledH) * 0.5f

        var pxLeft = offsetX + mirroredLeft * scaledW
        var pxTop = offsetY + rt * scaledH
        var pxRight = offsetX + mirroredRight * scaledW
        var pxBottom = offsetY + rb * scaledH

        // Enforce DPI-aware minimum hit/visual size for tiny objects so sub-pixel specks stay visible & tappable
        val minPx = (minTinySizeDp * metrics.density.coerceAtLeast(1f)).coerceAtLeast(12f)
        if ((pxRight - pxLeft) < minPx) {
            val cx = (pxLeft + pxRight) * 0.5f
            pxLeft = cx - minPx * 0.5f
            pxRight = cx + minPx * 0.5f
        }
        if ((pxBottom - pxTop) < minPx) {
            val cy = (pxTop + pxBottom) * 0.5f
            pxTop = cy - minPx * 0.5f
            pxBottom = cy + minPx * 0.5f
        }

        val clampedLeft = pxLeft.coerceIn(0f, metrics.previewWidthPx)
        val clampedTop = pxTop.coerceIn(0f, metrics.previewHeightPx)
        val clampedRight = pxRight.coerceIn(clampedLeft, metrics.previewWidthPx)
        val clampedBottom = pxBottom.coerceIn(clampedTop, metrics.previewHeightPx)
        return PixelRect(clampedLeft, clampedTop, clampedRight, clampedBottom)
    }

    /**
     * Converts normalized (0..1) polygon contour vertices into camera preview pixel coordinates.
     */
    fun normalizedPointsToPreviewPixels(
        pointsNorm: List<Pair<Float, Float>>,
        metrics: CameraPreviewMetrics,
        applyRotation: Boolean = false
    ): List<Pair<Float, Float>> {
        if (pointsNorm.size < 3 || metrics.previewWidthPx <= 0f || metrics.previewHeightPx <= 0f) {
            return emptyList()
        }
        val (effImgW, effImgH) = effectiveImageDimensions(metrics, applyRotation)
        val scale = computePreviewScale(
            previewW = metrics.previewWidthPx,
            previewH = metrics.previewHeightPx,
            imageW = effImgW,
            imageH = effImgH,
            scaleMode = metrics.scaleMode
        )
        val scaledW = effImgW * scale
        val scaledH = effImgH * scale
        val offsetX = (metrics.previewWidthPx - scaledW) * 0.5f
        val offsetY = (metrics.previewHeightPx - scaledH) * 0.5f
        val rot = ((metrics.rotationDegrees % 360) + 360) % 360

        return pointsNorm.map { (rawX, rawY) ->
            val (rx, ry) = if (applyRotation && rot != 0) {
                rotateNormalizedPoint(rawX, rawY, rot)
            } else {
                rawX.coerceIn(0f, 1f) to rawY.coerceIn(0f, 1f)
            }
            val mx = if (metrics.isFrontCamera) 1f - rx else rx
            val px = (offsetX + mx * scaledW).coerceIn(0f, metrics.previewWidthPx)
            val py = (offsetY + ry * scaledH).coerceIn(0f, metrics.previewHeightPx)
            px to py
        }
    }

    /**
     * Converts normalized (0..1) anatomical/structural landmarks into preview pixel coordinates.
     */
    fun normalizedLandmarksToPreviewPixels(
        landmarks: List<VisionLandmark>,
        metrics: CameraPreviewMetrics,
        applyRotation: Boolean = false
    ): List<Pair<Float, Float>> {
        if (landmarks.isEmpty() || metrics.previewWidthPx <= 0f || metrics.previewHeightPx <= 0f) {
            return emptyList()
        }
        val (effImgW, effImgH) = effectiveImageDimensions(metrics, applyRotation)
        val scale = computePreviewScale(
            previewW = metrics.previewWidthPx,
            previewH = metrics.previewHeightPx,
            imageW = effImgW,
            imageH = effImgH,
            scaleMode = metrics.scaleMode
        )
        val scaledW = effImgW * scale
        val scaledH = effImgH * scale
        val offsetX = (metrics.previewWidthPx - scaledW) * 0.5f
        val offsetY = (metrics.previewHeightPx - scaledH) * 0.5f
        val rot = ((metrics.rotationDegrees % 360) + 360) % 360

        return landmarks.map { lm ->
            val (rx, ry) = if (applyRotation && rot != 0) {
                rotateNormalizedPoint(lm.xNorm, lm.yNorm, rot)
            } else {
                lm.xNorm.coerceIn(0f, 1f) to lm.yNorm.coerceIn(0f, 1f)
            }
            val mx = if (metrics.isFrontCamera) 1f - rx else rx
            val px = (offsetX + mx * scaledW).coerceIn(0f, metrics.previewWidthPx)
            val py = (offsetY + ry * scaledH).coerceIn(0f, metrics.previewHeightPx)
            px to py
        }
    }

    /**
     * Smoothly interpolates and compensates normalized mark bounds during device motion.
     * Prevents jitter from tiny frame-to-frame micro-tremors while tracking deliberate panning.
     */
    fun stabilizeMarkTransition(
        previous: VisionMark?,
        incoming: VisionMark,
        alpha: Float = 0.62f,
        deadbandNorm: Float = 0.004f,
        isStationaryScene: Boolean = false
    ): VisionMark {
        if (previous == null) return incoming
        val effDeadband = if (isStationaryScene) max(deadbandNorm, 0.0085f) else deadbandNorm
        val dx = abs(incoming.centerXNorm - previous.centerXNorm)
        val dy = abs(incoming.centerYNorm - previous.centerYNorm)
        val dw = abs(incoming.widthNorm - previous.widthNorm)
        val dh = abs(incoming.heightNorm - previous.heightNorm)
        val dAngle = abs(incoming.angleDeg - previous.angleDeg)
        if (dx < effDeadband && dy < effDeadband && dw < effDeadband * 1.25f && dh < effDeadband * 1.25f && dAngle < 2.8f) {
            return previous.copy(
                label = incoming.label,
                type = incoming.type,
                shape = incoming.shape,
                confidence = incoming.confidence,
                pointsNorm = if (incoming.pointsNorm.size >= 3 && !isStationaryScene) {
                    incoming.pointsNorm
                } else if (previous.pointsNorm.size >= 3) {
                    previous.pointsNorm
                } else {
                    incoming.pointsNorm
                },
                angleDeg = if (dAngle < 2.8f) previous.angleDeg else incoming.angleDeg,
                landmarks = if (incoming.landmarks.isNotEmpty() && !isStationaryScene) {
                    incoming.landmarks
                } else if (previous.landmarks.isNotEmpty()) {
                    previous.landmarks
                } else {
                    incoming.landmarks
                },
                landmarkEdges = if (incoming.landmarkEdges.isNotEmpty()) incoming.landmarkEdges else previous.landmarkEdges,
                categoryTag = incoming.categoryTag.ifBlank { previous.categoryTag },
                frameId = incoming.frameId,
                timestampNs = incoming.timestampNs,
                isOnDeviceProposal = incoming.isOnDeviceProposal
            )
        }
        val k = alpha.coerceIn(0.15f, 1f)
        fun lerp(a: Float, b: Float) = a + (b - a) * k
        val blendedPoints = if (incoming.pointsNorm.size >= 3 && incoming.pointsNorm.size == previous.pointsNorm.size) {
            previous.pointsNorm.zip(incoming.pointsNorm) { p, n ->
                lerp(p.first, n.first) to lerp(p.second, n.second)
            }
        } else {
            incoming.pointsNorm
        }
        val blendedLandmarks = if (incoming.landmarks.isNotEmpty() && incoming.landmarks.size == previous.landmarks.size) {
            previous.landmarks.zip(incoming.landmarks) { p, n ->
                n.copy(
                    xNorm = lerp(p.xNorm, n.xNorm),
                    yNorm = lerp(p.yNorm, n.yNorm)
                )
            }
        } else {
            incoming.landmarks
        }
        return incoming.copy(
            leftNorm = lerp(previous.leftNorm, incoming.leftNorm),
            topNorm = lerp(previous.topNorm, incoming.topNorm),
            rightNorm = lerp(previous.rightNorm, incoming.rightNorm),
            bottomNorm = lerp(previous.bottomNorm, incoming.bottomNorm),
            pointsNorm = blendedPoints,
            angleDeg = lerp(previous.angleDeg, incoming.angleDeg),
            landmarks = blendedLandmarks,
            landmarkEdges = if (incoming.landmarkEdges.isNotEmpty()) incoming.landmarkEdges else previous.landmarkEdges,
            prevCenterXNorm = previous.centerXNorm,
            prevCenterYNorm = previous.centerYNorm
        )
    }

    /**
     * Adjusts tracked marks by an estimated normalized camera pan delta (e.g. optical/sensor motion compensation)
     * between consecutive vision model inferences so marks stay locked on physical targets during device movement.
     */
    fun applyMotionShift(
        marks: List<VisionMark>,
        deltaXNorm: Float,
        deltaYNorm: Float
    ): List<VisionMark> {
        if (abs(deltaXNorm) < 0.0005f && abs(deltaYNorm) < 0.0005f) return marks
        return marks.map { m -> m.withTranslation(deltaXNorm, deltaYNorm) }
    }

    /**
     * Downsamples an upright/rotated luma (Y) ByteBuffer into a tiny [gridW]x[gridH] normalized luminance grid
     * without mutating the source buffer position (safe to run before JPEG compression).
     */
    fun downsampleYPlane(
        yBuffer: java.nio.ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        rotationDegrees: Int,
        isFrontCamera: Boolean,
        gridW: Int = 16,
        gridH: Int = 12
    ): FloatArray? {
        if (width <= 0 || height <= 0 || rowStride <= 0 || pixelStride <= 0 || gridW <= 2 || gridH <= 2) {
            return null
        }
        val dup = yBuffer.duplicate()
        val limit = dup.limit()
        val out = FloatArray(gridW * gridH)
        val rot = ((rotationDegrees % 360) + 360) % 360
        for (gy in 0 until gridH) {
            val ny = (gy + 0.5f) / gridH.toFloat()
            for (gx in 0 until gridW) {
                val ux0 = (gx + 0.5f) / gridW.toFloat()
                val ux = if (isFrontCamera) 1f - ux0 else ux0
                // Map upright display (ux, ny) back to raw sensor coordinates
                val (sxNorm, syNorm) = when (rot) {
                    90 -> ny to (1f - ux)
                    180 -> (1f - ux) to (1f - ny)
                    270 -> (1f - ny) to ux
                    else -> ux to ny
                }
                val sx = (sxNorm * (width - 1)).toInt().coerceIn(0, width - 1)
                val sy = (syNorm * (height - 1)).toInt().coerceIn(0, height - 1)
                val idx = sy * rowStride + sx * pixelStride
                out[gy * gridW + gx] = if (idx in 0 until limit) {
                    (dup.get(idx).toInt() and 0xFF) / 255f
                } else {
                    0f
                }
            }
        }
        return out
    }

    /**
     * Estimates normalized frame-to-frame optical pan shift (deltaXNorm, deltaYNorm) between
     * two downsampled luma grids using Sum of Absolute Differences (SAD) + parabolic refinement.
     */
    fun estimateLumaShiftNorm(
        prevGrid: FloatArray,
        currGrid: FloatArray,
        gridW: Int = 16,
        gridH: Int = 12,
        maxShift: Int = 2
    ): Pair<Float, Float> {
        val total = gridW * gridH
        if (prevGrid.size < total || currGrid.size < total || gridW <= maxShift * 2 + 1 || gridH <= maxShift * 2 + 1) {
            return 0f to 0f
        }
        val side = maxShift * 2 + 1
        val scores = FloatArray(side * side) { Float.MAX_VALUE }
        var bestDx = 0
        var bestDy = 0
        var bestSad = Float.MAX_VALUE

        for (dy in -maxShift..maxShift) {
            for (dx in -maxShift..maxShift) {
                var sum = 0f
                var count = 0
                for (y in maxShift until (gridH - maxShift)) {
                    val py = y - dy
                    val currRow = y * gridW
                    val prevRow = py * gridW
                    for (x in maxShift until (gridW - maxShift)) {
                        val px = x - dx
                        sum += abs(currGrid[currRow + x] - prevGrid[prevRow + px])
                        count++
                    }
                }
                val sad = if (count > 0) sum / count else Float.MAX_VALUE
                scores[(dy + maxShift) * side + (dx + maxShift)] = sad
                if (sad < bestSad - 1e-5f || (abs(sad - bestSad) <= 1e-5f && (abs(dx) + abs(dy)) < (abs(bestDx) + abs(bestDy)))) {
                    bestSad = sad
                    bestDx = dx
                    bestDy = dy
                }
            }
        }

        // Reject static noise or completely washed-out motion
        val zeroSad = scores[maxShift * side + maxShift]
        if (bestSad > 0.24f || (bestDx == 0 && bestDy == 0 && zeroSad < 0.01f)) {
            return 0f to 0f
        }

        fun parabolicOffset(c0: Float, c1: Float, c2: Float): Float {
            val denom = 2f * (c0 - 2f * c1 + c2)
            return if (abs(denom) > 1e-4f) ((c0 - c2) / denom).coerceIn(-0.48f, 0.48f) else 0f
        }

        val ix = bestDx + maxShift
        val iy = bestDy + maxShift
        val subX = if (bestDx in (-maxShift + 1) until maxShift) {
            parabolicOffset(scores[iy * side + (ix - 1)], scores[iy * side + ix], scores[iy * side + (ix + 1)])
        } else 0f
        val subY = if (bestDy in (-maxShift + 1) until maxShift) {
            parabolicOffset(scores[(iy - 1) * side + ix], scores[iy * side + ix], scores[(iy + 1) * side + ix])
        } else 0f

        val rawX = ((bestDx + subX) / gridW.toFloat()).coerceIn(-0.18f, 0.18f)
        val rawY = ((bestDy + subY) / gridH.toFloat()).coerceIn(-0.18f, 0.18f)
        val dxNorm = if (abs(rawX) < 0.002f) 0f else rawX
        val dyNorm = if (abs(rawY) < 0.002f) 0f else rawY
        return dxNorm to dyNorm
    }

    internal fun effectiveImageDimensions(
        metrics: CameraPreviewMetrics,
        applyRotation: Boolean
    ): Pair<Float, Float> {
        val rawW = metrics.sourceImageWidthPx.coerceAtLeast(1f)
        val rawH = metrics.sourceImageHeightPx.coerceAtLeast(1f)
        if (!applyRotation) return rawW to rawH
        val normRot = ((metrics.rotationDegrees % 360) + 360) % 360
        return if (normRot == 90 || normRot == 270) rawH to rawW else rawW to rawH
    }

    internal fun computePreviewScale(
        previewW: Float,
        previewH: Float,
        imageW: Float,
        imageH: Float,
        scaleMode: CameraScaleMode
    ): Float {
        val sx = previewW / imageW.coerceAtLeast(1f)
        val sy = previewH / imageH.coerceAtLeast(1f)
        return when (scaleMode) {
            CameraScaleMode.FILL_CENTER -> max(sx, sy)
            CameraScaleMode.FIT_CENTER -> min(sx, sy)
        }
    }
}
