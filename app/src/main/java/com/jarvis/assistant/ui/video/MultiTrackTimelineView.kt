package com.jarvis.assistant.ui.video

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import com.jarvis.assistant.automation.video.motion.AudioTrackRole
import com.jarvis.assistant.automation.video.motion.EditorCommandHistory
import com.jarvis.assistant.automation.video.motion.MotionProjectBundle
import com.jarvis.assistant.automation.video.motion.TimelineTrackType
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * Interactive 10-Track Multi-Track Video & Audio Timeline Editor View.
 * Renders all 10 TimelineTrackTypes (Main Video, Secondary Video, Images, Graphics, Text,
 * Voiceover, Music, SFX, Transitions, VFX), time ruler, markers, playhead,
 * zoom/scroll, snap-to-grid, and per-track Mute/Visible/Lock toggles.
 */
class MultiTrackTimelineView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    interface TimelineInteractionListener {
        fun onSeekRequested(timeMs: Long)
        fun onClipSelected(sceneIndex: Int, layerId: String?)
        fun onTrackMuteToggled(trackType: TimelineTrackType)
        fun onTrackVisibleToggled(trackType: TimelineTrackType)
        fun onTrackLockedToggled(trackType: TimelineTrackType)
    }

    private var bundle: MotionProjectBundle? = null
    private var playheadMs: Long = 0L
    private var selectedSceneIndex: Int = 0
    private var selectedLayerId: String? = null
    private var zoomScale: Float = 1.0f
    private var scrollOffsetPx: Float = 0f
    private var snapEnabled: Boolean = true

    var listener: TimelineInteractionListener? = null

    private val density = context.resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density

    private val headerWidthPx = dp(88f)
    private val rulerHeightPx = dp(26f)
    private val rowHeightPx = dp(32f)
    private val rowGapPx = dp(2f)

    private var downX = 0f
    private var downY = 0f
    private var lastDragX = 0f
    private var isDragging = false

    private val bgPaint = Paint().apply { color = Color.parseColor("#0B1120") }
    private val headerBgPaint = Paint().apply { color = Color.parseColor("#111827") }
    private val rulerBgPaint = Paint().apply { color = Color.parseColor("#0F172A") }
    private val laneBgEvenPaint = Paint().apply { color = Color.parseColor("#0D1526") }
    private val laneBgOddPaint = Paint().apply { color = Color.parseColor("#101A2F") }
    private val dividerPaint = Paint().apply {
        color = Color.parseColor("#1E293B")
        strokeWidth = dp(1f)
    }
    private val headerTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#E2E8F0")
        textSize = dp(9.5f)
        isFakeBoldText = true
    }
    private val rulerTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#94A3B8")
        textSize = dp(9.5f)
    }
    private val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = dp(8.5f)
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val clipPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val clipStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.5f)
    }
    private val clipLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = dp(9f)
        isFakeBoldText = true
    }
    private val playheadPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#38BDF8")
        strokeWidth = dp(2f)
    }
    private val markerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F59E0B")
    }

    fun setBundle(newBundle: MotionProjectBundle?) {
        this.bundle = newBundle?.also { EditorCommandHistory.ensureTracksInitialized(it) }
        requestLayout()
        invalidate()
    }

    fun setPlayheadMs(ms: Long) {
        this.playheadMs = ms.coerceAtLeast(0L)
        invalidate()
    }

    fun setSelected(sceneIdx: Int, layerId: String?) {
        this.selectedSceneIndex = sceneIdx
        this.selectedLayerId = layerId
        invalidate()
    }

    fun setSnapEnabled(enabled: Boolean) {
        this.snapEnabled = enabled
    }

    fun zoomIn() {
        zoomScale = (zoomScale * 1.35f).coerceIn(0.6f, 5.0f)
        invalidate()
    }

    fun zoomOut() {
        zoomScale = (zoomScale / 1.35f).coerceIn(0.6f, 5.0f)
        clampScroll()
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desiredH = (rulerHeightPx + TimelineTrackType.entries.size * (rowHeightPx + rowGapPx) + dp(8f)).toInt()
        val w = MeasureSpec.getSize(widthMeasureSpec)
        setMeasuredDimension(w, resolveSize(desiredH, heightMeasureSpec))
    }

    private fun pxPerSec(): Float = dp(24f) * zoomScale

    private fun clampScroll() {
        val b = bundle ?: return
        val totalMs = b.scenes.sumOf { it.durationMs }.coerceAtLeast(5000L)
        val contentW = (totalMs / 1000f) * pxPerSec()
        val visibleW = (width - headerWidthPx).coerceAtLeast(100f)
        val maxScroll = (contentW - visibleW).coerceAtLeast(0f)
        scrollOffsetPx = scrollOffsetPx.coerceIn(0f, maxScroll)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)

        val b = bundle
        val totalMs = b?.scenes?.sumOf { it.durationMs }?.coerceAtLeast(5000L) ?: 10_000L
        val pps = pxPerSec()

        // 1. Track lanes & clips
        canvas.save()
        canvas.clipRect(headerWidthPx, rulerHeightPx, width.toFloat(), height.toFloat())
        TimelineTrackType.entries.forEachIndexed { rowIdx, trackType ->
            val top = rulerHeightPx + rowIdx * (rowHeightPx + rowGapPx)
            val bottom = top + rowHeightPx
            canvas.drawRect(headerWidthPx, top, width.toFloat(), bottom, if (rowIdx % 2 == 0) laneBgEvenPaint else laneBgOddPaint)
            canvas.drawLine(headerWidthPx, bottom, width.toFloat(), bottom, dividerPaint)

            if (b != null) {
                drawTrackClips(canvas, b, trackType, top + dp(3f), bottom - dp(3f), pps)
            }
        }
        canvas.restore()

        // 2. Time Ruler
        canvas.drawRect(headerWidthPx, 0f, width.toFloat(), rulerHeightPx, rulerBgPaint)
        val stepSec = when {
            zoomScale >= 2.2f -> 1
            zoomScale >= 1.1f -> 5
            else -> 10
        }
        val maxSec = (totalMs / 1000L).toInt() + stepSec
        for (sec in 0..maxSec step stepSec) {
            val x = headerWidthPx + sec * pps - scrollOffsetPx
            if (x in headerWidthPx..width.toFloat()) {
                canvas.drawLine(x, rulerHeightPx - dp(6f), x, rulerHeightPx, dividerPaint)
                canvas.drawText(String.format("%02d:%02d", sec / 60, sec % 60), x + dp(2f), rulerHeightPx - dp(9f), rulerTextPaint)
            }
        }

        // Markers on ruler
        b?.markers?.forEach { mrk ->
            val mx = headerWidthPx + (mrk.timeMs / 1000f) * pps - scrollOffsetPx
            if (mx in headerWidthPx..width.toFloat()) {
                val p = Path().apply {
                    moveTo(mx, rulerHeightPx)
                    lineTo(mx - dp(5f), rulerHeightPx - dp(9f))
                    lineTo(mx + dp(5f), rulerHeightPx - dp(9f))
                    close()
                }
                canvas.drawPath(p, markerPaint)
            }
        }

        // 3. Playhead vertical bar across all tracks
        val playX = headerWidthPx + (playheadMs / 1000f) * pps - scrollOffsetPx
        if (playX in headerWidthPx..width.toFloat()) {
            canvas.drawLine(playX, 0f, playX, height.toFloat(), playheadPaint)
            canvas.drawCircle(playX, dp(7f), dp(5f), playheadPaint)
        }

        // 4. Left Track Headers + M/V/L badges (drawn on top so scrolling clips clip cleanly under header)
        canvas.drawRect(0f, 0f, headerWidthPx, height.toFloat(), headerBgPaint)
        canvas.drawText("10 TRACKS", dp(6f), rulerHeightPx - dp(8f), rulerTextPaint)
        canvas.drawLine(headerWidthPx, 0f, headerWidthPx, height.toFloat(), dividerPaint)

        TimelineTrackType.entries.forEachIndexed { rowIdx, trackType ->
            val top = rulerHeightPx + rowIdx * (rowHeightPx + rowGapPx)
            val bottom = top + rowHeightPx
            val trackState = b?.tracks?.firstOrNull { it.trackType == trackType }
            val muted = trackState?.muted == true
            val visible = trackState?.visible ?: true
            val locked = trackState?.locked == true

            canvas.drawText(trackType.displayName.take(11), dp(5f), top + dp(12f), headerTextPaint)

            val badgeY = top + dp(17f)
            val badgeH = dp(12f)
            val badgeW = dp(16f)
            val gap = dp(3f)

            drawTogglePill(canvas, dp(5f), badgeY, badgeW, badgeH, "M", if (muted) "#EF4444" else "#334155")
            drawTogglePill(canvas, dp(5f) + badgeW + gap, badgeY, badgeW, badgeH, "V", if (visible) "#10B981" else "#475569")
            drawTogglePill(canvas, dp(5f) + (badgeW + gap) * 2f, badgeY, badgeW, badgeH, "L", if (locked) "#F59E0B" else "#334155")
            canvas.drawLine(0f, bottom, headerWidthPx, bottom, dividerPaint)
        }
    }

    private fun drawTogglePill(canvas: Canvas, x: Float, y: Float, w: Float, h: Float, text: String, hex: String) {
        badgePaint.color = Color.parseColor(hex)
        canvas.drawRoundRect(RectF(x, y, x + w, y + h), dp(3f), dp(3f), badgePaint)
        canvas.drawText(text, x + w / 2f, y + h - dp(2.5f), badgeTextPaint)
    }

    private fun drawTrackClips(
        canvas: Canvas,
        b: MotionProjectBundle,
        trackType: TimelineTrackType,
        top: Float,
        bottom: Float,
        pps: Float
    ) {
        val baseColor = when (trackType) {
            TimelineTrackType.MAIN_VIDEO -> "#2563EB"
            TimelineTrackType.SECONDARY_VIDEO -> "#0284C7"
            TimelineTrackType.IMAGES -> "#0D9488"
            TimelineTrackType.GRAPHICS -> "#7C3AED"
            TimelineTrackType.TEXT -> "#D97706"
            TimelineTrackType.VOICEOVER -> "#059669"
            TimelineTrackType.BACKGROUND_MUSIC -> "#4F46E5"
            TimelineTrackType.SOUND_EFFECTS -> "#E11D48"
            TimelineTrackType.TRANSITIONS -> "#9333EA"
            TimelineTrackType.VISUAL_EFFECTS -> "#0EA5E9"
        }

        val trackState = b.tracks.firstOrNull { it.trackType == trackType }
        val isDimmed = trackState?.visible == false || trackState?.muted == true

        when (trackType) {
            TimelineTrackType.VOICEOVER,
            TimelineTrackType.BACKGROUND_MUSIC,
            TimelineTrackType.SOUND_EFFECTS -> {
                val targetRole = when (trackType) {
                    TimelineTrackType.VOICEOVER -> AudioTrackRole.VOICEOVER
                    TimelineTrackType.BACKGROUND_MUSIC -> AudioTrackRole.MUSIC
                    else -> AudioTrackRole.SFX
                }
                val clips = b.audioTracks.filter { it.trackRole == targetRole }
                for (clip in clips) {
                    val left = headerWidthPx + (clip.startMs / 1000f) * pps - scrollOffsetPx
                    val w = ((clip.durationMs / 1000f) * pps).coerceAtLeast(dp(16f))
                    drawClipRect(canvas, left, top, left + w, bottom, clip.label, baseColor, isDimmed || clip.muted, selected = false)
                }
            }
            TimelineTrackType.TRANSITIONS -> {
                for (i in 0 until b.scenes.lastIndex) {
                    val boundaryMs = b.scenes[i].endMs
                    val dur = b.scenes[i].transitionSpec.durationMs.coerceAtLeast(350L)
                    val left = headerWidthPx + ((boundaryMs - dur / 2L) / 1000f) * pps - scrollOffsetPx
                    val w = ((dur / 1000f) * pps).coerceAtLeast(dp(18f))
                    drawClipRect(canvas, left, top, left + w, bottom, b.scenes[i].transitionSpec.type.displayName.take(8), baseColor, isDimmed, i == selectedSceneIndex)
                }
            }
            TimelineTrackType.VISUAL_EFFECTS -> {
                for ((idx, scene) in b.scenes.withIndex()) {
                    val fxCount = scene.vfxPresetIds.size + scene.vfxEffects.size
                    if (fxCount == 0) continue
                    val left = headerWidthPx + (scene.startMs / 1000f) * pps - scrollOffsetPx
                    val w = ((scene.durationMs / 1000f) * pps).coerceAtLeast(dp(16f))
                    val label = scene.vfxPresetIds.firstOrNull() ?: "${fxCount} FX"
                    drawClipRect(canvas, left, top, left + w, bottom, label, baseColor, isDimmed, idx == selectedSceneIndex)
                }
            }
            else -> {
                for ((idx, scene) in b.scenes.withIndex()) {
                    val matchingLayers = scene.layers.filter { it.trackType == trackType }
                    if (matchingLayers.isEmpty() && trackType == TimelineTrackType.MAIN_VIDEO) {
                        val left = headerWidthPx + (scene.startMs / 1000f) * pps - scrollOffsetPx
                        val w = ((scene.durationMs / 1000f) * pps).coerceAtLeast(dp(18f))
                        drawClipRect(canvas, left, top, left + w, bottom, "S${idx + 1}: ${scene.title}", baseColor, isDimmed, idx == selectedSceneIndex)
                    } else {
                        for (layer in matchingLayers) {
                            val absStart = scene.startMs + layer.startOffsetMs
                            val dur = (layer.endOffsetMs - layer.startOffsetMs).coerceAtLeast(300L)
                            val left = headerWidthPx + (absStart / 1000f) * pps - scrollOffsetPx
                            val w = ((dur / 1000f) * pps).coerceAtLeast(dp(16f))
                            val sel = idx == selectedSceneIndex && (selectedLayerId == null || selectedLayerId == layer.layerId)
                            drawClipRect(canvas, left, top, left + w, bottom, layer.name, baseColor, isDimmed || !layer.visible, sel)
                        }
                    }
                }
            }
        }
    }

    private fun drawClipRect(
        canvas: Canvas,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        label: String,
        colorHex: String,
        dimmed: Boolean,
        selected: Boolean
    ) {
        if (right < headerWidthPx || left > width) return
        val clampedL = left.coerceAtLeast(headerWidthPx + 1f)
        val clampedR = right.coerceAtMost(width.toFloat() - 1f)
        if (clampedR - clampedL < dp(4f)) return

        clipPaint.color = Color.parseColor(colorHex)
        clipPaint.alpha = if (dimmed) 95 else 215
        val rect = RectF(clampedL, top, clampedR, bottom)
        canvas.drawRoundRect(rect, dp(4f), dp(4f), clipPaint)

        clipStrokePaint.color = if (selected) Color.parseColor("#38BDF8") else Color.parseColor("#475569")
        clipStrokePaint.strokeWidth = if (selected) dp(2f) else dp(0.8f)
        canvas.drawRoundRect(rect, dp(4f), dp(4f), clipStrokePaint)

        if (clampedR - clampedL > dp(24f)) {
            canvas.save()
            canvas.clipRect(clampedL + dp(3f), top, clampedR - dp(3f), bottom)
            canvas.drawText(label, clampedL + dp(4f), (top + bottom) / 2f + dp(3f), clipLabelPaint)
            canvas.restore()
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val b = bundle ?: return super.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                lastDragX = event.x
                isDragging = false
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.x - lastDragX
                if (abs(event.x - downX) > dp(6f)) {
                    isDragging = true
                }
                if (isDragging) {
                    if (downY <= rulerHeightPx && downX > headerWidthPx) {
                        val ms = pxToMs(event.x)
                        listener?.onSeekRequested(snapTime(b, ms))
                    } else {
                        scrollOffsetPx -= dx
                        clampScroll()
                        invalidate()
                    }
                }
                lastDragX = event.x
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                if (!isDragging) {
                    handleTap(b, event.x, event.y)
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun handleTap(b: MotionProjectBundle, x: Float, y: Float) {
        if (x <= headerWidthPx && y > rulerHeightPx) {
            val rowIdx = ((y - rulerHeightPx) / (rowHeightPx + rowGapPx)).toInt()
            val trackType = TimelineTrackType.entries.getOrNull(rowIdx) ?: return
            val badgeW = dp(16f)
            val gap = dp(3f)
            when {
                x < dp(5f) + badgeW -> listener?.onTrackMuteToggled(trackType)
                x < dp(5f) + (badgeW + gap) * 2f -> listener?.onTrackVisibleToggled(trackType)
                else -> listener?.onTrackLockedToggled(trackType)
            }
            return
        }

        if (x > headerWidthPx) {
            val tapMs = snapTime(b, pxToMs(x))
            listener?.onSeekRequested(tapMs)

            if (y > rulerHeightPx) {
                val rowIdx = ((y - rulerHeightPx) / (rowHeightPx + rowGapPx)).toInt()
                val trackType = TimelineTrackType.entries.getOrNull(rowIdx) ?: return
                val sceneIdx = b.scenes.indexOfFirst { tapMs >= it.startMs && tapMs <= it.endMs }.coerceAtLeast(0)
                val scene = b.scenes.getOrNull(sceneIdx)
                val layerId = scene?.layers?.firstOrNull { it.trackType == trackType }?.layerId
                listener?.onClipSelected(sceneIdx, layerId)
            }
        }
    }

    private fun pxToMs(x: Float): Long {
        val sec = ((x - headerWidthPx + scrollOffsetPx) / pxPerSec()).coerceAtLeast(0f)
        val total = bundle?.scenes?.sumOf { it.durationMs } ?: 10_000L
        return (sec * 1000f).roundToLong().coerceIn(0L, total)
    }

    private fun snapTime(b: MotionProjectBundle, rawMs: Long): Long {
        if (!snapEnabled) return rawMs
        val thresholdMs = 320L
        for (s in b.scenes) {
            if (abs(rawMs - s.startMs) <= thresholdMs) return s.startMs
            if (abs(rawMs - s.endMs) <= thresholdMs) return s.endMs
        }
        for (m in b.markers) {
            if (abs(rawMs - m.timeMs) <= thresholdMs) return m.timeMs
        }
        return rawMs
    }
}
