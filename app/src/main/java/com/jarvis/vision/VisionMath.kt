package com.jarvis.vision

import android.graphics.Bitmap
import android.graphics.Matrix
import androidx.camera.core.ImageProxy
import java.io.ByteArrayOutputStream
import kotlin.math.abs
import kotlin.math.max

enum class HlShape { DOT, CIRCLE, ROUND_RECT, CAPSULE, POLYGON }
data class Pt(val x: Float, val y: Float)

class OneEuro(
    private val minCutoff: Float,
    private val beta: Float,
    private val dCutoff: Float = 1f
) {
    private var x = 0f
    private var dx = 0f
    private var t = 0.0
    private var init = false

    private fun alpha(cutoff: Float, dt: Float): Float {
        val r = 2f * Math.PI.toFloat() * cutoff * dt
        return r / (r + 1f)
    }

    fun filter(v: Float, ts: Double): Float {
        if (!init) { x = v; dx = 0f; t = ts; init = true; return v }
        val dt = (ts - t).toFloat().coerceAtLeast(1e-3f)
        t = ts
        val d = (v - x) / dt
        dx += alpha(dCutoff, dt) * (d - dx)
        val cutoff = minCutoff + beta * abs(dx)
        x += alpha(cutoff, dt) * (v - x)
        return x
    }
}

class Gray(val w: Int, val h: Int, val px: ByteArray)

fun ImageProxy.toGray(longSide: Int = 160): Gray {
    val buf = planes[0].buffer
    val stride = planes[0].rowStride
    val sw = width
    val sh = height
    val rot = imageInfo.rotationDegrees
    val upW = if (rot == 90 || rot == 270) sh else sw
    val upH = if (rot == 90 || rot == 270) sw else sh
    val s = longSide.toFloat() / max(upW, upH)
    val tw = (upW * s).toInt().coerceAtLeast(8)
    val th = (upH * s).toInt().coerceAtLeast(8)
    val out = ByteArray(tw * th)
    for (oy in 0 until th) {
        val uy = ((oy + 0.5f) / th * upH).toInt().coerceIn(0, upH - 1)
        for (ox in 0 until tw) {
            val ux = ((ox + 0.5f) / tw * upW).toInt().coerceIn(0, upW - 1)
            val sx: Int
            val sy: Int
            when (rot) {
                90 -> { sx = uy; sy = sh - 1 - ux }
                180 -> { sx = sw - 1 - ux; sy = sh - 1 - uy }
                270 -> { sx = sw - 1 - uy; sy = ux }
                else -> { sx = ux; sy = uy }
            }
            out[oy * tw + ox] = buf.get(sy * stride + sx)
        }
    }
    return Gray(tw, th, out)
}

fun ImageProxy.toJpeg(longSide: Int = 640): ByteArray {
    val src = toBitmap()
    val m = Matrix().apply { postRotate(imageInfo.rotationDegrees.toFloat()) }
    val up = Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
    val s = longSide.toFloat() / max(up.width, up.height)
    val sm = if (s < 1f)
        Bitmap.createScaledBitmap(up, (up.width * s).toInt(), (up.height * s).toInt(), true)
    else up
    return ByteArrayOutputStream().also { sm.compress(Bitmap.CompressFormat.JPEG, 70, it) }.toByteArray()
}
