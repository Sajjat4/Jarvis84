package com.jarvis.assistant.vision.camera

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import androidx.camera.core.ImageProxy
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

/**
 * Single-pass fast cropped & upright YUV_420_888 -> Bitmap + JPEG encoder.
 *
 * Eliminates the double JPEG compress/decode/Matrix-rotate bottleneck on analysisExecutor
 * and crops strictly to [ImageProxy.getCropRect] so CameraX PreviewView and model/ML Kit
 * normalized 0..1 coordinates match pixel-for-pixel.
 */
object CroppedYuvJpegEncoder {

    data class UprightFrameBitmap(
        val bitmap: Bitmap,
        val cropWidthUprightPx: Int,
        val cropHeightUprightPx: Int
    )

    fun extractCroppedUprightBitmap(
        image: ImageProxy,
        maxLongestSidePx: Int = 576
    ): UprightFrameBitmap? {
        if (image.format == ImageFormat.JPEG && image.planes.isNotEmpty()) {
            return decodeCroppedJpegBitmap(image, maxLongestSidePx)
        }
        if (image.format != ImageFormat.YUV_420_888 || image.planes.size < 3) return null

        val srcW = image.width
        val srcH = image.height
        if (srcW <= 1 || srcH <= 1) return null

        val crop: Rect = image.cropRect
        val cL = crop.left.coerceIn(0, srcW - 2)
        val cT = crop.top.coerceIn(0, srcH - 2)
        val cR = crop.right.coerceIn(cL + 2, srcW)
        val cB = crop.bottom.coerceIn(cT + 2, srcH)
        val rawCropW = (cR - cL).coerceAtLeast(2)
        val rawCropH = (cB - cT).coerceAtLeast(2)

        val rot = ((image.imageInfo.rotationDegrees % 360) + 360) % 360
        val uprightCropW = if (rot == 90 || rot == 270) rawCropH else rawCropW
        val uprightCropH = if (rot == 90 || rot == 270) rawCropW else rawCropH

        val longest = maxOf(uprightCropW, uprightCropH).coerceAtLeast(1)
        val scale = if (longest > maxLongestSidePx) maxLongestSidePx.toFloat() / longest.toFloat() else 1f
        val outW = (uprightCropW * scale).roundToInt().coerceAtLeast(16)
        val outH = (uprightCropH * scale).roundToInt().coerceAtLeast(16)

        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        val yBuf = yPlane.buffer.duplicate()
        val uBuf = uPlane.buffer.duplicate()
        val vBuf = vPlane.buffer.duplicate()
        val yLimit = yBuf.limit()
        val uLimit = uBuf.limit()
        val vLimit = vBuf.limit()

        val yRowStride = yPlane.rowStride
        val yPixStride = yPlane.pixelStride
        val uRowStride = uPlane.rowStride
        val uPixStride = uPlane.pixelStride
        val vRowStride = vPlane.rowStride
        val vPixStride = vPlane.pixelStride

        val pixels = IntArray(outW * outH)
        val cWMinus1 = (rawCropW - 1).coerceAtLeast(1)
        val cHMinus1 = (rawCropH - 1).coerceAtLeast(1)

        for (oy in 0 until outH) {
            val ny = (oy + 0.5f) / outH.toFloat()
            val rowOffset = oy * outW
            for (ox in 0 until outW) {
                val nx = (ox + 0.5f) / outW.toFloat()
                val sxNorm: Float
                val syNorm: Float
                when (rot) {
                    90 -> {
                        sxNorm = ny
                        syNorm = 1f - nx
                    }
                    180 -> {
                        sxNorm = 1f - nx
                        syNorm = 1f - ny
                    }
                    270 -> {
                        sxNorm = 1f - ny
                        syNorm = nx
                    }
                    else -> {
                        sxNorm = nx
                        syNorm = ny
                    }
                }
                val sx = (cL + (sxNorm * cWMinus1).toInt()).coerceIn(cL, cR - 1)
                val sy = (cT + (syNorm * cHMinus1).toInt()).coerceIn(cT, cB - 1)

                val yIdx = sy * yRowStride + sx * yPixStride
                val yVal = if (yIdx in 0 until yLimit) (yBuf.get(yIdx).toInt() and 0xFF) else 0

                val uvx = sx ushr 1
                val uvy = sy ushr 1
                val uIdx = uvy * uRowStride + uvx * uPixStride
                val vIdx = uvy * vRowStride + uvx * vPixStride
                val u = (if (uIdx in 0 until uLimit) (uBuf.get(uIdx).toInt() and 0xFF) else 128) - 128
                val v = (if (vIdx in 0 until vLimit) (vBuf.get(vIdx).toInt() and 0xFF) else 128) - 128

                val r = (yVal + ((1436 * v) shr 10)).coerceIn(0, 255)
                val g = (yVal - (((352 * u) + (731 * v)) shr 10)).coerceIn(0, 255)
                val b = (yVal + ((1815 * u) shr 10)).coerceIn(0, 255)
                pixels[rowOffset + ox] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }

        val bmp = Bitmap.createBitmap(pixels, outW, outH, Bitmap.Config.ARGB_8888)
        return UprightFrameBitmap(bmp, uprightCropW, uprightCropH)
    }

    fun encodeJpeg(bitmap: Bitmap, quality: Int = 78): ByteArray? {
        if (bitmap.isRecycled) return null
        return runCatching {
            ByteArrayOutputStream(24 * 1024).use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(45, 95), out)
                out.toByteArray()
            }
        }.getOrNull()
    }

    private fun decodeCroppedJpegBitmap(image: ImageProxy, maxLongestSidePx: Int): UprightFrameBitmap? {
        return runCatching {
            val buf = image.planes[0].buffer.duplicate()
            val rawBytes = ByteArray(buf.remaining()).also { buf.get(it) }
            val decoded = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size) ?: return null
            val crop = image.cropRect
            val cL = crop.left.coerceIn(0, decoded.width - 1)
            val cT = crop.top.coerceIn(0, decoded.height - 1)
            val cW = crop.width().coerceIn(1, decoded.width - cL)
            val cH = crop.height().coerceIn(1, decoded.height - cT)
            val rot = ((image.imageInfo.rotationDegrees % 360) + 360) % 360
            val uprightW = if (rot == 90 || rot == 270) cH else cW
            val uprightH = if (rot == 90 || rot == 270) cW else cH
            val longest = maxOf(uprightW, uprightH).coerceAtLeast(1)
            val scale = if (longest > maxLongestSidePx) maxLongestSidePx.toFloat() / longest.toFloat() else 1f
            val m = Matrix().apply {
                if (scale < 1f) postScale(scale, scale)
                if (rot != 0) postRotate(rot.toFloat())
            }
            val result = Bitmap.createBitmap(decoded, cL, cT, cW, cH, m, true)
            if (result !== decoded) decoded.recycle()
            UprightFrameBitmap(result, uprightW, uprightH)
        }.getOrNull()
    }
}
