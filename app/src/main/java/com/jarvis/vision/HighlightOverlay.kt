package com.jarvis.vision

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

private class RS(var x: Float, var y: Float, var w: Float, var h: Float, var a: Float, val born: Long)

private fun shapePath(sh: HlShape, r: Rect, ol: List<Pt>, minR: Float, mirror: Boolean): Path = Path().apply {
    val minSide = min(r.width, r.height)
    when {
        sh == HlShape.DOT -> addOval(Rect(r.center, max(max(r.width, r.height) / 2f, minR)))
        sh == HlShape.CIRCLE -> addOval(r)
        sh == HlShape.CAPSULE -> addRoundRect(RoundRect(r, CornerRadius(minSide / 2f)))
        sh == HlShape.POLYGON && ol.size >= 3 -> {
            val pts = ol.map {
                val px = if (mirror) 1f - it.x else it.x
                Offset(r.left + px * r.width, r.top + it.y * r.height)
            }
            fun mid(a: Offset, b: Offset) = Offset((a.x + b.x) / 2f, (a.y + b.y) / 2f)
            val m0 = mid(pts.last(), pts.first())
            moveTo(m0.x, m0.y)
            for (i in pts.indices) {
                val m = mid(pts[i], pts[(i + 1) % pts.size])
                quadraticBezierTo(pts[i].x, pts[i].y, m.x, m.y)
            }
            close()
        }
        else -> addRoundRect(RoundRect(r, CornerRadius(minSide * 0.24f)))
    }
}

@Composable
fun HighlightOverlay(engine: VisionEngine, modifier: Modifier = Modifier) {
    val states = remember { HashMap<Int, RS>() }
    var clock by remember { mutableLongStateOf(0L) }
    val tm = rememberTextMeasurer()

    LaunchedEffect(Unit) {
        var last = 0L
        while (true) {
            withFrameNanos { now ->
                val dt = if (last == 0L) 0.016f else ((now - last) / 1e9f).coerceAtMost(0.05f)
                last = now
                val list = engine.targets
                val kp = 1f - exp(-dt / 0.03f)
                val ka = 1f - exp(-dt / 0.12f)
                for (t in list) {
                    val s = states.getOrPut(t.id) { RS(t.cx, t.cy, t.w, t.h, 0f, now) }
                    s.x += (t.cx - s.x) * kp
                    s.y += (t.cy - s.y) * kp
                    s.w += (t.w - s.w) * kp
                    s.h += (t.h - s.h) * kp
                    s.a += ((if (t.alive) 1f else 0f) - s.a) * ka
                }
                states.keys.retainAll(list.map { it.id }.toSet())
                clock = now
            }
        }
    }

    Canvas(modifier.graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }) {
        val now = clock
        val list = engine.targets
        if (list.isEmpty()) return@Canvas
        val asp = engine.aspect
        val sc = max(size.width / asp, size.height)
        val iw = asp * sc
        val ih = sc
        val ox = (size.width - iw) / 2f
        val oy = (size.height - ih) / 2f
        val mirror = engine.mirrorX
        val items = list.mapNotNull { t -> states[t.id]?.let { t to it } }
        if (items.isEmpty()) return@Canvas
        drawRect(Color.Black.copy(alpha = 0.38f * items.maxOf { it.second.a }))
        val pad = 6.dp.toPx()
        val minR = 14.dp.toPx()
        val paths = items.map { (t, s) ->
            val nx = if (mirror) 1f - s.x else s.x
            val cx = ox + nx * iw
            val cy = oy + s.y * ih
            val hw = s.w * iw / 2f + pad
            val hh = s.h * ih / 2f + pad
            shapePath(t.shape, Rect(cx - hw, cy - hh, cx + hw, cy + hh), t.outline, minR, mirror)
        }
        paths.forEach { drawPath(it, Color.Black, blendMode = BlendMode.Clear) }
        items.forEachIndexed { i, (t, s) ->
            val path = paths[i]
            val a = s.a
            val b = path.getBounds()
            drawPath(path, Color.White.copy(alpha = 0.12f * a))
            drawPath(
                path, Color.White.copy(alpha = 0.92f * a),
                style = Stroke(1.6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
            )
            val age = (now - s.born) / 1e9f
            if (age < 0.7f) {
                val p = age / 0.7f
                withTransform({ scale(1f + p * 0.14f, 1f + p * 0.14f, pivot = b.center) }) {
                    drawPath(path, Color.White.copy(alpha = (1f - p) * 0.8f * a), style = Stroke(1.5.dp.toPx()))
                }
            }
            val bc = Offset(b.left + 2.dp.toPx(), b.top + 2.dp.toPx())
            drawCircle(Color.White.copy(alpha = a), 10.dp.toPx(), bc)
            val lay = tm.measure(
                t.num.toString(),
                TextStyle(color = Color(0xFF111111), fontSize = 12.sp, fontWeight = FontWeight.Medium)
            )
            drawText(
                lay,
                topLeft = Offset(bc.x - lay.size.width / 2f, bc.y - lay.size.height / 2f),
                alpha = a
            )
        }
    }
}
