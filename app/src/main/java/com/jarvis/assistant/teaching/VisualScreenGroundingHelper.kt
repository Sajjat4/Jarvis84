package com.jarvis.assistant.teaching

import android.content.Context
import android.util.Log
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.R
import com.jarvis.assistant.data.preferences.GeminiApiKeyManager
import com.jarvis.assistant.vision.ScreenCaptureManager
import com.jarvis.assistant.vision.camera.GeminiVisionRestClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Real-time Screen Share visual grounding & post-render self-correction bridge.
 * Uses the user's configured Gemini API key & gemini-2.5-flash when Accessibility node bounds
 * are missing or visual inspection of rendered overlay marks is needed.
 */
object VisualScreenGroundingHelper {

    private const val TAG = "VisualScreenGrounder"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    var onSendPostRenderFrameToLive: ((ByteArray) -> Boolean)? = null

    private var focusGroundJob: Job? = null
    private var highlightsGroundJob: Job? = null
    private var autoSceneMarkJob: Job? = null
    private var verificationPushJob: Job? = null

    @Volatile
    var isContinuousTrackingEnabled: Boolean = false
        private set

    @Volatile
    private var activeTrackingInstruction: String = ""

    @Volatile
    private var lastAutoScenePassAtMs: Long = 0L

    fun enableContinuousTracking(context: Context, instruction: String) {
        if (!TeachingOverlayCoordinator.SCREEN_HIGHLIGHT_FEATURE_ENABLED) {
            stopContinuousTracking()
            return
        }
        val appCtx = context.applicationContext
        isContinuousTrackingEnabled = true
        activeTrackingInstruction = instruction.trim()
        ScreenCaptureManager.getInstance().onVisualMotionDelta = { dxNorm, dyNorm, changeScore ->
            onScreenMotionDelta(appCtx, dxNorm, dyNorm, changeScore)
        }
        autoMarkVisibleSceneAsync(appCtx, instruction, enableTracking = true)
    }

    fun stopContinuousTracking() {
        isContinuousTrackingEnabled = false
        activeTrackingInstruction = ""
        autoSceneMarkJob?.cancel()
        autoSceneMarkJob = null
        ScreenCaptureManager.getInstance().onVisualMotionDelta = null
    }

    fun ensureMotionBridgeAttached(context: Context) {
        val appCtx = context.applicationContext
        val mgr = ScreenCaptureManager.getInstance()
        if (mgr.onVisualMotionDelta == null) {
            mgr.onVisualMotionDelta = { dxNorm, dyNorm, changeScore ->
                onScreenMotionDelta(appCtx, dxNorm, dyNorm, changeScore)
            }
        }
    }

    private fun onScreenMotionDelta(
        context: Context,
        dxNorm: Float,
        dyNorm: Float,
        sceneChangeScore: Float
    ) {
        val hasMarks = TeachingOverlayCoordinator.highlightEngine.externalBoxes.value.isNotEmpty() ||
            TeachingOverlayCoordinator.focusEngine.activeRequest.value?.fallbackNormBounds != null
        if (hasMarks) {
            scope.launch(Dispatchers.Main.immediate) {
                TeachingOverlayCoordinator.highlightEngine.applyMotionShift(dxNorm, dyNorm)
                TeachingOverlayCoordinator.focusEngine.applyMotionShift(dxNorm, dyNorm)
            }
        }
        if (isContinuousTrackingEnabled && sceneChangeScore >= 0.085f) {
            val now = System.currentTimeMillis()
            if (now - lastAutoScenePassAtMs >= 900L && autoSceneMarkJob?.isActive != true) {
                autoMarkVisibleSceneAsync(
                    context = context,
                    instruction = activeTrackingInstruction,
                    enableTracking = true
                )
            }
        }
    }

    /**
     * Automatically inspects the clean Screen Share frame and marks all visible items serially
     * with shape-matched overlays and smart pointer — zero Accessibility required.
     */
    fun autoMarkVisibleSceneAsync(
        context: Context,
        instruction: String,
        enableTracking: Boolean = isContinuousTrackingEnabled
    ) {
        if (!TeachingOverlayCoordinator.SCREEN_HIGHLIGHT_FEATURE_ENABLED) {
            stopContinuousTracking()
            return
        }
        val captureMgr = ScreenCaptureManager.getInstance()
        if (!captureMgr.isScreenShareActive()) return
        val appCtx = context.applicationContext
        if (enableTracking) {
            isContinuousTrackingEnabled = true
            activeTrackingInstruction = instruction.trim()
            ensureMotionBridgeAttached(appCtx)
        }
        lastAutoScenePassAtMs = System.currentTimeMillis()
        autoSceneMarkJob?.cancel()
        autoSceneMarkJob = scope.launch {
            val jpeg = captureMgr.captureCleanSnapshotJpeg(quality = 86, includeBorderRuler = false)
                ?: return@launch
            val apiKey = resolveApiKey()
            if (apiKey.isBlank()) return@launch
            val analysis = GeminiVisionRestClient.analyzeScreenScene(
                jpegBytes = jpeg,
                apiKey = apiKey,
                instruction = instruction
            ) ?: return@launch
            if (analysis.marks.isEmpty()) return@launch

            val externalBoxes = analysis.marks.mapIndexed { idx, mark ->
                val cat = when (mark.type) {
                    com.jarvis.assistant.vision.camera.VisionObjectType.MATH_EXPRESSION -> HighlightCategory.VOCABULARY
                    com.jarvis.assistant.vision.camera.VisionObjectType.LINE,
                    com.jarvis.assistant.vision.camera.VisionObjectType.WORD -> HighlightCategory.GRAMMAR
                    com.jarvis.assistant.vision.camera.VisionObjectType.FINGER_TIP,
                    com.jarvis.assistant.vision.camera.VisionObjectType.HAND,
                    com.jarvis.assistant.vision.camera.VisionObjectType.PERSON -> HighlightCategory.QUIZ_CORRECT
                    else -> if (idx % 2 == 0) HighlightCategory.IMPORTANT else HighlightCategory.VOCABULARY
                }
                val shape = when (mark.shape) {
                    com.jarvis.assistant.vision.camera.VisionShapeKind.DOT_WITH_RING -> SelectionShapeKind.FOCUSED_DOT
                    com.jarvis.assistant.vision.camera.VisionShapeKind.CIRCLE -> SelectionShapeKind.CIRCLE
                    com.jarvis.assistant.vision.camera.VisionShapeKind.CAPSULE -> SelectionShapeKind.CAPSULE
                    com.jarvis.assistant.vision.camera.VisionShapeKind.POLYGON -> SelectionShapeKind.POLYGON
                    else -> SelectionShapeKind.ROUNDED_BOX
                }
                ExternalHighlightBox(
                    id = mark.id.ifBlank { "aladdin_$idx" },
                    normBounds = NormalizedRect01(mark.leftNorm, mark.topNorm, mark.rightNorm, mark.bottomNorm),
                    category = cat,
                    label = mark.label,
                    preferredShape = shape,
                    pointsNorm = mark.pointsNorm,
                    angleDeg = mark.angleDeg
                )
            }

            val firstBox = externalBoxes.firstOrNull()
            scope.launch(Dispatchers.Main.immediate) {
                if (TeachingOverlayCoordinator.surfaceMode.value != TeachingSurfaceMode.VISION_CAMERA) {
                    TeachingOverlayCoordinator.setSurfaceMode(TeachingSurfaceMode.TEACHING_OVERLAY)
                }
                TeachingOverlayCoordinator.highlightEngine.mergeExternalBoxes(
                    incoming = externalBoxes,
                    replaceExisting = true
                )
                if (firstBox != null) {
                    TeachingOverlayCoordinator.focusTarget(
                        request = FocusTargetRequest(
                            targetId = firstBox.id,
                            queryText = firstBox.label,
                            fallbackNormBounds = firstBox.normBounds,
                            autoScroll = false,
                            showOrbTether = TeachingOverlayCoordinator.surfaceMode.value != TeachingSurfaceMode.VISION_CAMERA,
                            label = firstBox.label,
                            category = firstBox.category,
                            preferredShape = firstBox.preferredShape,
                            pointsNorm = firstBox.pointsNorm,
                            angleDeg = firstBox.angleDeg
                        ),
                        context = if (android.provider.Settings.canDrawOverlays(appCtx)) appCtx else null
                    )
                }
                if (android.provider.Settings.canDrawOverlays(appCtx)) {
                    TeachingOverlayCoordinator.showSystemOverlay(appCtx)
                }
                schedulePostRenderVerificationFrame()
            }
        }
    }

    fun groundFocusTargetAsync(
        context: Context,
        queryText: String,
        targetId: String,
        label: String,
        category: HighlightCategory,
        autoScroll: Boolean,
        preferredShape: SelectionShapeKind?
    ) {
        if (!TeachingOverlayCoordinator.SCREEN_HIGHLIGHT_FEATURE_ENABLED) return
        val cleanQuery = queryText.ifBlank { label }.trim()
        if (cleanQuery.isBlank()) return
        val captureMgr = ScreenCaptureManager.getInstance()
        if (!captureMgr.isScreenShareActive()) return
        ensureMotionBridgeAttached(context)

        focusGroundJob?.cancel()
        focusGroundJob = scope.launch {
            val jpeg = captureMgr.captureCleanSnapshotJpeg(quality = 86, includeBorderRuler = false)
                ?: return@launch
            val apiKey = resolveApiKey()
            if (apiKey.isBlank()) return@launch

            val grounded = GeminiVisionRestClient.groundScreenTargets(
                jpegBytes = jpeg,
                apiKey = apiKey,
                targetQueries = listOf(cleanQuery),
                categories = listOf(category)
            )
            val refined = grounded.firstOrNull()?.let { box ->
                val gran = MarkerDecisionEngine.inferGranularity(cleanQuery, label, preferredShape)
                val dims = com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService.instance?.getRealScreenDimensions()
                    ?: (context.resources.displayMetrics.widthPixels to context.resources.displayMetrics.heightPixels)
                val dec = MarkerDecisionEngine.decideStyle(
                    granularity = gran,
                    category = category,
                    queryText = cleanQuery,
                    boundsWidthPx = box.normBounds.width * dims.first,
                    boundsHeightPx = box.normBounds.height * dims.second,
                    density = context.resources.displayMetrics.density,
                    explicitShape = preferredShape ?: box.preferredShape,
                    pointsNorm = box.pointsNorm,
                    angleDeg = box.angleDeg,
                    targetNormBounds = box.normBounds
                )
                box.copy(
                    preferredShape = dec.shape,
                    strokeWidthDp = dec.strokeWidthDp,
                    targetGranularity = dec.granularity,
                    arrowTailNorm = dec.arrowTailNorm,
                    targetText = cleanQuery
                )
            }
            scope.launch(Dispatchers.Main.immediate) {
                if (refined != null) {
                    TeachingOverlayCoordinator.focusTarget(
                        request = FocusTargetRequest(
                            targetId = targetId.ifBlank { "visual_focus" },
                            queryText = cleanQuery,
                            fallbackNormBounds = refined.normBounds,
                            autoScroll = autoScroll,
                            showOrbTether = TeachingOverlayCoordinator.surfaceMode.value != TeachingSurfaceMode.VISION_CAMERA,
                            label = label.ifBlank { refined.label },
                            category = category,
                            preferredShape = refined.preferredShape,
                            pointsNorm = refined.pointsNorm,
                            angleDeg = refined.angleDeg,
                            granularity = refined.targetGranularity,
                            strokeWidthDp = refined.strokeWidthDp,
                            arrowTailNorm = refined.arrowTailNorm
                        ),
                        context = if (android.provider.Settings.canDrawOverlays(context)) context else null
                    )
                    schedulePostRenderVerificationFrame(context)
                } else if (TeachingOverlayCoordinator.focusEngine.resolvedTarget.value == null) {
                    TeachingOverlayCoordinator.focusEngine.reportErrorBn(
                        context.getString(R.string.err_grounding_failed_bn)
                    )
                }
            }
        }
    }

    fun groundHighlightRangesAsync(
        context: Context,
        queries: List<String>,
        ids: List<String>,
        categories: List<HighlightCategory>,
        labels: List<String>,
        replaceExisting: Boolean
    ) {
        if (!TeachingOverlayCoordinator.SCREEN_HIGHLIGHT_FEATURE_ENABLED) return
        if (queries.isEmpty()) return
        val captureMgr = ScreenCaptureManager.getInstance()
        if (!captureMgr.isScreenShareActive()) return
        ensureMotionBridgeAttached(context)

        highlightsGroundJob?.cancel()
        highlightsGroundJob = scope.launch {
            val jpeg = captureMgr.captureCleanSnapshotJpeg(quality = 86, includeBorderRuler = false)
                ?: return@launch
            val apiKey = resolveApiKey()
            if (apiKey.isBlank()) return@launch

            val grounded = GeminiVisionRestClient.groundScreenTargets(
                jpegBytes = jpeg,
                apiKey = apiKey,
                targetQueries = queries,
                categories = categories
            )
            if (grounded.isEmpty()) return@launch

            val dims = com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService.instance?.getRealScreenDimensions()
                ?: (context.resources.displayMetrics.widthPixels to context.resources.displayMetrics.heightPixels)
            val mapped = grounded.mapIndexed { idx, box ->
                val stableId = ids.getOrElse(idx) { box.id }
                val rawQuery = queries.getOrElse(idx) { box.label }
                val stableLabel = labels.getOrElse(idx) { "" }.ifBlank { box.label }
                val gran = MarkerDecisionEngine.inferGranularity(rawQuery, stableLabel, box.preferredShape)
                val dec = MarkerDecisionEngine.decideStyle(
                    granularity = gran,
                    category = box.category,
                    queryText = rawQuery,
                    boundsWidthPx = box.normBounds.width * dims.first,
                    boundsHeightPx = box.normBounds.height * dims.second,
                    density = context.resources.displayMetrics.density,
                    explicitShape = box.preferredShape,
                    pointsNorm = box.pointsNorm,
                    angleDeg = box.angleDeg,
                    targetNormBounds = box.normBounds
                )
                box.copy(
                    id = stableId,
                    label = stableLabel,
                    preferredShape = dec.shape,
                    strokeWidthDp = dec.strokeWidthDp,
                    alpha = dec.fillAlpha.coerceIn(0.15f, 0.30f),
                    targetGranularity = gran,
                    arrowTailNorm = dec.arrowTailNorm,
                    targetText = rawQuery
                )
            }
            scope.launch(Dispatchers.Main.immediate) {
                if (TeachingOverlayCoordinator.surfaceMode.value != TeachingSurfaceMode.VISION_CAMERA) {
                    TeachingOverlayCoordinator.setSurfaceMode(TeachingSurfaceMode.TEACHING_OVERLAY)
                }
                TeachingOverlayCoordinator.highlightEngine.mergeExternalBoxes(
                    incoming = mapped,
                    replaceExisting = replaceExisting
                )
                if (android.provider.Settings.canDrawOverlays(context)) {
                    TeachingOverlayCoordinator.showSystemOverlay(context)
                }
                schedulePostRenderVerificationFrame(context)
            }
        }
    }

    /**
     * Captures a fresh Screen Share frame ~240ms after marks render, verifies & auto-corrects
     * any oversized or shifted highlights via SelfCorrectionEngine, and pushes the clean verified
     * verification frame so Gemini Live sees the exact result.
     */
    fun schedulePostRenderVerificationFrame(context: Context? = null) {
        val captureMgr = ScreenCaptureManager.getInstance()
        if (!captureMgr.isScreenShareActive()) return
        verificationPushJob?.cancel()
        verificationPushJob = scope.launch {
            delay(240L)
            if (!captureMgr.isScreenShareActive()) return@launch
            val ctx = context ?: runCatching { JarvisApp.instance }.getOrNull()
            if (ctx != null) {
                com.jarvis.assistant.automation.agent.SelfCorrectionEngine.verifyAndCorrectActiveOverlay(ctx)
            }
            val jpeg = captureMgr.captureCleanSnapshotJpeg(quality = 82, includeBorderRuler = true)
                ?: return@launch
            runCatching {
                onSendPostRenderFrameToLive?.invoke(jpeg)
            }.onFailure {
                Log.d(TAG, "Post-render verification frame push skipped: ${it.message}")
            }
        }
    }

    private fun resolveApiKey(): String {
        return runCatching {
            val prefs = JarvisApp.instance.preferences
            GeminiApiKeyManager.getPool(prefs).getActiveKey().ifBlank { prefs.apiKey }
        }.getOrDefault("")
    }
}
