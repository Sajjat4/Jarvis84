package com.jarvis.assistant.offline.llm

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService
import com.jarvis.assistant.vision.ScreenCaptureManager
import com.jarvis.assistant.vision.UiGroundingEngine
import java.io.ByteArrayOutputStream

data class OfflineScreenSnapshot(
    val jpegBytes: ByteArray?,
    val uiSummaryText: String,
    val isScreenShareActive: Boolean
)

/**
 * Fast, low-memory screen snapshot builder for offline multimodal models (Gemma 4 E2B / Qwen VL)
 * and accessibility UI summary injector for text-only GGUF/LiteRT models.
 */
object OfflineScreenVisionHelper {

    fun captureFastContext(maxImageEdgePx: Int = 576, includeUiTree: Boolean = true): OfflineScreenSnapshot {
        val captureMgr = ScreenCaptureManager.getInstance()
        val isSharing = captureMgr.isScreenShareActive()
        val rawJpeg = if (isSharing) {
            captureMgr.captureCleanSnapshotJpeg(quality = 78, includeBorderRuler = false)
        } else {
            null
        }

        val scaledJpeg = rawJpeg?.let { downscaleJpeg(it, maxImageEdgePx) }

        val uiSummary = if (includeUiTree) {
            val a11y = JarvisAccessibilityService.instance
            val root = a11y?.getAppRootNode() ?: a11y?.getActiveRootNode()
            if (root != null) {
                try {
                    val grounding = UiGroundingEngine()
                    val elements = grounding.scanScreen(root)
                    grounding.formatElementsSummary(elements, root).take(2200)
                } catch (_: Exception) {
                    ""
                }
            } else {
                ""
            }
        } else {
            ""
        }

        return OfflineScreenSnapshot(
            jpegBytes = scaledJpeg,
            uiSummaryText = uiSummary,
            isScreenShareActive = isSharing
        )
    }

    private fun downscaleJpeg(rawJpeg: ByteArray, maxEdgePx: Int): ByteArray {
        return try {
            val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(rawJpeg, 0, rawJpeg.size, boundsOpts)
            val w = boundsOpts.outWidth
            val h = boundsOpts.outHeight
            if (w <= 0 || h <= 0) return rawJpeg
            val maxDim = maxOf(w, h)
            if (maxDim <= maxEdgePx) return rawJpeg

            var sampleSize = 1
            while ((maxDim / sampleSize) > maxEdgePx * 2) {
                sampleSize *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            val decoded = BitmapFactory.decodeByteArray(rawJpeg, 0, rawJpeg.size, decodeOpts)
                ?: return rawJpeg
            val curMax = maxOf(decoded.width, decoded.height)
            val finalBmp = if (curMax > maxEdgePx) {
                val ratio = maxEdgePx.toFloat() / curMax.toFloat()
                val nw = (decoded.width * ratio).toInt().coerceAtLeast(1)
                val nh = (decoded.height * ratio).toInt().coerceAtLeast(1)
                val scaled = Bitmap.createScaledBitmap(decoded, nw, nh, true)
                if (scaled !== decoded) decoded.recycle()
                scaled
            } else {
                decoded
            }
            val out = ByteArrayOutputStream()
            finalBmp.compress(Bitmap.CompressFormat.JPEG, 76, out)
            finalBmp.recycle()
            out.toByteArray()
        } catch (_: Exception) {
            rawJpeg
        }
    }
}
