package com.jarvis.assistant.teaching

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.text.TextRange

enum class TeachingSurfaceMode {
    NONE,
    TEACHING_IN_APP,
    TEACHING_OVERLAY,
    VISION_CAMERA
}

enum class HighlightCategory {
    VOCABULARY,
    GRAMMAR,
    AUDIO_SYNC,
    IMPORTANT,
    QUIZ_CORRECT,
    QUIZ_WRONG;

    companion object {
        fun parse(raw: String?): HighlightCategory {
            val n = raw?.trim()?.lowercase().orEmpty()
            return when {
                n.contains("vocab") || n.contains("word") || n.contains("term") -> VOCABULARY
                n.contains("gram") || n.contains("syntax") || n.contains("structure") -> GRAMMAR
                n.contains("sync") || n.contains("spoken") || n.contains("audio") -> AUDIO_SYNC
                n.contains("correct") || n.contains("right") || n.contains("tick") -> QUIZ_CORRECT
                n.contains("wrong") || n.contains("incorrect") || n.contains("error") -> QUIZ_WRONG
                else -> IMPORTANT
            }
        }
    }
}

enum class TargetGranularity {
    WORD,
    SENTENCE,
    PARAGRAPH,
    UI_CONTROL,
    OBJECT_SHAPE,
    POINT,
    UNDERLINE,
    ARROW,
    MULTIPLE
}

enum class SelectionShapeKind {
    ROUNDED_BOX,
    RECTANGLE,
    CIRCLE,
    ELLIPSE,
    FOCUSED_DOT,
    CAPSULE,
    POLYGON,
    UNDERLINE,
    ARROW;

    companion object {
        fun fromWire(raw: String?): SelectionShapeKind? {
            return when (raw?.trim()?.lowercase()) {
                "rounded_box", "box", "rounded_rect", "rounded_rectangle" -> ROUNDED_BOX
                "rect", "rectangle", "square" -> RECTANGLE
                "circle" -> CIRCLE
                "ellipse", "oval" -> ELLIPSE
                "dot", "focused_dot", "dot_with_ring", "point" -> FOCUSED_DOT
                "capsule", "pill", "pen", "elongated" -> CAPSULE
                "polygon", "contour", "poly", "outline" -> POLYGON
                "underline", "line_highlight", "line" -> UNDERLINE
                "arrow", "pointer_arrow", "direction" -> ARROW
                else -> null
            }
        }

        fun resolveAdaptive(
            category: HighlightCategory,
            queryText: String,
            boundsWidthPx: Float,
            boundsHeightPx: Float,
            density: Float = 2f,
            pointsNorm: List<Pair<Float, Float>> = emptyList(),
            angleDeg: Float = 0f,
            granularity: TargetGranularity? = null
        ): SelectionShapeKind {
            if (pointsNorm.size >= 3) return POLYGON
            when (granularity) {
                TargetGranularity.UNDERLINE -> return UNDERLINE
                TargetGranularity.ARROW -> return ARROW
                TargetGranularity.POINT -> return FOCUSED_DOT
                TargetGranularity.PARAGRAPH -> return ROUNDED_BOX
                TargetGranularity.UI_CONTROL -> return RECTANGLE
                TargetGranularity.WORD -> {
                    val safeDensity = density.coerceAtLeast(1f)
                    val widthDp = boundsWidthPx / safeDensity
                    val heightDp = boundsHeightPx / safeDensity
                    val aspect = widthDp / heightDp.coerceAtLeast(1f)
                    return if (aspect >= 1.55f) ELLIPSE else ROUNDED_BOX
                }
                else -> Unit
            }
            val safeDensity = density.coerceAtLeast(1f)
            val widthDp = boundsWidthPx / safeDensity
            val heightDp = boundsHeightPx / safeDensity
            val aspect = widthDp / heightDp.coerceAtLeast(1f)
            val inverseAspect = heightDp / widthDp.coerceAtLeast(1f)
            val trimmed = queryText.trim()
            val wordCount = if (trimmed.isEmpty()) 0 else trimmed.split(Regex("\\s+")).size
            val isNumericOrSymbol = trimmed.isNotEmpty() && trimmed.length <= 6 &&
                trimmed.all { it.isDigit() || !it.isLetterOrDigit() || it in setOf('x', 'y', 'z') }
            val isCompactForCircle = widthDp <= 104f && heightDp <= 72f && aspect <= 2.35f

            return when {
                widthDp <= 28f && heightDp <= 28f -> FOCUSED_DOT
                kotlin.math.abs(angleDeg) > 6f ||
                    ((aspect >= 3.2f || inverseAspect >= 3.2f) && trimmed.isEmpty()) -> CAPSULE
                isCompactForCircle && (
                    isNumericOrSymbol ||
                        (wordCount == 1 && trimmed.length <= 14) ||
                        (category == HighlightCategory.VOCABULARY && wordCount in 1..2 && trimmed.length <= 18) ||
                        (trimmed.isEmpty() && widthDp <= 72f && heightDp <= 56f && aspect <= 1.8f)
                    ) -> CIRCLE
                else -> ROUNDED_BOX
            }
        }
    }
}

data class HighlightRangeSpec(
    val id: String,
    val range: TextRange,
    val category: HighlightCategory,
    val label: String = "",
    val targetId: String = "study_body",
    val alpha: Float = when (category) {
        HighlightCategory.VOCABULARY -> 0.22f
        HighlightCategory.GRAMMAR -> 0.20f
        HighlightCategory.AUDIO_SYNC -> 0.26f
        HighlightCategory.QUIZ_CORRECT -> 0.22f
        HighlightCategory.QUIZ_WRONG -> 0.20f
        HighlightCategory.IMPORTANT -> 0.25f
    }
) {
    val clampedAlpha: Float get() = alpha.coerceIn(0.15f, 0.30f)
}

data class FocusTargetRequest(
    val targetId: String,
    val queryText: String = "",
    val fallbackNormBounds: NormalizedRect01? = null,
    val autoScroll: Boolean = true,
    val showOrbTether: Boolean = true,
    val label: String = "",
    val category: HighlightCategory = HighlightCategory.IMPORTANT,
    val preferredShape: SelectionShapeKind? = null,
    val pointsNorm: List<Pair<Float, Float>> = emptyList(),
    val angleDeg: Float = 0f,
    val requestEpoch: Long = System.nanoTime(),
    val granularity: TargetGranularity? = null,
    val strokeWidthDp: Float? = null,
    val arrowTailNorm: Pair<Float, Float>? = null
)

data class NormalizedRect01(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
) {
    val width: Float get() = (right - left).coerceAtLeast(0f)
    val height: Float get() = (bottom - top).coerceAtLeast(0f)
    val centerX: Float get() = (left + right) * 0.5f
    val centerY: Float get() = (top + bottom) * 0.5f

    companion object {
        fun from1000(left: Int, top: Int, right: Int, bottom: Int): NormalizedRect01 {
            val l = (minOf(left, right) / 1000f).coerceIn(0f, 1f)
            val t = (minOf(top, bottom) / 1000f).coerceIn(0f, 1f)
            val r = (maxOf(left, right) / 1000f).coerceIn(l, 1f)
            val b = (maxOf(top, bottom) / 1000f).coerceIn(t, 1f)
            return NormalizedRect01(l, t, r, b)
        }
    }
}

data class ResolvedFocusTarget(
    val targetId: String,
    val boundsInOverlay: Rect,
    val centerInOverlay: Offset,
    val verifiedInsideBounds: Boolean,
    val settled: Boolean,
    val label: String = "",
    val category: HighlightCategory = HighlightCategory.IMPORTANT,
    val showOrbTether: Boolean = true,
    val selectionShape: SelectionShapeKind = SelectionShapeKind.ROUNDED_BOX,
    val correctionDeltaPx: Offset = Offset.Zero,
    val pointsInOverlay: List<Offset> = emptyList(),
    val angleDeg: Float = 0f,
    val strokeWidthDp: Float? = null,
    val arrowTailInOverlay: Offset? = null
)

enum class ExplanationStep(val displayTitle: String) {
    VOCABULARY("শব্দভাণ্ডার"),
    MEANING("অর্থ"),
    GRAMMAR("ব্যাকরণ"),
    EXAMPLE("উদাহরণ");

    companion object {
        val ORDERED = listOf(VOCABULARY, MEANING, GRAMMAR, EXAMPLE)
    }
}

data class QuizOption(
    val id: String,
    val text: String,
    val isCorrect: Boolean,
    val wrongReason: String = ""
)

data class QuizItem(
    val id: String,
    val prompt: String,
    val options: List<QuizOption>,
    val vocabularyNote: String,
    val meaningNote: String,
    val grammarNote: String,
    val exampleNote: String,
    val targetId: String = ""
) {
    fun noteFor(step: ExplanationStep): String = when (step) {
        ExplanationStep.VOCABULARY -> vocabularyNote
        ExplanationStep.MEANING -> meaningNote
        ExplanationStep.GRAMMAR -> grammarNote
        ExplanationStep.EXAMPLE -> exampleNote
    }
}

sealed interface QuizState {
    data object Idle : QuizState

    data class ShowingOptions(
        val item: QuizItem,
        val selectedOptionId: String? = null,
        val isCorrectSelection: Boolean? = null,
        val feedbackReason: String? = null
    ) : QuizState

    data class Explaining(
        val item: QuizItem,
        val isCorrectSelection: Boolean,
        val currentStep: ExplanationStep,
        val completedSteps: Set<ExplanationStep> = emptySet(),
        val isPaused: Boolean = false,
        val waitingForNextCommand: Boolean = false
    ) : QuizState

    data class ContinuousRunning(
        val queue: List<QuizItem>,
        val currentIndex: Int,
        val isPaused: Boolean,
        val subState: QuizState
    ) : QuizState
}

data class WordTimestamp(
    val word: String,
    val startChar: Int,
    val endChar: Int,
    val startMs: Long,
    val endMs: Long
)

data class SentenceTimestamp(
    val sentence: String,
    val startChar: Int,
    val endChar: Int,
    val startMs: Long,
    val endMs: Long
)

data class AudioSyncState(
    val fullText: String = "",
    val isPlaying: Boolean = false,
    val positionMs: Long = 0L,
    val activeWordRange: TextRange? = null,
    val activeSentenceRange: TextRange? = null,
    val sourceLabel: String = "idle"
)
