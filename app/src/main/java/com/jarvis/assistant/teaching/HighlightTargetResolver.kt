package com.jarvis.assistant.teaching

import android.graphics.Bitmap
import android.graphics.Rect
import com.jarvis.assistant.vision.ScreenCaptureManager
import com.jarvis.assistant.vision.ScreenTextAndRegionAnalyzer
import com.jarvis.assistant.vision.UiElementInfo
import java.util.Locale
import kotlin.math.abs

data class ResolvedScreenCandidate(
    val normBounds: NormalizedRect01,
    val granularity: TargetGranularity,
    val decision: MarkerVisualDecision,
    val source: String,
    val matchedText: String,
    val confidence: Float
)

sealed class TargetResolutionOutcome {
    data class Resolved(val targets: List<ResolvedScreenCandidate>) : TargetResolutionOutcome()
    data class Ambiguous(
        val query: String,
        val candidates: List<ResolvedScreenCandidate>,
        val clarificationQuestion: String
    ) : TargetResolutionOutcome()
    data class NotFound(val query: String, val reason: String) : TargetResolutionOutcome()
}

/**
 * Multi-source target resolution engine fusing Accessibility character/node bounds,
 * wrapped-line estimation, Bitmap ink projection, and model-provided visual coordinates.
 * Never fabricates missing targets or inflates a single word highlight to a whole sentence.
 */
object HighlightTargetResolver {

    fun resolveScreenTargets(
        queryText: String,
        elements: List<UiElementInfo>,
        screenWidthPx: Int,
        screenHeightPx: Int,
        density: Float = 2.5f,
        bitmapSnapshot: Bitmap? = ScreenCaptureManager.getInstance().getLatestBitmapSnapshot(),
        modelNormBounds: NormalizedRect01? = null,
        explicitShape: SelectionShapeKind? = null,
        explicitGranularity: TargetGranularity? = null,
        category: HighlightCategory = HighlightCategory.IMPORTANT,
        label: String = "",
        pointsNorm: List<Pair<Float, Float>> = emptyList(),
        angleDeg: Float = 0f,
        arrowTailNorm: Pair<Float, Float>? = null,
        contextHint: String = "",
        cursorOffsetHint: Int? = null,
        allowMultipleMatches: Boolean = false,
        recycleSnapshotWhenDone: Boolean = true
    ): TargetResolutionOutcome {
        val cleanQuery = StudyModePolicy.cleanBrokenScreenRubySpacing(queryText).trim()
        val resolvedGranularity = explicitGranularity ?: MarkerDecisionEngine.inferGranularity(
            queryText = cleanQuery,
            label = label,
            explicitShape = explicitShape,
            pointsNorm = pointsNorm,
            isUiControl = false,
            userInstruction = contextHint
        )

        try {
            if (cleanQuery.isBlank() && modelNormBounds == null && pointsNorm.size < 3) {
                return TargetResolutionOutcome.NotFound(
                    query = queryText,
                    reason = "No target text, contour, or coordinates were provided."
                )
            }

            // 1. Collect Accessibility matches (exact character location or wrapped-line sub-bounds)
            val a11yCandidates = if (cleanQuery.isNotBlank() && screenWidthPx > 0 && screenHeightPx > 0) {
                collectAccessibilityCandidates(
                    query = cleanQuery,
                    elements = elements,
                    screenWidthPx = screenWidthPx,
                    screenHeightPx = screenHeightPx,
                    density = density,
                    granularity = resolvedGranularity,
                    bitmapSnapshot = bitmapSnapshot,
                    explicitShape = explicitShape,
                    category = category,
                    label = label,
                    pointsNorm = pointsNorm,
                    angleDeg = angleDeg,
                    arrowTailNorm = arrowTailNorm,
                    contextHint = contextHint,
                    cursorOffsetHint = cursorOffsetHint
                )
            } else {
                emptyList()
            }

            if (a11yCandidates.isNotEmpty()) {
                return selectOrDisambiguate(
                    query = cleanQuery,
                    candidates = a11yCandidates,
                    allowMultipleMatches = allowMultipleMatches,
                    contextHint = contextHint
                )
            }

            // 2. Model/Visual coordinate candidate (e.g. WebView canvas, PDF image, camera/UI icon)
            if (modelNormBounds != null) {
                val validatedVisual = validateAndRefineVisualCandidate(
                    normBounds = modelNormBounds,
                    query = cleanQuery,
                    granularity = resolvedGranularity,
                    explicitShape = explicitShape,
                    category = category,
                    label = label,
                    pointsNorm = pointsNorm,
                    angleDeg = angleDeg,
                    arrowTailNorm = arrowTailNorm,
                    screenWidthPx = screenWidthPx,
                    screenHeightPx = screenHeightPx,
                    density = density,
                    bitmapSnapshot = bitmapSnapshot
                )
                if (validatedVisual != null) {
                    return TargetResolutionOutcome.Resolved(listOf(validatedVisual))
                }
                return TargetResolutionOutcome.NotFound(
                    query = cleanQuery.ifBlank { label },
                    reason = "Visual candidate rejected: oversized sentence-width box for word request or empty background region."
                )
            }

            return TargetResolutionOutcome.NotFound(
                query = cleanQuery,
                reason = "Target '$cleanQuery' could not be grounded in the current screen state."
            )
        } finally {
            if (recycleSnapshotWhenDone && bitmapSnapshot != null && !bitmapSnapshot.isRecycled) {
                runCatching { bitmapSnapshot.recycle() }
            }
        }
    }

    private data class ScoredA11yMatch(
        val candidate: ResolvedScreenCandidate,
        val score: Int
    )

    private fun collectAccessibilityCandidates(
        query: String,
        elements: List<UiElementInfo>,
        screenWidthPx: Int,
        screenHeightPx: Int,
        density: Float,
        granularity: TargetGranularity,
        bitmapSnapshot: Bitmap?,
        explicitShape: SelectionShapeKind?,
        category: HighlightCategory,
        label: String,
        pointsNorm: List<Pair<Float, Float>>,
        angleDeg: Float,
        arrowTailNorm: Pair<Float, Float>?,
        contextHint: String,
        cursorOffsetHint: Int?
    ): List<ResolvedScreenCandidate> {
        val nonGiant = elements.filter { el ->
            val wRatio = el.bounds.width().toFloat() / screenWidthPx.coerceAtLeast(1)
            val hRatio = el.bounds.height().toFloat() / screenHeightPx.coerceAtLeast(1)
            !(wRatio > 0.96f && hRatio > 0.90f)
        }.ifEmpty { elements }

        val matches = mutableListOf<ScoredA11yMatch>()
        val contextLower = contextHint.lowercase(Locale.ROOT)
        val wantFirst = listOf("first", "প্রথম", "উপরের", "top").any { contextLower.contains(it) }
        val wantLast = listOf("last", "শেষ", "নিচের", "bottom").any { contextLower.contains(it) }

        for (el in nonGiant) {
            val cleanText = StudyModePolicy.cleanBrokenScreenRubySpacing(el.text)
            val cleanDesc = StudyModePolicy.cleanBrokenScreenRubySpacing(el.contentDescription)
            val useText = cleanText.contains(query, ignoreCase = true)
            val useDesc = !useText && cleanDesc.contains(query, ignoreCase = true)
            if (!useText && !useDesc) continue

            val sourceString = if (useText) cleanText else cleanDesc
            val spans = ScreenTextAndRegionAnalyzer.findMatchingSpans(sourceString, query, granularity)
            if (spans.isEmpty()) continue

            val isUiControl = (el.isClickable || el.isCheckable || el.isEditable) &&
                sourceString.equals(query, ignoreCase = true)
            val effectiveGranularity = if (isUiControl && explicitGranularityForControl(granularity)) {
                TargetGranularity.UI_CONTROL
            } else {
                granularity
            }

            for (span in spans) {
                val rectPx = if (useText && el.node != null) {
                    ScreenTextAndRegionAnalyzer.resolveNodeSubrangeBoundsPx(
                        node = el.node,
                        nodeBoundsPx = el.bounds,
                        fullText = sourceString,
                        startIdx = span.start,
                        endExclusive = span.endExclusive,
                        screenWidthPx = screenWidthPx,
                        screenHeightPx = screenHeightPx,
                        density = density
                    )
                } else {
                    ScreenTextAndRegionAnalyzer.estimateWrappedSubstringBoundsPx(
                        nodeBounds = el.bounds,
                        fullText = sourceString,
                        startIdx = span.start,
                        endExclusive = span.endExclusive,
                        density = density
                    )
                } ?: continue

                var norm = ScreenTextAndRegionAnalyzer.toNormalized01(rectPx, screenWidthPx, screenHeightPx)
                    ?: continue

                if (bitmapSnapshot != null && !bitmapSnapshot.isRecycled) {
                    val metrics = ScreenTextAndRegionAnalyzer.inspectRegionInkMetrics(bitmapSnapshot, norm)
                    if (metrics.tightenedBoundsNorm != null &&
                        (effectiveGranularity == TargetGranularity.WORD || effectiveGranularity == TargetGranularity.POINT) &&
                        metrics.foregroundFraction > 0.01f
                    ) {
                        val tightened = metrics.tightenedBoundsNorm
                        if (tightened.width <= norm.width * 0.92f && tightened.height <= norm.height * 1.15f &&
                            tightened.width >= 0.012f && tightened.height >= 0.01f
                        ) {
                            norm = tightened
                        }
                    }
                }

                // Prevent oversized single-word highlight when sub-slicing failed on a massive block
                if (effectiveGranularity == TargetGranularity.WORD &&
                    (norm.height > 0.14f || norm.width > 0.78f) &&
                    sourceString.length > query.length * 2
                ) {
                    continue
                }

                val decision = MarkerDecisionEngine.decideStyle(
                    granularity = effectiveGranularity,
                    category = category,
                    queryText = span.matchedText,
                    boundsWidthPx = norm.width * screenWidthPx,
                    boundsHeightPx = norm.height * screenHeightPx,
                    density = density,
                    explicitShape = explicitShape,
                    pointsNorm = pointsNorm,
                    angleDeg = angleDeg,
                    targetNormBounds = norm,
                    explicitArrowTailNorm = arrowTailNorm
                )

                var score = 100
                if (sourceString.equals(query, ignoreCase = true)) score += 60
                if (ScreenTextAndRegionAnalyzer.isWordBoundaryMatch(sourceString, span.start, span.endExclusive)) score += 25
                if (el.text.contains(" • ")) score -= 80
                if (el.isEditable && cursorOffsetHint != null && cursorOffsetHint >= 0) {
                    val dist = abs(span.start - cursorOffsetHint)
                    score += (45 - (dist / 4)).coerceIn(0, 45)
                }
                if (contextHint.isNotBlank()) {
                    val windowStart = (span.start - 36).coerceAtLeast(0)
                    val windowEnd = (span.endExclusive + 36).coerceAtMost(sourceString.length)
                    val localWindow = sourceString.substring(windowStart, windowEnd).lowercase(Locale.ROOT)
                    val hintTokens = contextLower.split(Regex("\\s+")).filter { it.length >= 3 && !it.equals(query, true) }
                    score += hintTokens.count { localWindow.contains(it) } * 30
                }
                if (wantFirst) score += ((1f - norm.top) * 20f).toInt()
                if (wantLast) score += (norm.top * 20f).toInt()

                matches += ScoredA11yMatch(
                    candidate = ResolvedScreenCandidate(
                        normBounds = norm,
                        granularity = effectiveGranularity,
                        decision = decision,
                        source = "accessibility_fused",
                        matchedText = span.matchedText,
                        confidence = (score / 200f).coerceIn(0.4f, 0.99f)
                    ),
                    score = score
                )
            }
        }

        return matches
            .sortedWith(compareByDescending<ScoredA11yMatch> { it.score }.thenBy { it.candidate.normBounds.top })
            .map { it.candidate }
            .distinctBy { c ->
                val qx = (c.normBounds.centerX * 40).toInt()
                val qy = (c.normBounds.centerY * 40).toInt()
                qx to qy
            }
    }

    private fun explicitGranularityForControl(granularity: TargetGranularity): Boolean {
        return granularity != TargetGranularity.UNDERLINE &&
            granularity != TargetGranularity.ARROW &&
            granularity != TargetGranularity.POINT
    }

    private fun validateAndRefineVisualCandidate(
        normBounds: NormalizedRect01,
        query: String,
        granularity: TargetGranularity,
        explicitShape: SelectionShapeKind?,
        category: HighlightCategory,
        label: String,
        pointsNorm: List<Pair<Float, Float>>,
        angleDeg: Float,
        arrowTailNorm: Pair<Float, Float>?,
        screenWidthPx: Int,
        screenHeightPx: Int,
        density: Float,
        bitmapSnapshot: Bitmap?
    ): ResolvedScreenCandidate? {
        var refined = normBounds
        var confidence = 0.80f

        if (bitmapSnapshot != null && !bitmapSnapshot.isRecycled) {
            val metrics = ScreenTextAndRegionAnalyzer.inspectRegionInkMetrics(bitmapSnapshot, normBounds)
            // If visual model gave a large blank region (< 0.8% foreground pixels), reject fabricated box
            if (metrics.pixelCount >= 24 && metrics.foregroundFraction < 0.008f && granularity != TargetGranularity.POINT) {
                return null
            }
            // Reject or tighten word box that clearly swallows multiple text lines or many disconnected words
            if (granularity == TargetGranularity.WORD) {
                if (metrics.estimatedTextLineCount >= 2 && normBounds.height > 0.09f) {
                    return null
                }
                if (metrics.horizontalWordGapCount >= 3 && query.split(Regex("\\s+")).size <= 1 && normBounds.width > 0.45f) {
                    return null
                }
            }
            if (metrics.tightenedBoundsNorm != null && metrics.foregroundFraction > 0.012f &&
                metrics.tightenedBoundsNorm.width < normBounds.width * 0.92f &&
                metrics.tightenedBoundsNorm.width >= 0.012f
            ) {
                refined = metrics.tightenedBoundsNorm
                confidence = 0.88f
            }
        } else if (granularity == TargetGranularity.WORD && (normBounds.width > 0.72f || normBounds.height > 0.14f)) {
            return null
        }

        val effW = screenWidthPx.takeIf { it > 0 }?.toFloat() ?: 1080f
        val effH = screenHeightPx.takeIf { it > 0 }?.toFloat() ?: 2400f
        val decision = MarkerDecisionEngine.decideStyle(
            granularity = granularity,
            category = category,
            queryText = query,
            boundsWidthPx = refined.width * effW,
            boundsHeightPx = refined.height * effH,
            density = density,
            explicitShape = explicitShape,
            pointsNorm = pointsNorm,
            angleDeg = angleDeg,
            targetNormBounds = refined,
            explicitArrowTailNorm = arrowTailNorm
        )
        return ResolvedScreenCandidate(
            normBounds = refined,
            granularity = granularity,
            decision = decision,
            source = "visual_bitmap_verified",
            matchedText = query.ifBlank { label },
            confidence = confidence
        )
    }

    private fun selectOrDisambiguate(
        query: String,
        candidates: List<ResolvedScreenCandidate>,
        allowMultipleMatches: Boolean,
        contextHint: String
    ): TargetResolutionOutcome {
        if (candidates.size == 1 || allowMultipleMatches) {
            return TargetResolutionOutcome.Resolved(candidates)
        }
        val top = candidates[0]
        val second = candidates[1]
        val clearlyDistinctTop = (top.confidence - second.confidence) >= 0.12f || contextHint.isNotBlank()
        if (clearlyDistinctTop) {
            return TargetResolutionOutcome.Resolved(listOf(top))
        }
        return TargetResolutionOutcome.Ambiguous(
            query = query,
            candidates = candidates.take(4),
            clarificationQuestion = "স্ক্রিনে '$query' একাধিক জায়গায় (${candidates.size}টি) দেখা যাচ্ছে — উপরেরটা না নিচেরটা মার্ক করবো?"
        )
    }
}
