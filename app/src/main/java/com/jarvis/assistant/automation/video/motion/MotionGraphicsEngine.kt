package com.jarvis.assistant.automation.video.motion

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Camera
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.BlurMaskFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.media.MediaMetadataRetriever
import android.util.LruCache
import java.io.File
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/**
 * JARVIS Dynamic Motion Graphics Engine.
 * Supports multi-layer compositing, 2.5D perspective camera motion, dynamic custom hex palettes,
 * imported media/screenshot compositing, 8 kinetic typography styles, 8 particle presets,
 * 10 vector/HUD overlays, VFX post-processing, and 15 scene transitions.
 */
class MotionGraphicsEngine(private val context: Context) {

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val cardStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.5f
    }
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }
    private val subtextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
    }
    private val captionPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }
    private val camera25D = Camera()
    private val cameraMatrix = Matrix()
    private val reusableRect = RectF()
    private val srcRect = Rect()

    private val bitmapCache = object : LruCache<String, Bitmap>(20 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    data class SmartBitmapLayout(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float
    )

    companion object {
        /**
         * Pure JVM-testable camera impact punch + micro-handheld shake calculator.
         */
        fun computeCameraShakeOffset(
            shakeIntensity: Float,
            progress: Float,
            w: Float,
            h: Float
        ): Pair<Float, Float> {
            val intensity = shakeIntensity.coerceIn(0f, 1.5f)
            if (intensity <= 0.01f) return 0f to 0f
            val p = progress.coerceIn(0f, 1f)
            val impactEnvelope = if (p < 0.26f) {
                val decay = 1f - (p / 0.26f)
                decay * decay * intensity
            } else {
                0f
            }
            val ambientEnvelope = 0.14f * intensity
            val mag = (impactEnvelope + ambientEnvelope) * (min(w, h) * 0.018f)
            val sx = (sin(p * 62f) * 0.65f + cos(p * 113f) * 0.35f) * mag
            val sy = (cos(p * 54f) * 0.65f + sin(p * 97f) * 0.35f) * mag
            return sx to sy
        }

        /**
         * Pure JVM-testable aspect-aware bitmap destination rectangle:
         * - Tall portrait screenshots sweep smoothly from top header down to bottom content instead of ugly center cropping.
         * - Ultra-wide banners sweep smoothly left-to-right.
         * - Standard photos use smooth alternating Ken Burns zoom & lateral drift.
         */
        fun computeSmartBitmapLayout(
            bmpW: Float,
            bmpH: Float,
            slotLeft: Float,
            slotTop: Float,
            slotW: Float,
            slotH: Float,
            progress: Float,
            sceneIndex: Int
        ): SmartBitmapLayout {
            val safeBmpW = bmpW.coerceAtLeast(1f)
            val safeBmpH = bmpH.coerceAtLeast(1f)
            val safeSlotW = slotW.coerceAtLeast(1f)
            val safeSlotH = slotH.coerceAtLeast(1f)
            val p = progress.coerceIn(0f, 1f)
            val eased = p * p * (3f - 2f * p)

            val bmpRatio = safeBmpW / safeBmpH
            val slotRatio = safeSlotW / safeSlotH

            return when {
                // Tall portrait screenshot inside wider/landscape card -> smooth top-to-bottom vertical sweep
                bmpRatio < 0.72f && bmpRatio < slotRatio * 0.78f -> {
                    val drawW = safeSlotW * 1.04f
                    val drawH = drawW / bmpRatio
                    val maxScrollY = (drawH - safeSlotH).coerceAtLeast(0f)
                    val top = slotTop - maxScrollY * eased
                    val left = slotLeft - (drawW - safeSlotW) / 2f
                    SmartBitmapLayout(left, top, left + drawW, top + drawH)
                }
                // Ultra-wide panorama / UI bar inside narrower card -> smooth horizontal sweep
                bmpRatio > 1.75f && bmpRatio > slotRatio * 1.32f -> {
                    val drawH = safeSlotH * 1.05f
                    val drawW = drawH * bmpRatio
                    val maxScrollX = (drawW - safeSlotW).coerceAtLeast(0f)
                    val sweep = if (sceneIndex % 2 == 0) eased else (1f - eased)
                    val left = slotLeft - maxScrollX * sweep
                    val top = slotTop - (drawH - safeSlotH) / 2f
                    SmartBitmapLayout(left, top, left + drawW, top + drawH)
                }
                // Balanced photo/graphic -> Ken Burns gentle zoom + alternating drift
                else -> {
                    val kenScale = 1.03f + 0.12f * eased
                    val fitScale = max(safeSlotW / safeBmpW, safeSlotH / safeBmpH) * kenScale
                    val drawW = safeBmpW * fitScale
                    val drawH = safeBmpH * fitScale
                    val panDir = if (sceneIndex % 2 == 0) 1f else -1f
                    val panOffsetX = panDir * (safeSlotW * 0.03f) * (eased - 0.5f)
                    val panOffsetY = (safeSlotH * 0.02f) * (0.5f - eased)
                    val cx = slotLeft + safeSlotW / 2f
                    val cy = slotTop + safeSlotH / 2f
                    val left = cx - drawW / 2f + panOffsetX
                    val top = cy - drawH / 2f + panOffsetY
                    SmartBitmapLayout(left, top, left + drawW, top + drawH)
                }
            }
        }

        data class EvaluatedLayerState(
            val isActive: Boolean,
            val localProgress: Float,
            val offsetX: Float,
            val offsetY: Float,
            val scaleX: Float,
            val scaleY: Float,
            val rotationDeg: Float,
            val opacity: Float
        )

        /**
         * Pure JVM-testable evaluator for TimelineLayer keyframe interpolation,
         * quadratic motion paths, trim windows, start/end timing offsets, and track visibility.
         */
        fun evaluateLayerState(
            layer: TimelineLayer,
            sceneElapsedMs: Long,
            sceneDurationMs: Long,
            trackVisible: Boolean = true
        ): EvaluatedLayerState {
            if (!layer.visible || !trackVisible) {
                return EvaluatedLayerState(false, 0f, layer.offsetX, layer.offsetY, layer.scaleX, layer.scaleY, layer.rotationDeg, 0f)
            }
            val start = layer.startOffsetMs.coerceAtLeast(0L)
            val end = if (layer.endOffsetMs > start) layer.endOffsetMs else sceneDurationMs.coerceAtLeast(start + 1L)
            if (sceneElapsedMs < start || sceneElapsedMs > end) {
                return EvaluatedLayerState(false, 0f, layer.offsetX, layer.offsetY, layer.scaleX, layer.scaleY, layer.rotationDeg, 0f)
            }

            val trimIn = layer.trimInMs.coerceAtLeast(0L)
            val trimOut = if (layer.trimOutMs > trimIn) layer.trimOutMs else (end - start)
            val effectiveSpan = (trimOut - trimIn).coerceAtLeast(1L)
            val rawLocalP = (((sceneElapsedMs - start).toFloat() / (end - start).coerceAtLeast(1L)) *
                layer.animationSpeed.coerceIn(0.25f, 3.0f)).coerceIn(0f, 1f)
            val localP = if (effectiveSpan < (end - start)) {
                (rawLocalP * ((end - start).toFloat() / effectiveSpan)).coerceIn(0f, 1f)
            } else rawLocalP

            var kOffX = 0f
            var kOffY = 0f
            var kScaleX = 1f
            var kScaleY = 1f
            var kRot = 0f
            var kOpacity = 1f

            val sortedKeys = layer.keyframes.sortedBy { it.timeFraction }
            if (sortedKeys.isNotEmpty()) {
                if (localP <= sortedKeys.first().timeFraction) {
                    val k = sortedKeys.first()
                    kOffX = k.offsetX; kOffY = k.offsetY
                    kScaleX = k.scaleX; kScaleY = k.scaleY
                    kRot = k.rotationDeg; kOpacity = k.opacity
                } else if (localP >= sortedKeys.last().timeFraction) {
                    val k = sortedKeys.last()
                    kOffX = k.offsetX; kOffY = k.offsetY
                    kScaleX = k.scaleX; kScaleY = k.scaleY
                    kRot = k.rotationDeg; kOpacity = k.opacity
                } else {
                    var prev = sortedKeys.first()
                    var next = sortedKeys.last()
                    for (i in 0 until sortedKeys.lastIndex) {
                        if (localP >= sortedKeys[i].timeFraction && localP <= sortedKeys[i + 1].timeFraction) {
                            prev = sortedKeys[i]
                            next = sortedKeys[i + 1]
                            break
                        }
                    }
                    val segSpan = (next.timeFraction - prev.timeFraction).coerceAtLeast(0.0001f)
                    val segT = MotionEffectsRenderer.applyEasing((localP - prev.timeFraction) / segSpan, next.easing)
                    kOffX = prev.offsetX + (next.offsetX - prev.offsetX) * segT
                    kOffY = prev.offsetY + (next.offsetY - prev.offsetY) * segT
                    kScaleX = prev.scaleX + (next.scaleX - prev.scaleX) * segT
                    kScaleY = prev.scaleY + (next.scaleY - prev.scaleY) * segT
                    kRot = prev.rotationDeg + (next.rotationDeg - prev.rotationDeg) * segT
                    kOpacity = prev.opacity + (next.opacity - prev.opacity) * segT
                }
            }

            var pathOffX = 0f
            var pathOffY = 0f
            val pathSpec = layer.motionPath
            if (pathSpec != null && pathSpec.enabled) {
                val u = 1f - localP
                pathOffX = 2f * u * localP * pathSpec.controlX + localP * localP * pathSpec.endX
                pathOffY = 2f * u * localP * pathSpec.controlY + localP * localP * pathSpec.endY
            }

            return EvaluatedLayerState(
                isActive = true,
                localProgress = localP,
                offsetX = layer.offsetX + kOffX + pathOffX,
                offsetY = layer.offsetY + kOffY + pathOffY,
                scaleX = (layer.scale * layer.scaleX * kScaleX).coerceIn(0.15f, 4.5f),
                scaleY = (layer.scale * layer.scaleY * kScaleY).coerceIn(0.15f, 4.5f),
                rotationDeg = layer.rotationDeg + kRot,
                opacity = (layer.opacity * kOpacity).coerceIn(0f, 1f)
            )
        }
    }

    /**
     * Master entry point for interactive preview scrubbing & MediaCodec rendering by timeline timestamp.
     */
    fun renderCompositionAtMs(
        canvas: Canvas,
        width: Int,
        height: Int,
        bundle: MotionProjectBundle,
        timelineMs: Long,
        isDraftPreview: Boolean = true
    ) {
        val scenes = bundle.scenes
        if (scenes.isEmpty()) {
            canvas.drawColor(parseHexSafe(bundle.creativeDirection.paletteBgHex, Color.parseColor("#050B14")))
            return
        }

        val clampedMs = timelineMs.coerceAtLeast(0L)
        var currentIdx = 0
        for (i in scenes.indices) {
            if (clampedMs >= scenes[i].startMs) currentIdx = i else break
        }
        val scene = scenes[currentIdx]
        val nextScene = scenes.getOrNull(currentIdx + 1)
        val elapsed = (clampedMs - scene.startMs).coerceIn(0L, scene.durationMs.coerceAtLeast(1L))
        val progress = (elapsed.toFloat() / scene.durationMs.coerceAtLeast(1L)).coerceIn(0f, 1f)

        renderSceneFrame(
            canvas = canvas,
            width = width,
            height = height,
            scene = scene,
            nextScene = nextScene,
            sceneProgress = progress,
            theme = bundle.metadata.visualTheme,
            direction = bundle.creativeDirection,
            isPortrait = height > width,
            isDraftPreview = isDraftPreview,
            bundle = bundle
        )
    }

    fun renderSceneFrame(
        canvas: Canvas,
        width: Int,
        height: Int,
        scene: StoryboardScene,
        nextScene: StoryboardScene?,
        sceneProgress: Float,
        theme: MotionVisualTheme,
        direction: CreativeDirection?,
        isPortrait: Boolean,
        isDraftPreview: Boolean,
        bundle: MotionProjectBundle? = null
    ) {
        val w = width.toFloat()
        val h = height.toFloat()

        val pCol = parseHexSafe(scene.palettePrimaryHex ?: direction?.palettePrimaryHex, Color.parseColor(theme.primaryColorHex))
        val sCol = parseHexSafe(scene.paletteSecondaryHex ?: direction?.paletteSecondaryHex, Color.parseColor(theme.secondaryColorHex))
        val aCol = parseHexSafe(scene.paletteAccentHex ?: direction?.paletteAccentHex, Color.parseColor("#F59E0B"))
        val bgCol = parseHexSafe(scene.paletteBgHex ?: direction?.paletteBgHex, Color.parseColor(theme.bgHex))

        val sceneElapsedMs = (sceneProgress * scene.durationMs.coerceAtLeast(1L)).toLong()
        val trackVisMap = bundle?.tracks?.associate { it.trackType to it.visible }.orEmpty()

        val orderedLayers = if (scene.layers.isNotEmpty()) {
            scene.layers.sortedBy { it.zIndex }
        } else {
            listOf(
                TimelineLayer("def_bg", "Background", LayerType.BACKGROUND, zIndex = 0),
                TimelineLayer("def_pt", "Particles", LayerType.PARTICLES, zIndex = 1),
                TimelineLayer("def_med", "Media", LayerType.MEDIA_ASSET, zIndex = 2),
                TimelineLayer("def_hud", "HUD", LayerType.VECTOR_HUD, zIndex = 3),
                TimelineLayer("def_txt", "Typography", LayerType.TYPOGRAPHY, zIndex = 4),
                TimelineLayer("def_vfx", "VFX", LayerType.VFX_OVERLAY, zIndex = 5),
                TimelineLayer("def_cap", "Captions", LayerType.CAPTIONS, zIndex = 6)
            )
        }

        // Camera 2.5D & Pan/Zoom + Shake space for non-screen-space layers
        canvas.save()
        applyCameraMotion(canvas, w, h, scene.cameraMotion, sceneProgress, scene.shakeIntensity)

        var backgroundRendered = false
        for (layer in orderedLayers) {
            if (layer.layerType == LayerType.VFX_OVERLAY || layer.layerType == LayerType.CAPTIONS) continue
            val state = evaluateLayerState(
                layer = layer,
                sceneElapsedMs = sceneElapsedMs,
                sceneDurationMs = scene.durationMs,
                trackVisible = trackVisMap[layer.trackType] ?: true
            )
            if (!state.isActive) {
                if (layer.layerType == LayerType.BACKGROUND && !backgroundRendered) {
                    canvas.drawColor(bgCol)
                    backgroundRendered = true
                }
                continue
            }

            val saveCount = canvas.save()
            applyLayerTransformsAndEffects(canvas, w, h, layer, state)

            when (layer.layerType) {
                LayerType.BACKGROUND -> {
                    backgroundRendered = true
                    val srcVideoPath = bundle?.metadata?.sourceVideoPath
                    if (scene.useSourceVideoBackground && !srcVideoPath.isNullOrBlank()) {
                        val videoTimeMs = scene.sourceVideoStartMs + sceneElapsedMs
                        val videoBmp = loadVideoFrameBitmap(srcVideoPath, videoTimeMs, width, height)
                        if (videoBmp != null) {
                            drawBitmapCoverWithColor(canvas, videoBmp, w, h, layer.colorCorrection, state.opacity)
                        } else {
                            drawAnimatedBackground(canvas, w, h, state.localProgress, bgCol, pCol, sCol, aCol)
                        }
                    } else {
                        drawAnimatedBackground(canvas, w, h, state.localProgress, bgCol, pCol, sCol, aCol)
                    }
                }
                LayerType.PARTICLES -> {
                    MotionEffectsRenderer.drawParticles(
                        canvas = canvas,
                        w = w,
                        h = h,
                        preset = scene.particlePreset,
                        progress = state.localProgress,
                        pCol = pCol,
                        sCol = sCol,
                        aCol = aCol,
                        opacity = state.opacity
                    )
                }
                LayerType.MEDIA_ASSET -> {
                    val customPath = layer.mediaFilePath ?: scene.mediaAssetPath
                    drawVisualOrMediaShowcase(
                        canvas = canvas,
                        w = w,
                        h = h,
                        scene = scene,
                        progress = state.localProgress,
                        pCol = pCol,
                        sCol = sCol,
                        aCol = aCol,
                        opacity = state.opacity,
                        isPortrait = isPortrait,
                        isAppPromo = direction?.isAppPromotionMode == true,
                        isDraftPreview = isDraftPreview,
                        overrideMediaPath = customPath,
                        sceneElapsedMs = sceneElapsedMs,
                        colorCorrection = layer.colorCorrection
                    )
                }
                LayerType.VECTOR_HUD -> {
                    MotionEffectsRenderer.drawVectorOverlay(
                        canvas = canvas,
                        w = w,
                        h = h,
                        overlay = scene.vectorOverlay,
                        progress = state.localProgress,
                        pCol = pCol,
                        sCol = sCol,
                        aCol = aCol,
                        opacity = state.opacity
                    )
                }
                LayerType.TYPOGRAPHY -> {
                    drawKineticTypography(
                        canvas = canvas,
                        w = w,
                        h = h,
                        scene = scene,
                        progress = state.localProgress,
                        pCol = pCol,
                        aCol = aCol,
                        opacity = state.opacity,
                        isPortrait = isPortrait,
                        overrideHeadline = layer.textContent
                    )
                }
                else -> {}
            }

            if (layer.vfxPresetIds.isNotEmpty() && layer.layerType != LayerType.BACKGROUND) {
                MotionEffectsRenderer.drawVfxPresets(canvas, w, h, layer.vfxPresetIds, state.localProgress, pCol, sCol, aCol)
            }
            canvas.restoreToCount(saveCount)
        }

        if (!backgroundRendered) {
            // Safety fallback so black frames never occur if user deleted background layer
            drawAnimatedBackground(canvas, w, h, sceneProgress, bgCol, pCol, sCol, aCol)
        }

        canvas.restore()

        // Screen-space VFX layers (post-processing + 140 preset VFX)
        val vfxLayers = orderedLayers.filter { it.layerType == LayerType.VFX_OVERLAY }
        for (vfxLayer in vfxLayers) {
            val state = evaluateLayerState(vfxLayer, sceneElapsedMs, scene.durationMs, trackVisMap[vfxLayer.trackType] ?: true)
            if (state.isActive) {
                MotionEffectsRenderer.drawVfxPostProcessing(canvas, w, h, scene.vfxEffects, state.localProgress, pCol, aCol)
                val combinedPresetIds = (scene.vfxPresetIds + vfxLayer.vfxPresetIds).distinct()
                MotionEffectsRenderer.drawVfxPresets(canvas, w, h, combinedPresetIds, state.localProgress, pCol, sCol, aCol)
            }
        }
        if (vfxLayers.isEmpty()) {
            MotionEffectsRenderer.drawVfxPostProcessing(canvas, w, h, scene.vfxEffects, sceneProgress, pCol, aCol)
            MotionEffectsRenderer.drawVfxPresets(canvas, w, h, scene.vfxPresetIds, sceneProgress, pCol, sCol, aCol)
        }

        // Kinetic Subtitles / Captions (screen-space)
        val captionLayers = orderedLayers.filter { it.layerType == LayerType.CAPTIONS }
        val captionActive = captionLayers.isEmpty() || captionLayers.any {
            evaluateLayerState(it, sceneElapsedMs, scene.durationMs, trackVisMap[it.trackType] ?: true).isActive
        }
        if (scene.showCaptions && captionActive) {
            drawCaptions(canvas, w, h, scene, sceneProgress, pCol, isPortrait)
        }

        // 15-Transition Outgoing Overlay near end of scene
        val transDurFrac = (scene.transitionSpec.durationMs.toFloat() / scene.durationMs.coerceAtLeast(1000L)).coerceIn(0.08f, 0.28f)
        val transThreshold = 1f - transDurFrac
        if (sceneProgress > transThreshold && nextScene != null) {
            val transProgress = ((sceneProgress - transThreshold) / transDurFrac).coerceIn(0f, 1f)
            MotionEffectsRenderer.drawTransition15(
                canvas = canvas,
                w = w,
                h = h,
                spec = scene.transitionSpec,
                rawProgress = transProgress,
                bgCol = bgCol,
                pCol = pCol,
                aCol = aCol
            )
        }
    }

    private fun applyLayerTransformsAndEffects(
        canvas: Canvas,
        w: Float,
        h: Float,
        layer: TimelineLayer,
        state: EvaluatedLayerState
    ) {
        val anchorPxX = w * layer.anchorX.coerceIn(0f, 1f)
        val anchorPxY = h * layer.anchorY.coerceIn(0f, 1f)
        if (state.offsetX != 0f || state.offsetY != 0f) {
            canvas.translate(state.offsetX * w, state.offsetY * h)
        }
        if (state.rotationDeg != 0f) {
            canvas.rotate(state.rotationDeg, anchorPxX, anchorPxY)
        }
        if (state.scaleX != 1f || state.scaleY != 1f) {
            canvas.scale(state.scaleX, state.scaleY, anchorPxX, anchorPxY)
        }
        if (layer.cropLeft > 0f || layer.cropTop > 0f || layer.cropRight < 1f || layer.cropBottom < 1f) {
            canvas.clipRect(
                layer.cropLeft.coerceIn(0f, 0.9f) * w,
                layer.cropTop.coerceIn(0f, 0.9f) * h,
                layer.cropRight.coerceIn(0.1f, 1f) * w,
                layer.cropBottom.coerceIn(0.1f, 1f) * h
            )
        }
        MotionEffectsRenderer.buildMaskClipPath(w, h, layer.maskSpec)?.let { maskPath ->
            canvas.clipPath(maskPath)
        }
    }

    private fun applyCameraMotion(
        canvas: Canvas,
        w: Float,
        h: Float,
        motion: CameraMotionType,
        progress: Float,
        shakeIntensity: Float = 0f
    ) {
        val cx = w / 2f
        val cy = h / 2f
        val eased = MotionEffectsRenderer.applyEasing(progress, EasingType.EASE_IN_OUT)
        val (shakeX, shakeY) = computeCameraShakeOffset(shakeIntensity, progress, w, h)
        if (shakeX != 0f || shakeY != 0f) {
            canvas.translate(shakeX, shakeY)
        }

        when (motion) {
            CameraMotionType.ZOOM_IN -> {
                val scale = 1.0f + 0.14f * eased
                canvas.scale(scale, scale, cx, cy)
            }
            CameraMotionType.ZOOM_OUT -> {
                val scale = 1.14f - 0.14f * eased
                canvas.scale(scale, scale, cx, cy)
            }
            CameraMotionType.PAN_RIGHT -> {
                val dx = -w * 0.045f * (eased - 0.5f)
                canvas.translate(dx, 0f)
                canvas.scale(1.06f, 1.06f, cx, cy)
            }
            CameraMotionType.PAN_LEFT -> {
                val dx = w * 0.045f * (eased - 0.5f)
                canvas.translate(dx, 0f)
                canvas.scale(1.06f, 1.06f, cx, cy)
            }
            CameraMotionType.PARALLAX -> {
                val angle = sin(progress * Math.PI.toFloat()) * 1.6f
                canvas.rotate(angle, cx, cy)
                val scale = 1.03f + 0.045f * sin(progress * Math.PI.toFloat())
                canvas.scale(scale, scale, cx, cy)
            }
            CameraMotionType.PULSE -> {
                val pulse = sin(progress * Math.PI.toFloat() * 2f) * 0.035f
                canvas.scale(1.03f + pulse, 1.03f + pulse, cx, cy)
            }
            CameraMotionType.TILT_2_5D_LEFT, CameraMotionType.TILT_2_5D_RIGHT -> {
                val dir = if (motion == CameraMotionType.TILT_2_5D_LEFT) -1f else 1f
                camera25D.save()
                camera25D.rotateY(dir * (5.5f * (eased - 0.5f)))
                camera25D.rotateX(2.5f * sin(progress * Math.PI.toFloat()))
                camera25D.getMatrix(cameraMatrix)
                camera25D.restore()
                cameraMatrix.preTranslate(-cx, -cy)
                cameraMatrix.postTranslate(cx, cy)
                canvas.concat(cameraMatrix)
                canvas.scale(1.05f, 1.05f, cx, cy)
            }
            CameraMotionType.PUSH_IN_DRAMATIC -> {
                val scale = 1.0f + 0.22f * (eased * eased)
                canvas.scale(scale, scale, cx, cy)
            }
            CameraMotionType.ORBIT_DRIFT -> {
                val ox = cos(progress * Math.PI.toFloat() * 2f) * w * 0.02f
                val oy = sin(progress * Math.PI.toFloat() * 2f) * h * 0.015f
                canvas.translate(ox, oy)
                canvas.scale(1.06f, 1.06f, cx, cy)
            }
            CameraMotionType.STATIC -> {}
        }
    }

    private fun drawAnimatedBackground(
        canvas: Canvas,
        w: Float,
        h: Float,
        progress: Float,
        bgCol: Int,
        pCol: Int,
        sCol: Int,
        aCol: Int
    ) {
        val shiftX = sin(progress * Math.PI.toFloat() * 2f) * (w * 0.22f)
        val midCol = Color.rgb(
            (Color.red(bgCol) + (Color.red(pCol) / 7)).coerceAtMost(255),
            (Color.green(bgCol) + (Color.green(pCol) / 7)).coerceAtMost(255),
            (Color.blue(bgCol) + (Color.blue(sCol) / 6)).coerceAtMost(255)
        )
        bgPaint.shader = LinearGradient(
            shiftX, 0f, w - shiftX, h,
            intArrayOf(bgCol, midCol, bgCol),
            null,
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h, bgPaint)

        // Primary ambient orb
        val glowRadius = max(w, h) * 0.55f
        val glowX = w * 0.78f + cos(progress * Math.PI.toFloat() * 2f) * (w * 0.1f)
        val glowY = h * 0.24f + sin(progress * Math.PI.toFloat() * 2f) * (h * 0.08f)
        glowPaint.shader = RadialGradient(
            glowX, glowY, glowRadius,
            intArrayOf(
                Color.argb(85, Color.red(pCol), Color.green(pCol), Color.blue(pCol)),
                Color.argb(32, Color.red(sCol), Color.green(sCol), Color.blue(sCol)),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(glowX, glowY, glowRadius, glowPaint)

        // Accent secondary orb
        val rad2 = RadialGradient(
            w * 0.16f, h * 0.82f, max(w, h) * 0.45f,
            intArrayOf(Color.argb(60, Color.red(aCol), Color.green(aCol), Color.blue(aCol)), Color.TRANSPARENT),
            null,
            Shader.TileMode.CLAMP
        )
        glowPaint.shader = rad2
        canvas.drawCircle(w * 0.16f, h * 0.82f, max(w, h) * 0.45f, glowPaint)
    }

    private fun drawVisualOrMediaShowcase(
        canvas: Canvas,
        w: Float,
        h: Float,
        scene: StoryboardScene,
        progress: Float,
        pCol: Int,
        sCol: Int,
        aCol: Int,
        opacity: Float,
        isPortrait: Boolean,
        isAppPromo: Boolean,
        isDraftPreview: Boolean,
        overrideMediaPath: String? = scene.mediaAssetPath,
        sceneElapsedMs: Long = (progress * scene.durationMs.coerceAtLeast(1L)).toLong(),
        colorCorrection: ColorCorrectionSpec = ColorCorrectionSpec()
    ) {
        val floatY = sin(progress * Math.PI.toFloat() * 2f) * (h * 0.009f)
        val springEnter = MotionEffectsRenderer.applyEasing((progress / 0.22f).coerceIn(0f, 1f), EasingType.SPRING_OVERSHOOT)
        val entryShiftY = (1f - springEnter) * (h * 0.035f)
        val entryScale = (0.92f + 0.08f * springEnter).coerceIn(0.85f, 1.06f)

        val secondaryPath = scene.secondaryMediaPaths.firstOrNull { File(it).exists() }
        val loadedSecondary = secondaryPath?.let { loadMediaOrVideoBitmap(it, sceneElapsedMs, (w * 0.35f).toInt(), (h * 0.30f).toInt()) }
        val loadedPrimary = (overrideMediaPath ?: scene.mediaAssetPath)?.let {
            loadMediaOrVideoBitmap(it, sceneElapsedMs, (w * 0.65f).toInt(), (h * 0.48f).toInt())
        }

        if (loadedPrimary == null && loadedSecondary == null) return

        val useSideBySideSplit = loadedSecondary != null && !isPortrait &&
            (scene.visualLayoutStyle == VisualLayoutStyle.SPLIT_COMPARISON || scene.sceneIndex % 2 == 1)

        val cardWidth = when {
            useSideBySideSplit -> w * 0.42f
            isPortrait -> w * 0.80f
            else -> w * 0.50f
        }
        val cardHeight = if (isPortrait) h * 0.34f else h * 0.44f
        val cardLeft = if (useSideBySideSplit) {
            w * 0.09f
        } else {
            (w - cardWidth) / 2f
        }
        val cardTop = (if (isPortrait) h * 0.19f else h * 0.15f) + floatY + entryShiftY
        val corner = if (isAppPromo) 36f else 26f

        if (loadedPrimary != null) {
            canvas.save()
            canvas.scale(entryScale, entryScale, cardLeft + cardWidth / 2f, cardTop + cardHeight / 2f)

            reusableRect.set(cardLeft, cardTop, cardLeft + cardWidth, cardTop + cardHeight)

            // Frosted glass frame wrapping verified AI/user media
            cardPaint.color = Color.argb((178 * opacity).toInt(), 12, 19, 36)
            canvas.drawRoundRect(reusableRect, corner, corner, cardPaint)

            drawBitmapInsideRoundedSlot(
                canvas = canvas,
                bitmap = loadedPrimary,
                slotRect = reusableRect,
                corner = corner,
                progress = progress,
                sceneIndex = scene.sceneIndex,
                opacity = opacity,
                colorCorrection = colorCorrection
            )

            // Luminous gradient border with continuous sheen angle shift
            cardStrokePaint.shader = LinearGradient(
                cardLeft + cardWidth * progress * 0.4f,
                cardTop,
                cardLeft + cardWidth,
                cardTop + cardHeight,
                intArrayOf(pCol, sCol, aCol),
                floatArrayOf(0f, 0.5f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawRoundRect(reusableRect, corner, corner, cardStrokePaint)

            // Live scene timeline progress hairline along bottom edge of card
            val barMargin = 20f
            val barFillEnd = (cardLeft + barMargin) + ((cardWidth - barMargin * 2f) * progress.coerceIn(0f, 1f))
            val progressBarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = aCol
                strokeWidth = 4f
                strokeCap = Paint.Cap.ROUND
            }
            canvas.drawLine(cardLeft + barMargin, reusableRect.bottom - 8f, barFillEnd, reusableRect.bottom - 8f, progressBarPaint)

            // Section badge pill at top of showcase card
            val badgeW = min(cardWidth * 0.44f, 170f)
            val badgeH = max(24f, min(w, h) * 0.036f)
            val bx = reusableRect.centerX()
            val badgeRect = RectF(bx - badgeW / 2f, cardTop + 14f, bx + badgeW / 2f, cardTop + 14f + badgeH)
            val badgeFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(165, Color.red(bgCol(pCol)), Color.green(bgCol(pCol)), Color.blue(bgCol(pCol)))
            }
            canvas.drawRoundRect(badgeRect, badgeH / 2f, badgeH / 2f, badgeFill)
            val badgeTxt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = pCol
                textSize = (badgeH * 0.50f).coerceIn(11f, 18f)
                textAlign = Paint.Align.CENTER
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            }
            canvas.drawText(scene.sectionType, bx, badgeRect.centerY() + badgeTxt.textSize * 0.35f, badgeTxt)

            canvas.restore()
        }

        // Secondary Asset Composition: Side-by-side split panel OR kinetic floating PiP card
        if (loadedSecondary != null) {
            val secEnter = MotionEffectsRenderer.applyEasing(((progress - 0.08f) / 0.25f).coerceIn(0f, 1f), EasingType.SPRING_OVERSHOOT)
            val secRect = if (useSideBySideSplit) {
                val secW = w * 0.36f
                val secH = cardHeight * 0.88f
                val secLeft = w * 0.55f + (1f - secEnter) * (w * 0.06f)
                val secTop = cardTop + (cardHeight - secH) / 2f - floatY * 1.3f
                RectF(secLeft, secTop, secLeft + secW, secTop + secH)
            } else {
                val pipW = if (isPortrait) w * 0.34f else w * 0.21f
                val pipH = if (isPortrait) h * 0.14f else h * 0.21f
                val pipLeft = cardLeft + cardWidth - pipW * 0.82f + (1f - secEnter) * 28f
                val pipTop = cardTop + cardHeight - pipH * 0.78f - floatY * 1.4f
                RectF(pipLeft, pipTop, pipLeft + pipW, pipTop + pipH)
            }

            canvas.save()
            val secCorner = if (useSideBySideSplit) 24f else 18f
            cardPaint.color = Color.argb((210 * opacity).toInt(), 8, 13, 28)
            canvas.drawRoundRect(secRect, secCorner, secCorner, cardPaint)
            drawBitmapInsideRoundedSlot(
                canvas = canvas,
                bitmap = loadedSecondary,
                slotRect = secRect,
                corner = secCorner,
                progress = progress,
                sceneIndex = scene.sceneIndex + 1,
                opacity = opacity,
                colorCorrection = colorCorrection
            )
            cardStrokePaint.shader = LinearGradient(
                secRect.left, secRect.top, secRect.right, secRect.bottom,
                intArrayOf(aCol, pCol),
                null,
                Shader.TileMode.CLAMP
            )
            canvas.drawRoundRect(secRect, secCorner, secCorner, cardStrokePaint)
            canvas.restore()
        }
    }

    private fun drawBitmapInsideRoundedSlot(
        canvas: Canvas,
        bitmap: Bitmap,
        slotRect: RectF,
        corner: Float,
        progress: Float,
        sceneIndex: Int,
        opacity: Float,
        colorCorrection: ColorCorrectionSpec = ColorCorrectionSpec()
    ) {
        canvas.save()
        val clipPath = Path().apply { addRoundRect(slotRect, corner, corner, Path.Direction.CW) }
        canvas.clipPath(clipPath)

        val smart = computeSmartBitmapLayout(
            bmpW = bitmap.width.toFloat(),
            bmpH = bitmap.height.toFloat(),
            slotLeft = slotRect.left,
            slotTop = slotRect.top,
            slotW = slotRect.width(),
            slotH = slotRect.height(),
            progress = progress,
            sceneIndex = sceneIndex
        )
        srcRect.set(0, 0, bitmap.width, bitmap.height)
        bitmapPaint.colorFilter = MotionEffectsRenderer.buildColorCorrectionFilter(colorCorrection)
        bitmapPaint.alpha = (255 * opacity).toInt()
        canvas.drawBitmap(bitmap, srcRect, RectF(smart.left, smart.top, smart.right, smart.bottom), bitmapPaint)
        bitmapPaint.colorFilter = null
        canvas.restore()
    }

    private fun drawBitmapCoverWithColor(
        canvas: Canvas,
        bitmap: Bitmap,
        w: Float,
        h: Float,
        cc: ColorCorrectionSpec,
        opacity: Float
    ) {
        val bmpW = bitmap.width.toFloat().coerceAtLeast(1f)
        val bmpH = bitmap.height.toFloat().coerceAtLeast(1f)
        val scale = max(w / bmpW, h / bmpH)
        val drawW = bmpW * scale
        val drawH = bmpH * scale
        val left = (w - drawW) / 2f
        val top = (h - drawH) / 2f
        srcRect.set(0, 0, bitmap.width, bitmap.height)
        bitmapPaint.colorFilter = MotionEffectsRenderer.buildColorCorrectionFilter(cc)
        bitmapPaint.alpha = (255 * opacity).toInt()
        canvas.drawBitmap(bitmap, srcRect, RectF(left, top, left + drawW, top + drawH), bitmapPaint)
        bitmapPaint.colorFilter = null
    }

    private fun bgCol(accent: Int): Int = Color.rgb(
        (Color.red(accent) * 0.2f).toInt(),
        (Color.green(accent) * 0.2f).toInt(),
        (Color.blue(accent) * 0.25f).toInt()
    )

    private fun drawKineticTypography(
        canvas: Canvas,
        w: Float,
        h: Float,
        scene: StoryboardScene,
        progress: Float,
        pCol: Int,
        aCol: Int,
        opacity: Float,
        isPortrait: Boolean,
        overrideHeadline: String? = null
    ) {
        val baseTitleSize = if (isPortrait) w * 0.056f else w * 0.036f
        val baseSubSize = if (isPortrait) w * 0.030f else w * 0.020f
        titlePaint.textSize = baseTitleSize.coerceIn(22f, 96f)
        subtextPaint.textSize = baseSubSize.coerceIn(14f, 48f)

        val driftY = sin(progress * Math.PI.toFloat() * 1.5f) * (h * 0.005f)
        val titleY = (if (isPortrait) h * 0.62f else h * 0.70f) + driftY
        val subtextY = titleY + titlePaint.textSize * 1.15f
        val entrance = MotionEffectsRenderer.applyEasing((progress / 0.26f).coerceIn(0f, 1f), EasingType.SPRING_OVERSHOOT)
        val subEntrance = MotionEffectsRenderer.applyEasing(((progress - 0.10f) / 0.28f).coerceIn(0f, 1f), EasingType.EASE_IN_OUT)
        val baseAlpha = (entrance.coerceIn(0f, 1f) * 255 * opacity).toInt()
        val subAlpha = (subEntrance.coerceIn(0f, 1f) * 255 * opacity).toInt()

        val headline = overrideHeadline?.takeIf { it.isNotBlank() } ?: scene.onScreenHeadline
        var displayedHeadline = headline
        var offsetX = 0f
        var offsetY = (1f - entrance) * (h * 0.03f)
        titlePaint.letterSpacing = 0f

        when (scene.textAnimationStyle) {
            TextAnimationStyle.LETTER_BY_LETTER -> {
                val chars = ((progress / 0.40f).coerceIn(0f, 1f) * headline.length).toInt().coerceIn(0, headline.length)
                displayedHeadline = headline.substring(0, chars)
            }
            TextAnimationStyle.TYPEWRITER -> {
                val chars = ((progress / 0.45f).coerceIn(0f, 1f) * headline.length).toInt().coerceIn(0, headline.length)
                val cursor = if (((progress * 10).toInt() % 2) == 0 && chars < headline.length) "_" else ""
                displayedHeadline = headline.substring(0, chars) + cursor
            }
            TextAnimationStyle.WORD_REVEAL -> {
                val words = headline.split(" ")
                val count = ((progress / 0.40f).coerceIn(0f, 1f) * words.size).toInt().coerceIn(1, words.size)
                displayedHeadline = words.take(count).joinToString(" ")
            }
            TextAnimationStyle.TRACKING_EXPAND -> {
                titlePaint.letterSpacing = (1f - entrance.coerceIn(0f, 1f)) * 0.25f + 0.02f
            }
            TextAnimationStyle.EXTRUDED_3D -> {
                titlePaint.color = Color.argb((160 * opacity).toInt(), Color.red(pCol), Color.green(pCol), Color.blue(pCol))
                canvas.drawText(headline, w / 2f + 4f, titleY + offsetY + 4f, titlePaint)
            }
            TextAnimationStyle.GLITCH_DECODE -> {
                if (progress < 0.22f) {
                    offsetX = (sin(progress * 90f) * 10f)
                    titlePaint.color = Color.argb(140, Color.red(aCol), Color.green(aCol), Color.blue(aCol))
                    canvas.drawText(headline, w / 2f - offsetX, titleY, titlePaint)
                }
            }
            TextAnimationStyle.MASK_SLIDE -> {
                offsetY = (1f - entrance) * (h * 0.05f)
            }
            TextAnimationStyle.KINETIC_POP -> {
                // Smooth breathing scale handled via gentle micro-motion
            }
        }

        titlePaint.color = Color.WHITE
        titlePaint.alpha = baseAlpha
        subtextPaint.color = Color.parseColor("#CBD5E1")
        subtextPaint.alpha = subAlpha

        canvas.drawText(displayedHeadline, w / 2f + offsetX, titleY + offsetY, titlePaint)
        canvas.drawText(scene.onScreenSubtext, w / 2f, subtextY + offsetY + (1f - subEntrance) * 12f, subtextPaint)

        // Kinetic underline accent sweep keeping continuous motion across scene speech
        val lineSpan = (min(titlePaint.measureText(headline.ifBlank { "MOTION" }), w * 0.58f) * 0.65f) * (0.25f + 0.75f * progress)
        val lineY = titleY + offsetY + 12f
        val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = aCol
            alpha = baseAlpha
            strokeWidth = 3.5f
            strokeCap = Paint.Cap.ROUND
        }
        canvas.drawLine(w / 2f - lineSpan, lineY, w / 2f + lineSpan, lineY, linePaint)
    }

    private fun drawCaptions(
        canvas: Canvas,
        w: Float,
        h: Float,
        scene: StoryboardScene,
        progress: Float,
        pCol: Int,
        isPortrait: Boolean
    ) {
        val fullText = scene.voiceoverText
        if (fullText.isBlank()) return
        val words = fullText.split(" ").filter { it.isNotBlank() }
        if (words.isEmpty()) return

        val currentWordIdx = (progress * words.size).toInt().coerceIn(0, words.size - 1)
        val visibleWords = words.take((currentWordIdx + 3).coerceAtMost(words.size)).takeLast(7).joinToString(" ")

        captionPaint.textSize = (if (isPortrait) w * 0.032f else w * 0.022f).coerceIn(16f, 48f)
        val captionY = if (isPortrait) h * 0.89f else h * 0.91f
        val textWidth = captionPaint.measureText(visibleWords) + captionPaint.textSize * 2.2f
        val pillH = captionPaint.textSize * 2.1f
        val pillRect = RectF((w - textWidth) / 2f, captionY - pillH * 0.72f, (w + textWidth) / 2f, captionY + pillH * 0.28f)

        val pillBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(205, 3, 7, 18) }
        val pillStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(115, Color.red(pCol), Color.green(pCol), Color.blue(pCol))
            style = Paint.Style.STROKE
            strokeWidth = 2.5f
        }
        canvas.drawRoundRect(pillRect, pillH / 2f, pillH / 2f, pillBg)
        canvas.drawRoundRect(pillRect, pillH / 2f, pillH / 2f, pillStroke)

        captionPaint.color = Color.parseColor("#F8FAFC")
        canvas.drawText(visibleWords, w / 2f, captionY, captionPaint)
    }

    private fun loadMediaOrVideoBitmap(path: String, timeMs: Long, reqW: Int, reqH: Int): Bitmap? {
        val lower = path.lowercase()
        if (lower.endsWith(".mp4") || lower.endsWith(".mov") || lower.endsWith(".webm") || lower.endsWith(".mkv")) {
            return loadVideoFrameBitmap(path, timeMs, reqW, reqH)
        }
        return loadScaledBitmap(path, reqW, reqH)
    }

    private fun loadVideoFrameBitmap(path: String, timeMs: Long, reqW: Int, reqH: Int): Bitmap? {
        val bucketMs = (timeMs.coerceAtLeast(0L) / 200L) * 200L
        val key = "v_${path}_${bucketMs}_${reqW}x${reqH}"
        bitmapCache.get(key)?.let { if (!it.isRecycled) return it }
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(path)
            val raw = retriever.getFrameAtTime(bucketMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: retriever.getFrameAtTime(0L)
                ?: return null
            val scaled = if (raw.width > reqW * 1.5f || raw.height > reqH * 1.5f) {
                val aspect = raw.width.toFloat() / raw.height.coerceAtLeast(1)
                val targetW = reqW.coerceAtLeast(160)
                val targetH = (targetW / aspect).toInt().coerceAtLeast(120)
                Bitmap.createScaledBitmap(raw, targetW, targetH, true).also {
                    if (it !== raw) raw.recycle()
                }
            } else {
                raw
            }
            bitmapCache.put(key, scaled)
            scaled
        } catch (_: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun loadScaledBitmap(path: String, reqW: Int, reqH: Int): Bitmap? {
        val key = "${path}_${reqW}x${reqH}"
        bitmapCache.get(key)?.let { if (!it.isRecycled) return it }
        return try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, opts)
            if (opts.outWidth <= 0 || opts.outHeight <= 0) return null
            var inSample = 1
            while ((opts.outWidth / inSample) > reqW * 2 && (opts.outHeight / inSample) > reqH * 2) {
                inSample *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = inSample }
            val bmp = BitmapFactory.decodeFile(path, decodeOpts) ?: return null
            bitmapCache.put(key, bmp)
            bmp
        } catch (_: Exception) {
            null
        }
    }

    private fun parseHexSafe(hex: String?, fallback: Int): Int {
        if (hex.isNullOrBlank()) return fallback
        return try {
            Color.parseColor(hex.trim())
        } catch (_: Exception) {
            fallback
        }
    }
}
