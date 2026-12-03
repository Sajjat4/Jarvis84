package com.jarvis.assistant.vision

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.DisplayMetrics
import android.util.Log
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/**
 * Manages background screen capture via Android's MediaProjection API.
 * Streams real-time downscaled JPEG frames to Gemini Live WebSocket
 * and supports on-demand high-resolution screen verification snapshots.
 */
class ScreenCaptureManager private constructor() {

    companion object {
        private const val TAG = "ScreenCaptureManager"

        @Volatile
        private var instance: ScreenCaptureManager? = null

        fun getInstance(): ScreenCaptureManager {
            return instance ?: synchronized(this) {
                instance ?: ScreenCaptureManager().also { instance = it }
            }
        }

        /**
         * Builds the system Screen Share intent configured for the entire display on Android 14+
         * so the picker does not offer "Share a single app" and goes straight to "Share entire screen".
         */
        fun createFullScreenCaptureIntent(manager: MediaProjectionManager): Intent {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                manager.createScreenCaptureIntent(
                    MediaProjectionConfig.createConfigForDefaultDisplay()
                )
            } else {
                manager.createScreenCaptureIntent()
            }
        }

        internal const val MOTION_GRID_W = 12
        internal const val MOTION_GRID_H = 16

        internal fun extractLumaGrid(bmp: Bitmap): IntArray {
            val w = bmp.width.coerceAtLeast(1)
            val h = bmp.height.coerceAtLeast(1)
            val grid = IntArray(MOTION_GRID_W * MOTION_GRID_H)
            for (gy in 0 until MOTION_GRID_H) {
                val py = ((gy + 0.5f) / MOTION_GRID_H * h).toInt().coerceIn(0, h - 1)
                val rowOff = gy * MOTION_GRID_W
                for (gx in 0 until MOTION_GRID_W) {
                    val px = ((gx + 0.5f) / MOTION_GRID_W * w).toInt().coerceIn(0, w - 1)
                    val c = bmp.getPixel(px, py)
                    val r = (c ushr 16) and 0xFF
                    val g = (c ushr 8) and 0xFF
                    val b = c and 0xFF
                    grid[rowOff + gx] = (r * 3 + g * 6 + b) / 10
                }
            }
            return grid
        }

        /**
         * Estimates normalized displacement (dxNorm, dyNorm) and normalized mean luma delta [0..1]
         * between two 12x16 luma grids over a local +/-2 cell search window.
         */
        internal fun estimateShiftAndChange(
            prev: IntArray,
            curr: IntArray
        ): Triple<Float, Float, Float> {
            val expected = MOTION_GRID_W * MOTION_GRID_H
            if (prev.size != expected || curr.size != expected) return Triple(0f, 0f, 0f)
            var zeroDiffSum = 0L
            for (i in 0 until expected) {
                zeroDiffSum += kotlin.math.abs(curr[i] - prev[i])
            }
            val zeroMeanDiff = zeroDiffSum.toFloat() / expected.toFloat()
            val sceneChangeScore = (zeroMeanDiff / 255f).coerceIn(0f, 1f)
            // Ignore static jitter
            if (zeroMeanDiff < 2.2f) return Triple(0f, 0f, sceneChangeScore)

            var bestDx = 0
            var bestDy = 0
            var bestErr = Float.MAX_VALUE
            for (dy in -2..2) {
                for (dx in -2..2) {
                    var sum = 0L
                    var count = 0
                    for (y in 2 until (MOTION_GRID_H - 2)) {
                        for (x in 2 until (MOTION_GRID_W - 2)) {
                            val sx = x - dx
                            val sy = y - dy
                            if (sx in 0 until MOTION_GRID_W && sy in 0 until MOTION_GRID_H) {
                                sum += kotlin.math.abs(curr[y * MOTION_GRID_W + x] - prev[sy * MOTION_GRID_W + sx])
                                count++
                            }
                        }
                    }
                    if (count > 0) {
                        val err = sum.toFloat() / count.toFloat()
                        if (err < bestErr) {
                            bestErr = err
                            bestDx = dx
                            bestDy = dy
                        }
                    }
                }
            }
            val improvedEnough = bestErr < zeroMeanDiff * 0.88f
            val dxNorm = if (improvedEnough) bestDx.toFloat() / MOTION_GRID_W.toFloat() else 0f
            val dyNorm = if (improvedEnough) bestDy.toFloat() / MOTION_GRID_H.toFloat() else 0f
            return Triple(dxNorm, dyNorm, sceneChangeScore)
        }
    }

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var backgroundThread: HandlerThread? = null
    private var backgroundHandler: Handler? = null

    private var projectionCallback: MediaProjection.Callback? = null

    private val _isSharing = MutableStateFlow(false)
    val isSharing: StateFlow<Boolean> = _isSharing.asStateFlow()
    private val _hasReceivedFrame = MutableStateFlow(false)
    val hasReceivedFrame: StateFlow<Boolean> = _hasReceivedFrame.asStateFlow()

    private var onFrameCallback: ((ByteArray) -> Unit)? = null
    var onStoppedListener: (() -> Unit)? = null
    @Volatile
    var onVisualMotionDelta: ((dxNorm: Float, dyNorm: Float, sceneChangeScore: Float) -> Unit)? = null
    private var previousLumaGrid: IntArray? = null
    private var lastFrameTime = 0L
    @Volatile
    private var lastBitmapTime = 0L
    @Volatile
    private var lastSentBitmapTimeMs = 0L
    @Volatile
    private var lastSentFrameAtMs = 0L
    @Volatile
    private var isAutomationGridActive = false
    private var minFrameIntervalMs = 650L // ~1.5 FPS keeps shared-screen context fresh without bloating socket
    private var framesSent = 0

    @Volatile
    private var latestBitmap: Bitmap? = null
    private val bitmapLock = Any()

    @Volatile
    private var lastVisualTapX: Int? = null
    @Volatile
    private var lastVisualTapY: Int? = null
    @Volatile
    private var lastVisualTapLabel: String? = null
    @Volatile
    private var lastVisualTapChanged: Boolean? = null
    @Volatile
    private var lastVisualTapAtMs: Long = 0L

    fun isScreenShareActive(): Boolean = _isSharing.value

    fun getLastBitmapTimeMs(): Long = lastBitmapTime

    fun getLastFrameAgeMs(nowMs: Long = System.currentTimeMillis()): Long =
        if (lastBitmapTime > 0L) (nowMs - lastBitmapTime).coerceAtLeast(0L) else -1L

    fun getLastSentFrameAgeMs(nowMs: Long = System.currentTimeMillis()): Long =
        if (lastSentFrameAtMs > 0L) (nowMs - lastSentFrameAtMs).coerceAtLeast(0L) else -1L

    fun hasUnsentNewerBitmap(): Boolean = lastBitmapTime > lastSentBitmapTimeMs

    fun setAutomationGridActive(active: Boolean) {
        isAutomationGridActive = active
    }

    fun isAutomationGridMode(): Boolean = isAutomationGridActive

    fun markFrameDispatched(bitmapTimeMs: Long = lastBitmapTime, sentAtMs: Long = System.currentTimeMillis()) {
        if (bitmapTimeMs > lastSentBitmapTimeMs) {
            lastSentBitmapTimeMs = bitmapTimeMs
        }
        lastSentFrameAtMs = sentAtMs
        lastFrameTime = sentAtMs
    }

    fun hasRecentFrame(maxAgeMs: Long = 2_000L): Boolean =
        _isSharing.value && _hasReceivedFrame.value &&
            lastBitmapTime > 0L && System.currentTimeMillis() - lastBitmapTime <= maxAgeMs

    fun recordLastVisualTap(normX: Int, normY: Int, targetLabel: String, changed: Boolean) {
        lastVisualTapX = normX.coerceIn(0, 1000)
        lastVisualTapY = normY.coerceIn(0, 1000)
        lastVisualTapLabel = targetLabel
        lastVisualTapChanged = changed
        lastVisualTapAtMs = System.currentTimeMillis()
    }

    fun clearLastVisualTap() {
        lastVisualTapX = null
        lastVisualTapY = null
        lastVisualTapLabel = null
        lastVisualTapChanged = null
        lastVisualTapAtMs = 0L
    }

    fun computeRawFrameSignature(): Long {
        synchronized(bitmapLock) {
            val bmp = latestBitmap ?: return 0L
            return VisualCoordinateMapper.computeFrameSignature(bmp)
        }
    }

    fun computeTapRegionHash(normX: Int, normY: Int): Long {
        synchronized(bitmapLock) {
            val bmp = latestBitmap ?: return 0L
            return VisualCoordinateMapper.computeRegionSignature(bmp, normX, normY)
        }
    }

    /**
     * Returns an independent copy of the latest clean screen frame for local OCR,
     * word/region segmentation, and closed-loop visual verification. Caller owns recycling.
     */
    fun getLatestBitmapSnapshot(): Bitmap? {
        synchronized(bitmapLock) {
            val bmp = latestBitmap ?: return null
            if (bmp.isRecycled) return null
            return runCatching {
                bmp.copy(Bitmap.Config.ARGB_8888, false)
            }.getOrNull()
        }
    }

    suspend fun awaitFreshFrameAfter(previousBitmapTimeMs: Long, timeoutMs: Long = 650L): Boolean {
        if (!_isSharing.value) return false
        val deadline = System.currentTimeMillis() + timeoutMs.coerceIn(100L, 1500L)
        while (System.currentTimeMillis() < deadline) {
            if (lastBitmapTime > previousBitmapTimeMs) return true
            delay(55L)
        }
        return lastBitmapTime > previousBitmapTimeMs
    }

    @SuppressLint("WrongConstant")
    fun startCapture(
        projection: MediaProjection,
        metrics: DisplayMetrics,
        frameListener: ((ByteArray) -> Unit)? = null
    ): Boolean {
        if (_isSharing.value) {
            Log.w(TAG, "Screen capture is already active")
            return false
        }

        this.mediaProjection = projection
        this.onFrameCallback = frameListener
        this.framesSent = 0

        val originalWidth = metrics.widthPixels
        val originalHeight = metrics.heightPixels
        val density = metrics.densityDpi

        // Use 1024px max dimension so small icons/text inside browser viewports remain crisp on 9:20 screens
        val maxDimension = 1024f
        val scale = (maxDimension / maxOf(originalWidth, originalHeight)).coerceAtMost(1.0f)
        val captureWidth = (originalWidth * scale).toInt() and 1.inv() // must be even
        val captureHeight = (originalHeight * scale).toInt() and 1.inv()

        Log.i(TAG, "Starting screen capture: ${captureWidth}x${captureHeight} (orig: ${originalWidth}x${originalHeight}) at density $density")

        backgroundThread = HandlerThread("JarvisScreenCaptureThread").apply { start() }
        backgroundHandler = Handler(backgroundThread!!.looper)

        // Mandatory on Android 14+ (API 34/35): Must register callback before createVirtualDisplay
        val callback = object : MediaProjection.Callback() {
            override fun onStop() {
                Log.i(TAG, "MediaProjection stopped by system")
                stopCapture()
                onStoppedListener?.invoke()
            }
        }
        this.projectionCallback = callback
        return try {
            projection.registerCallback(callback, backgroundHandler)

            imageReader = ImageReader.newInstance(
                captureWidth,
                captureHeight,
                PixelFormat.RGBA_8888,
                2
            )

            imageReader?.setOnImageAvailableListener({ reader ->
                handleImageAvailable(reader, captureWidth, captureHeight)
            }, backgroundHandler)

            virtualDisplay = projection.createVirtualDisplay(
                "JarvisScreenMirror",
                captureWidth,
                captureHeight,
                density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader?.surface,
                object : VirtualDisplay.Callback() {
                    override fun onPaused() {
                        Log.d(TAG, "VirtualDisplay paused")
                    }
                    override fun onResumed() {
                        Log.d(TAG, "VirtualDisplay resumed")
                    }
                    override fun onStopped() {
                        Log.d(TAG, "VirtualDisplay stopped")
                    }
                },
                backgroundHandler
            ) ?: throw IllegalStateException("Android did not create a screen capture display")

            _hasReceivedFrame.value = false
            _isSharing.value = true
            Log.i(TAG, "Screen capture display started; waiting for first frame")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Could not start screen capture: ${e.message}", e)
            stopCapture()
            false
        }
    }

    private fun handleImageAvailable(reader: ImageReader, width: Int, height: Int) {
        val now = System.currentTimeMillis()
        // Keep raw latestBitmap fresh within ~220ms (up to ~4.5 FPS) for instant post-tap pixel verification
        if (now - lastBitmapTime < 220L && latestBitmap != null) {
            val img = reader.acquireLatestImage()
            img?.close()
            return
        }

        var image: Image? = null
        try {
            image = reader.acquireLatestImage() ?: return
            val planes = image.planes
            if (planes.isEmpty()) return

            val buffer: ByteBuffer = planes[0].buffer
            val pixelStride = planes[0].pixelStride
            val rowStride = planes[0].rowStride
            val rowPadding = rowStride - pixelStride * width

            val cleanBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val rowBytes = width * pixelStride

            if (rowPadding == 0 && buffer.remaining() >= width * height * pixelStride) {
                buffer.position(0)
                cleanBitmap.copyPixelsFromBuffer(buffer)
            } else {
                val rowBuffer = ByteArray(rowBytes)
                val destBuffer = ByteBuffer.allocate(width * height * 4)
                val totalRows = minOf(height, image.height)
                for (row in 0 until totalRows) {
                    val srcPos = row * rowStride
                    if (srcPos + rowBytes <= buffer.capacity()) {
                        buffer.position(srcPos)
                        buffer.get(rowBuffer, 0, rowBytes)
                        destBuffer.put(rowBuffer, 0, rowBytes)
                    }
                }
                destBuffer.rewind()
                cleanBitmap.copyPixelsFromBuffer(destBuffer)
            }

            synchronized(bitmapLock) {
                val old = latestBitmap
                latestBitmap = cleanBitmap
                old?.recycle()
                lastBitmapTime = now
            }
            _hasReceivedFrame.value = true

            val motionListener = onVisualMotionDelta
            val currGrid = if (motionListener != null) extractLumaGrid(cleanBitmap) else null
            if (motionListener != null && currGrid != null) {
                val prevGrid = previousLumaGrid
                previousLumaGrid = currGrid
                if (prevGrid != null) {
                    val (dxNorm, dyNorm, changeScore) = estimateShiftAndChange(prevGrid, currGrid)
                    if (kotlin.math.abs(dxNorm) >= 0.002f || kotlin.math.abs(dyNorm) >= 0.002f || changeScore >= 0.045f) {
                        motionListener.invoke(dxNorm, dyNorm, changeScore)
                    }
                }
            }

            // Check if we should stream this frame out to Gemini Live
            if (now - lastFrameTime >= minFrameIntervalMs) {
                lastFrameTime = now
                val jpegBytes = if (isAutomationGridActive) {
                    compressAnnotatedBitmapToJpeg(cleanBitmap, 76)
                } else {
                    compressCleanBitmapToJpeg(cleanBitmap, 82, includeBorderRuler = true)
                }
                lastSentBitmapTimeMs = now
                lastSentFrameAtMs = now
                framesSent++
                if (framesSent % 10 == 1) {
                    Log.i(TAG, "Streamed frame #$framesSent to Gemini (${jpegBytes.size / 1024} KB, ${cleanBitmap.width}x${cleanBitmap.height}, grid=$isAutomationGridActive)")
                }
                onFrameCallback?.invoke(jpegBytes)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error acquiring image frame: ${e.message}", e)
        } finally {
            image?.close()
        }
    }

    /**
     * Captures a single current snapshot of the screen as JPEG bytes with 0-1000 calibration grid.
     * Ideal for immediate verification after an action was executed.
     */
    fun captureSnapshotJpeg(quality: Int = 78): ByteArray? {
        synchronized(bitmapLock) {
            val bmp = latestBitmap ?: return null
            if (bmp.isRecycled) return null
            val now = System.currentTimeMillis()
            val bytes = compressAnnotatedBitmapToJpeg(bmp, quality)
            markFrameDispatched(lastBitmapTime, now)
            return bytes
        }
    }

    /**
     * Captures the optimal current screen snapshot depending on mode:
     * crisp uncluttered frame (outer border ruler only) for reading/Q&A/teaching,
     * or full 0-1000 grid + tap crosshair during active click automation.
     */
    fun capturePreferredSnapshotJpeg(
        isAutomationActive: Boolean,
        quality: Int = if (isAutomationActive) 74 else 80
    ): ByteArray? {
        return if (isAutomationActive) {
            captureSnapshotJpeg(quality)
        } else {
            captureCleanSnapshotJpeg(quality = quality, includeBorderRuler = false)
        }
    }

    /**
     * Captures a high-clarity unannotated screen snapshot (without center coordinate grid lines)
     * so small text, equations, and code are sharp for visual reading and teaching,
     * with subtle outer-edge 0-1000 ruler ticks for accurate yellow highlighter placement.
     */
    fun captureCleanSnapshotJpeg(quality: Int = 88, includeBorderRuler: Boolean = true): ByteArray? {
        synchronized(bitmapLock) {
            val bmp = latestBitmap ?: return null
            if (bmp.isRecycled) return null
            val now = System.currentTimeMillis()
            val bytes = compressCleanBitmapToJpeg(bmp, quality, includeBorderRuler)
            markFrameDispatched(lastBitmapTime, now)
            return bytes
        }
    }

    private fun compressCleanBitmapToJpeg(
        rawBitmap: Bitmap,
        quality: Int,
        includeBorderRuler: Boolean
    ): ByteArray {
        val frame = if (includeBorderRuler) {
            VisualCoordinateMapper.annotateBitmapWithBorderRuler(rawBitmap)
        } else {
            rawBitmap
        }
        return try {
            val stream = ByteArrayOutputStream()
            frame.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(50, 96), stream)
            stream.toByteArray()
        } finally {
            if (frame !== rawBitmap && !frame.isRecycled) {
                frame.recycle()
            }
        }
    }

    private fun compressAnnotatedBitmapToJpeg(rawBitmap: Bitmap, quality: Int): ByteArray {
        val now = System.currentTimeMillis()
        val hasActiveTapMarker = lastVisualTapX != null && lastVisualTapY != null &&
            (now - lastVisualTapAtMs) <= VisualCoordinateMapper.LAST_TAP_HIGHLIGHT_TTL_MS
        val annotated = VisualCoordinateMapper.annotateBitmapWithCalibrationGrid(
            source = rawBitmap,
            lastTapNormX = if (hasActiveTapMarker) lastVisualTapX else null,
            lastTapNormY = if (hasActiveTapMarker) lastVisualTapY else null,
            lastTapLabel = if (hasActiveTapMarker) lastVisualTapLabel else null,
            lastTapChanged = if (hasActiveTapMarker) lastVisualTapChanged else null
        )
        return try {
            val stream = ByteArrayOutputStream()
            annotated.compress(Bitmap.CompressFormat.JPEG, quality, stream)
            stream.toByteArray()
        } finally {
            if (annotated !== rawBitmap && !annotated.isRecycled) {
                annotated.recycle()
            }
        }
    }

    fun setStreamingInterval(intervalMs: Long) {
        this.minFrameIntervalMs = intervalMs.coerceAtLeast(300L)
    }

    fun stopCapture() {
        Log.i(TAG, "Stopping screen capture...")
        _isSharing.value = false
        _hasReceivedFrame.value = false
        isAutomationGridActive = false
        lastSentBitmapTimeMs = 0L
        lastSentFrameAtMs = 0L
        lastBitmapTime = 0L
        lastFrameTime = 0L
        onFrameCallback = null
        onVisualMotionDelta = null
        previousLumaGrid = null
        framesSent = 0
        clearLastVisualTap()

        try {
            virtualDisplay?.release()
        } catch (e: Exception) {
            Log.e(TAG, "Error releasing virtual display: ${e.message}")
        }
        virtualDisplay = null

        try {
            imageReader?.close()
        } catch (e: Exception) {
            Log.e(TAG, "Error closing image reader: ${e.message}")
        }
        imageReader = null

        try {
            projectionCallback?.let { mediaProjection?.unregisterCallback(it) }
        } catch (e: Exception) {
            Log.e(TAG, "Error unregistering projection callback: ${e.message}")
        }
        projectionCallback = null

        try {
            mediaProjection?.stop()
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping media projection: ${e.message}")
        }
        mediaProjection = null

        backgroundThread?.quitSafely()
        backgroundThread = null
        backgroundHandler = null

        synchronized(bitmapLock) {
            latestBitmap?.recycle()
            latestBitmap = null
        }
        Log.i(TAG, "Screen capture stopped cleanly")
    }
}
