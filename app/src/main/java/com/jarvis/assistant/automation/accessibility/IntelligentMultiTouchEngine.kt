package com.jarvis.assistant.automation.accessibility

import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import com.jarvis.assistant.vision.UiElementInfo
import com.jarvis.assistant.vision.UiGroundingEngine
import java.util.Locale
import kotlin.math.abs

/**
 * Intelligent Multi-Touch Planning & Execution Engine.
 *
 * Ensures every multi-touch tap, permission/list batch decision, and multi-finger game
 * control gesture is grounded against screen geometry and Accessibility hierarchy before
 * dispatch—never blindly tapping random spots.
 */
object IntelligentMultiTouchEngine {

    /** Normalized 0..1000 stroke specification (used for games, sliders, multi-finger combos, or grounded taps). */
    data class FingerStrokeSpec(
        val startX: Int,
        val startY: Int,
        val endX: Int? = null,
        val endY: Int? = null,
        val durationMs: Long = 80L,
        val startDelayMs: Long = 0L,
        val label: String = ""
    )

    /** Pixel-space stroke ready for GestureDescription injection. */
    data class PixelStroke(
        val startX: Float,
        val startY: Float,
        val endX: Float,
        val endY: Float,
        val durationMs: Long,
        val startDelayMs: Long,
        val label: String = ""
    )

    /** Semantic batch target (e.g., list row + Allow / Not allow / switch / checkbox). */
    data class SemanticBatchTarget(
        val targetName: String,
        val actionButton: String? = null,
        val isToggle: Boolean = false,
        val elementId: Int? = null
    )

    data class ResolvedSemanticAction(
        val request: SemanticBatchTarget,
        val resolvedElement: UiElementInfo,
        val pixelStroke: PixelStroke
    )

    enum class ExecutionStrategy {
        SIMULTANEOUS,
        STAGGERED_GESTURE,
        VERIFIED_SEQUENTIAL
    }

    data class SemanticBatchPlan(
        val resolved: List<ResolvedSemanticAction>,
        val unresolved: List<SemanticBatchTarget>,
        val recommendedStrategy: ExecutionStrategy
    )

    data class MultiTouchReport(
        val success: Boolean,
        val strategyUsed: String,
        val requestedCount: Int,
        val executedCount: Int,
        val verifiedCount: Int,
        val details: List<String>,
        val message: String,
        val screenSummary: String = ""
    )

    private val dialogTransitionWords = setOf(
        "allow", "don't allow", "dont allow", "not allow", "deny", "only this time",
        "while using the app", "always allow", "ask every time", "install", "uninstall",
        "delete", "confirm", "continue", "next", "ok", "cancel", "open", "submit", "send"
    )

    /**
     * Resolves a list of requested semantic screen targets against the active Accessibility elements.
     * Supports list-row sub-actions (e.g., row="Camera" + action="Allow", row="Contacts" + action="Not allow"),
     * switches/checkboxes, and avoids giant wrapper containers or duplicate taps on identical bounds.
     */
    fun planSemanticActions(
        elements: List<UiElementInfo>,
        requests: List<SemanticBatchTarget>,
        screenWidth: Int,
        screenHeight: Int,
        groundingEngine: UiGroundingEngine = UiGroundingEngine()
    ): SemanticBatchPlan {
        if (elements.isEmpty() || requests.isEmpty() || screenWidth <= 0 || screenHeight <= 0) {
            return SemanticBatchPlan(emptyList(), requests, ExecutionStrategy.VERIFIED_SEQUENTIAL)
        }

        val resolved = mutableListOf<ResolvedSemanticAction>()
        val unresolved = mutableListOf<SemanticBatchTarget>()
        val usedRects = mutableSetOf<Rect>()
        val screenArea = screenWidth.toLong() * screenHeight.toLong()
        val rowBandPx = (screenHeight * 0.085f).toInt().coerceIn(72, 190)

        for (req in requests) {
            val matched = resolveSingleTarget(
                elements = elements,
                req = req,
                rowBandPx = rowBandPx,
                screenArea = screenArea,
                usedRects = usedRects,
                groundingEngine = groundingEngine
            )

            if (matched == null) {
                unresolved += req
                continue
            }

            val cx = matched.bounds.exactCenterX().coerceIn(4f, (screenWidth - 4).toFloat())
            val cy = matched.bounds.exactCenterY().coerceIn(4f, (screenHeight - 4).toFloat())
            usedRects += Rect(matched.bounds)

            resolved += ResolvedSemanticAction(
                request = req,
                resolvedElement = matched,
                pixelStroke = PixelStroke(
                    startX = cx,
                    startY = cy,
                    endX = cx + 1f,
                    endY = cy + 1f,
                    durationMs = 60L,
                    startDelayMs = 0L,
                    label = buildString {
                        append(req.targetName)
                        if (!req.actionButton.isNullOrBlank()) {
                            append(" -> ")
                            append(req.actionButton)
                        }
                    }
                )
            )
        }

        // Choose safe intelligent strategy:
        // - If any item is a system dialog / navigation / modal button or action changes list structure,
        //   VERIFIED_SEQUENTIAL ensures the next row's refreshed coordinates aren't clicked blindly!
        // - If all resolved elements are persistent non-overlapping switches/checkboxes/chips on the same list,
        //   STAGGERED_GESTURE or SIMULTANEOUS fires them in one coordinated multi-touch burst.
        val triggersModalOrLayoutShift = resolved.any { action ->
            val lbl = action.resolvedElement.primaryLabel.lowercase(Locale.ROOT)
            val act = action.request.actionButton?.lowercase(Locale.ROOT).orEmpty()
            dialogTransitionWords.any { kw -> lbl == kw || lbl.contains(kw) || act == kw } ||
                !action.resolvedElement.isSwitchOrToggle() && !action.request.isToggle
        }

        val hasClosePoints = hasMinimumTouchSeparationIssue(resolved.map { it.pixelStroke }, minDistancePx = 56f)

        val strategy = when {
            resolved.size <= 1 -> ExecutionStrategy.VERIFIED_SEQUENTIAL
            triggersModalOrLayoutShift -> ExecutionStrategy.VERIFIED_SEQUENTIAL
            hasClosePoints -> ExecutionStrategy.STAGGERED_GESTURE
            resolved.size <= 10 -> ExecutionStrategy.SIMULTANEOUS
            else -> ExecutionStrategy.STAGGERED_GESTURE
        }

        return SemanticBatchPlan(resolved, unresolved, strategy)
    }

    private fun resolveSingleTarget(
        elements: List<UiElementInfo>,
        req: SemanticBatchTarget,
        rowBandPx: Int,
        screenArea: Long,
        usedRects: Set<Rect>,
        groundingEngine: UiGroundingEngine
    ): UiElementInfo? {
        val available = elements.filter { el ->
            el.bounds.width() > 4 && el.bounds.height() > 4 &&
                Rect(el.bounds) !in usedRects
        }

        // Case A: Row + Specific sub-action requested (e.g. targetName="Contacts", actionButton="Allow" / "Not allow")
        val subAction = req.actionButton?.trim()?.takeIf { it.isNotBlank() }
        if (subAction != null) {
            val anchor = findBestAnchor(available, req.targetName, req.elementId)
            if (anchor != null) {
                val actionLower = subAction.lowercase(Locale.ROOT)
                val isToggleAction = req.isToggle || actionLower in setOf("toggle", "on", "off", "enable", "disable", "check", "uncheck")
                val rowControls = available.filter { candidate ->
                    candidate.bounds != anchor.bounds &&
                        (candidate.isClickable || candidate.isCheckable) &&
                        !candidate.isEditable &&
                        (candidate.bounds.width().toLong() * candidate.bounds.height().toLong()) < (screenArea * 0.45) &&
                        abs(candidate.bounds.centerY() - anchor.bounds.centerY()) <= rowBandPx
                }

                if (isToggleAction) {
                    val rowSwitch = rowControls
                        .filter { it.isSwitchOrToggle() }
                        .minByOrNull { abs(it.bounds.centerY() - anchor.bounds.centerY()) }
                    if (rowSwitch != null) return rowSwitch
                }

                val exactSub = rowControls.filter { candidate ->
                    val lbl = candidate.primaryLabel.lowercase(Locale.ROOT)
                    val vid = candidate.viewId.substringAfterLast('/').lowercase(Locale.ROOT)
                    lbl == actionLower || vid == actionLower
                }.minByOrNull { it.bounds.width().toLong() * it.bounds.height().toLong() }
                if (exactSub != null) return exactSub

                val partialSub = rowControls.filter { candidate ->
                    val lbl = candidate.primaryLabel.lowercase(Locale.ROOT)
                    val vid = candidate.viewId.substringAfterLast('/').lowercase(Locale.ROOT)
                    matchesActionPhrase(lbl, actionLower) || matchesActionPhrase(vid, actionLower)
                }.minByOrNull { it.bounds.width().toLong() * it.bounds.height().toLong() }
                if (partialSub != null) return partialSub
            }
        }

        // Case B: Direct element / toggle grounding via UiGroundingEngine
        val grounded = groundingEngine.findTargetElement(
            elements = available,
            targetName = req.targetName,
            isToggleIntent = req.isToggle,
            elementId = req.elementId
        ) ?: return null

        // Avoid selecting huge outer card if a smaller clickable control with matching text/toggle exists inside it
        if (!req.isToggle && (grounded.bounds.width().toLong() * grounded.bounds.height().toLong()) > (screenArea * 0.40)) {
            val tighter = available.filter {
                it.id != grounded.id &&
                    it.isClickable &&
                    Rect(grounded.bounds).contains(it.bounds) &&
                    (it.bounds.width().toLong() * it.bounds.height().toLong()) < (grounded.bounds.width().toLong() * grounded.bounds.height().toLong())
            }.minByOrNull { it.bounds.width().toLong() * it.bounds.height().toLong() }
            if (tighter != null) return tighter
        }

        return grounded
    }

    private fun findBestAnchor(
        elements: List<UiElementInfo>,
        targetName: String,
        elementId: Int?
    ): UiElementInfo? {
        if (elementId != null && elementId > 0) {
            elements.firstOrNull { it.id == elementId }?.let { return it }
        }
        val query = targetName.trim().lowercase(Locale.ROOT)
        if (query.isBlank()) return null

        return elements.firstOrNull {
            it.text.equals(query, ignoreCase = true) || it.contentDescription.equals(query, ignoreCase = true)
        } ?: elements.filter {
            it.hasTextOrDesc && (it.primaryLabel.lowercase(Locale.ROOT).contains(query) ||
                query.contains(it.primaryLabel.lowercase(Locale.ROOT).takeIf { p -> p.length >= 3 } ?: "____"))
        }.minByOrNull { it.primaryLabel.length }
    }

    internal fun matchesActionPhrase(labelLower: String, actionLower: String): Boolean {
        if (labelLower.isBlank() || actionLower.isBlank()) return false
        val isNegativeLabel = labelLower.contains("don't") || labelLower.contains("dont") ||
            labelLower.contains("not allow") || labelLower.contains("deny") ||
            labelLower.contains("disallow") || labelLower.contains("decline") ||
            labelLower.contains("reject")
        // Prevent "allow" matching "not allow" / "don't allow"!
        if (actionLower == "allow" || actionLower == "grant" || actionLower == "accept") {
            return !isNegativeLabel && (labelLower.contains("allow") || labelLower.contains("while using") || labelLower.contains(actionLower))
        }
        if (actionLower in setOf("not allow", "don't allow", "dont allow", "deny", "block", "reject", "disallow")) {
            return isNegativeLabel || labelLower.contains(actionLower)
        }
        return labelLower.contains(actionLower)
    }

    /**
     * Converts normalized (0..1000) multi-finger stroke specifications into bounded pixel strokes.
     * Supports up to [maxStrokes] simultaneous or staggered fingers (for gaming, joysticks, sliders, multi-taps).
     */
    fun buildNormalizedStrokes(
        strokes: List<FingerStrokeSpec>,
        screenWidth: Int,
        screenHeight: Int,
        maxStrokes: Int = 10,
        maxDurationMs: Long = 10_000L
    ): List<PixelStroke> {
        if (strokes.isEmpty() || screenWidth <= 0 || screenHeight <= 0 || maxStrokes <= 0) return emptyList()
        val marginX = 4f.coerceAtMost(screenWidth / 4f)
        val marginY = 4f.coerceAtMost(screenHeight / 4f)
        val safeMaxDur = maxDurationMs.coerceIn(60L, 60_000L)

        return strokes.take(maxStrokes.coerceIn(1, 10)).map { spec ->
            val sx = ((spec.startX.coerceIn(0, 1000) / 1000f) * screenWidth)
                .coerceIn(marginX, screenWidth - marginX)
            val sy = ((spec.startY.coerceIn(0, 1000) / 1000f) * screenHeight)
                .coerceIn(marginY, screenHeight - marginY)
            val exRaw = spec.endX?.let { (it.coerceIn(0, 1000) / 1000f) * screenWidth } ?: (sx + 1f)
            val eyRaw = spec.endY?.let { (it.coerceIn(0, 1000) / 1000f) * screenHeight } ?: (sy + 1f)
            val ex = exRaw.coerceIn(marginX, screenWidth - marginX)
            val ey = eyRaw.coerceIn(marginY, screenHeight - marginY)

            PixelStroke(
                startX = sx,
                startY = sy,
                endX = ex,
                endY = ey,
                durationMs = spec.durationMs.coerceIn(30L, safeMaxDur),
                startDelayMs = spec.startDelayMs.coerceIn(0L, safeMaxDur - 30L),
                label = spec.label
            )
        }
    }

    /** Adjusts startDelayMs when dispatching sequential strokes inside a single staggered GestureDescription. */
    fun assignStaggeredDelays(strokes: List<PixelStroke>, staggerGapMs: Long = 85L): List<PixelStroke> {
        val gap = staggerGapMs.coerceIn(35L, 400L)
        return strokes.mapIndexed { idx, stroke ->
            val delay = stroke.startDelayMs + (idx * gap)
            stroke.copy(startDelayMs = delay, durationMs = stroke.durationMs.coerceIn(35L, 120L))
        }
    }

    /**
     * Checks if any two simultaneous taps are physically too close, which can cause Android
     * pointer palm-rejection or unintended pinch interpretation.
     */
    fun hasMinimumTouchSeparationIssue(strokes: List<PixelStroke>, minDistancePx: Float = 56f): Boolean {
        val minSq = minDistancePx * minDistancePx
        for (i in strokes.indices) {
            for (j in i + 1 until strokes.size) {
                val dx = strokes[i].startX - strokes[j].startX
                val dy = strokes[i].startY - strokes[j].startY
                if ((dx * dx + dy * dy) < minSq) return true
            }
        }
        return false
    }

    /** Builds an Android API 24+ multi-stroke GestureDescription ready for AccessibilityService dispatch. */
    fun buildGestureDescription(pixelStrokes: List<PixelStroke>): GestureDescription? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N || pixelStrokes.isEmpty()) return null
        val maxSupported = runCatching { GestureDescription.getMaxStrokeCount() }.getOrDefault(10).coerceIn(1, 10)
        val maxGestDur = runCatching { GestureDescription.getMaxGestureDuration() }.getOrDefault(60_000L).coerceAtLeast(1_000L)
        val builder = GestureDescription.Builder()

        for (stroke in pixelStrokes.take(maxSupported)) {
            val startTime = stroke.startDelayMs.coerceIn(0L, maxGestDur - 50L)
            val duration = stroke.durationMs.coerceIn(30L, maxGestDur - startTime)
            val path = Path().apply {
                moveTo(stroke.startX, stroke.startY)
                if (stroke.endX != stroke.startX || stroke.endY != stroke.startY) {
                    lineTo(stroke.endX, stroke.endY)
                }
            }
            builder.addStroke(GestureDescription.StrokeDescription(path, startTime, duration))
        }
        return builder.build()
    }
}
