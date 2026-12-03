package com.jarvis.assistant.ui.video

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.media.MediaPlayer
import android.util.AttributeSet
import android.view.Choreographer
import android.view.MotionEvent
import android.view.View
import com.jarvis.assistant.automation.video.motion.MotionGraphicsEngine
import com.jarvis.assistant.automation.video.motion.MotionProjectBundle
import com.jarvis.assistant.automation.video.motion.VideoAspectRatio
import java.io.File
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.roundToLong

/**
 * Interactive Hardware-Accelerated Preview Viewport for JARVIS Motion Graphics Studio.
 * Plays/scrubs live MotionProjectBundle timelines via Choreographer synchronized with master_mix.wav audio,
 * supports frame-by-frame stepping (-1f / +1f) and direct touch-interactive canvas transform handles.
 */
class MotionTimelinePreviewView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    interface PlaybackListener {
        fun onProgress(currentMs: Long, totalMs: Long, sceneIndex: Int, isPlaying: Boolean)
    }

    interface LayerTransformListener {
        fun onLayerTransformChanged(
            sceneId: String,
            layerId: String,
            offsetX: Float,
            offsetY: Float,
            scaleX: Float,
            scaleY: Float,
            rotationDeg: Float,
            finished: Boolean
        )
    }

    private var bundle: MotionProjectBundle? = null
    private var graphicsEngine: MotionGraphicsEngine? = null
    private var mediaPlayer: MediaPlayer? = null

    private var currentTimelineMs: Long = 0L
    private var totalDurationMs: Long = 4000L
    private var isPlaying: Boolean = false
    private var playbackSpeed: Float = 1.0f
    private var lastFrameNanos: Long = 0L

    private var interactiveEditingEnabled: Boolean = true
    private var selectedLayerId: String? = null
    private var lastDrawRect = RectF(0f, 0f, 100f, 100f)

    private enum class DragMode { NONE, MOVE, SCALE, ROTATE }
    private var dragMode = DragMode.NONE
    private var downX = 0f
    private var downY = 0f
    private var startOffsetX = 0f
    private var startOffsetY = 0f
    private var startScaleX = 1f
    private var startScaleY = 1f
    private var startRotationDeg = 0f
    private var startTouchAngleDeg = 0f
    private var startTouchDist = 1f

    var playbackListener: PlaybackListener? = null
    var layerTransformListener: LayerTransformListener? = null

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#1E293B")
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }
    private val selectionBoxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#38BDF8")
        style = Paint.Style.STROKE
        strokeWidth = 3f
        pathEffect = DashPathEffect(floatArrayOf(12f, 8f), 0f)
    }
    private val handleFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#0F172A")
        style = Paint.Style.FILL
    }
    private val handleStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#38BDF8")
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }
    private val rotateHandlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F59E0B")
        style = Paint.Style.FILL
    }

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!isPlaying) return
            val deltaMs = if (lastFrameNanos == 0L) 16L else ((frameTimeNanos - lastFrameNanos) / 1_000_000L).coerceIn(1L, 100L)
            lastFrameNanos = frameTimeNanos

            val nextMs = currentTimelineMs + (deltaMs * playbackSpeed).toLong()
            if (nextMs >= totalDurationMs) {
                currentTimelineMs = 0L
                seekAudioQuietly(0)
            } else {
                currentTimelineMs = nextMs
            }

            notifyListener()
            invalidate()
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    fun setBundle(newBundle: MotionProjectBundle?, engine: MotionGraphicsEngine) {
        val prevAudio = bundle?.metadata?.masterAudioPath
        val newAudio = newBundle?.metadata?.masterAudioPath
        this.bundle = newBundle
        this.graphicsEngine = engine
        this.totalDurationMs = newBundle?.scenes?.sumOf { it.durationMs }?.coerceAtLeast(1000L) ?: 4000L
        this.currentTimelineMs = currentTimelineMs.coerceIn(0L, totalDurationMs)

        if (prevAudio != newAudio) {
            prepareAudio(newAudio)
        }
        notifyListener()
        invalidate()
    }

    fun setInteractiveEditingEnabled(enabled: Boolean) {
        interactiveEditingEnabled = enabled
        invalidate()
    }

    fun setSelectedLayerId(layerId: String?) {
        selectedLayerId = layerId
        invalidate()
    }

    fun stepFrames(deltaFrames: Int, fps: Int = bundle?.metadata?.frameRate?.fps ?: 30) {
        pause()
        val frameMs = (1000.0 / fps.coerceIn(15, 60)).roundToLong().coerceAtLeast(16L)
        seekToMs(currentTimelineMs + deltaFrames * frameMs)
    }

    fun play() {
        if (bundle == null || bundle?.scenes.isNullOrEmpty()) return
        if (isPlaying) return
        isPlaying = true
        lastFrameNanos = 0L
        startAudioIfReady()
        Choreographer.getInstance().postFrameCallback(frameCallback)
        notifyListener()
        invalidate()
    }

    fun pause() {
        if (!isPlaying) return
        isPlaying = false
        Choreographer.getInstance().removeFrameCallback(frameCallback)
        runCatching { if (mediaPlayer?.isPlaying == true) mediaPlayer?.pause() }
        notifyListener()
        invalidate()
    }

    fun stop() {
        pause()
        currentTimelineMs = 0L
        seekAudioQuietly(0)
        notifyListener()
        invalidate()
    }

    fun seekToMs(ms: Long) {
        currentTimelineMs = ms.coerceIn(0L, totalDurationMs)
        seekAudioQuietly(currentTimelineMs.toInt())
        notifyListener()
        invalidate()
    }

    fun setPlaybackSpeed(speed: Float) {
        playbackSpeed = speed.coerceIn(0.5f, 2.0f)
        runCatching {
            val mp = mediaPlayer ?: return@runCatching
            mp.playbackParams = mp.playbackParams.setSpeed(playbackSpeed)
        }
    }

    fun isCurrentlyPlaying(): Boolean = isPlaying
    fun getCurrentTimelineMs(): Long = currentTimelineMs

    fun release() {
        pause()
        runCatching {
            mediaPlayer?.stop()
            mediaPlayer?.release()
        }
        mediaPlayer = null
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        release()
    }

    private fun activeSceneAndLayer(): Pair<com.jarvis.assistant.automation.video.motion.StoryboardScene, com.jarvis.assistant.automation.video.motion.TimelineLayer>? {
        val b = bundle ?: return null
        val scene = b.scenes.firstOrNull { currentTimelineMs >= it.startMs && currentTimelineMs <= it.endMs }
            ?: b.scenes.firstOrNull()
            ?: return null
        val layer = scene.layers.firstOrNull { it.layerId == selectedLayerId && !it.locked }
            ?: scene.layers.firstOrNull {
                !it.locked && it.visible && it.layerType != com.jarvis.assistant.automation.video.motion.LayerType.BACKGROUND
            }
            ?: scene.layers.firstOrNull()
            ?: return null
        return scene to layer
    }

    private fun computeLayerBox(layer: com.jarvis.assistant.automation.video.motion.TimelineLayer): RectF {
        val drawW = lastDrawRect.width().coerceAtLeast(100f)
        val drawH = lastDrawRect.height().coerceAtLeast(100f)
        val cx = lastDrawRect.centerX() + layer.offsetX * drawW
        val cy = lastDrawRect.centerY() + layer.offsetY * drawH
        val halfW = (drawW * 0.24f * layer.scaleX * layer.scale).coerceIn(drawW * 0.08f, drawW * 0.48f)
        val halfH = (drawH * 0.20f * layer.scaleY * layer.scale).coerceIn(drawH * 0.08f, drawH * 0.48f)
        return RectF(cx - halfW, cy - halfH, cx + halfW, cy + halfH)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(Color.parseColor("#020617"))

        val activeBundle = bundle ?: return
        val engine = graphicsEngine ?: return
        if (width <= 0 || height <= 0) return

        val targetRatio = when (activeBundle.metadata.aspectRatio) {
            VideoAspectRatio.RATIO_16_9 -> 16f / 9f
            VideoAspectRatio.RATIO_9_16 -> 9f / 16f
            VideoAspectRatio.RATIO_1_1 -> 1f
        }

        val viewW = width.toFloat()
        val viewH = height.toFloat()
        val viewRatio = viewW / viewH

        val drawW: Float
        val drawH: Float
        if (viewRatio > targetRatio) {
            drawH = viewH
            drawW = drawH * targetRatio
        } else {
            drawW = viewW
            drawH = drawW / targetRatio
        }

        val left = (viewW - drawW) / 2f
        val top = (viewH - drawH) / 2f
        lastDrawRect.set(left, top, left + drawW, top + drawH)

        canvas.save()
        canvas.translate(left, top)
        canvas.clipRect(0f, 0f, drawW, drawH)
        engine.renderCompositionAtMs(
            canvas = canvas,
            width = drawW.toInt().coerceAtLeast(120),
            height = drawH.toInt().coerceAtLeast(120),
            bundle = activeBundle,
            timelineMs = currentTimelineMs,
            isDraftPreview = true
        )
        canvas.restore()

        canvas.drawRect(left, top, left + drawW, top + drawH, borderPaint)

        // Draw interactive selection box & transform handles when paused
        if (interactiveEditingEnabled && !isPlaying) {
            val (_, layer) = activeSceneAndLayer() ?: return
            val box = computeLayerBox(layer)
            canvas.save()
            canvas.rotate(layer.rotationDeg, box.centerX(), box.centerY())
            canvas.drawRect(box, selectionBoxPaint)

            val hr = 11f
            val corners = listOf(
                box.left to box.top,
                box.right to box.top,
                box.left to box.bottom,
                box.right to box.bottom
            )
            for ((hx, hy) in corners) {
                canvas.drawCircle(hx, hy, hr, handleFillPaint)
                canvas.drawCircle(hx, hy, hr, handleStrokePaint)
            }
            val rotY = (box.top - 28f).coerceAtLeast(lastDrawRect.top + 8f)
            canvas.drawLine(box.centerX(), box.top, box.centerX(), rotY, selectionBoxPaint)
            canvas.drawCircle(box.centerX(), rotY, 10f, rotateHandlePaint)
            canvas.restore()
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!interactiveEditingEnabled || isPlaying) return super.onTouchEvent(event)
        val (scene, layer) = activeSceneAndLayer() ?: return super.onTouchEvent(event)
        val box = computeLayerBox(layer)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val rotY = (box.top - 28f).coerceAtLeast(lastDrawRect.top + 8f)
                val distRot = hypot(event.x - box.centerX(), event.y - rotY)
                val corners = listOf(box.left to box.top, box.right to box.top, box.left to box.bottom, box.right to box.bottom)
                val nearCorner = corners.any { (cx, cy) -> hypot(event.x - cx, event.y - cy) <= 32f }
                val insideBox = box.contains(event.x, event.y) || lastDrawRect.contains(event.x, event.y)

                dragMode = when {
                    distRot <= 34f -> DragMode.ROTATE
                    nearCorner -> DragMode.SCALE
                    insideBox -> DragMode.MOVE
                    else -> DragMode.NONE
                }
                if (dragMode == DragMode.NONE) return false

                downX = event.x
                downY = event.y
                startOffsetX = layer.offsetX
                startOffsetY = layer.offsetY
                startScaleX = layer.scaleX
                startScaleY = layer.scaleY
                startRotationDeg = layer.rotationDeg
                startTouchAngleDeg = Math.toDegrees(atan2((event.y - box.centerY()).toDouble(), (event.x - box.centerX()).toDouble())).toFloat()
                startTouchDist = hypot(event.x - box.centerX(), event.y - box.centerY()).coerceAtLeast(12f)
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (dragMode == DragMode.NONE) return false
                when (dragMode) {
                    DragMode.MOVE -> {
                        val dx = (event.x - downX) / lastDrawRect.width().coerceAtLeast(100f)
                        val dy = (event.y - downY) / lastDrawRect.height().coerceAtLeast(100f)
                        layer.offsetX = (startOffsetX + dx).coerceIn(-0.45f, 0.45f)
                        layer.offsetY = (startOffsetY + dy).coerceIn(-0.45f, 0.45f)
                    }
                    DragMode.SCALE -> {
                        val currDist = hypot(event.x - box.centerX(), event.y - box.centerY()).coerceAtLeast(8f)
                        val factor = (currDist / startTouchDist).coerceIn(0.3f, 2.6f)
                        layer.scaleX = (startScaleX * factor).coerceIn(0.3f, 2.5f)
                        layer.scaleY = (startScaleY * factor).coerceIn(0.3f, 2.5f)
                        layer.scale = ((layer.scaleX + layer.scaleY) * 0.5f).coerceIn(0.3f, 2.5f)
                    }
                    DragMode.ROTATE -> {
                        val currAngle = Math.toDegrees(atan2((event.y - box.centerY()).toDouble(), (event.x - box.centerX()).toDouble())).toFloat()
                        layer.rotationDeg = ((startRotationDeg + (currAngle - startTouchAngleDeg)) % 360f)
                    }
                    DragMode.NONE -> {}
                }
                scene.isRendered = false
                layerTransformListener?.onLayerTransformChanged(
                    scene.sceneId, layer.layerId, layer.offsetX, layer.offsetY, layer.scaleX, layer.scaleY, layer.rotationDeg, finished = false
                )
                invalidate()
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (dragMode != DragMode.NONE) {
                    parent?.requestDisallowInterceptTouchEvent(false)
                    layerTransformListener?.onLayerTransformChanged(
                        scene.sceneId, layer.layerId, layer.offsetX, layer.offsetY, layer.scaleX, layer.scaleY, layer.rotationDeg, finished = true
                    )
                    dragMode = DragMode.NONE
                    invalidate()
                    return true
                }
            }
        }
        return super.onTouchEvent(event)
    }

    private fun prepareAudio(audioPath: String?) {
        runCatching {
            mediaPlayer?.stop()
            mediaPlayer?.release()
        }
        mediaPlayer = null
        if (audioPath.isNullOrBlank()) return
        val file = File(audioPath)
        if (!file.exists() || file.length() < 128L) return

        runCatching {
            val mp = MediaPlayer()
            mp.setDataSource(file.absolutePath)
            mp.isLooping = true
            mp.prepare()
            mediaPlayer = mp
        }
    }

    private fun startAudioIfReady() {
        runCatching {
            val mp = mediaPlayer ?: return@runCatching
            mp.seekTo(currentTimelineMs.toInt().coerceIn(0, mp.duration.coerceAtLeast(1)))
            mp.playbackParams = mp.playbackParams.setSpeed(playbackSpeed)
            mp.start()
        }
    }

    private fun seekAudioQuietly(ms: Int) {
        runCatching {
            val mp = mediaPlayer ?: return@runCatching
            mp.seekTo(ms.coerceIn(0, mp.duration.coerceAtLeast(1)))
        }
    }

    private fun notifyListener() {
        val scenes = bundle?.scenes.orEmpty()
        var idx = 0
        for (i in scenes.indices) {
            if (currentTimelineMs >= scenes[i].startMs) idx = i else break
        }
        playbackListener?.onProgress(currentTimelineMs, totalDurationMs, idx, isPlaying)
    }
}
