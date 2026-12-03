package com.jarvis.assistant.teaching

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * Module 1: Smart Focus Engine.
 * Tracks registered targets with Compose [LayoutCoordinates], converts
 * Local -> Window -> Overlay coordinates via [CoordinateTransformPipeline],
 * exposes off-screen detection + auto-scroll hooks, and enforces single post-settle
 * re-measurement rather than blind per-frame correction loops.
 */
class SmartFocusEngine(
    private val timerScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
) {

    @Volatile
    var autoDismissEnabled: Boolean = true

    @Volatile
    var autoDismissDurationMs: Long = HighlightEngine.DEFAULT_AUTO_DISMISS_MS

    private var focusAutoDismissJob: Job? = null
    private var errorAutoDismissJob: Job? = null

    data class RegisteredTarget(
        val id: String,
        val textContent: String,
        val coordinates: LayoutCoordinates,
        val scrollToTarget: (suspend () -> Unit)? = null,
        val isScrollInProgress: (() -> Boolean)? = null
    )

    private val targets = ConcurrentHashMap<String, RegisteredTarget>()
    @Volatile
    private var overlayCoordinates: LayoutCoordinates? = null
    @Volatile
    var overlayScreenOriginPx: Offset = Offset.Zero
        private set
    @Volatile
    var screenDimensionsPx: IntSize = IntSize.Zero
        private set
    @Volatile
    private var pendingRawOrbScreenCenter: Offset? = null
    @Volatile
    private var lastSettledEpoch: Long = -1L
    @Volatile
    private var canResolveOffscreenFn: ((targetId: String, queryText: String) -> Boolean)? = null
    @Volatile
    private var resolveOffscreenScrollFn: (suspend (targetId: String, queryText: String) -> Boolean)? = null
    @Volatile
    private var isContainerScrollingFn: (() -> Boolean)? = null

    private val _activeRequest = MutableStateFlow<FocusTargetRequest?>(null)
    val activeRequest: StateFlow<FocusTargetRequest?> = _activeRequest.asStateFlow()

    private val _resolvedTarget = MutableStateFlow<ResolvedFocusTarget?>(null)
    val resolvedTarget: StateFlow<ResolvedFocusTarget?> = _resolvedTarget.asStateFlow()

    private val _orbOriginInOverlay = MutableStateFlow<Offset?>(null)
    val orbOriginInOverlay: StateFlow<Offset?> = _orbOriginInOverlay.asStateFlow()

    private val _lastErrorBn = MutableStateFlow<String?>(null)
    val lastErrorBn: StateFlow<String?> = _lastErrorBn.asStateFlow()

    @Volatile
    private var currentDensity: Float = 2f

    fun updateDensity(density: Float) {
        if (density > 0f) currentDensity = density
    }

    fun setOffscreenScrollResolver(
        canResolve: ((targetId: String, queryText: String) -> Boolean)?,
        scrollTo: (suspend (targetId: String, queryText: String) -> Boolean)?,
        isContainerScrolling: (() -> Boolean)? = null
    ) {
        canResolveOffscreenFn = canResolve
        resolveOffscreenScrollFn = scrollTo
        isContainerScrollingFn = isContainerScrolling
    }

    fun updateOverlayCoordinates(
        coords: LayoutCoordinates?,
        screenOriginPx: Offset? = null,
        screenSizePx: IntSize? = null
    ) {
        overlayCoordinates = coords?.takeIf { it.isAttached }
        if (screenOriginPx != null) {
            overlayScreenOriginPx = screenOriginPx
        }
        if (screenSizePx != null && screenSizePx.width > 0 && screenSizePx.height > 0) {
            screenDimensionsPx = screenSizePx
        }
        val pendingOrb = pendingRawOrbScreenCenter
        if (pendingOrb != null && overlayCoordinates?.isAttached == true) {
            updateOrbOriginFromWindow(pendingOrb)
        }
    }

    fun updateOrbOriginFromWindow(orbCenterInWindow: Offset) {
        pendingRawOrbScreenCenter = orbCenterInWindow
        val overlay = overlayCoordinates
        if (overlay == null || !overlay.isAttached) return
        _orbOriginInOverlay.value = if (overlayScreenOriginPx != Offset.Zero) {
            CoordinateTransformPipeline.screenPointToOverlayOffset(
                screenPoint = orbCenterInWindow,
                overlayOriginInScreen = overlayScreenOriginPx
            )
        } else {
            overlay.windowToLocal(orbCenterInWindow)
        }
    }

    fun updateOrbOriginOverlayLocal(offset: Offset?) {
        _orbOriginInOverlay.value = offset
    }

    fun registerTarget(
        id: String,
        textContent: String = "",
        coordinates: LayoutCoordinates,
        scrollToTarget: (suspend () -> Unit)? = null,
        isScrollInProgress: (() -> Boolean)? = null
    ) {
        if (!coordinates.isAttached) return
        targets[id] = RegisteredTarget(
            id = id,
            textContent = textContent,
            coordinates = coordinates,
            scrollToTarget = scrollToTarget,
            isScrollInProgress = isScrollInProgress
        )
    }

    fun unregisterTarget(id: String) {
        targets.remove(id)
    }

    fun requestFocus(request: FocusTargetRequest, durationMs: Long = autoDismissDurationMs) {
        lastSettledEpoch = -1L
        errorAutoDismissJob?.cancel()
        _lastErrorBn.value = null
        _activeRequest.value = request
        scheduleFocusAutoDismiss(durationMs)
    }

    fun clearFocus() {
        focusAutoDismissJob?.cancel()
        focusAutoDismissJob = null
        errorAutoDismissJob?.cancel()
        errorAutoDismissJob = null
        lastSettledEpoch = -1L
        _activeRequest.value = null
        _resolvedTarget.value = null
        _lastErrorBn.value = null
    }

    fun clearError() {
        errorAutoDismissJob?.cancel()
        errorAutoDismissJob = null
        _lastErrorBn.value = null
    }

    fun reportErrorBn(message: String, durationMs: Long = autoDismissDurationMs) {
        _lastErrorBn.value = message
        errorAutoDismissJob?.cancel()
        if (autoDismissEnabled && durationMs > 0L) {
            errorAutoDismissJob = timerScope.launch {
                delay(durationMs)
                _lastErrorBn.value = null
            }
        }
    }

    private fun scheduleFocusAutoDismiss(durationMs: Long) {
        focusAutoDismissJob?.cancel()
        focusAutoDismissJob = null
        if (!autoDismissEnabled || durationMs <= 0L) return
        focusAutoDismissJob = timerScope.launch {
            delay(durationMs)
            lastSettledEpoch = -1L
            _activeRequest.value = null
            _resolvedTarget.value = null
        }
    }

    fun retryLastFocus(): Boolean {
        val current = _activeRequest.value ?: return false
        clearError()
        lastSettledEpoch = -1L
        _activeRequest.value = current.copy(requestEpoch = System.nanoTime())
        scheduleFocusAutoDismiss(autoDismissDurationMs)
        return true
    }

    /**
     * Shifts fallback normalized bounds & polygon points during live Screen Share motion tracking
     * so the pointer and focus frame stay locked on moving content between AI passes.
     */
    fun applyMotionShift(dxNorm: Float, dyNorm: Float) {
        val current = _activeRequest.value ?: return
        val fb = current.fallbackNormBounds ?: return
        if (kotlin.math.abs(dxNorm) < 0.0015f && kotlin.math.abs(dyNorm) < 0.0015f) return
        val dx = dxNorm.coerceIn(-0.22f, 0.22f)
        val dy = dyNorm.coerceIn(-0.22f, 0.22f)
        val w = (fb.right - fb.left).coerceAtLeast(0.01f)
        val h = (fb.bottom - fb.top).coerceAtLeast(0.01f)
        val newLeft = (fb.left + dx).coerceIn(0f, (1f - w).coerceAtLeast(0f))
        val newTop = (fb.top + dy).coerceIn(0f, (1f - h).coerceAtLeast(0f))
        val shiftedPts = if (current.pointsNorm.isEmpty()) {
            emptyList()
        } else {
            current.pointsNorm.map { (px, py) ->
                (px + dx).coerceIn(0f, 1f) to (py + dy).coerceIn(0f, 1f)
            }
        }
        lastSettledEpoch = -1L
        _activeRequest.value = current.copy(
            fallbackNormBounds = NormalizedRect01(
                left = newLeft,
                top = newTop,
                right = (newLeft + w).coerceAtMost(1f),
                bottom = (newTop + h).coerceAtMost(1f)
            ),
            pointsNorm = shiftedPts,
            requestEpoch = System.nanoTime()
        )
    }

    fun findBestTarget(targetId: String, queryText: String): RegisteredTarget? {
        targets[targetId]?.takeIf { it.coordinates.isAttached }?.let { return it }
        val cleanQuery = queryText.trim().lowercase()
        if (cleanQuery.isNotEmpty()) {
            val attached = targets.values.filter { it.coordinates.isAttached }
            attached.firstOrNull { entry ->
                entry.id.equals(cleanQuery, ignoreCase = true) ||
                    entry.textContent.trim().equals(cleanQuery, ignoreCase = true)
            }?.let { return it }

            return attached
                .filter { it.textContent.lowercase().contains(cleanQuery) }
                .minByOrNull { it.textContent.length }
        }
        return null
    }

    fun isTargetOffscreen(
        rectInOverlay: Rect,
        viewportSize: IntSize,
        marginPx: Float = 16f
    ): Boolean {
        if (viewportSize.width <= 0 || viewportSize.height <= 0) return false
        return rectInOverlay.bottom < marginPx ||
            rectInOverlay.top > viewportSize.height - marginPx ||
            rectInOverlay.right < marginPx ||
            rectInOverlay.left > viewportSize.width - marginPx
    }

    /**
     * Resolves the current focus request into overlay-local coordinates using [CoordinateTransformPipeline]
     * and validates via [ValidationRecoveryEngine]. Returns whether an off-screen auto-scroll
     * should be triggered before settling.
     */
    fun resolveCurrentTarget(
        viewportSize: IntSize,
        isSingleSettlePass: Boolean = false
    ): Pair<ResolvedFocusTarget?, Boolean> {
        val req = _activeRequest.value ?: return null to false
        if (isSingleSettlePass && lastSettledEpoch == req.requestEpoch) {
            return _resolvedTarget.value to false
        }

        val overlay = overlayCoordinates
        val registered = findBestTarget(req.targetId, req.queryText)
        val rawRect: Rect? = when {
            registered != null && overlay != null && overlay.isAttached -> {
                CoordinateTransformPipeline.localToOverlayRect(registered.coordinates, overlay)
            }
            req.fallbackNormBounds != null && viewportSize.width > 0 && viewportSize.height > 0 -> {
                CoordinateTransformPipeline.normalizedScreenToOverlayRect(
                    normRect = req.fallbackNormBounds,
                    screenSize = screenDimensionsPx,
                    overlayOriginInScreen = overlayScreenOriginPx,
                    overlaySize = viewportSize
                )
            }
            else -> null
        }

        if (rawRect == null) {
            val needsVirtualScroll = !isSingleSettlePass &&
                req.autoScroll &&
                registered == null &&
                canResolveOffscreenFn?.invoke(req.targetId, req.queryText) == true
            // Module 7 fallback: fall back to no-mark when target cannot be resolved & show friendly Bengali hint if settled
            _resolvedTarget.value = null
            if (isSingleSettlePass || (!needsVirtualScroll && registered == null && targets.isNotEmpty())) {
                _lastErrorBn.value = "টার্গেট খুঁজে পাওয়া যায়নি। স্ক্রিন স্ক্রল করে আবার চেষ্টা করুন।"
            }
            return null to needsVirtualScroll
        }

        val needsScroll = req.autoScroll &&
            registered?.scrollToTarget != null &&
            isTargetOffscreen(rawRect, viewportSize)

        val viewportRect = Rect(
            0f,
            0f,
            viewportSize.width.toFloat().coerceAtLeast(1f),
            viewportSize.height.toFloat().coerceAtLeast(1f)
        )
        val clampedBounds = ValidationRecoveryEngine.clampBoundsToViewport(rawRect, viewportRect)
        val validatedCenter = ValidationRecoveryEngine.ensurePointerInsideBounds(
            pointer = clampedBounds.center,
            targetBounds = clampedBounds
        )
        val inside = ValidationRecoveryEngine.isPointerInsideBounds(validatedCenter, clampedBounds)
        val prevCenter = _resolvedTarget.value?.centerInOverlay ?: validatedCenter
        val deltaPx = CoordinateTransformPipeline.computeCenterDeltaPx(prevCenter, clampedBounds)
        val decision = MarkerDecisionEngine.decideStyle(
            granularity = req.granularity ?: MarkerDecisionEngine.inferGranularity(
                queryText = req.queryText.ifBlank { req.label },
                label = req.label,
                explicitShape = req.preferredShape,
                pointsNorm = req.pointsNorm
            ),
            category = req.category,
            queryText = req.queryText.ifBlank { req.label },
            boundsWidthPx = clampedBounds.width,
            boundsHeightPx = clampedBounds.height,
            density = currentDensity,
            explicitShape = req.preferredShape,
            pointsNorm = req.pointsNorm,
            angleDeg = req.angleDeg,
            targetNormBounds = req.fallbackNormBounds,
            explicitArrowTailNorm = req.arrowTailNorm
        )
        val adaptiveShape = decision.shape
        val resolvedPoints = if (req.pointsNorm.size >= 3 && viewportSize.width > 0 && viewportSize.height > 0) {
            req.pointsNorm.mapNotNull { pt ->
                CoordinateTransformPipeline.normalizedScreenPointToOverlayOffset(
                    normPoint = pt,
                    screenSize = screenDimensionsPx,
                    overlayOriginInScreen = overlayScreenOriginPx,
                    overlaySize = viewportSize
                )
            }
        } else {
            emptyList()
        }
        val arrowTailNorm = req.arrowTailNorm ?: decision.arrowTailNorm
        val resolvedArrowTail = if (arrowTailNorm != null && viewportSize.width > 0 && viewportSize.height > 0) {
            CoordinateTransformPipeline.normalizedScreenPointToOverlayOffset(
                normPoint = arrowTailNorm,
                screenSize = screenDimensionsPx,
                overlayOriginInScreen = overlayScreenOriginPx,
                overlaySize = viewportSize
            )
        } else {
            null
        }

        val resolved = ResolvedFocusTarget(
            targetId = registered?.id ?: req.targetId,
            boundsInOverlay = clampedBounds,
            centerInOverlay = validatedCenter,
            verifiedInsideBounds = inside,
            settled = isSingleSettlePass,
            label = req.label,
            category = req.category,
            showOrbTether = req.showOrbTether,
            selectionShape = adaptiveShape,
            correctionDeltaPx = deltaPx,
            pointsInOverlay = resolvedPoints,
            angleDeg = req.angleDeg,
            strokeWidthDp = req.strokeWidthDp ?: decision.strokeWidthDp,
            arrowTailInOverlay = resolvedArrowTail
        )
        if (isSingleSettlePass) {
            lastSettledEpoch = req.requestEpoch
            com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logUiPerf(
                action = "focus_target_settled",
                detail = "id=${resolved.targetId} shape=${adaptiveShape.name} inside=$inside deltaPx=${"%.1f".format(deltaPx.x)},${"%.1f".format(deltaPx.y)} label=${req.label.take(24)}"
            )
        }
        _lastErrorBn.value = null
        _resolvedTarget.value = resolved
        return resolved to needsScroll
    }

    fun refreshOrbOrigin(context: android.content.Context) {
        runCatching {
            com.jarvis.assistant.ui.agent.FloatingVoiceController.getOrbRawCenterPx(context)?.let { (ox, oy) ->
                updateOrbOriginFromWindow(Offset(ox, oy))
            }
        }
    }

    suspend fun triggerAutoScrollIfNeeded(request: FocusTargetRequest): Boolean {
        val target = findBestTarget(request.targetId, request.queryText)
        if (target?.scrollToTarget != null) {
            target.scrollToTarget.invoke()
            return true
        }
        return resolveOffscreenScrollFn?.invoke(request.targetId, request.queryText) == true
    }

    fun isAnyScrollInProgress(request: FocusTargetRequest): Boolean {
        if (isContainerScrollingFn?.invoke() == true) return true
        val target = findBestTarget(request.targetId, request.queryText) ?: return false
        return target.isScrollInProgress?.invoke() == true
    }
}
