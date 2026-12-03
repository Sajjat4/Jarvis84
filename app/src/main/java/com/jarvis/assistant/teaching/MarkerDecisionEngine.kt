package com.jarvis.assistant.teaching

import java.util.Locale
import kotlin.math.abs

data class MarkerVisualDecision(
    val granularity: TargetGranularity,
    val shape: SelectionShapeKind,
    val strokeWidthDp: Float,
    val fillAlpha: Float,
    val cornerRadiusDp: Float,
    val arrowTailNorm: Pair<Float, Float>? = null
)

/**
 * Autonomously selects highlight granularity, geometric marker shape, stroke thickness,
 * transparency, and directional tail based on user request intent, target text structure,
 * physical pixel dimensions, density, and visual context.
 */
object MarkerDecisionEngine {

    fun inferGranularity(
        queryText: String,
        label: String = "",
        explicitShape: SelectionShapeKind? = null,
        pointsNorm: List<Pair<Float, Float>> = emptyList(),
        isUiControl: Boolean = false,
        userInstruction: String = ""
    ): TargetGranularity {
        val combinedInstruction = "$userInstruction $label".lowercase(Locale.ROOT).trim()
        val trimmedQuery = queryText.trim()

        if (explicitShape == SelectionShapeKind.UNDERLINE ||
            hasAny(combinedInstruction, listOf("underline", "আন্ডারলাইন", "নিচে দাগ", "নীচে দাগ", "নিচ দিয়ে দাগ"))
        ) {
            return TargetGranularity.UNDERLINE
        }
        if (explicitShape == SelectionShapeKind.ARROW ||
            hasAny(combinedInstruction, listOf("arrow", "তীর", "নির্দেশ", "point arrow", "তীর চিহ্ন"))
        ) {
            return TargetGranularity.ARROW
        }
        if (explicitShape == SelectionShapeKind.FOCUSED_DOT ||
            hasAny(combinedInstruction, listOf("dot", "point", "বিন্দু", "পয়েন্ট", "পয়েন্ট", "fingertip", "আঙুলের ডগা"))
        ) {
            return TargetGranularity.POINT
        }
        if (pointsNorm.size >= 3 || explicitShape == SelectionShapeKind.POLYGON) {
            return TargetGranularity.OBJECT_SHAPE
        }
        if (isUiControl || hasAny(combinedInstruction, listOf("button", "icon", "switch", "tab", "বাটন", "আইকন", "সুইচ"))) {
            return TargetGranularity.UI_CONTROL
        }
        if (hasAny(combinedInstruction, listOf("paragraph", "অনুচ্ছেদ", "প্যারাগ্রাফ", "প্যারা"))) {
            return TargetGranularity.PARAGRAPH
        }
        if (hasAny(combinedInstruction, listOf("sentence", "বাক্য", "লাইন", "line"))) {
            return TargetGranularity.SENTENCE
        }
        if (hasAny(combinedInstruction, listOf("word", "vocab", "vocabulary", "শব্দ", "ভোকাব", "টার্ম"))) {
            return TargetGranularity.WORD
        }

        if (trimmedQuery.isEmpty()) {
            return if (pointsNorm.size >= 3) TargetGranularity.OBJECT_SHAPE else TargetGranularity.UI_CONTROL
        }

        val words = trimmedQuery.split(Regex("\\s+")).filter { it.isNotBlank() }
        val lineCount = trimmedQuery.count { it == '\n' } + 1
        return when {
            lineCount >= 3 || trimmedQuery.length >= 160 || words.size >= 24 -> TargetGranularity.PARAGRAPH
            words.size >= 4 || trimmedQuery.any { it in charArrayOf('.', '।', '?', '!') } -> TargetGranularity.SENTENCE
            else -> TargetGranularity.WORD
        }
    }

    fun decideStyle(
        granularity: TargetGranularity,
        category: HighlightCategory,
        queryText: String,
        boundsWidthPx: Float,
        boundsHeightPx: Float,
        density: Float = 2.5f,
        explicitShape: SelectionShapeKind? = null,
        pointsNorm: List<Pair<Float, Float>> = emptyList(),
        angleDeg: Float = 0f,
        targetNormBounds: NormalizedRect01? = null,
        explicitArrowTailNorm: Pair<Float, Float>? = null
    ): MarkerVisualDecision {
        val safeDensity = density.coerceIn(1f, 4.5f)
        val widthDp = (boundsWidthPx / safeDensity).coerceAtLeast(4f)
        val heightDp = (boundsHeightPx / safeDensity).coerceAtLeast(4f)
        val aspect = widthDp / heightDp.coerceAtLeast(1f)
        val inverseAspect = heightDp / widthDp.coerceAtLeast(1f)

        val shape = explicitShape ?: when {
            pointsNorm.size >= 3 -> SelectionShapeKind.POLYGON
            granularity == TargetGranularity.UNDERLINE -> SelectionShapeKind.UNDERLINE
            granularity == TargetGranularity.ARROW -> SelectionShapeKind.ARROW
            granularity == TargetGranularity.POINT -> SelectionShapeKind.FOCUSED_DOT
            granularity == TargetGranularity.PARAGRAPH -> SelectionShapeKind.ROUNDED_BOX
            granularity == TargetGranularity.SENTENCE -> SelectionShapeKind.ROUNDED_BOX
            granularity == TargetGranularity.UI_CONTROL -> {
                if (widthDp <= 56f && heightDp <= 56f && aspect in 0.72f..1.38f) {
                    SelectionShapeKind.CIRCLE
                } else {
                    SelectionShapeKind.RECTANGLE
                }
            }
            granularity == TargetGranularity.OBJECT_SHAPE -> {
                when {
                    abs(angleDeg) > 6f || aspect >= 2.8f || inverseAspect >= 2.8f -> SelectionShapeKind.CAPSULE
                    widthDp <= 28f && heightDp <= 28f -> SelectionShapeKind.FOCUSED_DOT
                    aspect in 0.78f..1.28f && widthDp <= 110f -> SelectionShapeKind.CIRCLE
                    else -> SelectionShapeKind.ELLIPSE
                }
            }
            granularity == TargetGranularity.WORD -> {
                when {
                    widthDp <= 24f && heightDp <= 24f -> SelectionShapeKind.FOCUSED_DOT
                    category == HighlightCategory.VOCABULARY && widthDp <= 96f && aspect <= 1.8f -> SelectionShapeKind.CIRCLE
                    aspect >= 1.55f && heightDp <= 46f -> SelectionShapeKind.ROUNDED_BOX
                    else -> SelectionShapeKind.ELLIPSE
                }
            }
            else -> SelectionShapeKind.resolveAdaptive(
                category = category,
                queryText = queryText,
                boundsWidthPx = boundsWidthPx,
                boundsHeightPx = boundsHeightPx,
                density = safeDensity,
                pointsNorm = pointsNorm,
                angleDeg = angleDeg,
                granularity = granularity
            )
        }

        val strokeWidthDp = when (shape) {
            SelectionShapeKind.UNDERLINE -> when {
                heightDp <= 26f -> 2.1f
                else -> 2.6f
            }
            SelectionShapeKind.ARROW -> 2.8f
            SelectionShapeKind.FOCUSED_DOT -> 2.0f
            SelectionShapeKind.CIRCLE, SelectionShapeKind.ELLIPSE -> if (widthDp < 52f) 1.85f else 2.2f
            SelectionShapeKind.RECTANGLE -> 2.1f
            SelectionShapeKind.POLYGON, SelectionShapeKind.CAPSULE -> 2.2f
            SelectionShapeKind.ROUNDED_BOX -> if (granularity == TargetGranularity.WORD) 1.8f else 2.1f
        }

        val fillAlpha = when (shape) {
            SelectionShapeKind.UNDERLINE, SelectionShapeKind.ARROW -> 0.0f
            SelectionShapeKind.FOCUSED_DOT -> 0.16f
            SelectionShapeKind.ROUNDED_BOX -> when (granularity) {
                TargetGranularity.PARAGRAPH -> 0.16f
                TargetGranularity.SENTENCE -> 0.20f
                else -> when (category) {
                    HighlightCategory.AUDIO_SYNC -> 0.26f
                    HighlightCategory.VOCABULARY -> 0.22f
                    else -> 0.23f
                }
            }
            else -> 0.21f
        }

        val cornerRadiusDp = when (shape) {
            SelectionShapeKind.RECTANGLE -> 4f
            SelectionShapeKind.ROUNDED_BOX -> (minOf(widthDp, heightDp) * 0.22f).coerceIn(6f, 14f)
            SelectionShapeKind.CAPSULE -> minOf(widthDp, heightDp) * 0.5f
            else -> 10f
        }

        val resolvedTail = if (shape == SelectionShapeKind.ARROW) {
            explicitArrowTailNorm ?: targetNormBounds?.let { nb ->
                val dx = if (nb.centerX > 0.52f) -0.14f else 0.14f
                val dy = if (nb.centerY > 0.35f) -0.10f else 0.10f
                (nb.centerX + dx).coerceIn(0.03f, 0.97f) to (nb.centerY + dy).coerceIn(0.03f, 0.97f)
            }
        } else {
            null
        }

        return MarkerVisualDecision(
            granularity = granularity,
            shape = shape,
            strokeWidthDp = strokeWidthDp,
            fillAlpha = fillAlpha,
            cornerRadiusDp = cornerRadiusDp,
            arrowTailNorm = resolvedTail
        )
    }

    private fun hasAny(text: String, keywords: List<String>): Boolean = keywords.any { text.contains(it) }
}
