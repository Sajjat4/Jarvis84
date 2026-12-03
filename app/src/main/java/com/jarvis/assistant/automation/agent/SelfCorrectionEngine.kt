package com.jarvis.assistant.automation.agent

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService
import com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger
import com.jarvis.assistant.teaching.ExternalHighlightBox
import com.jarvis.assistant.teaching.HighlightTargetResolver
import com.jarvis.assistant.teaching.MarkerDecisionEngine
import com.jarvis.assistant.teaching.NormalizedRect01
import com.jarvis.assistant.teaching.SelectionShapeKind
import com.jarvis.assistant.teaching.TargetGranularity
import com.jarvis.assistant.teaching.TargetResolutionOutcome
import com.jarvis.assistant.teaching.TeachingOverlayCoordinator
import com.jarvis.assistant.vision.ScreenCaptureManager
import com.jarvis.assistant.vision.ScreenTextAndRegionAnalyzer
import com.jarvis.assistant.vision.UiElementInfo
import com.jarvis.assistant.vision.UiGroundingEngine
import kotlin.math.abs

enum class HighlightDefectKind {
    NONE,
    OVERSIZED_FOR_GRANULARITY,
    EMPTY_OR_OFF_TARGET,
    SHIFTED_POSITION
}

data class HighlightAuditIssue(
    val boxId: String,
    val defect: HighlightDefectKind,
    val detail: String,
    val correctedBox: ExternalHighlightBox? = null
)

data class HighlightVerificationReport(
    val verified: Boolean,
    val issues: List<HighlightAuditIssue>,
    val correctedCount: Int,
    val removedCount: Int,
    val message: String
)

/**
 * Closed-loop SelfCorrectionEngine verifying actual visual & structural outcomes after
 * highlighting, typing, editing, deleting, clicking, scrolling, or messaging.
 * Detects oversized vocabulary boxes, off-target/shifted boxes, and missing outcomes,
 * applies targeted corrections, and re-verifies before reporting success.
 */
object SelfCorrectionEngine {

    private const val TAG = "SelfCorrectionEngine"
    private val groundingEngine by lazy { UiGroundingEngine() }

    /**
     * Audits rendered [boxes] against live Accessibility UI elements + clean screen [bitmap].
     * Automatically corrects oversized or slightly shifted boxes using [HighlightTargetResolver],
     * removes ungroundable ghost marks rather than keeping wrong highlights, and re-verifies.
     */
    fun verifyAndCorrectHighlights(
        boxes: List<ExternalHighlightBox>,
        elements: List<UiElementInfo>,
        screenWidthPx: Int,
        screenHeightPx: Int,
        density: Float = 2.5f,
        bitmap: Bitmap? = ScreenCaptureManager.getInstance().getLatestBitmapSnapshot(),
        applyToCoordinator: Boolean = true,
        recycleBitmap: Boolean = true
    ): HighlightVerificationReport {
        if (boxes.isEmpty()) {
            return HighlightVerificationReport(
                verified = false,
                issues = emptyList(),
                correctedCount = 0,
                removedCount = 0,
                message = "No active highlights to verify."
            )
        }

        val issues = mutableListOf<HighlightAuditIssue>()
        val corrections = mutableListOf<ExternalHighlightBox>()
        val idsToRemove = mutableSetOf<String>()

        try {
            for (box in boxes) {
                val query = box.targetText.ifBlank { box.label }.trim()
                val granularity = box.targetGranularity ?: MarkerDecisionEngine.inferGranularity(
                    queryText = query,
                    label = box.label,
                    explicitShape = box.preferredShape,
                    pointsNorm = box.pointsNorm
                )

                val defect = detectBoxDefect(
                    box = box,
                    granularity = granularity,
                    bitmap = bitmap,
                    screenWidthPx = screenWidthPx,
                    screenHeightPx = screenHeightPx
                )
                if (defect == HighlightDefectKind.NONE) continue

                val reResolved = if (query.isNotBlank()) {
                    HighlightTargetResolver.resolveScreenTargets(
                        queryText = query,
                        elements = elements,
                        screenWidthPx = screenWidthPx,
                        screenHeightPx = screenHeightPx,
                        density = density,
                        bitmapSnapshot = bitmap,
                        modelNormBounds = null,
                        explicitShape = box.preferredShape,
                        explicitGranularity = granularity,
                        category = box.category,
                        label = box.label,
                        pointsNorm = box.pointsNorm,
                        angleDeg = box.angleDeg,
                        arrowTailNorm = box.arrowTailNorm,
                        recycleSnapshotWhenDone = false
                    )
                } else {
                    TargetResolutionOutcome.NotFound("", "No query text to re-ground")
                }

                when (reResolved) {
                    is TargetResolutionOutcome.Resolved -> {
                        val best = reResolved.targets.first()
                        val refinedBox = box.copy(
                            normBounds = best.normBounds,
                            preferredShape = best.decision.shape,
                            strokeWidthDp = best.decision.strokeWidthDp,
                            targetGranularity = best.granularity,
                            arrowTailNorm = best.decision.arrowTailNorm ?: box.arrowTailNorm,
                            correctionOfId = box.id
                        )
                        val postDefect = detectBoxDefect(
                            box = refinedBox,
                            granularity = best.granularity,
                            bitmap = bitmap,
                            screenWidthPx = screenWidthPx,
                            screenHeightPx = screenHeightPx
                        )
                        if (postDefect == HighlightDefectKind.NONE) {
                            corrections += refinedBox
                            issues += HighlightAuditIssue(
                                boxId = box.id,
                                defect = defect,
                                detail = "Auto-corrected ${defect.name} to exact tight bounds",
                                correctedBox = refinedBox
                            )
                        } else {
                            idsToRemove += box.id
                            issues += HighlightAuditIssue(
                                boxId = box.id,
                                defect = defect,
                                detail = "Removed unverified mark after correction attempt remained ${postDefect.name}"
                            )
                        }
                    }
                    else -> {
                        // Try pure bitmap tightening if we only have visual ink inside existing box
                        val tightened = if (bitmap != null && !bitmap.isRecycled && defect == HighlightDefectKind.OVERSIZED_FOR_GRANULARITY) {
                            ScreenTextAndRegionAnalyzer.inspectRegionInkMetrics(bitmap, box.normBounds).tightenedBoundsNorm
                        } else null

                        if (tightened != null && isAcceptableWordOrTargetBox(tightened, granularity)) {
                            val tightenedBox = box.copy(normBounds = tightened, correctionOfId = box.id)
                            corrections += tightenedBox
                            issues += HighlightAuditIssue(
                                boxId = box.id,
                                defect = defect,
                                detail = "Tightened bounds using clean-screen ink projection",
                                correctedBox = tightenedBox
                            )
                        } else if (defect == HighlightDefectKind.EMPTY_OR_OFF_TARGET ||
                            defect == HighlightDefectKind.OVERSIZED_FOR_GRANULARITY
                        ) {
                            idsToRemove += box.id
                            issues += HighlightAuditIssue(
                                boxId = box.id,
                                defect = defect,
                                detail = "Removed inaccurate highlight; exact target boundaries could not be confirmed"
                            )
                        }
                    }
                }
            }

            if (applyToCoordinator && (corrections.isNotEmpty() || idsToRemove.isNotEmpty())) {
                val current = TeachingOverlayCoordinator.highlightEngine.externalBoxes.value
                val correctedMap = corrections.associateBy { it.id }
                val updated = current.mapNotNull { existing ->
                    when {
                        existing.id in idsToRemove -> null
                        existing.id in correctedMap -> correctedMap[existing.id]
                        else -> existing
                    }
                }
                TeachingOverlayCoordinator.highlightEngine.setExternalBoxes(updated)
            }

            val remainingValid = boxes.size - idsToRemove.size
            val allVerified = remainingValid > 0 && issues.all { it.correctedBox != null }
            JarvisDiagnosticsLogger.logProcessing(
                action = "highlight_self_correction_audit",
                target = "${boxes.size} mark(s)",
                verified = allVerified,
                detail = "corrected=${corrections.size}, removed=${idsToRemove.size}, issues=${issues.size}"
            )
            return HighlightVerificationReport(
                verified = allVerified,
                issues = issues,
                correctedCount = corrections.size,
                removedCount = idsToRemove.size,
                message = when {
                    issues.isEmpty() -> "Verified ${boxes.size} highlight(s) accurately cover only intended target(s)."
                    allVerified -> "Corrected ${corrections.size} oversized/shifted highlight(s) and re-verified boundaries."
                    else -> "Removed ${idsToRemove.size} unverified highlight(s); ${corrections.size} corrected."
                }
            )
        } finally {
            if (recycleBitmap && bitmap != null && !bitmap.isRecycled) {
                runCatching { bitmap.recycle() }
            }
        }
    }

    fun verifyAndCorrectActiveOverlay(context: Context): HighlightVerificationReport {
        val boxes = TeachingOverlayCoordinator.highlightEngine.externalBoxes.value
        val service = JarvisAccessibilityService.instance
        val root = service?.getAppRootNode() ?: service?.getActiveRootNode()
        val elements = if (root != null) groundingEngine.scanScreen(root) else emptyList()
        val dims = service?.getRealScreenDimensions()
            ?: (context.resources.displayMetrics.widthPixels to context.resources.displayMetrics.heightPixels)
        val density = context.resources.displayMetrics.density
        return verifyAndCorrectHighlights(
            boxes = boxes,
            elements = elements,
            screenWidthPx = dims.first,
            screenHeightPx = dims.second,
            density = density,
            bitmap = ScreenCaptureManager.getInstance().getLatestBitmapSnapshot(),
            applyToCoordinator = true
        )
    }

    internal fun detectBoxDefect(
        box: ExternalHighlightBox,
        granularity: TargetGranularity,
        bitmap: Bitmap?,
        screenWidthPx: Int,
        screenHeightPx: Int
    ): HighlightDefectKind {
        val b = box.normBounds
        val singleWordQuery = box.targetText.trim().split(Regex("\\s+")).filter { it.isNotBlank() }.size <= 1
        val wordCount = box.targetText.trim().split(Regex("\\s+")).filter { it.isNotBlank() }.size.coerceAtLeast(1)

        if (granularity == TargetGranularity.WORD) {
            if (b.height > 0.11f || (singleWordQuery && b.width > 0.56f)) {
                return HighlightDefectKind.OVERSIZED_FOR_GRANULARITY
            }
        }

        if (granularity == TargetGranularity.POINT && (b.width > 0.12f || b.height > 0.12f)) {
            return HighlightDefectKind.OVERSIZED_FOR_GRANULARITY
        }

        if (bitmap != null && !bitmap.isRecycled) {
            val metrics = ScreenTextAndRegionAnalyzer.inspectRegionInkMetrics(bitmap, b)
            if (metrics.pixelCount >= 24 && metrics.foregroundFraction < 0.008f &&
                granularity != TargetGranularity.POINT && box.preferredShape != SelectionShapeKind.ARROW
            ) {
                return HighlightDefectKind.EMPTY_OR_OFF_TARGET
            }
            if (granularity == TargetGranularity.WORD &&
                (metrics.estimatedTextLineCount >= 2 && b.height > 0.06f ||
                    (wordCount == 1 && metrics.horizontalWordGapCount >= 2 && b.width > 0.34f))
            ) {
                return HighlightDefectKind.OVERSIZED_FOR_GRANULARITY
            }
            val tight = metrics.tightenedBoundsNorm
            if (tight != null && metrics.foregroundFraction > 0.01f && granularity != TargetGranularity.PARAGRAPH) {
                val shiftX = abs(tight.centerX - b.centerX)
                val shiftY = abs(tight.centerY - b.centerY)
                if ((shiftX > b.width * 0.35f || shiftY > b.height * 0.35f) &&
                    (tight.width < b.width * 0.72f || tight.height < b.height * 0.72f)
                ) {
                    return HighlightDefectKind.SHIFTED_POSITION
                }
            }
        }

        val pxW = b.width * screenWidthPx.coerceAtLeast(1)
        val pxH = b.height * screenHeightPx.coerceAtLeast(1)
        if (pxW < 4f || pxH < 4f) {
            return HighlightDefectKind.EMPTY_OR_OFF_TARGET
        }
        return HighlightDefectKind.NONE
    }

    private fun isAcceptableWordOrTargetBox(bounds: NormalizedRect01, granularity: TargetGranularity): Boolean {
        return when (granularity) {
            TargetGranularity.WORD -> bounds.width <= 0.50f && bounds.height <= 0.10f
            TargetGranularity.POINT -> bounds.width <= 0.12f && bounds.height <= 0.12f
            else -> bounds.width <= 0.94f && bounds.height <= 0.85f
        }
    }

    /**
     * Generic closed-loop execute -> verify -> self-correct -> re-verify runner for screen actions.
     */
    suspend fun <T> executeWithVerification(
        actionName: String,
        maxCorrections: Int = 2,
        execute: suspend (attempt: Int) -> T,
        verify: suspend (result: T, attempt: Int) -> VerificationResult,
        correct: suspend (result: T, verification: VerificationResult, attempt: Int) -> Boolean
    ): Pair<T?, VerificationResult> {
        var lastResult: T? = null
        var lastVerification = VerificationResult(isVerified = false, reason = "$actionName was not executed")

        for (attempt in 0..maxCorrections) {
            val result = execute(attempt)
            lastResult = result
            val verification = verify(result, attempt)
            lastVerification = verification
            if (verification.isVerified) {
                JarvisDiagnosticsLogger.logProcessing(
                    action = "self_correction_verified",
                    target = actionName,
                    verified = true,
                    detail = "attempt=${attempt + 1} | ${verification.reason}"
                )
                return result to verification
            }
            Log.w(TAG, "Verification failed on $actionName (attempt ${attempt + 1}): ${verification.reason}")
            if (attempt < maxCorrections && verification.isRetryable) {
                val recovered = correct(result, verification, attempt)
                if (!recovered) break
            } else {
                break
            }
        }
        return lastResult to lastVerification
    }
}
