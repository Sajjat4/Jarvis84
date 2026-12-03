package com.jarvis.assistant.automation.video.motion

import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Modular VFX, Particle Presets (8), Vector/HUD Overlays (10), and 15 Transitions renderer
 * used by MotionGraphicsEngine with zero heavy per-frame object churn.
 */
object MotionEffectsRenderer {

    private data class ParticleSeed(
        val xNorm: Float,
        val yNorm: Float,
        val radius: Float,
        val speed: Float,
        val phase: Float
    )

    private val seeds = List(44) { idx ->
        ParticleSeed(
            xNorm = ((idx * 37 + 13) % 100) / 100f,
            yNorm = ((idx * 53 + 7) % 100) / 100f,
            radius = 2.5f + (idx % 5) * 1.6f,
            speed = 0.25f + (idx % 4) * 0.22f,
            phase = (idx * 0.41f)
        )
    }

    fun applyEasing(t: Float, easing: EasingType): Float {
        val x = t.coerceIn(0f, 1f)
        return when (easing) {
            EasingType.LINEAR -> x
            EasingType.EASE_IN_OUT -> if (x < 0.5f) 2f * x * x else -1f + (4f - 2f * x) * x
            EasingType.CUBIC_BEZIER -> x * x * (3f - 2f * x)
            EasingType.SPRING_OVERSHOOT -> {
                val c1 = 1.70158f
                val c3 = c1 + 1f
                (1f + c3 * (x - 1f) * (x - 1f) * (x - 1f) + c1 * (x - 1f) * (x - 1f)).coerceIn(0f, 1.08f)
            }
            EasingType.ANTICIPATION -> {
                val c1 = 1.4f
                val c3 = c1 + 1f
                (c3 * x * x * x - c1 * x * x).coerceIn(-0.08f, 1.0f)
            }
        }
    }

    fun drawParticles(
        canvas: Canvas,
        w: Float,
        h: Float,
        preset: ParticlePreset,
        progress: Float,
        pCol: Int,
        sCol: Int,
        aCol: Int,
        opacity: Float
    ) {
        if (preset == ParticlePreset.NONE || opacity <= 0.02f) return
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f
            color = Color.argb((42 * opacity).toInt(), Color.red(pCol), Color.green(pCol), Color.blue(pCol))
        }
        val pts = ArrayList<Pair<Float, Float>>(seeds.size)

        for ((idx, s) in seeds.withIndex()) {
            val baseCol = when (idx % 3) {
                0 -> pCol
                1 -> sCol
                else -> aCol
            }
            val px: Float
            val py: Float
            var radius = s.radius * (min(w, h) / 720f).coerceAtLeast(0.75f)
            var alpha = (130 * opacity).toInt()

            when (preset) {
                ParticlePreset.FLOATING_BOKEH -> {
                    px = ((s.xNorm + sin(progress * 2f + s.phase) * 0.04f) % 1f) * w
                    py = ((1f + s.yNorm - progress * s.speed * 0.4f) % 1f) * h
                    radius *= 3.4f
                    alpha = (46 * opacity).toInt()
                }
                ParticlePreset.ENERGY_STREAMS -> {
                    px = ((s.xNorm + progress * s.speed * 1.4f) % 1f) * w
                    py = (s.yNorm + sin(progress * 6f + s.phase) * 0.03f).coerceIn(0f, 1f) * h
                    paint.color = Color.argb((110 * opacity).toInt(), Color.red(baseCol), Color.green(baseCol), Color.blue(baseCol))
                    paint.strokeWidth = radius
                    canvas.drawLine(px - 28f, py, px + 14f, py, paint)
                    continue
                }
                ParticlePreset.AMBIENT_DUST -> {
                    px = ((s.xNorm + cos(progress * 3f + s.phase) * 0.03f) % 1f) * w
                    py = ((s.yNorm + progress * s.speed * 0.25f) % 1f) * h
                    radius *= 0.85f
                    alpha = (85 * opacity).toInt()
                }
                ParticlePreset.SPARK_SHOWER -> {
                    px = ((s.xNorm + (progress - 0.5f) * 0.2f * cos(s.phase)) % 1f) * w
                    py = ((s.yNorm + progress * progress * 0.9f * s.speed) % 1f) * h
                    alpha = (180 * opacity).toInt()
                }
                ParticlePreset.ORBIT_TRAILS -> {
                    val ang = progress * 4.5f + s.phase
                    val rad = (0.14f + (idx % 6) * 0.06f) * min(w, h)
                    px = w / 2f + cos(ang) * rad
                    py = h / 2f + sin(ang) * rad * 0.65f
                    alpha = (145 * opacity).toInt()
                }
                ParticlePreset.BURST_EXPLOSION -> {
                    val burst = easeOut(progress)
                    val ang = s.phase * 2.3f
                    val dist = burst * (0.12f + s.speed * 0.45f) * max(w, h)
                    px = w / 2f + cos(ang) * dist
                    py = h / 2f + sin(ang) * dist
                    alpha = ((1f - progress * 0.65f) * 190f * opacity).toInt().coerceIn(0, 255)
                }
                else -> {
                    // NEURAL_NETWORK
                    px = s.xNorm * w
                    py = ((s.yNorm + progress * s.speed * 0.55f) % 1f) * h
                }
            }

            paint.color = Color.argb(alpha.coerceIn(0, 255), Color.red(baseCol), Color.green(baseCol), Color.blue(baseCol))
            canvas.drawCircle(px, py, radius, paint)
            if (preset == ParticlePreset.NEURAL_NETWORK) {
                pts.add(px to py)
            }
        }

        if (preset == ParticlePreset.NEURAL_NETWORK && pts.size > 1) {
            val threshSq = (w * 0.20f) * (w * 0.20f)
            for (i in 0 until pts.size - 1) {
                val (x1, y1) = pts[i]
                val (x2, y2) = pts[i + 1]
                if ((x1 - x2) * (x1 - x2) + (y1 - y2) * (y1 - y2) < threshSq) {
                    canvas.drawLine(x1, y1, x2, y2, linePaint)
                }
            }
        }
    }

    fun drawVectorOverlay(
        canvas: Canvas,
        w: Float,
        h: Float,
        overlay: VectorOverlayType,
        progress: Float,
        pCol: Int,
        sCol: Int,
        aCol: Int,
        opacity: Float
    ) {
        if (overlay == VectorOverlayType.NONE || opacity <= 0.02f) return
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = (min(w, h) * 0.004f).coerceIn(2f, 6f)
            color = Color.argb((175 * opacity).toInt(), Color.red(pCol), Color.green(pCol), Color.blue(pCol))
        }
        val accent = Paint(stroke).apply {
            color = Color.argb((190 * opacity).toInt(), Color.red(aCol), Color.green(aCol), Color.blue(aCol))
        }
        val pad = min(w, h) * 0.045f

        when (overlay) {
            VectorOverlayType.HUD_RETICLE -> {
                val len = min(w, h) * 0.055f
                // Corner tech brackets
                canvas.drawLine(pad, pad, pad + len, pad, stroke)
                canvas.drawLine(pad, pad, pad, pad + len, stroke)
                canvas.drawLine(w - pad, pad, w - pad - len, pad, stroke)
                canvas.drawLine(w - pad, pad, w - pad, pad + len, stroke)
                canvas.drawLine(pad, h - pad, pad + len, h - pad, stroke)
                canvas.drawLine(pad, h - pad, pad, h - pad - len, stroke)
                canvas.drawLine(w - pad, h - pad, w - pad - len, h - pad, stroke)
                canvas.drawLine(w - pad, h - pad, w - pad, h - pad - len, stroke)
                // Center subtle rotating arc
                val r = min(w, h) * 0.24f
                val oval = RectF(w / 2f - r, h / 2f - r, w / 2f + r, h / 2f + r)
                canvas.drawArc(oval, progress * 180f, 65f, false, accent)
            }
            VectorOverlayType.AUDIO_WAVEFORM -> {
                val baseY = h * 0.50f
                val path = Path()
                val segs = 48
                for (i in 0..segs) {
                    val nx = i.toFloat() / segs
                    val x = w * 0.12f + nx * w * 0.76f
                    val amp = sin(nx * Math.PI).toFloat() * h * 0.07f * sin(nx * 18f + progress * 14f)
                    val y = baseY + amp
                    if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                canvas.drawPath(path, stroke)
            }
            VectorOverlayType.EQUALIZER_BARS -> {
                val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.FILL
                    color = Color.argb((140 * opacity).toInt(), Color.red(sCol), Color.green(sCol), Color.blue(sCol))
                }
                val bars = 14
                val totalW = w * 0.36f
                val startX = w * 0.32f
                val barW = totalW / (bars * 1.6f)
                val baseY = h * 0.56f
                for (b in 0 until bars) {
                    val mag = (0.25f + 0.75f * abs(sin(progress * 9f + b * 0.7f))) * h * 0.11f
                    val bx = startX + b * barW * 1.6f
                    canvas.drawRoundRect(RectF(bx, baseY - mag, bx + barW, baseY), 6f, 6f, fill)
                }
            }
            VectorOverlayType.PROGRESS_RING -> {
                val r = min(w, h) * 0.16f
                val oval = RectF(w / 2f - r, h * 0.36f - r, w / 2f + r, h * 0.36f + r)
                stroke.alpha = (60 * opacity).toInt()
                canvas.drawOval(oval, stroke)
                canvas.drawArc(oval, -90f, progress * 360f, false, accent)
            }
            VectorOverlayType.SCANNER_GRID -> {
                stroke.strokeWidth = 1.5f
                stroke.alpha = (45 * opacity).toInt()
                val step = min(w, h) * 0.08f
                var gx = step
                while (gx < w) {
                    canvas.drawLine(gx, 0f, gx, h, stroke)
                    gx += step
                }
                var gy = step
                while (gy < h) {
                    canvas.drawLine(0f, gy, w, gy, stroke)
                    gy += step
                }
                val scanY = ((progress * 1.5f) % 1f) * h
                accent.strokeWidth = 3f
                canvas.drawLine(0f, scanY, w, scanY, accent)
            }
            VectorOverlayType.DATA_CHART -> {
                val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.argb((130 * opacity).toInt(), Color.red(pCol), Color.green(pCol), Color.blue(pCol))
                }
                val vals = floatArrayOf(0.35f, 0.55f, 0.48f, 0.80f, 0.92f)
                val chartW = w * 0.34f
                val left = w * 0.33f
                val base = h * 0.56f
                val bw = chartW / (vals.size * 1.6f)
                vals.forEachIndexed { idx, v ->
                    val anim = min(1f, progress * 2.2f - idx * 0.15f).coerceIn(0f, 1f)
                    val bh = h * 0.18f * v * anim
                    val x = left + idx * bw * 1.6f
                    canvas.drawRoundRect(RectF(x, base - bh, x + bw, base), 8f, 8f, fill)
                }
            }
            VectorOverlayType.LOGO_BADGE -> {
                val cx = w - pad * 1.8f
                val cy = pad * 1.8f
                canvas.drawCircle(cx, cy, min(w, h) * 0.032f, stroke)
                canvas.drawCircle(cx, cy, min(w, h) * 0.015f, accent)
            }
            VectorOverlayType.MORPHING_GEOMETRY -> {
                val poly = Path()
                val sides = if (progress < 0.5f) 6 else 8
                val r = min(w, h) * (0.20f + 0.04f * sin(progress * 6.28f))
                for (i in 0 until sides) {
                    val a = i * (2 * Math.PI / sides) + progress * 2.2
                    val px = w / 2f + (cos(a) * r).toFloat()
                    val py = h * 0.40f + (sin(a) * r).toFloat()
                    if (i == 0) poly.moveTo(px, py) else poly.lineTo(px, py)
                }
                poly.close()
                canvas.drawPath(poly, stroke)
            }
            VectorOverlayType.TIMELINE_AXIS -> {
                val y = h * 0.96f
                stroke.alpha = (75 * opacity).toInt()
                canvas.drawLine(pad, y, w - pad, y, stroke)
                val fillW = (w - pad * 2f) * progress
                canvas.drawLine(pad, y, pad + fillW, y, accent)
            }
            VectorOverlayType.NONE -> {}
        }
    }

    fun drawVfxPostProcessing(
        canvas: Canvas,
        w: Float,
        h: Float,
        effects: List<VisualEffectType>,
        progress: Float,
        pCol: Int,
        aCol: Int
    ) {
        if (effects.isEmpty()) return
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        for (fx in effects) {
            when (fx) {
                VisualEffectType.VIGNETTE -> {
                    paint.shader = RadialGradient(
                        w / 2f, h / 2f, max(w, h) * 0.72f,
                        intArrayOf(Color.TRANSPARENT, Color.TRANSPARENT, Color.argb(145, 2, 4, 10)),
                        floatArrayOf(0f, 0.55f, 1f),
                        Shader.TileMode.CLAMP
                    )
                    canvas.drawRect(0f, 0f, w, h, paint)
                    paint.shader = null
                }
                VisualEffectType.LENS_FLARE, VisualEffectType.LIGHT_LEAK -> {
                    val fxX = w * (0.15f + 0.7f * progress)
                    val fxY = h * 0.18f
                    paint.shader = RadialGradient(
                        fxX, fxY, w * 0.32f,
                        intArrayOf(Color.argb(72, Color.red(aCol), Color.green(aCol), Color.blue(aCol)), Color.TRANSPARENT),
                        null,
                        Shader.TileMode.CLAMP
                    )
                    canvas.drawCircle(fxX, fxY, w * 0.32f, paint)
                    paint.shader = null
                }
                VisualEffectType.LIGHT_RAYS -> {
                    paint.shader = LinearGradient(
                        0f, 0f, w * 0.6f, h * 0.75f,
                        intArrayOf(Color.argb(40, Color.red(pCol), Color.green(pCol), Color.blue(pCol)), Color.TRANSPARENT),
                        null,
                        Shader.TileMode.CLAMP
                    )
                    canvas.drawRect(0f, 0f, w, h, paint)
                    paint.shader = null
                }
                VisualEffectType.SCANLINES -> {
                    paint.color = Color.argb(24, 0, 0, 0)
                    paint.strokeWidth = 2f
                    var sy = 0f
                    while (sy < h) {
                        canvas.drawLine(0f, sy, w, sy, paint)
                        sy += 8f
                    }
                }
                VisualEffectType.CHROMATIC_ABERRATION, VisualEffectType.RGB_SPLIT -> {
                    paint.style = Paint.Style.STROKE
                    paint.strokeWidth = 3f
                    paint.color = Color.argb(45, 255, 40, 80)
                    canvas.drawRect(6f, 6f, w - 6f, h - 6f, paint)
                    paint.color = Color.argb(45, 0, 240, 255)
                    canvas.drawRect(10f, 10f, w - 10f, h - 10f, paint)
                    paint.style = Paint.Style.FILL
                }
                VisualEffectType.FILM_GRAIN -> {
                    paint.color = Color.argb(18, 255, 255, 255)
                    val seed = (progress * 1000).toInt()
                    for (g in 0 until 24) {
                        val gx = ((seed * 31 + g * 97) % 1000) / 1000f * w
                        val gy = ((seed * 17 + g * 131) % 1000) / 1000f * h
                        canvas.drawCircle(gx, gy, 1.5f, paint)
                    }
                }
                VisualEffectType.BLOOM, VisualEffectType.GLOW_NEON -> {
                    paint.shader = RadialGradient(
                        w / 2f, h * 0.45f, min(w, h) * 0.45f,
                        intArrayOf(Color.argb(28, Color.red(pCol), Color.green(pCol), Color.blue(pCol)), Color.TRANSPARENT),
                        null,
                        Shader.TileMode.CLAMP
                    )
                    canvas.drawCircle(w / 2f, h * 0.45f, min(w, h) * 0.45f, paint)
                    paint.shader = null
                }
                else -> {}
            }
        }
    }

    /**
     * Renders all 15 transition types cleanly between outgoing and incoming scenes.
     */
    fun drawTransition15(
        canvas: Canvas,
        w: Float,
        h: Float,
        spec: TransitionSpec,
        rawProgress: Float,
        bgCol: Int,
        pCol: Int,
        aCol: Int
    ) {
        val p = applyEasing(rawProgress, spec.easing).coerceIn(0f, 1f)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        when (spec.type) {
            TransitionType15.FADE, TransitionType15.CROSS_DISSOLVE -> {
                paint.color = Color.argb((p * 235).toInt(), Color.red(bgCol), Color.green(bgCol), Color.blue(bgCol))
                canvas.drawRect(0f, 0f, w, h, paint)
            }
            TransitionType15.ZOOM, TransitionType15.CINEMATIC_CAMERA -> {
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = max(w, h) * p
                paint.color = bgCol
                canvas.drawCircle(w / 2f, h / 2f, max(w, h) * 0.65f, paint)
            }
            TransitionType15.WHIP_PAN -> {
                val dx = (1f - p) * w
                paint.shader = LinearGradient(dx - w * 0.2f, 0f, dx + w * 0.1f, 0f, Color.TRANSPARENT, bgCol, Shader.TileMode.CLAMP)
                canvas.drawRect(max(0f, dx - w * 0.2f), 0f, w, h, paint)
            }
            TransitionType15.DIRECTIONAL_WIPE -> {
                paint.color = bgCol
                canvas.drawRect((1f - p) * w, 0f, w, h, paint)
            }
            TransitionType15.MASK_REVEAL, TransitionType15.SHAPE -> {
                val r = (1f - p) * max(w, h) * 0.78f
                val path = Path().apply {
                    addRect(0f, 0f, w, h, Path.Direction.CW)
                    addCircle(w / 2f, h / 2f, max(1f, r), Path.Direction.CCW)
                }
                paint.color = bgCol
                canvas.drawPath(path, paint)
            }
            TransitionType15.GLITCH -> {
                val bands = 6
                val bandH = h / bands
                for (b in 0 until bands) {
                    paint.color = when (b % 3) {
                        0 -> Color.argb((p * 210).toInt(), Color.red(pCol), Color.green(pCol), Color.blue(pCol))
                        1 -> Color.argb((p * 210).toInt(), Color.red(aCol), Color.green(aCol), Color.blue(aCol))
                        else -> Color.argb((p * 235).toInt(), Color.red(bgCol), Color.green(bgCol), Color.blue(bgCol))
                    }
                    val shift = if (b % 2 == 0) p * 40f else -p * 40f
                    canvas.drawRect(shift, b * bandH, w + shift, (b + 1) * bandH, paint)
                }
            }
            TransitionType15.LIGHT_SWEEP -> {
                val sweepX = p * w * 1.4f - w * 0.2f
                paint.shader = LinearGradient(
                    sweepX - w * 0.25f, 0f, sweepX + w * 0.25f, h,
                    intArrayOf(Color.TRANSPARENT, Color.argb((p * 220).toInt(), 255, 255, 255), Color.TRANSPARENT),
                    null,
                    Shader.TileMode.CLAMP
                )
                canvas.drawRect(0f, 0f, w, h, paint)
            }
            TransitionType15.FLASH -> {
                val flashAlpha = (sin(p * Math.PI) * 245).toInt().coerceIn(0, 255)
                paint.color = Color.argb(flashAlpha, 255, 255, 255)
                canvas.drawRect(0f, 0f, w, h, paint)
            }
            TransitionType15.MOTION_BLUR -> {
                paint.color = Color.argb((p * 190).toInt(), Color.red(bgCol), Color.green(bgCol), Color.blue(bgCol))
                canvas.drawRect(0f, 0f, w, h, paint)
                paint.color = Color.argb((p * 95).toInt(), Color.red(pCol), Color.green(pCol), Color.blue(pCol))
                for (line in 0..8) {
                    val y = (line / 8f) * h
                    canvas.drawRect(0f, y, w * p, y + 6f, paint)
                }
            }
            TransitionType15.MORPH, TransitionType15.CUSTOM_KEYFRAME -> {
                paint.color = Color.argb((p * 220).toInt(), Color.red(bgCol), Color.green(bgCol), Color.blue(bgCol))
                canvas.drawRoundRect(RectF(0f, (1f - p) * h * 0.5f, w, h - (1f - p) * h * 0.5f), 64f, 64f, paint)
            }
            TransitionType15.PARTICLE -> {
                drawParticles(canvas, w, h, ParticlePreset.BURST_EXPLOSION, p, pCol, aCol, Color.WHITE, 1f)
                paint.color = Color.argb((p * 200).toInt(), Color.red(bgCol), Color.green(bgCol), Color.blue(bgCol))
                canvas.drawRect(0f, 0f, w, h, paint)
            }
        }
    }

    fun buildMaskClipPath(w: Float, h: Float, mask: MaskSpec): Path? {
        if (mask.type == MaskType.NONE) return null
        val p = mask.progress.coerceIn(0.05f, 1f)
        val path = Path()
        when (mask.type) {
            MaskType.CIRCLE_SPOTLIGHT -> {
                val radius = (max(w, h) * 0.55f) * p
                path.addCircle(w / 2f, h / 2f, radius, Path.Direction.CW)
            }
            MaskType.ROUNDED_FRAME -> {
                val padX = w * (0.14f * (1f - p) + 0.04f)
                val padY = h * (0.14f * (1f - p) + 0.04f)
                path.addRoundRect(RectF(padX, padY, w - padX, h - padY), 38f, 38f, Path.Direction.CW)
            }
            MaskType.WIPE_HORIZONTAL -> {
                path.addRect(0f, 0f, w * p, h, Path.Direction.CW)
            }
            MaskType.WIPE_VERTICAL -> {
                path.addRect(0f, 0f, w, h * p, Path.Direction.CW)
            }
            MaskType.SPLIT_DIAGONAL -> {
                path.moveTo(0f, 0f)
                path.lineTo(w * (0.35f + 0.65f * p), 0f)
                path.lineTo(w * p, h)
                path.lineTo(0f, h)
                path.close()
            }
            MaskType.NONE -> return null
        }
        return path
    }

    fun buildColorCorrectionFilter(cc: ColorCorrectionSpec): ColorMatrixColorFilter? {
        val isIdentity = abs(cc.brightness) < 0.01f &&
            abs(cc.contrast - 1f) < 0.01f &&
            abs(cc.saturation - 1f) < 0.01f &&
            abs(cc.hueShiftDeg) < 0.5f
        if (isIdentity) return null

        val cm = ColorMatrix()
        if (abs(cc.saturation - 1f) >= 0.01f) {
            val sat = ColorMatrix().apply { setSaturation(cc.saturation.coerceIn(0f, 2.5f)) }
            cm.postConcat(sat)
        }
        val c = cc.contrast.coerceIn(0.3f, 2.2f)
        val b = cc.brightness.coerceIn(-0.6f, 0.6f) * 255f
        val translate = (-0.5f * c + 0.5f) * 255f + b
        val contrastMat = ColorMatrix(
            floatArrayOf(
                c, 0f, 0f, 0f, translate,
                0f, c, 0f, 0f, translate,
                0f, 0f, c, 0f, translate,
                0f, 0f, 0f, 1f, 0f
            )
        )
        cm.postConcat(contrastMat)
        if (abs(cc.hueShiftDeg) >= 0.5f) {
            val hueMat = ColorMatrix().apply { setRotate(0, cc.hueShiftDeg.coerceIn(-180f, 180f)) }
            cm.postConcat(hueMat)
        }
        return ColorMatrixColorFilter(cm)
    }

    fun drawVfxPresets(
        canvas: Canvas,
        w: Float,
        h: Float,
        presetIds: List<String>,
        progress: Float,
        pCol: Int,
        sCol: Int,
        aCol: Int
    ) {
        if (presetIds.isEmpty()) return
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        for (id in presetIds) {
            val preset = VfxLibraryCatalog.getById(id) ?: continue
            val accentCol = runCatching { Color.parseColor(preset.accentColorHex) }.getOrDefault(aCol)
            val intensity = preset.defaultIntensity.coerceIn(0.15f, 1.2f)
            paint.reset()
            paint.isAntiAlias = true
            if (preset.blendMode == LayerBlendMode.ADDITIVE_GLOW || preset.blendMode == LayerBlendMode.SCREEN) {
                paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.SCREEN)
            } else if (preset.blendMode == LayerBlendMode.MULTIPLY) {
                paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.MULTIPLY)
            }

            when (preset.category) {
                VfxCategory.GLOW, VfxCategory.BLOOM -> {
                    val alpha = (56 * intensity).toInt().coerceIn(15, 135)
                    paint.shader = RadialGradient(
                        w * (0.35f + 0.3f * sin(progress * 3.14f)),
                        h * 0.42f,
                        max(w, h) * 0.50f,
                        intArrayOf(Color.argb(alpha, Color.red(accentCol), Color.green(accentCol), Color.blue(accentCol)), Color.TRANSPARENT),
                        null,
                        Shader.TileMode.CLAMP
                    )
                    canvas.drawRect(0f, 0f, w, h, paint)
                }
                VfxCategory.LENS_FLARE, VfxCategory.LIGHT_SWEEP -> {
                    val sx = w * (-0.2f + progress * 1.4f)
                    paint.shader = LinearGradient(
                        sx - w * 0.16f, 0f, sx + w * 0.16f, h,
                        intArrayOf(Color.TRANSPARENT, Color.argb((75 * intensity).toInt().coerceIn(20, 140), Color.red(accentCol), Color.green(accentCol), Color.blue(accentCol)), Color.TRANSPARENT),
                        null,
                        Shader.TileMode.CLAMP
                    )
                    canvas.drawRect(0f, 0f, w, h, paint)
                }
                VfxCategory.PARTICLE_BURST -> drawParticles(canvas, w, h, ParticlePreset.BURST_EXPLOSION, progress, accentCol, pCol, sCol, intensity * 0.85f)
                VfxCategory.DUST -> drawParticles(canvas, w, h, ParticlePreset.AMBIENT_DUST, progress, accentCol, sCol, pCol, intensity * 0.85f)
                VfxCategory.SPARKS -> drawParticles(canvas, w, h, ParticlePreset.SPARK_SHOWER, progress, accentCol, aCol, pCol, intensity * 0.85f)
                VfxCategory.SMOKE -> {
                    paint.maskFilter = BlurMaskFilter(24f, BlurMaskFilter.Blur.NORMAL)
                    paint.color = Color.argb((38 * intensity).toInt(), Color.red(accentCol), Color.green(accentCol), Color.blue(accentCol))
                    val drift = sin(progress * 6.28f) * w * 0.08f
                    canvas.drawCircle(w * 0.25f + drift, h * 0.78f, w * 0.28f, paint)
                    canvas.drawCircle(w * 0.76f - drift, h * 0.72f, w * 0.25f, paint)
                }
                VfxCategory.GLITCH -> {
                    paint.color = Color.argb((65 * intensity).toInt(), Color.red(accentCol), Color.green(accentCol), Color.blue(accentCol))
                    val sliceY = ((progress * 11f) % 1f) * h
                    canvas.drawRect(0f, sliceY, w, sliceY + max(4f, h * 0.014f), paint)
                }
                VfxCategory.RGB_SPLIT -> {
                    paint.style = Paint.Style.STROKE
                    paint.strokeWidth = 3.5f * intensity
                    paint.color = Color.argb(65, 255, 50, 90)
                    canvas.drawRect(5f, 5f, w - 5f, h - 5f, paint)
                    paint.color = Color.argb(65, 0, 240, 255)
                    canvas.drawRect(10f, 10f, w - 10f, h - 10f, paint)
                }
                VfxCategory.MOTION_BLUR, VfxCategory.ZOOM_BLUR -> {
                    paint.style = Paint.Style.STROKE
                    paint.strokeWidth = 2f
                    paint.color = Color.argb((42 * intensity).toInt(), Color.red(accentCol), Color.green(accentCol), Color.blue(accentCol))
                    for (k in 0 until 6) {
                        val r = min(w, h) * (0.28f + k * 0.07f + (progress * 0.05f))
                        canvas.drawCircle(w / 2f, h / 2f, r, paint)
                    }
                }
                VfxCategory.DISTORTION, VfxCategory.PARALLAX -> {
                    paint.style = Paint.Style.STROKE
                    paint.strokeWidth = 2.5f
                    paint.color = Color.argb((48 * intensity).toInt(), Color.red(accentCol), Color.green(accentCol), Color.blue(accentCol))
                    val wavePath = Path()
                    for (xStep in 0..24) {
                        val nx = xStep / 24f
                        val x = nx * w
                        val y = h * 0.5f + sin(nx * 10f + progress * 8f) * (h * 0.04f * intensity)
                        if (xStep == 0) wavePath.moveTo(x, y) else wavePath.lineTo(x, y)
                    }
                    canvas.drawPath(wavePath, paint)
                }
                VfxCategory.VIGNETTE -> {
                    paint.xfermode = null
                    paint.shader = RadialGradient(
                        w / 2f, h / 2f, max(w, h) * 0.72f,
                        intArrayOf(Color.TRANSPARENT, Color.TRANSPARENT, Color.argb((130 * intensity).toInt().coerceIn(40, 195), 2, 4, 12)),
                        floatArrayOf(0f, 0.58f, 1f),
                        Shader.TileMode.CLAMP
                    )
                    canvas.drawRect(0f, 0f, w, h, paint)
                }
                VfxCategory.FILM_GRAIN -> drawVfxPostProcessing(canvas, w, h, listOf(VisualEffectType.FILM_GRAIN), progress, pCol, accentCol)
                VfxCategory.MASK_EFFECTS -> {
                    val barH = h * 0.045f * intensity
                    paint.xfermode = null
                    paint.color = Color.argb(180, 2, 6, 20)
                    canvas.drawRect(0f, 0f, w, barH, paint)
                    canvas.drawRect(0f, h - barH, w, h, paint)
                }
                VfxCategory.TEXT_EFFECTS -> {
                    paint.color = Color.argb((44 * intensity).toInt(), Color.red(accentCol), Color.green(accentCol), Color.blue(accentCol))
                    canvas.drawRoundRect(RectF(w * 0.14f, h * 0.64f, w * 0.86f, h * 0.82f), 20f, 20f, paint)
                }
                VfxCategory.HUD_EFFECTS -> drawVectorOverlay(canvas, w, h, VectorOverlayType.HUD_RETICLE, progress, accentCol, sCol, pCol, intensity * 0.75f)
                VfxCategory.TRANSITIONS -> drawVfxPostProcessing(canvas, w, h, listOf(VisualEffectType.LIGHT_LEAK), progress, accentCol, aCol)
            }
        }
    }

    private fun easeOut(t: Float): Float = 1f - (1f - t) * (1f - t)
}
