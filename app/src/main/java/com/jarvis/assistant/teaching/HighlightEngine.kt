package com.jarvis.assistant.teaching

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.math.abs

data class ResolvedHighlightBox(
    val id: String,
    val rect: Rect,
    val category: HighlightCategory,
    val alpha: Float,
    val label: String = "",
    val cornerRadiusPx: Float = 10f,
    val preferredShape: SelectionShapeKind? = null,
    val pointsInOverlay: List<Offset> = emptyList(),
    val angleDeg: Float = 0f,
    val strokeWidthDp: Float? = null,
    val arrowTailInOverlay: Offset? = null,
    val targetGranularity: TargetGranularity? = null
)

data class ExternalHighlightBox(
    val id: String,
    val normBounds: NormalizedRect01,
    val category: HighlightCategory,
    val alpha: Float = 0.24f,
    val label: String = "",
    val preferredShape: SelectionShapeKind? = null,
    val pointsNorm: List<Pair<Float, Float>> = emptyList(),
    val angleDeg: Float = 0f,
    val correctionOfId: String? = null,
    val strokeWidthDp: Float? = null,
    val arrowTailNorm: Pair<Float, Float>? = null,
    val targetGranularity: TargetGranularity? = null,
    val targetText: String = ""
) {
    val clampedAlpha: Float get() = alpha.coerceIn(0.15f, 0.30f)
}

/**
 * Module 2: Highlight Engine.
 * Supports multiple independent TextRange highlights at 15-30% alpha with soft rounded corners,
 * distinct semantic colors (vocabulary vs grammar vs active audio sync), non-overlapping layout,
 * and automatic fade-out dismissal so highlights never stay stuck on screen.
 */
class HighlightEngine(
    private val timerScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
) {

    @Volatile
    var autoDismissEnabled: Boolean = true

    @Volatile
    var autoDismissDurationMs: Long = DEFAULT_AUTO_DISMISS_MS

    @Volatile
    var fadeOutDurationMs: Long = FADE_OUT_DURATION_MS

    private var autoDismissJob: Job? = null

    private val _highlights = MutableStateFlow<List<HighlightRangeSpec>>(emptyList())
    val highlights: StateFlow<List<HighlightRangeSpec>> = _highlights.asStateFlow()

    private val _externalBoxes = MutableStateFlow<List<ExternalHighlightBox>>(emptyList())
    val externalBoxes: StateFlow<List<ExternalHighlightBox>> = _externalBoxes.asStateFlow()

    private val _isFadingOut = MutableStateFlow(false)
    val isFadingOut: StateFlow<Boolean> = _isFadingOut.asStateFlow()

    fun setHighlights(specs: List<HighlightRangeSpec>, durationMs: Long = autoDismissDurationMs) {
        _highlights.value = specs.map { spec ->
            spec.copy(alpha = spec.alpha.coerceIn(0.15f, 0.30f))
        }
        onHighlightContentUpdated(durationMs)
    }

    fun setExternalBoxes(boxes: List<ExternalHighlightBox>, durationMs: Long = autoDismissDurationMs) {
        _externalBoxes.value = boxes.map { it.copy(alpha = it.alpha.coerceIn(0.15f, 0.30f)) }
        onHighlightContentUpdated(durationMs)
    }

    /**
     * Merges unlimited external screen marks into the active screen-share overlay.
     * Supports targeted self-correction via [ExternalHighlightBox.correctionOfId].
     */
    fun mergeExternalBoxes(
        incoming: List<ExternalHighlightBox>,
        replaceExisting: Boolean = false,
        durationMs: Long = autoDismissDurationMs
    ) {
        val normalized = incoming.map { it.copy(alpha = it.alpha.coerceIn(0.15f, 0.30f)) }
        if (replaceExisting) {
            _externalBoxes.value = normalized
            onHighlightContentUpdated(durationMs)
            return
        }
        val replacedIds = normalized.mapNotNull { it.correctionOfId }.toSet()
        val incomingIds = normalized.map { it.id }.toSet()
        val retained = _externalBoxes.value.filterNot { it.id in replacedIds || it.id in incomingIds }
        _externalBoxes.value = retained + normalized
        onHighlightContentUpdated(durationMs)
    }

    fun addOrUpdateHighlight(spec: HighlightRangeSpec, durationMs: Long = autoDismissDurationMs) {
        val clamped = spec.copy(alpha = spec.alpha.coerceIn(0.15f, 0.30f))
        val current = _highlights.value.filterNot { it.id == clamped.id }
        _highlights.value = current + clamped
        onHighlightContentUpdated(durationMs)
    }

    fun removeHighlight(id: String) {
        _highlights.value = _highlights.value.filterNot { it.id == id }
        if (_highlights.value.isEmpty() && _externalBoxes.value.isEmpty()) {
            cancelAutoDismiss()
        }
    }

    fun clearAll() {
        cancelAutoDismiss()
        _isFadingOut.value = false
        _highlights.value = emptyList()
        _externalBoxes.value = emptyList()
    }

    fun cancelAutoDismiss() {
        autoDismissJob?.cancel()
        autoDismissJob = null
    }

    private fun onHighlightContentUpdated(durationMs: Long) {
        _isFadingOut.value = false
        if (_highlights.value.isEmpty() && _externalBoxes.value.isEmpty()) {
            cancelAutoDismiss()
            return
        }
        scheduleAutoDismiss(durationMs)
    }

    fun scheduleAutoDismiss(durationMs: Long = autoDismissDurationMs) {
        cancelAutoDismiss()
        if (!autoDismissEnabled || durationMs <= 0L) return
        val fadeMs = fadeOutDurationMs.coerceIn(0L, 1_000L)
        autoDismissJob = timerScope.launch {
            delay(durationMs)
            if (fadeMs > 0L) {
                _isFadingOut.value = true
                delay(fadeMs)
            }
            _isFadingOut.value = false
            _highlights.value = emptyList()
            _externalBoxes.value = emptyList()
        }
    }

    /**
     * Smoothly shifts active visual overlay marks in normalized 0..1 coordinates when optical
     * motion is detected between AI re-groundings (Aladdin real-time tracking).
     */
    fun applyMotionShift(dxNorm: Float, dyNorm: Float) {
        val current = _externalBoxes.value
        if (current.isEmpty()) return
        if (abs(dxNorm) < 0.0015f && abs(dyNorm) < 0.0015f) return
        val dx = dxNorm.coerceIn(-0.22f, 0.22f)
        val dy = dyNorm.coerceIn(-0.22f, 0.22f)
        _externalBoxes.value = current.map { box ->
            val nb = box.normBounds
            val w = (nb.right - nb.left).coerceAtLeast(0.01f)
            val h = (nb.bottom - nb.top).coerceAtLeast(0.01f)
            val newLeft = (nb.left + dx).coerceIn(0f, (1f - w).coerceAtLeast(0f))
            val newTop = (nb.top + dy).coerceIn(0f, (1f - h).coerceAtLeast(0f))
            val shiftedPts = if (box.pointsNorm.isEmpty()) {
                emptyList()
            } else {
                box.pointsNorm.map { (px, py) ->
                    (px + dx).coerceIn(0f, 1f) to (py + dy).coerceIn(0f, 1f)
                }
            }
            box.copy(
                normBounds = NormalizedRect01(
                    left = newLeft,
                    top = newTop,
                    right = (newLeft + w).coerceAtMost(1f),
                    bottom = (newTop + h).coerceAtMost(1f)
                ),
                pointsNorm = shiftedPts
            )
        }
    }

    companion object {
        const val DEFAULT_AUTO_DISMISS_MS = 3_200L
        const val FADE_OUT_DURATION_MS = 350L

        /**
         * Resolves visual line-segmented rectangles from a Compose [TextLayoutResult]
         * for each [HighlightRangeSpec] and deconflicts overlapping boxes so multi-highlight
         * layers remain clean and readable.
         */
        fun computeLayoutHighlightBoxes(
            textLayoutResult: TextLayoutResult,
            specs: List<HighlightRangeSpec>,
            textLength: Int,
            horizontalPadPx: Float = 4f,
            verticalPadPx: Float = 2f
        ): List<ResolvedHighlightBox> {
            if (textLength <= 0 || specs.isEmpty()) return emptyList()
            val rawBoxes = mutableListOf<ResolvedHighlightBox>()

            for (spec in specs) {
                val start = spec.range.min.coerceIn(0, textLength - 1)
                val endExclusive = spec.range.max.coerceIn(start + 1, textLength)
                if (endExclusive <= start) continue

                val startLine = textLayoutResult.getLineForOffset(start)
                val endLine = textLayoutResult.getLineForOffset(endExclusive - 1)

                for (line in startLine..endLine) {
                    val lineStart = if (line == startLine) start else textLayoutResult.getLineStart(line)
                    val lineEndChar = if (line == endLine) {
                        endExclusive - 1
                    } else {
                        (textLayoutResult.getLineEnd(line, visibleEnd = true) - 1).coerceAtLeast(lineStart)
                    }
                    if (lineEndChar < lineStart) continue

                    val firstBox = textLayoutResult.getBoundingBox(lineStart)
                    val lastBox = textLayoutResult.getBoundingBox(lineEndChar)
                    val left = minOf(firstBox.left, lastBox.left) - horizontalPadPx
                    val right = maxOf(firstBox.right, lastBox.right) + horizontalPadPx
                    val top = textLayoutResult.getLineTop(line) + verticalPadPx
                    val bottom = textLayoutResult.getLineBottom(line) - verticalPadPx
                    if (right > left + 1f && bottom > top + 1f) {
                        rawBoxes += ResolvedHighlightBox(
                            id = "${spec.id}_L$line",
                            rect = Rect(left, top, right, bottom),
                            category = spec.category,
                            alpha = spec.clampedAlpha,
                            label = if (line == startLine) spec.label else "",
                            cornerRadiusPx = ((bottom - top) * 0.28f).coerceIn(6f, 14f)
                        )
                    }
                }
            }

            return deconflictHighlightBoxes(rawBoxes)
        }

        /**
         * Ensures multiple highlights on the same text do not overlap or stack muddily.
         * When two horizontal spans collide on the same line, trims/separates their X boundaries
         * cleanly (giving priority to AUDIO_SYNC / active emphasis, then VOCABULARY / GRAMMAR).
         */
        fun deconflictHighlightBoxes(boxes: List<ResolvedHighlightBox>): List<ResolvedHighlightBox> {
            if (boxes.size <= 1) return boxes
            val sorted = boxes.sortedByDescending { categoryPriority(it.category) }
            val accepted = mutableListOf<ResolvedHighlightBox>()

            for (candidate in sorted) {
                var currentRect = candidate.rect
                var dropped = false
                for (existing in accepted) {
                    if (!rectsOverlap(currentRect, existing.rect)) continue
                    val sameRow = abs(currentRect.center.y - existing.rect.center.y) <=
                        minOf(currentRect.height, existing.rect.height) * 0.6f
                    if (sameRow) {
                        // Trim non-overlapping horizontal segment if possible
                        val leftSlice = Rect(
                            currentRect.left,
                            currentRect.top,
                            minOf(currentRect.right, existing.rect.left - 2f),
                            currentRect.bottom
                        )
                        val rightSlice = Rect(
                            maxOf(currentRect.left, existing.rect.right + 2f),
                            currentRect.top,
                            currentRect.right,
                            currentRect.bottom
                        )
                        val bestSlice = listOf(leftSlice, rightSlice)
                            .filter { it.width >= 6f }
                            .maxByOrNull { it.width }
                        if (bestSlice != null) {
                            currentRect = bestSlice
                        } else {
                            dropped = true
                            break
                        }
                    } else {
                        // Separate vertically by 2px gap
                        if (currentRect.top < existing.rect.bottom && currentRect.bottom > existing.rect.bottom) {
                            val shifted = Rect(
                                currentRect.left,
                                existing.rect.bottom + 2f,
                                currentRect.right,
                                currentRect.bottom
                            )
                            if (shifted.height >= 4f) {
                                currentRect = shifted
                            } else {
                                dropped = true
                                break
                            }
                        } else {
                            dropped = true
                            break
                        }
                    }
                }
                if (!dropped && currentRect.width >= 4f && currentRect.height >= 4f) {
                    accepted += candidate.copy(rect = currentRect)
                }
            }
            return accepted
        }

        /**
         * Preserves unlimited simultaneous screen-share targets (e.g. 5 fingertips, buttons,
         * math problems, products) and suppresses only near-duplicate overlaps (>78% smaller area).
         */
        fun deconflictExternalScreenBoxes(boxes: List<ResolvedHighlightBox>): List<ResolvedHighlightBox> {
            if (boxes.size <= 1) return boxes
            val sorted = boxes.sortedByDescending { categoryPriority(it.category) }
            val accepted = mutableListOf<ResolvedHighlightBox>()
            for (candidate in sorted) {
                val candArea = (candidate.rect.width * candidate.rect.height).coerceAtLeast(1f)
                val nearDuplicate = accepted.any { existing ->
                    val exArea = (existing.rect.width * existing.rect.height).coerceAtLeast(1f)
                    val ox = (minOf(candidate.rect.right, existing.rect.right) - maxOf(candidate.rect.left, existing.rect.left)).coerceAtLeast(0f)
                    val oy = (minOf(candidate.rect.bottom, existing.rect.bottom) - maxOf(candidate.rect.top, existing.rect.top)).coerceAtLeast(0f)
                    val intersection = ox * oy
                    intersection / minOf(candArea, exArea) > 0.78f
                }
                if (!nearDuplicate && candidate.rect.width >= 4f && candidate.rect.height >= 4f) {
                    accepted += candidate
                }
            }
            return accepted
        }

        private fun categoryPriority(category: HighlightCategory): Int = when (category) {
            HighlightCategory.AUDIO_SYNC -> 5
            HighlightCategory.QUIZ_CORRECT -> 4
            HighlightCategory.QUIZ_WRONG -> 4
            HighlightCategory.VOCABULARY -> 3
            HighlightCategory.GRAMMAR -> 2
            HighlightCategory.IMPORTANT -> 1
        }

        private fun rectsOverlap(a: Rect, b: Rect): Boolean {
            return a.left < b.right - 0.5f &&
                a.right > b.left + 0.5f &&
                a.top < b.bottom - 0.5f &&
                a.bottom > b.top + 0.5f
        }

        /**
         * Helper to resolve character [TextRange] occurrences inside [fullText] for tool calls.
         */
        fun findRangeForPhrase(
            fullText: String,
            phrase: String,
            occurrenceIndex: Int = 0
        ): TextRange? {
            if (fullText.isBlank() || phrase.isBlank()) return null
            var from = 0
            var count = 0
            while (from < fullText.length) {
                val idx = fullText.indexOf(phrase, startIndex = from, ignoreCase = true)
                if (idx < 0) return null
                if (count == occurrenceIndex) {
                    return TextRange(idx, (idx + phrase.length).coerceAtMost(fullText.length))
                }
                count++
                from = idx + phrase.length.coerceAtLeast(1)
            }
            return null
        }
    }
}
