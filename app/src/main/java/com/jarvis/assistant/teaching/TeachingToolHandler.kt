package com.jarvis.assistant.teaching

import android.content.Context
import android.provider.Settings
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService
import com.jarvis.assistant.ui.agent.FloatingVoiceController
import com.jarvis.assistant.vision.ScreenCaptureManager
import com.jarvis.assistant.vision.UiGroundingEngine
import com.jarvis.assistant.vision.camera.CameraControlAction
import com.jarvis.assistant.vision.camera.MathStep
import com.jarvis.assistant.vision.camera.VisionCameraCoordinator
import com.jarvis.assistant.vision.camera.VisionMark
import com.jarvis.assistant.vision.camera.VisionObjectType
import org.json.JSONArray
import org.json.JSONObject

/**
 * Clean JSON-to-engine dispatcher for all Smart Teaching & Vision Camera AI tool calls:
 *  - focus_target
 *  - highlight_ranges
 *  - show_quiz
 *  - camera_control
 *  - vision_mark
 *  - legacy highlight_screen_region (routed through Smart Teaching overlay)
 */
object TeachingToolHandler {

    private val screenGroundingEngine by lazy { UiGroundingEngine() }

    fun execute(
        context: Context,
        toolName: String,
        args: JSONObject
    ): JSONObject {
        val result = JSONObject()
        syncOrbOrigin(context)
        val isScreenSharingNow = ScreenCaptureManager.getInstance().isScreenShareActive()

        when (toolName) {
            "focus_target" -> {
                if (!TeachingOverlayCoordinator.SCREEN_HIGHLIGHT_FEATURE_ENABLED) {
                    TeachingOverlayCoordinator.stopScreenHighlightsAndHideOverlay()
                    com.jarvis.assistant.ui.agent.ScreenHighlightOverlay.clear()
                    result.put("success", false)
                    result.put("verified", false)
                    result.put("disabled", true)
                    result.put("message", "Screen highlighting has been disabled. Answer directly from the shared screen without drawing overlays.")
                    return result
                }
                val targetId = args.optString("target_id", "").trim()
                val queryText = args.optString("query_text", "").trim()
                val label = args.optString("label", "").trim()
                val category = HighlightCategory.parse(args.optString("category", "important"))
                val autoScroll = args.optBoolean("auto_scroll", true)
                val autoGround = args.optBoolean("auto_ground", false)
                val preferredShape = SelectionShapeKind.fromWire(args.optString("shape"))
                val explicitGranularity = parseGranularity(args.optString("granularity", ""))
                val contextHint = args.optString("context_hint", "").trim()
                val pointsNorm = TeachingCoordinateParser.parsePointsNorm01(args)
                val angleDeg = TeachingCoordinateParser.parseAngleDeg(args)
                val parsedBox = TeachingCoordinateParser.parseNormalizedBox(args, treatMissingSizeAsPoint = true)
                val explicitArrowTail = parseArrowTailNorm(args)
                val explicitStrokeDp = args.optDouble("stroke_width_dp", -1.0).toFloat().takeIf { it in 1.0f..8.0f }

                val resolution = if (isScreenSharingNow || TeachingOverlayCoordinator.surfaceMode.value != TeachingSurfaceMode.TEACHING_IN_APP) {
                    val service = JarvisAccessibilityService.instance
                    val root = service?.getAppRootNode() ?: service?.getActiveRootNode()
                    val elements = if (root != null) screenGroundingEngine.scanScreen(root) else emptyList()
                    val dims = service?.getRealScreenDimensions()
                        ?: (context.resources.displayMetrics.widthPixels to context.resources.displayMetrics.heightPixels)
                    HighlightTargetResolver.resolveScreenTargets(
                        queryText = queryText.ifBlank { label },
                        elements = elements,
                        screenWidthPx = dims.first,
                        screenHeightPx = dims.second,
                        density = context.resources.displayMetrics.density,
                        modelNormBounds = parsedBox,
                        explicitShape = preferredShape,
                        explicitGranularity = explicitGranularity,
                        category = category,
                        label = label,
                        pointsNorm = pointsNorm,
                        angleDeg = angleDeg,
                        arrowTailNorm = explicitArrowTail,
                        contextHint = contextHint
                    )
                } else {
                    null
                }

                when (resolution) {
                    is TargetResolutionOutcome.Ambiguous -> {
                        result.put("success", false)
                        result.put("verified", false)
                        result.put("ambiguous", true)
                        result.put("candidate_count", resolution.candidates.size)
                        result.put("clarification_question", resolution.clarificationQuestion)
                        result.put("message", resolution.clarificationQuestion)
                    }
                    is TargetResolutionOutcome.NotFound -> {
                        if (isScreenSharingNow && queryText.isNotBlank() && parsedBox == null) {
                            VisualScreenGroundingHelper.groundFocusTargetAsync(
                                context = context.applicationContext,
                                queryText = queryText,
                                targetId = targetId.ifBlank { "study_body" },
                                label = label,
                                category = category,
                                autoScroll = autoScroll,
                                preferredShape = preferredShape
                            )
                            result.put("success", true)
                            result.put("verified", false)
                            result.put("pending_visual_grounding", 1)
                            result.put("visual_only", true)
                            result.put("message", "Locating '$queryText' visually on screen share...")
                        } else {
                            result.put("success", false)
                            result.put("verified", false)
                            result.put("message", resolution.reason)
                        }
                    }
                    else -> {
                        val resolvedTop = (resolution as? TargetResolutionOutcome.Resolved)?.targets?.firstOrNull()
                        val fallback = resolvedTop?.normBounds ?: parsedBox
                        val finalDecision = resolvedTop?.decision
                        val finalShape = preferredShape ?: finalDecision?.shape
                        val finalGranularity = resolvedTop?.granularity ?: explicitGranularity

                        if (isScreenSharingNow && TeachingOverlayCoordinator.surfaceMode.value != TeachingSurfaceMode.VISION_CAMERA) {
                            TeachingOverlayCoordinator.setSurfaceMode(TeachingSurfaceMode.TEACHING_OVERLAY)
                        }

                        val request = FocusTargetRequest(
                            targetId = targetId.ifBlank { "study_body" },
                            queryText = queryText,
                            fallbackNormBounds = fallback,
                            autoScroll = autoScroll,
                            showOrbTether = TeachingOverlayCoordinator.surfaceMode.value != TeachingSurfaceMode.VISION_CAMERA,
                            label = label,
                            category = category,
                            preferredShape = finalShape,
                            pointsNorm = pointsNorm,
                            angleDeg = angleDeg,
                            granularity = finalGranularity,
                            strokeWidthDp = explicitStrokeDp ?: finalDecision?.strokeWidthDp,
                            arrowTailNorm = explicitArrowTail ?: finalDecision?.arrowTailNorm
                        )
                        TeachingOverlayCoordinator.focusTarget(
                            request = request,
                            context = if (Settings.canDrawOverlays(context)) context else null
                        )
                        android.os.Handler(android.os.Looper.getMainLooper()).post { syncOrbOrigin(context) }

                        if (isScreenSharingNow && ((fallback == null && queryText.isNotBlank()) || autoGround)) {
                            VisualScreenGroundingHelper.groundFocusTargetAsync(
                                context = context.applicationContext,
                                queryText = queryText,
                                targetId = targetId.ifBlank { "study_body" },
                                label = label,
                                category = category,
                                autoScroll = autoScroll,
                                preferredShape = finalShape
                            )
                        } else if (isScreenSharingNow && fallback != null) {
                            VisualScreenGroundingHelper.schedulePostRenderVerificationFrame(context)
                        }

                        com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logUiPerf(
                            action = "focus_target_tool",
                            detail = "id=${targetId.ifBlank { "study_body" }} shape=${finalShape?.name ?: "auto"} gran=${finalGranularity?.name ?: "auto"} src=${resolvedTop?.source ?: "fallback"}"
                        )
                        result.put("success", fallback != null || queryText.isNotBlank())
                        result.put("verified", resolvedTop != null || fallback != null)
                        result.put("shape", finalShape?.name?.lowercase() ?: "auto")
                        result.put("visual_only", true)
                        result.put("message", "Focused teaching pointer on ${targetId.ifBlank { queryText.ifBlank { "target region" } }}.")
                    }
                }
            }

            "highlight_ranges" -> {
                if (!TeachingOverlayCoordinator.SCREEN_HIGHLIGHT_FEATURE_ENABLED) {
                    TeachingOverlayCoordinator.stopScreenHighlightsAndHideOverlay()
                    com.jarvis.assistant.ui.agent.ScreenHighlightOverlay.clear()
                    result.put("success", false)
                    result.put("verified", false)
                    result.put("disabled", true)
                    result.put("message", "Screen highlighting has been disabled. Describe or explain directly from Screen Share without drawing overlays.")
                    return result
                }
                val studyText = args.optString("study_text", "").trim()
                val caption = args.optString("caption", "").trim()
                val replaceExisting = args.optBoolean("replace", true)
                val autoGround = args.optBoolean("auto_ground", false)
                val items = args.optJSONArray("items") ?: JSONArray()

                if (isScreenSharingNow && TeachingOverlayCoordinator.surfaceMode.value != TeachingSurfaceMode.VISION_CAMERA) {
                    TeachingOverlayCoordinator.setSurfaceMode(TeachingSurfaceMode.TEACHING_OVERLAY)
                }
                if (studyText.isNotBlank() && !isScreenSharingNow &&
                    TeachingOverlayCoordinator.surfaceMode.value == TeachingSurfaceMode.TEACHING_IN_APP
                ) {
                    TeachingOverlayCoordinator.setStudyContent(
                        title = caption.ifBlank { "অধ্যয়ন সেশন" },
                        bodyText = studyText
                    )
                }
                val activeBody = if (isScreenSharingNow || TeachingOverlayCoordinator.surfaceMode.value != TeachingSurfaceMode.TEACHING_IN_APP) {
                    ""
                } else {
                    studyText.ifBlank { TeachingOverlayCoordinator.studyBodyText.value }
                }

                val service = JarvisAccessibilityService.instance
                val root = service?.getAppRootNode() ?: service?.getActiveRootNode()
                val elements = if (root != null) screenGroundingEngine.scanScreen(root) else emptyList()
                val dims = service?.getRealScreenDimensions()
                    ?: (context.resources.displayMetrics.widthPixels to context.resources.displayMetrics.heightPixels)
                val density = context.resources.displayMetrics.density
                val sharedBitmap = ScreenCaptureManager.getInstance().getLatestBitmapSnapshot()

                val rangeSpecs = mutableListOf<HighlightRangeSpec>()
                val externalBoxes = mutableListOf<ExternalHighlightBox>()
                val groundQueries = mutableListOf<String>()
                val groundIds = mutableListOf<String>()
                val groundCategories = mutableListOf<HighlightCategory>()
                val groundLabels = mutableListOf<String>()
                val unresolvedMessages = mutableListOf<String>()
                var ambiguousPrompt: String? = null

                try {
                    for (i in 0 until items.length()) {
                        val obj = items.optJSONObject(i) ?: continue
                        val id = obj.optString("id").ifBlank { "ext_hl_$i" }
                        val correctionOfId = obj.optString("correction_of_id", "").trim().takeIf { it.isNotBlank() }
                        val phrase = obj.optString("phrase", "").trim()
                        val cat = HighlightCategory.parse(obj.optString("category", "important"))
                        val label = obj.optString("label", "").trim()
                        val preferredShape = SelectionShapeKind.fromWire(obj.optString("shape"))
                        val explicitGranularity = parseGranularity(obj.optString("granularity", ""))
                        val contextHint = obj.optString("context_hint", "").trim()
                        val allowMulti = obj.optBoolean("match_all", false)
                        val pointsNorm = TeachingCoordinateParser.parsePointsNorm01(obj)
                        val angleDeg = TeachingCoordinateParser.parseAngleDeg(obj)
                        val arrowTailNorm = parseArrowTailNorm(obj)
                        val explicitStrokeDp = obj.optDouble("stroke_width_dp", -1.0).toFloat().takeIf { it in 1.0f..8.0f }
                        val start = obj.optInt("start", -1)
                        val end = obj.optInt("end", -1)
                        var matchedInStudy = false

                        if (start >= 0 && end > start && end <= activeBody.length) {
                            rangeSpecs += HighlightRangeSpec(
                                id = "hl_$i",
                                range = androidx.compose.ui.text.TextRange(start, end),
                                category = cat,
                                label = label
                            )
                            matchedInStudy = true
                        } else if (phrase.isNotBlank() && activeBody.isNotBlank()) {
                            val found = HighlightEngine.findRangeForPhrase(activeBody, phrase)
                            if (found != null) {
                                rangeSpecs += HighlightRangeSpec(
                                    id = "hl_$i",
                                    range = found,
                                    category = cat,
                                    label = label
                                )
                                matchedInStudy = true
                            }
                        }

                        val parsedBox = TeachingCoordinateParser.parseNormalizedBox(obj, treatMissingSizeAsPoint = true)
                        if (isScreenSharingNow || !matchedInStudy) {
                            val outcome = HighlightTargetResolver.resolveScreenTargets(
                                queryText = phrase,
                                elements = elements,
                                screenWidthPx = dims.first,
                                screenHeightPx = dims.second,
                                density = density,
                                bitmapSnapshot = sharedBitmap,
                                modelNormBounds = parsedBox,
                                explicitShape = preferredShape,
                                explicitGranularity = explicitGranularity,
                                category = cat,
                                label = label,
                                pointsNorm = pointsNorm,
                                angleDeg = angleDeg,
                                arrowTailNorm = arrowTailNorm,
                                contextHint = contextHint,
                                allowMultipleMatches = allowMulti,
                                recycleSnapshotWhenDone = false
                            )
                            when (outcome) {
                                is TargetResolutionOutcome.Resolved -> {
                                    outcome.targets.forEachIndexed { tIdx, cand ->
                                        val boxId = if (tIdx == 0) id else "${id}_$tIdx"
                                        externalBoxes += ExternalHighlightBox(
                                            id = boxId,
                                            normBounds = cand.normBounds,
                                            category = cat,
                                            alpha = cand.decision.fillAlpha.coerceIn(0.15f, 0.30f),
                                            label = label.ifBlank { cand.matchedText.take(28) },
                                            preferredShape = cand.decision.shape,
                                            pointsNorm = pointsNorm,
                                            angleDeg = angleDeg,
                                            correctionOfId = if (tIdx == 0) correctionOfId else null,
                                            strokeWidthDp = explicitStrokeDp ?: cand.decision.strokeWidthDp,
                                            arrowTailNorm = cand.decision.arrowTailNorm,
                                            targetGranularity = cand.granularity,
                                            targetText = phrase.ifBlank { cand.matchedText }
                                        )
                                    }
                                    if (isScreenSharingNow && autoGround && !outcome.targets.first().source.startsWith("accessibility")) {
                                        groundQueries += phrase
                                        groundIds += id
                                        groundCategories += cat
                                        groundLabels += label.ifBlank { phrase.take(28) }
                                    }
                                }
                                is TargetResolutionOutcome.Ambiguous -> {
                                    if (ambiguousPrompt == null) {
                                        ambiguousPrompt = outcome.clarificationQuestion
                                    }
                                }
                                is TargetResolutionOutcome.NotFound -> {
                                    if (isScreenSharingNow && phrase.isNotBlank() && parsedBox == null) {
                                        groundQueries += phrase
                                        groundIds += id
                                        groundCategories += cat
                                        groundLabels += label.ifBlank { phrase.take(28) }
                                    } else {
                                        unresolvedMessages += outcome.reason
                                    }
                                }
                            }
                        }
                    }

                    if ((externalBoxes.isNotEmpty() || groundQueries.isNotEmpty()) &&
                        TeachingOverlayCoordinator.surfaceMode.value != TeachingSurfaceMode.VISION_CAMERA &&
                        (isScreenSharingNow || studyText.isBlank())
                    ) {
                        TeachingOverlayCoordinator.setSurfaceMode(TeachingSurfaceMode.TEACHING_OVERLAY)
                    }

                    TeachingOverlayCoordinator.applyHighlightRanges(
                        specs = rangeSpecs,
                        studyTextUpdate = if (isScreenSharingNow) null else studyText.ifBlank { null },
                        context = if (Settings.canDrawOverlays(context)) context else null
                    )
                    TeachingOverlayCoordinator.highlightEngine.mergeExternalBoxes(
                        incoming = externalBoxes,
                        replaceExisting = replaceExisting
                    )

                    val verificationReport = if (externalBoxes.isNotEmpty()) {
                        com.jarvis.assistant.automation.agent.SelfCorrectionEngine.verifyAndCorrectHighlights(
                            boxes = TeachingOverlayCoordinator.highlightEngine.externalBoxes.value,
                            elements = elements,
                            screenWidthPx = dims.first,
                            screenHeightPx = dims.second,
                            density = density,
                            bitmap = sharedBitmap,
                            applyToCoordinator = true,
                            recycleBitmap = false
                        )
                    } else null

                    android.os.Handler(android.os.Looper.getMainLooper()).post { syncOrbOrigin(context) }

                    if (isScreenSharingNow && groundQueries.isNotEmpty()) {
                        VisualScreenGroundingHelper.groundHighlightRangesAsync(
                            context = context.applicationContext,
                            queries = groundQueries,
                            ids = groundIds,
                            categories = groundCategories,
                            labels = groundLabels,
                            replaceExisting = replaceExisting && externalBoxes.isEmpty()
                        )
                    } else if (isScreenSharingNow && externalBoxes.isNotEmpty()) {
                        VisualScreenGroundingHelper.schedulePostRenderVerificationFrame(context)
                    }

                    val finalBoxesCount = TeachingOverlayCoordinator.highlightEngine.externalBoxes.value.size
                    val totalApplied = rangeSpecs.size + finalBoxesCount
                    val isVerified = (rangeSpecs.isNotEmpty() || verificationReport?.verified == true) &&
                        ambiguousPrompt == null

                    com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logUiPerf(
                        action = "highlights_applied",
                        detail = "ranges=${rangeSpecs.size} boxes=$finalBoxesCount corrected=${verificationReport?.correctedCount ?: 0} removed=${verificationReport?.removedCount ?: 0} pending=${groundQueries.size}"
                    )
                    if (ambiguousPrompt != null && totalApplied == 0) {
                        result.put("success", false)
                        result.put("verified", false)
                        result.put("ambiguous", true)
                        result.put("clarification_question", ambiguousPrompt)
                        result.put("message", ambiguousPrompt)
                    } else {
                        result.put("success", totalApplied > 0 || groundQueries.isNotEmpty() || items.length() == 0)
                        result.put("verified", isVerified)
                        result.put("visual_only", true)
                        result.put("ranges_applied", totalApplied)
                        result.put("self_corrected_count", verificationReport?.correctedCount ?: 0)
                        result.put("removed_inaccurate_count", verificationReport?.removedCount ?: 0)
                        result.put("pending_visual_grounding", groundQueries.size)
                        if (unresolvedMessages.isNotEmpty()) {
                            result.put("unresolved_reasons", JSONArray(unresolvedMessages))
                        }
                        result.put(
                            "message",
                            verificationReport?.message
                                ?: unresolvedMessages.firstOrNull()
                                ?: "Applied ${rangeSpecs.size} text range highlight(s) and $finalBoxesCount screen highlight(s)."
                        )
                    }
                } finally {
                    if (sharedBitmap != null && !sharedBitmap.isRecycled) {
                        runCatching { sharedBitmap.recycle() }
                    }
                }
            }

            "show_quiz" -> {
                val control = args.optString("control", "start").trim().lowercase()
                val mode = args.optString("mode", "single").trim().lowercase()
                val rawItems = args.optJSONArray("items")

                when (control) {
                    "pause" -> {
                        TeachingOverlayCoordinator.quizEngine.pause()
                        result.put("success", true)
                        result.put("message", "Quiz paused.")
                    }
                    "resume" -> {
                        TeachingOverlayCoordinator.quizEngine.resume()
                        result.put("success", true)
                        result.put("message", "Quiz resumed.")
                    }
                    "stop" -> {
                        TeachingOverlayCoordinator.stopAllWork()
                        result.put("success", true)
                        result.put("message", "Quiz stopped.")
                    }
                    "skip" -> {
                        TeachingOverlayCoordinator.quizEngine.skip()
                        result.put("success", true)
                        result.put("message", "Skipped to next quiz item.")
                    }
                    "repeat" -> {
                        TeachingOverlayCoordinator.quizEngine.repeat()
                        result.put("success", true)
                        result.put("message", "Repeating current quiz explanation.")
                    }
                    else -> {
                        val quizItems = parseQuizItems(rawItems)
                        if (quizItems.isEmpty()) {
                            result.put("success", false)
                            result.put("message", "No valid quiz items provided.")
                        } else {
                            TeachingOverlayCoordinator.startQuiz(
                                items = quizItems,
                                continuous = mode == "continuous",
                                context = if (Settings.canDrawOverlays(context)) context else null
                            )
                            result.put("success", true)
                            result.put("verified", true)
                            result.put("visual_only", true)
                            result.put("items_count", quizItems.size)
                            result.put("message", "Started ${if (mode == "continuous") "continuous" else "interactive"} quiz with ${quizItems.size} item(s).")
                        }
                    }
                }
            }

            "camera_control" -> {
                val action = CameraControlAction.fromWire(args.optString("action", "open"))
                val focusHint = args.optString("focus_hint", "").trim()
                val msg = VisionCameraCoordinator.handleCameraControlTool(
                    context = context,
                    action = action,
                    focusHint = focusHint
                )
                result.put("success", true)
                result.put("verified", true)
                result.put("visual_only", true)
                result.put("message", msg)
            }

            "vision_mark" -> {
                val replace = args.optBoolean("replace", true)
                val summary = args.optString("summary", "").trim()
                val rawMarks = args.optJSONArray("marks") ?: JSONArray()
                val marks = mutableListOf<VisionMark>()
                for (i in 0 until rawMarks.length()) {
                    val m = rawMarks.optJSONObject(i) ?: continue
                    val norm = TeachingCoordinateParser.parseNormalizedBox(m, treatMissingSizeAsPoint = true)
                        ?: continue
                    val objType = VisionObjectType.fromWire(m.optString("type"))
                    val pointsNorm = TeachingCoordinateParser.parsePointsNorm01(m)
                    val landmarks = TeachingCoordinateParser.parseLandmarks01(m)
                    val landmarkEdges = TeachingCoordinateParser.inferLandmarkEdges(landmarks, objType)
                    val angleDeg = TeachingCoordinateParser.parseAngleDeg(m)
                    val conf = m.optDouble("confidence", 0.9).toFloat().coerceIn(0.1f, 1f)
                    val catTag = m.optString("category", "").trim()
                    val shapeKind = com.jarvis.assistant.vision.camera.VisionShapeKind.fromWire(m.optString("shape"))
                        ?: when {
                            pointsNorm.size >= 3 -> com.jarvis.assistant.vision.camera.VisionShapeKind.POLYGON
                            kotlin.math.abs(angleDeg) > 6f -> com.jarvis.assistant.vision.camera.VisionShapeKind.CAPSULE
                            else -> objType.defaultShape()
                        }
                    val rawId = m.optString("id").ifBlank { "vm_$i" }
                    marks += VisionMark(
                        id = rawId,
                        leftNorm = norm.left,
                        topNorm = norm.top,
                        rightNorm = norm.right,
                        bottomNorm = norm.bottom,
                        label = m.optString("label", "").trim(),
                        type = objType,
                        shape = shapeKind,
                        confidence = conf,
                        correctionOfId = m.optString("correction_of_id", "").trim(),
                        pointsNorm = pointsNorm,
                        angleDeg = angleDeg,
                        stableId = rawId,
                        categoryTag = catTag,
                        landmarks = landmarks,
                        landmarkEdges = landmarkEdges
                    )
                }
                val rawSteps = args.optJSONArray("math_steps") ?: JSONArray()
                val steps = mutableListOf<MathStep>()
                for (i in 0 until rawSteps.length()) {
                    val s = rawSteps.optJSONObject(i) ?: continue
                    val expr = s.optString("expression", "").trim()
                    val expl = s.optString("explanation", "").trim()
                    if (expr.isNotBlank() || expl.isNotBlank()) {
                        steps += MathStep(
                            stepNumber = s.optInt("step", i + 1),
                            expression = expr,
                            explanation = expl
                        )
                    }
                }
                VisionCameraCoordinator.markLiveMarkReceived()
                VisionCameraCoordinator.updateMarksFromModel(
                    incoming = marks,
                    replaceExisting = replace,
                    mathSteps = steps,
                    summary = summary
                )
                result.put("success", true)
                result.put("verified", true)
                result.put("visual_only", true)
                result.put("marks_count", marks.size)
                result.put("message", "Rendered ${marks.size} adaptive vision mark(s) on camera preview.")
            }

            "highlight_screen_region" -> {
                if (!TeachingOverlayCoordinator.SCREEN_HIGHLIGHT_FEATURE_ENABLED) {
                    TeachingOverlayCoordinator.stopScreenHighlightsAndHideOverlay()
                    com.jarvis.assistant.ui.agent.ScreenHighlightOverlay.clear()
                    result.put("success", false)
                    result.put("verified", false)
                    result.put("disabled", true)
                    result.put("message", "Screen highlighting has been disabled.")
                    return result
                }
                // Legacy fallback routed through Smart Teaching overlay (zero ScreenHighlightOverlay)
                val lines = args.optJSONArray("lines") ?: JSONArray()
                val boxes = mutableListOf<ExternalHighlightBox>()
                var primaryFocus: FocusTargetRequest? = null
                for (i in 0 until lines.length()) {
                    val seg = lines.optJSONObject(i) ?: continue
                    val x1 = seg.optInt("x1", -1)
                    val y1 = seg.optInt("y1", -1)
                    val x2 = seg.optInt("x2", -1)
                    val y2 = seg.optInt("y2", -1)
                    val thickness = seg.optInt("thickness", 24).coerceIn(14, 60)
                    if (x1 >= 0 && y1 >= 0 && x2 > x1) {
                        val top = ((minOf(y1, y2) - thickness / 2).coerceIn(0, 990))
                        val bottom = ((maxOf(y1, y2) + thickness / 2).coerceIn(top + 8, 1000))
                        val norm = NormalizedRect01.from1000(x1, top, x2, bottom)
                        val cat = HighlightCategory.parse(seg.optString("status", "important"))
                        val lbl = seg.optString("label", "")
                        boxes += ExternalHighlightBox("legacy_$i", norm, cat, label = lbl)
                        if (primaryFocus == null) {
                            primaryFocus = FocusTargetRequest(
                                targetId = "legacy_focus",
                                queryText = seg.optString("target_text", lbl),
                                fallbackNormBounds = norm,
                                category = cat,
                                label = lbl,
                                showOrbTether = true
                            )
                        }
                    }
                }
                TeachingOverlayCoordinator.highlightEngine.setExternalBoxes(boxes)
                if (primaryFocus != null) {
                    TeachingOverlayCoordinator.focusTarget(
                        request = primaryFocus,
                        context = if (Settings.canDrawOverlays(context)) context else null
                    )
                }
                result.put("success", boxes.isNotEmpty())
                result.put("verified", boxes.isNotEmpty())
                result.put("visual_only", true)
                result.put("lines_highlighted", boxes.size)
            }
        }
        return result
    }

    private fun parseQuizItems(rawItems: JSONArray?): List<QuizItem> {
        if (rawItems == null) return emptyList()
        val list = mutableListOf<QuizItem>()
        for (i in 0 until rawItems.length()) {
            val obj = rawItems.optJSONObject(i) ?: continue
            val prompt = obj.optString("prompt", "").trim()
            if (prompt.isBlank()) continue
            val rawOpts = obj.optJSONArray("options") ?: JSONArray()
            val options = mutableListOf<QuizOption>()
            for (j in 0 until rawOpts.length()) {
                val o = rawOpts.optJSONObject(j) ?: continue
                val txt = o.optString("text", "").trim()
                if (txt.isBlank()) continue
                options += QuizOption(
                    id = o.optString("id").ifBlank { ('a' + j).toString() },
                    text = txt,
                    isCorrect = o.optBoolean("is_correct", false),
                    wrongReason = o.optString("wrong_reason", "").trim()
                )
            }
            list += QuizItem(
                id = obj.optString("id").ifBlank { "quiz_$i" },
                prompt = prompt,
                options = options,
                vocabularyNote = obj.optString("vocabulary_note", "").trim(),
                meaningNote = obj.optString("meaning_note", "").trim(),
                grammarNote = obj.optString("grammar_note", "").trim(),
                exampleNote = obj.optString("example_note", "").trim(),
                targetId = obj.optString("target_id", "").trim()
            )
        }
        return list
    }

    private fun resolveScreenPhraseNormBounds(phrase: String): NormalizedRect01? {
        val clean = StudyModePolicy.cleanBrokenScreenRubySpacing(phrase).trim()
        if (clean.isBlank()) return null
        val service = JarvisAccessibilityService.instance ?: return null
        val root = service.getAppRootNode() ?: service.getActiveRootNode() ?: return null
        val elements = screenGroundingEngine.scanScreen(root)
        val (realW, realH) = service.getRealScreenDimensions()
        if (realW <= 0 || realH <= 0) return null

        val match = findBestTightScreenElement(
            elements = elements,
            query = clean,
            screenWidthPx = realW,
            screenHeightPx = realH
        ) ?: return null

        val matchedRawText = when {
            StudyModePolicy.cleanBrokenScreenRubySpacing(match.text).contains(clean, ignoreCase = true) ->
                StudyModePolicy.cleanBrokenScreenRubySpacing(match.text)
            StudyModePolicy.cleanBrokenScreenRubySpacing(match.contentDescription).contains(clean, ignoreCase = true) ->
                StudyModePolicy.cleanBrokenScreenRubySpacing(match.contentDescription)
            else -> ""
        }

        var leftPx = match.bounds.left.toFloat()
        var rightPx = match.bounds.right.toFloat()
        val topPx = match.bounds.top.toFloat()
        val bottomPx = match.bounds.bottom.toFloat()

        // If the matched node is a single-line phrase longer than the requested word/token,
        // estimate the proportional horizontal slice so pointers & circles land right on the target word.
        if (matchedRawText.isNotEmpty() &&
            !matchedRawText.equals(clean, ignoreCase = true) &&
            matchedRawText.length >= clean.length * 1.75f &&
            (bottomPx - topPx) <= 150f &&
            !matchedRawText.contains('\n')
        ) {
            val idx = matchedRawText.indexOf(clean, ignoreCase = true)
            if (idx >= 0) {
                val totalLen = matchedRawText.length.toFloat().coerceAtLeast(1f)
                val nodeW = (rightPx - leftPx).coerceAtLeast(1f)
                val startFrac = (idx.toFloat() / totalLen).coerceIn(0f, 0.94f)
                val endFrac = ((idx + clean.length).toFloat() / totalLen).coerceIn(startFrac + 0.04f, 1f)
                val subL = leftPx + nodeW * startFrac
                val subR = (leftPx + nodeW * endFrac).coerceAtLeast(subL + 24f)
                leftPx = subL
                rightPx = subR
            }
        }

        val left = (leftPx / realW.toFloat()).coerceIn(0f, 1f)
        val top = (topPx / realH.toFloat()).coerceIn(0f, 1f)
        val right = (rightPx / realW.toFloat()).coerceIn((left + 0.01f).coerceAtMost(1f), 1f)
        val bottom = (bottomPx / realH.toFloat()).coerceIn((top + 0.01f).coerceAtMost(1f), 1f)
        return NormalizedRect01(left, top, right, bottom)
    }

    internal fun findBestTightScreenElement(
        elements: List<com.jarvis.assistant.vision.UiElementInfo>,
        query: String,
        screenWidthPx: Int,
        screenHeightPx: Int
    ): com.jarvis.assistant.vision.UiElementInfo? {
        val clean = StudyModePolicy.cleanBrokenScreenRubySpacing(query).trim()
        if (clean.isBlank()) return null

        val nonGiant = elements.filter { el ->
            val wRatio = el.bounds.width().toFloat() / screenWidthPx.coerceAtLeast(1).toFloat()
            val hRatio = el.bounds.height().toFloat() / screenHeightPx.coerceAtLeast(1).toFloat()
            !(wRatio > 0.95f && hRatio > 0.85f)
        }.ifEmpty { elements }

        fun area(el: com.jarvis.assistant.vision.UiElementInfo): Long =
            el.bounds.width().toLong().coerceAtLeast(1L) * el.bounds.height().toLong().coerceAtLeast(1L)

        // 1. Exact text/desc match -> smallest bounding area
        val exact = nonGiant.filter { el ->
            val t = StudyModePolicy.cleanBrokenScreenRubySpacing(el.text)
            val d = StudyModePolicy.cleanBrokenScreenRubySpacing(el.contentDescription)
            t.equals(clean, ignoreCase = true) || d.equals(clean, ignoreCase = true)
        }.minByOrNull { area(it) }
        if (exact != null) return exact

        // 2. Contains clean phrase -> prefer non-combined leaf & smallest bounding area
        return nonGiant.filter { el ->
            val t = StudyModePolicy.cleanBrokenScreenRubySpacing(el.text)
            val d = StudyModePolicy.cleanBrokenScreenRubySpacing(el.contentDescription)
            t.contains(clean, ignoreCase = true) || d.contains(clean, ignoreCase = true)
        }.minByOrNull { el ->
            val combinedPenalty = if (el.text.contains(" • ")) 1_000_000_000L else 0L
            combinedPenalty + area(el)
        }
    }

    private fun syncOrbOrigin(context: Context) {
        val raw = FloatingVoiceController.getOrbRawCenterPx(context) ?: return
        TeachingOverlayCoordinator.focusEngine.updateOrbOriginFromWindow(
            androidx.compose.ui.geometry.Offset(raw.first, raw.second)
        )
    }

    private fun parseGranularity(raw: String): TargetGranularity? {
        return when (raw.trim().lowercase()) {
            "word", "vocab", "vocabulary" -> TargetGranularity.WORD
            "sentence", "line" -> TargetGranularity.SENTENCE
            "paragraph", "block" -> TargetGranularity.PARAGRAPH
            "ui_control", "button", "icon", "control" -> TargetGranularity.UI_CONTROL
            "object", "object_shape", "shape", "contour" -> TargetGranularity.OBJECT_SHAPE
            "point", "dot" -> TargetGranularity.POINT
            "underline" -> TargetGranularity.UNDERLINE
            "arrow" -> TargetGranularity.ARROW
            "multiple", "multi" -> TargetGranularity.MULTIPLE
            else -> null
        }
    }

    private fun parseArrowTailNorm(obj: JSONObject): Pair<Float, Float>? {
        val tailObj = obj.optJSONObject("arrow_tail")
        if (tailObj != null && tailObj.has("x") && tailObj.has("y")) {
            val rawX = tailObj.optDouble("x", -1.0).toFloat()
            val rawY = tailObj.optDouble("y", -1.0).toFloat()
            if (rawX >= 0f && rawY >= 0f) {
                val nx = if (rawX > 1.0f) (rawX / 1000f).coerceIn(0f, 1f) else rawX.coerceIn(0f, 1f)
                val ny = if (rawY > 1.0f) (rawY / 1000f).coerceIn(0f, 1f) else rawY.coerceIn(0f, 1f)
                return nx to ny
            }
        }
        return null
    }
}
