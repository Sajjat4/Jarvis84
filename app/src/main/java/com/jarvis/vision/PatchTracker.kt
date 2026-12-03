package com.jarvis.vision

import kotlin.math.abs

class TrackResult(val x: Float, val y: Float, val score: Float)

class PatchTracker {
    private var tpl = IntArray(0)
    private var pw = 0
    private var ph = 0
    private var cx = 0f
    private var cy = 0f
    private var offX = 0f
    private var offY = 0f
    private var vx = 0f
    private var vy = 0f
    private var weak = false

    fun init(g: Gray, boxCx: Float, boxCy: Float, boxW: Float, boxH: Float) {
        pw = (boxW * 0.8f).toInt().coerceIn(10, 44).coerceAtMost(g.w)
        ph = (boxH * 0.8f).toInt().coerceIn(10, 44).coerceAtMost(g.h)
        val x0 = (boxCx - pw / 2f).toInt().coerceIn(0, g.w - pw)
        val y0 = (boxCy - ph / 2f).toInt().coerceIn(0, g.h - ph)
        cx = x0 + pw / 2f
        cy = y0 + ph / 2f
        offX = boxCx - cx
        offY = boxCy - cy
        vx = 0f
        vy = 0f
        tpl = IntArray(pw * ph)
        var sum = 0
        for (j in 0 until ph) for (i in 0 until pw) {
            val v = g.px[(y0 + j) * g.w + x0 + i].toInt() and 0xFF
            tpl[j * pw + i] = v
            sum += v
        }
        val mean = sum / (pw * ph)
        var dev = 0
        for (v in tpl) dev += abs(v - mean)
        weak = dev / (pw * ph) < 4
    }

    fun update(g: Gray): TrackResult? {
        if (tpl.isEmpty()) return null
        if (weak) return TrackResult(cx + offX, cy + offY, 0f)
        val r = 14
        val ex = (cx + vx - pw / 2f).toInt()
        val ey = (cy + vy - ph / 2f).toInt()
        val maxX = g.w - pw
        val maxY = g.h - ph
        var best = Int.MAX_VALUE
        var bx = -1
        var by = -1
        for (dy in -r..r) {
            val y0 = ey + dy
            if (y0 < 0 || y0 > maxY) continue
            for (dx in -r..r) {
                val x0 = ex + dx
                if (x0 < 0 || x0 > maxX) continue
                val s = sad(g, x0, y0, best)
                if (s < best) { best = s; bx = x0; by = y0 }
            }
        }
        if (bx < 0) return null
        val score = best.toFloat() / (((pw + 1) / 2) * ((ph + 1) / 2))
        val ncx = bx + pw / 2f
        val ncy = by + ph / 2f
        vx = 0.6f * vx + 0.4f * (ncx - cx)
        vy = 0.6f * vy + 0.4f * (ncy - cy)
        cx = ncx
        cy = ncy
        if (score < 14f) {
            for (j in 0 until ph) for (i in 0 until pw) {
                val k = j * pw + i
                val cur = g.px[(by + j) * g.w + bx + i].toInt() and 0xFF
                tpl[k] = (tpl[k] * 7 + cur) / 8
            }
        }
        return TrackResult(cx + offX, cy + offY, score)
    }

    private fun sad(g: Gray, x0: Int, y0: Int, cutoff: Int): Int {
        var s = 0
        var j = 0
        while (j < ph) {
            val row = (y0 + j) * g.w + x0
            val trow = j * pw
            var i = 0
            while (i < pw) {
                s += abs((g.px[row + i].toInt() and 0xFF) - tpl[trow + i])
                i += 2
            }
            if (s >= cutoff) return s
            j += 2
        }
        return s
    }
}
