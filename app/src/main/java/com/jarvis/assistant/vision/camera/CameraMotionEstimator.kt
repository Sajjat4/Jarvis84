package com.jarvis.assistant.vision.camera

import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Global Camera Motion Estimator separating camera ego-motion from independent foreground object motion.
 *
 * Divides the downsampled YUV luma frame into a 3x3 grid of regional motion estimators and extracts
 * a trimmed-median inlier consensus vector fused with Gyroscope telemetry. Moving foreground objects
 * occupying a subset of blocks are rejected as motion outliers so background camera pan remains clean.
 */
object CameraMotionEstimator {

    const val DEFAULT_GRID_W = 32
    const val DEFAULT_GRID_H = 24

    data class CameraMotionEstimate(
        val camDxNorm: Float = 0f,
        val camDyNorm: Float = 0f,
        val residualError: Float = 0f,
        val inlierBlocks: Int = 0,
        val totalTexturedBlocks: Int = 0,
        val confidence: Float = 0f,
        val isSceneCut: Boolean = false,
        val isStationary: Boolean = false,
        val meanFrameDiff: Float = 0f
    )

    private var prevLumaBuffer: FloatArray? = null
    private var lastGridW: Int = 0
    private var lastGridH: Int = 0

    // Reusable scratch arrays for 3x3 block SAD evaluation (zero per-frame heap allocation)
    private val blockDx = FloatArray(9)
    private val blockDy = FloatArray(9)
    private val blockValid = BooleanArray(9)
    private val blockSad = FloatArray(9)
    private val sortedScratch = FloatArray(9)

    fun reset() {
        prevLumaBuffer = null
        lastGridW = 0
        lastGridH = 0
    }

    /**
     * Downsamples an ImageAnalysis Y plane into [outGrid] cleanly without mutating [yBuffer]'s position.
     */
    fun downsampleYPlaneInto(
        yBuffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        rotationDegrees: Int,
        isFrontCamera: Boolean,
        outGrid: FloatArray,
        gridW: Int = DEFAULT_GRID_W,
        gridH: Int = DEFAULT_GRID_H
    ): Boolean = downsampleCroppedYPlaneInto(
        yBuffer = yBuffer,
        width = width,
        height = height,
        cropLeft = 0,
        cropTop = 0,
        cropRight = width,
        cropBottom = height,
        rowStride = rowStride,
        pixelStride = pixelStride,
        rotationDegrees = rotationDegrees,
        mirrorHorizontal = isFrontCamera,
        outGrid = outGrid,
        gridW = gridW,
        gridH = gridH
    )

    /**
     * Downsamples a cropped ImageAnalysis Y plane region (matching PreviewView ViewPort cropRect)
     * into upright [outGrid] without mutating [yBuffer]'s position.
     */
    fun downsampleCroppedYPlaneInto(
        yBuffer: ByteBuffer,
        width: Int,
        height: Int,
        cropLeft: Int,
        cropTop: Int,
        cropRight: Int,
        cropBottom: Int,
        rowStride: Int,
        pixelStride: Int,
        rotationDegrees: Int,
        mirrorHorizontal: Boolean,
        outGrid: FloatArray,
        gridW: Int = DEFAULT_GRID_W,
        gridH: Int = DEFAULT_GRID_H
    ): Boolean {
        if (width <= 0 || height <= 0 || rowStride <= 0 || pixelStride <= 0 ||
            gridW <= 2 || gridH <= 2 || outGrid.size < gridW * gridH
        ) {
            return false
        }
        val cL = cropLeft.coerceIn(0, width - 1)
        val cT = cropTop.coerceIn(0, height - 1)
        val cR = cropRight.coerceIn(cL + 1, width)
        val cB = cropBottom.coerceIn(cT + 1, height)
        val cW = (cR - cL).coerceAtLeast(1)
        val cH = (cB - cT).coerceAtLeast(1)

        val dup = yBuffer.duplicate()
        val limit = dup.limit()
        val rot = ((rotationDegrees % 360) + 360) % 360
        for (gy in 0 until gridH) {
            val ny = (gy + 0.5f) / gridH.toFloat()
            val rowBase = gy * gridW
            for (gx in 0 until gridW) {
                val ux0 = (gx + 0.5f) / gridW.toFloat()
                val ux = if (mirrorHorizontal) 1f - ux0 else ux0
                val sxNorm: Float
                val syNorm: Float
                when (rot) {
                    90 -> {
                        sxNorm = ny
                        syNorm = 1f - ux
                    }
                    180 -> {
                        sxNorm = 1f - ux
                        syNorm = 1f - ny
                    }
                    270 -> {
                        sxNorm = 1f - ny
                        syNorm = ux
                    }
                    else -> {
                        sxNorm = ux
                        syNorm = ny
                    }
                }
                val sx = (cL + sxNorm * (cW - 1)).toInt().coerceIn(cL, cR - 1)
                val sy = (cT + syNorm * (cH - 1)).toInt().coerceIn(cT, cB - 1)
                val idx = sy * rowStride + sx * pixelStride
                outGrid[rowBase + gx] = if (idx in 0 until limit) {
                    (dup.get(idx).toInt() and 0xFF) / 255f
                } else {
                    0f
                }
            }
        }
        return true
    }

    /**
     * Stateful convenience step: updates internal previous grid and estimates global camera motion.
     */
    fun updateAndEstimate(
        currGrid: FloatArray,
        gridW: Int = DEFAULT_GRID_W,
        gridH: Int = DEFAULT_GRID_H,
        gyroDxNorm: Float = 0f,
        gyroDyNorm: Float = 0f
    ): CameraMotionEstimate {
        val total = gridW * gridH
        if (currGrid.size < total) return CameraMotionEstimate()
        val prev = prevLumaBuffer
        if (prev == null || prev.size != total || lastGridW != gridW || lastGridH != gridH) {
            prevLumaBuffer = currGrid.copyOf(total)
            lastGridW = gridW
            lastGridH = gridH
            return CameraMotionEstimate(isStationary = true, confidence = 0.9f)
        }
        val est = estimateGlobalMotion(
            prevGrid = prev,
            currGrid = currGrid,
            gridW = gridW,
            gridH = gridH,
            gyroDxNorm = gyroDxNorm,
            gyroDyNorm = gyroDyNorm
        )
        System.arraycopy(currGrid, 0, prev, 0, total)
        return est
    }

    /**
     * Pure stateless global motion estimator using 3x3 regional block SAD + outlier rejection + gyro fusion.
     */
    fun estimateGlobalMotion(
        prevGrid: FloatArray,
        currGrid: FloatArray,
        gridW: Int = DEFAULT_GRID_W,
        gridH: Int = DEFAULT_GRID_H,
        gyroDxNorm: Float = 0f,
        gyroDyNorm: Float = 0f
    ): CameraMotionEstimate {
        val total = gridW * gridH
        if (prevGrid.size < total || currGrid.size < total || gridW < 9 || gridH < 9) {
            return CameraMotionEstimate(camDxNorm = gyroDxNorm, camDyNorm = gyroDyNorm)
        }

        // Fast stationary-scene lock gate before full SAD search
        var diffSum = 0f
        for (i in 0 until total) {
            diffSum += abs(currGrid[i] - prevGrid[i])
        }
        val meanDiff = diffSum / total.toFloat()
        if (meanDiff < 0.011f && abs(gyroDxNorm) < 0.0025f && abs(gyroDyNorm) < 0.0025f) {
            return CameraMotionEstimate(
                camDxNorm = 0f,
                camDyNorm = 0f,
                residualError = meanDiff,
                inlierBlocks = 9,
                totalTexturedBlocks = 9,
                confidence = 0.96f,
                isSceneCut = false,
                isStationary = true,
                meanFrameDiff = meanDiff
            )
        }

        val maxShift = if (gridW >= 24) 3 else 2
        val side = maxShift * 2 + 1
        val scores = FloatArray(side * side)

        var texturedCount = 0
        for (by in 0 until 3) {
            for (bx in 0 until 3) {
                val bIdx = by * 3 + bx
                val xStart = max(maxShift, (bx * gridW) / 3)
                val xEnd = min(gridW - maxShift, ((bx + 1) * gridW) / 3)
                val yStart = max(maxShift, (by * gridH) / 3)
                val yEnd = min(gridH - maxShift, ((by + 1) * gridH) / 3)
                if (xEnd <= xStart || yEnd <= yStart) {
                    blockValid[bIdx] = false
                    continue
                }

                // Check local contrast/texture so blank walls don't corrupt consensus
                var minL = 1f
                var maxL = 0f
                for (y in yStart until yEnd) {
                    val rowBase = y * gridW
                    for (x in xStart until xEnd) {
                        val v = currGrid[rowBase + x]
                        if (v < minL) minL = v
                        if (v > maxL) maxL = v
                    }
                }
                if ((maxL - minL) < 0.045f) {
                    blockValid[bIdx] = false
                    continue
                }

                texturedCount++
                var bestDx = 0
                var bestDy = 0
                var bestSad = Float.MAX_VALUE
                for (dy in -maxShift..maxShift) {
                    for (dx in -maxShift..maxShift) {
                        var sum = 0f
                        var cnt = 0
                        for (y in yStart until yEnd) {
                            val currRow = y * gridW
                            val prevRow = (y - dy) * gridW
                            for (x in xStart until xEnd) {
                                sum += abs(currGrid[currRow + x] - prevGrid[prevRow + (x - dx)])
                                cnt++
                            }
                        }
                        val sad = if (cnt > 0) sum / cnt else Float.MAX_VALUE
                        scores[(dy + maxShift) * side + (dx + maxShift)] = sad
                        if (sad < bestSad - 1e-5f ||
                            (abs(sad - bestSad) <= 1e-5f && (abs(dx) + abs(dy)) < (abs(bestDx) + abs(bestDy)))
                        ) {
                            bestSad = sad
                            bestDx = dx
                            bestDy = dy
                        }
                    }
                }

                if (bestSad > 0.28f) {
                    blockValid[bIdx] = false
                    blockSad[bIdx] = bestSad
                    continue
                }

                val ix = bestDx + maxShift
                val iy = bestDy + maxShift
                val subX = if (bestDx in (-maxShift + 1) until maxShift) {
                    parabolicOffset(scores[iy * side + (ix - 1)], scores[iy * side + ix], scores[iy * side + (ix + 1)])
                } else 0f
                val subY = if (bestDy in (-maxShift + 1) until maxShift) {
                    parabolicOffset(scores[(iy - 1) * side + ix], scores[iy * side + ix], scores[(iy + 1) * side + ix])
                } else 0f

                blockDx[bIdx] = ((bestDx + subX) / gridW.toFloat()).coerceIn(-0.22f, 0.22f)
                blockDy[bIdx] = ((bestDy + subY) / gridH.toFloat()).coerceIn(-0.22f, 0.22f)
                blockSad[bIdx] = bestSad
                blockValid[bIdx] = true
            }
        }

        // Gather valid block estimates
        var validCount = 0
        for (i in 0 until 9) {
            if (blockValid[i]) validCount++
        }
        if (validCount == 0) {
            val isCut = texturedCount >= 4
            return CameraMotionEstimate(
                camDxNorm = if (isCut) 0f else gyroDxNorm,
                camDyNorm = if (isCut) 0f else gyroDyNorm,
                residualError = if (isCut) 0.35f else 0f,
                inlierBlocks = 0,
                totalTexturedBlocks = texturedCount,
                confidence = if (isCut) 0f else if (abs(gyroDxNorm) > 0.001f || abs(gyroDyNorm) > 0.001f) 0.45f else 0.7f,
                isSceneCut = isCut
            )
        }

        // Compute component-wise median to reject moving foreground objects
        var k = 0
        for (i in 0 until 9) if (blockValid[i]) sortedScratch[k++] = blockDx[i]
        sortedScratch.sort(0, k)
        val medDx = sortedScratch[k / 2]

        k = 0
        for (i in 0 until 9) if (blockValid[i]) sortedScratch[k++] = blockDy[i]
        sortedScratch.sort(0, k)
        val medDy = sortedScratch[k / 2]

        // Consensus averaging among blocks within outlier radius (~1 grid cell)
        val inlierTol = max(1.1f / gridW.toFloat(), 0.032f)
        var inlierSumX = 0f
        var inlierSumY = 0f
        var inlierErr = 0f
        var inliers = 0
        for (i in 0 until 9) {
            if (!blockValid[i]) continue
            val dist = hypot(blockDx[i] - medDx, blockDy[i] - medDy)
            if (dist <= inlierTol) {
                inlierSumX += blockDx[i]
                inlierSumY += blockDy[i]
                inlierErr += blockSad[i]
                inliers++
            }
        }

        val optDx = if (inliers > 0) inlierSumX / inliers else medDx
        val optDy = if (inliers > 0) inlierSumY / inliers else medDy
        val meanSad = if (inliers > 0) inlierErr / inliers else 0.1f

        val hasOptMotion = abs(optDx) >= 0.0022f || abs(optDy) >= 0.0022f
        val hasGyro = abs(gyroDxNorm) >= 0.002f || abs(gyroDyNorm) >= 0.002f
        val fusedDx = when {
            inliers >= 3 && hasOptMotion && hasGyro -> optDx * 0.74f + gyroDxNorm * 0.26f
            inliers >= 2 && hasOptMotion -> optDx
            hasGyro -> gyroDxNorm
            else -> 0f
        }
        val fusedDy = when {
            inliers >= 3 && hasOptMotion && hasGyro -> optDy * 0.74f + gyroDyNorm * 0.26f
            inliers >= 2 && hasOptMotion -> optDy
            hasGyro -> gyroDyNorm
            else -> 0f
        }
        val cleanDx = if (abs(fusedDx) < 0.0022f) 0f else fusedDx.coerceIn(-0.20f, 0.20f)
        val cleanDy = if (abs(fusedDy) < 0.0022f) 0f else fusedDy.coerceIn(-0.20f, 0.20f)
        val stationaryNow = cleanDx == 0f && cleanDy == 0f
        val conf = ((inliers / 6f).coerceIn(0.2f, 1f) * (1f - meanSad * 2.4f).coerceIn(0.15f, 1f))
            .coerceIn(0.1f, 0.99f)

        return CameraMotionEstimate(
            camDxNorm = cleanDx,
            camDyNorm = cleanDy,
            residualError = meanSad,
            inlierBlocks = inliers,
            totalTexturedBlocks = texturedCount,
            confidence = conf,
            isSceneCut = false,
            isStationary = stationaryNow,
            meanFrameDiff = meanDiff
        )
    }

    private fun parabolicOffset(c0: Float, c1: Float, c2: Float): Float {
        val denom = 2f * (c0 - 2f * c1 + c2)
        return if (abs(denom) > 1e-4f) ((c0 - c2) / denom).coerceIn(-0.48f, 0.48f) else 0f
    }
}
