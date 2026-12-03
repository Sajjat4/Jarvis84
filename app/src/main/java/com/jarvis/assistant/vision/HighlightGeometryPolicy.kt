package com.jarvis.assistant.vision

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Pure-Kotlin geometry optimizer & validator for visual yellow highlighter overlays.
 * Ensures screen-share markings align smoothly along real lines, animate left-to-right
 * like a cursor/highlighter, and never spam random giant full-screen smudges.
 */
object HighlightGeometryPolicy {

    const val DEFAULT_HOLD_DURATION_MS = 2_900L
    const val MIN_HOLD_DURATION_MS = 2_000L
    const val MAX_HOLD_DURATION_MS = 6_000L
    const val FADE_OUT_DURATION_MS = 380L

    enum class MarkStatus {
        IMPORTANT_YELLOW,
        MCQ_WRONG_RED_CROSS,
        MCQ_CORRECT_GREEN_BLUE_TICK;

        companion object {
            fun parse(raw: String?): MarkStatus {
                val n = raw?.trim()?.lowercase().orEmpty()
                return when {
                    n in setOf("wrong", "incorrect", "cross", "false", "bad", "x", "wrong_option") ||
                        n.contains("wrong") || n.contains("incorrect") || n.contains("cross") ->
                        MCQ_WRONG_RED_CROSS
                    n in setOf("correct", "right", "tick", "true", "answer", "correct_option") ||
                        n.contains("correct") || n.contains("right_answer") || n.contains("tick") ->
                        MCQ_CORRECT_GREEN_BLUE_TICK
                    else -> IMPORTANT_YELLOW
                }
            }
        }
    }

    data class RawLineInput(
        val x1: Int,
        val y1: Int,
        val x2: Int,
        val y2: Int,
        val thicknessNorm: Int = 22,
        val label: String = "",
        val status: String = "important",
        val targetText: String = ""
    )

    data class RawBoxInput(
        val x: Int,
        val y: Int,
        val width: Int,
        val height: Int,
        val label: String = "",
        val status: String = "important",
        val targetText: String = ""
    )

    data class SanitizedLineSegment(
        val startXNorm: Float,
        val startYNorm: Float,
        val endXNorm: Float,
        val endYNorm: Float,
        val strokeThicknessNorm: Float,
        val startDelayMs: Long,
        val sweepDurationMs: Long,
        val label: String,
        val markStatus: MarkStatus = MarkStatus.IMPORTANT_YELLOW,
        val targetText: String = ""
    )

    data class SanitizedHighlightBox(
        val leftNorm: Float,
        val topNorm: Float,
        val rightNorm: Float,
        val bottomNorm: Float,
        val label: String,
        val markStatus: MarkStatus = MarkStatus.IMPORTANT_YELLOW,
        val targetText: String = ""
    )

    data class HighlightPlan(
        val lines: List<SanitizedLineSegment>,
        val box: SanitizedHighlightBox?,
        val caption: String,
        val totalSweepDurationMs: Long,
        val holdDurationMs: Long,
        val fadeOutDurationMs: Long = FADE_OUT_DURATION_MS,
        val orbOriginXNorm: Float = 500f,
        val orbOriginYNorm: Float = 44f,
        val showOrbTether: Boolean = true,
        val showPointerCursor: Boolean = true
    ) {
        val totalLifetimeMs: Long get() = totalSweepDurationMs + holdDurationMs + fadeOutDurationMs
    }

    fun buildHighlightPlan(
        rawLines: List<RawLineInput>,
        rawBox: RawBoxInput? = null,
        caption: String = "",
        requestedDurationMs: Long = DEFAULT_HOLD_DURATION_MS,
        orbOriginXNorm: Float = 500f,
        orbOriginYNorm: Float = 44f
    ): HighlightPlan? {
        val cleanedLines = sanitizeLines(rawLines)
        val cleanedBox = rawBox?.let(::sanitizeBox)

        if (cleanedLines.isEmpty() && cleanedBox == null) return null

        val orderedLines = cleanedLines.sortedWith(compareBy<SanitizedLineSegment>({ it.startYNorm }, { it.startXNorm }))
        val timedLines = mutableListOf<SanitizedLineSegment>()
        var cursorDelayMs = 0L

        for (seg in orderedLines.take(8)) {
            val lengthNorm = hypot(
                (seg.endXNorm - seg.startXNorm).toDouble(),
                (seg.endYNorm - seg.startYNorm).toDouble()
            ).toFloat()
            val sweepMs = (240L + (lengthNorm * 0.45f).toLong()).coerceIn(280L, 620L)
            timedLines += seg.copy(
                startDelayMs = cursorDelayMs,
                sweepDurationMs = sweepMs
            )
            cursorDelayMs += sweepMs + 65L
        }

        val totalSweep = if (timedLines.isNotEmpty()) {
            timedLines.maxOf { it.startDelayMs + it.sweepDurationMs }
        } else {
            420L
        }
        val holdMs = requestedDurationMs.coerceIn(MIN_HOLD_DURATION_MS, MAX_HOLD_DURATION_MS)
        val cleanCaption = caption.trim()
            .ifBlank { timedLines.firstOrNull { it.markStatus == MarkStatus.MCQ_CORRECT_GREEN_BLUE_TICK && it.label.isNotBlank() }?.label.orEmpty() }
            .ifBlank { timedLines.firstOrNull { it.label.isNotBlank() }?.label.orEmpty() }
            .ifBlank { cleanedBox?.label.orEmpty() }
            .take(36)

        return HighlightPlan(
            lines = timedLines,
            box = cleanedBox,
            caption = cleanCaption,
            totalSweepDurationMs = totalSweep,
            holdDurationMs = holdMs,
            orbOriginXNorm = orbOriginXNorm.coerceIn(30f, 970f),
            orbOriginYNorm = orbOriginYNorm.coerceIn(12f, 970f),
            showOrbTether = true,
            showPointerCursor = true
        )
    }

    private fun sanitizeLines(rawLines: List<RawLineInput>): List<SanitizedLineSegment> {
        if (rawLines.isEmpty()) return emptyList()
        val result = mutableListOf<SanitizedLineSegment>()

        for (raw in rawLines) {
            var x1 = raw.x1.coerceIn(12, 988).toFloat()
            var y1 = raw.y1.coerceIn(18, 982).toFloat()
            var x2 = raw.x2.coerceIn(12, 988).toFloat()
            var y2 = raw.y2.coerceIn(18, 982).toFloat()

            val dx = abs(x2 - x1)
            val dy = abs(y2 - y1)
            val totalLen = hypot(dx.toDouble(), dy.toDouble()).toFloat()

            // Reject tiny dots or degenerate segments
            if (totalLen < 24f) continue

            // Enforce clean left-to-right reading sweep for near-horizontal lines and snap micro-tilt
            if (dx >= dy) {
                val leftX = min(x1, x2)
                val rightX = max(x1, x2)
                val leftY = if (x1 <= x2) y1 else y2
                val rightY = if (x1 <= x2) y2 else y1
                if (abs(rightY - leftY) <= 18f) {
                    val flatY = (leftY + rightY) * 0.5f
                    x1 = leftX
                    x2 = rightX
                    y1 = flatY
                    y2 = flatY
                } else {
                    x1 = leftX
                    y1 = leftY
                    x2 = rightX
                    y2 = rightY
                }
            }

            // Clamp line highlight thickness strictly to readable line height (never giant whole-screen bands)
            val thickness = raw.thicknessNorm.coerceIn(14, 52).toFloat()
            result += SanitizedLineSegment(
                startXNorm = x1,
                startYNorm = y1,
                endXNorm = x2,
                endYNorm = y2,
                strokeThicknessNorm = thickness,
                startDelayMs = 0L,
                sweepDurationMs = 420L,
                label = raw.label.trim().take(32),
                markStatus = MarkStatus.parse(raw.status),
                targetText = raw.targetText.trim().take(80)
            )
        }
        return result
    }

    private fun sanitizeBox(raw: RawBoxInput): SanitizedHighlightBox? {
        if (raw.width <= 0 || raw.height <= 0) return null
        val left = raw.x.coerceIn(10, 960).toFloat()
        val top = raw.y.coerceIn(15, 960).toFloat()
        val requestedW = raw.width.coerceAtMost(980).toFloat()
        val requestedH = raw.height.coerceAtMost(980).toFloat()
        val rawRight = (left + requestedW).coerceAtMost(990f)
        val rawBottom = (top + requestedH).coerceAtMost(985f)
        val rawAreaFraction = ((rawRight - left) * (rawBottom - top)) / (1000f * 1000f)
        // Reject accidental full-screen box highlights (> 65% of viewport area) BEFORE clamping dimensions
        if (rawAreaFraction > 0.65f) return null

        val w = raw.width.coerceIn(30, 940).toFloat()
        val h = raw.height.coerceIn(20, 480).toFloat()
        val right = (left + w).coerceAtMost(990f)
        val bottom = (top + h).coerceAtMost(985f)
        val finalW = right - left
        val finalH = bottom - top

        if (finalW < 28f || finalH < 18f) return null

        return SanitizedHighlightBox(
            leftNorm = left,
            topNorm = top,
            rightNorm = right,
            bottomNorm = bottom,
            label = raw.label.trim().take(32),
            markStatus = MarkStatus.parse(raw.status),
            targetText = raw.targetText.trim().take(80)
        )
    }
}
