package com.jarvis.assistant.teaching

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AllInclusive
import androidx.compose.material.icons.rounded.ArrowForward
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Replay
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.jarvis.assistant.R
import com.jarvis.assistant.ui.theme.AppleGlassCircleButtonSurface
import com.jarvis.assistant.ui.theme.AppleGlassPillSurface
import com.jarvis.assistant.ui.theme.LocalJarvisGlass
import com.jarvis.assistant.ui.theme.LocalReduceMotion
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Module 3 (Smart Pointer Engine) + Module 4 (Apple Glass Quiz UI) + Module 7 (1-Frame Self-Correction).
 * - Launches pointer from Dynamic Island origin and returns smoothly to Dynamic Island when done.
 * - Uses boundsInWindow() + status bar/notch/safe-area aware coordinate transforms.
 * - Self-corrects pixel delta within 1 frame on scroll, rotation, or keyboard resize.
 * - Adapts selection geometry (RoundedCornerShape box for sentences vs Circle/Focused Dot for words/numbers/icons).
 * - All user-facing text & errors in Bengali.
 */
@Composable
fun PointerAndHighlightOverlay(
    focusEngine: SmartFocusEngine,
    highlightEngine: HighlightEngine,
    quizEngine: QuizEngine,
    surfaceMode: TeachingSurfaceMode,
    modifier: Modifier = Modifier,
    layoutMutationVersion: Int = 0
) {
    val glass = LocalJarvisGlass.current
    val reduceMotion = LocalReduceMotion.current
    val context = LocalContext.current
    val view = LocalView.current
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    val imeBottomPx = WindowInsets.ime.getBottom(density)

    focusEngine.updateDensity(density.density)

    val activeRequest by focusEngine.activeRequest.collectAsState()
    val resolvedTarget by focusEngine.resolvedTarget.collectAsState()
    val orbOrigin by focusEngine.orbOriginInOverlay.collectAsState()
    val focusErrorBn by focusEngine.lastErrorBn.collectAsState()
    val coordinatorNoticeBn by TeachingOverlayCoordinator.overlayNoticeBn.collectAsState()
    val highlights by highlightEngine.highlights.collectAsState()
    val externalBoxes by highlightEngine.externalBoxes.collectAsState()
    val isHighlightFadingOut by highlightEngine.isFadingOut.collectAsState()
    val highlightLayerAlpha by animateFloatAsState(
        targetValue = if (isHighlightFadingOut) 0f else 1f,
        animationSpec = tween(
            durationMillis = if (reduceMotion) 0 else highlightEngine.fadeOutDurationMs.toInt().coerceIn(150, 600),
            easing = FastOutSlowInEasing
        ),
        label = "highlight_fade_alpha"
    )
    val quizState by quizEngine.state.collectAsState()

    var viewportSize by remember { mutableStateOf(IntSize.Zero) }
    var settleCounter by remember { mutableIntStateOf(0) }
    var scrollCompletedEpoch by remember { mutableStateOf<Long?>(null) }

    // Scroll & single post-settle re-measurement keyed on requestEpoch so LazyColumn scroll
    // layoutMutationVersion bumps do not cancel animateScrollToItem mid-flight.
    LaunchedEffect(activeRequest?.requestEpoch) {
        val req = activeRequest ?: return@LaunchedEffect
        var sizeWait = 0
        while ((viewportSize.width <= 0 || viewportSize.height <= 0) && sizeWait < 12) {
            withFrameNanos { }
            sizeWait++
        }
        if (viewportSize.width <= 0 || viewportSize.height <= 0) return@LaunchedEffect

        // Refresh Dynamic Island orb center immediately inside the active overlay coordinates
        runCatching {
            com.jarvis.assistant.ui.agent.FloatingVoiceController.getOrbRawCenterPx(context)?.let { (ox, oy) ->
                focusEngine.updateOrbOriginFromWindow(Offset(ox, oy))
            }
        }

        val (_, needsScroll) = focusEngine.resolveCurrentTarget(viewportSize, isSingleSettlePass = false)
        if (needsScroll) {
            focusEngine.triggerAutoScrollIfNeeded(req)
            var guard = 0
            while (focusEngine.isAnyScrollInProgress(req) && guard < 25) {
                delay(16L)
                guard++
            }
            withFrameNanos { }
            focusEngine.resolveCurrentTarget(viewportSize, isSingleSettlePass = true)
        } else {
            // Zero extra wait frames when target is already in viewport / screen share
            focusEngine.resolveCurrentTarget(viewportSize, isSingleSettlePass = true)
        }
        scrollCompletedEpoch = req.requestEpoch
        settleCounter++
    }

    // Re-measure immediately after rotation, keyboard open/close (imeBottomPx), or scroll/layout shifts.
    LaunchedEffect(viewportSize, layoutMutationVersion, imeBottomPx) {
        val req = activeRequest ?: return@LaunchedEffect
        if (viewportSize.width <= 0 || viewportSize.height <= 0) return@LaunchedEffect
        if (scrollCompletedEpoch != req.requestEpoch) return@LaunchedEffect
        if (focusEngine.isAnyScrollInProgress(req)) return@LaunchedEffect
        withFrameNanos { }
        focusEngine.resolveCurrentTarget(viewportSize, isSingleSettlePass = false)
        settleCounter++
    }

    // Animated pointer position emerging from Dynamic Island & returning smoothly on completion
    val pointerPos = remember { Animatable(Offset.Zero, Offset.VectorConverter) }
    val pointerTravelAlpha = remember { Animatable(0f) }
    var hasInitializedPointer by remember { mutableStateOf(false) }
    var lastActiveTarget by remember { mutableStateOf<ResolvedFocusTarget?>(null) }
    var isReturningToIsland by remember { mutableStateOf(false) }

    LaunchedEffect(resolvedTarget, viewportSize, reduceMotion) {
        val islandHome = orbOrigin ?: Offset(
            x = (viewportSize.width.takeIf { it > 0 }?.toFloat() ?: 540f) * 0.5f,
            y = with(density) { 38.dp.toPx() }
        )
        val target = resolvedTarget
        if (target != null && target.verifiedInsideBounds) {
            val wasIdle = lastActiveTarget == null || isReturningToIsland
            isReturningToIsland = false
            lastActiveTarget = target

            val dest = ValidationRecoveryEngine.ensurePointerInsideBounds(
                target.centerInOverlay,
                target.boundsInOverlay
            )

            if (!hasInitializedPointer || wasIdle) {
                pointerPos.snapTo(islandHome)
                hasInitializedPointer = true
            }
            pointerTravelAlpha.snapTo(1f)

            if (reduceMotion) {
                pointerPos.snapTo(dest)
            } else if (wasIdle || !target.settled) {
                pointerPos.animateTo(
                    targetValue = dest,
                    animationSpec = spring(
                        dampingRatio = 0.84f,
                        stiffness = 750f
                    )
                )
                // 1-frame self-correction: compute pixel delta after spring settles and snap if > 0.5px
                val latestBounds = focusEngine.resolvedTarget.value?.boundsInOverlay ?: target.boundsInOverlay
                val latestDest = ValidationRecoveryEngine.ensurePointerInsideBounds(
                    latestBounds.center,
                    latestBounds
                )
                val delta = CoordinateTransformPipeline.computeCenterDeltaPx(pointerPos.value, latestBounds)
                if (hypot(delta.x.toDouble(), delta.y.toDouble()) > 0.5) {
                    pointerPos.snapTo(latestDest)
                }
            } else {
                // Already settled and layout shifted (scroll/rotation/keyboard): 1-frame correction
                val delta = CoordinateTransformPipeline.computeCenterDeltaPx(pointerPos.value, target.boundsInOverlay)
                if (hypot(delta.x.toDouble(), delta.y.toDouble()) > 0.5) {
                    pointerPos.snapTo(dest)
                }
            }
            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        } else if (lastActiveTarget != null && !isReturningToIsland) {
            // Task ended -> smoothly return pointer back into the Dynamic Island
            isReturningToIsland = true
            if (reduceMotion) {
                pointerPos.snapTo(islandHome)
                pointerTravelAlpha.snapTo(0f)
            } else {
                pointerPos.animateTo(
                    targetValue = islandHome,
                    animationSpec = spring(
                        dampingRatio = 0.88f,
                        stiffness = 850f
                    )
                )
                pointerTravelAlpha.animateTo(
                    targetValue = 0f,
                    animationSpec = tween(120, easing = FastOutSlowInEasing)
                )
            }
            lastActiveTarget = null
            isReturningToIsland = false
        }
    }

    val smartPointerDesc = stringResource(R.string.desc_smart_pointer)

    Box(
        modifier = modifier
            .fillMaxSize()
            .onGloballyPositioned { coords ->
                val screenOrigin = runCatching {
                    val loc = IntArray(2)
                    view.getLocationOnScreen(loc)
                    val localInRoot = coords.localToWindow(Offset.Zero)
                    val rootLoc = IntArray(2)
                    view.getLocationInWindow(rootLoc)
                    Offset(
                        x = loc[0].toFloat() + (localInRoot.x - rootLoc[0].toFloat()),
                        y = loc[1].toFloat() + (localInRoot.y - rootLoc[1].toFloat())
                    )
                }.getOrDefault(Offset.Zero)
                val screenDims = runCatching {
                    val dm = context.resources.displayMetrics
                    val wm = context.getSystemService(android.content.Context.WINDOW_SERVICE) as? android.view.WindowManager
                    if (wm != null && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                        val b = wm.currentWindowMetrics.bounds
                        IntSize(b.width(), b.height())
                    } else {
                        IntSize(dm.widthPixels, dm.heightPixels)
                    }
                }.getOrDefault(IntSize.Zero)
                focusEngine.updateOverlayCoordinates(
                    coords = coords,
                    screenOriginPx = screenOrigin,
                    screenSizePx = screenDims
                )
            }
            .onSizeChanged { size ->
                viewportSize = size
            }
            .testTag("smart_teaching_overlay_root")
    ) {
        // Layer 1: Low-opacity screen-space highlights + Adaptive Shape Marker + Bezier Tether + Smart Pointer
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer { alpha = highlightLayerAlpha }
                .semantics { contentDescription = smartPointerDesc }
        ) {
            val viewportRect = Rect(0f, 0f, size.width, size.height)
            val currentTarget = resolvedTarget ?: if (isReturningToIsland) lastActiveTarget else null
            val activeAlpha = pointerTravelAlpha.value
            val occupied = mutableListOf<Rect>()

            // Draw normalized Screen Share highlight boxes (strictly 15-30% alpha for crisp readability)
            if (surfaceMode == TeachingSurfaceMode.TEACHING_OVERLAY) {
                val resolvedExternal = externalBoxes.mapNotNull { box ->
                    val rect = CoordinateTransformPipeline.normalizedScreenToOverlayRect(
                        normRect = box.normBounds,
                        screenSize = focusEngine.screenDimensionsPx,
                        overlayOriginInScreen = focusEngine.overlayScreenOriginPx,
                        overlaySize = viewportSize
                    ) ?: return@mapNotNull null
                    val pts = if (box.pointsNorm.size >= 3) {
                        box.pointsNorm.mapNotNull { pt ->
                            CoordinateTransformPipeline.normalizedScreenPointToOverlayOffset(
                                normPoint = pt,
                                screenSize = focusEngine.screenDimensionsPx,
                                overlayOriginInScreen = focusEngine.overlayScreenOriginPx,
                                overlaySize = viewportSize
                            )
                        }
                    } else {
                        emptyList()
                    }
                    val resolvedTail = box.arrowTailNorm?.let { tail ->
                        CoordinateTransformPipeline.normalizedScreenPointToOverlayOffset(
                            normPoint = tail,
                            screenSize = focusEngine.screenDimensionsPx,
                            overlayOriginInScreen = focusEngine.overlayScreenOriginPx,
                            overlaySize = viewportSize
                        )
                    }
                    val crPx = ((minOf(rect.width, rect.height) * 0.22f).coerceIn(6f, 14f))
                    ResolvedHighlightBox(
                        id = box.id,
                        rect = rect,
                        category = box.category,
                        alpha = box.clampedAlpha,
                        label = box.label,
                        cornerRadiusPx = crPx,
                        preferredShape = box.preferredShape,
                        pointsInOverlay = pts,
                        angleDeg = box.angleDeg,
                        strokeWidthDp = box.strokeWidthDp,
                        arrowTailInOverlay = resolvedTail,
                        targetGranularity = box.targetGranularity
                    )
                }
                val cleanExternal = HighlightEngine.deconflictExternalScreenBoxes(resolvedExternal)
                cleanExternal.forEach { rBox ->
                    occupied += rBox.rect
                    val baseColor = when (rBox.category) {
                        HighlightCategory.VOCABULARY -> glass.vocabHighlight
                        HighlightCategory.GRAMMAR -> glass.grammarHighlight
                        HighlightCategory.QUIZ_CORRECT -> glass.correctTint
                        HighlightCategory.QUIZ_WRONG -> glass.wrongTint
                        else -> Color.Yellow.copy(alpha = 0.25f)
                    }
                    val ringStrokeColor = when (rBox.category) {
                        HighlightCategory.VOCABULARY -> glass.accentCyan
                        HighlightCategory.GRAMMAR -> Color(0xFF8B5CF6)
                        HighlightCategory.QUIZ_CORRECT -> glass.correctAccent
                        HighlightCategory.QUIZ_WRONG -> glass.wrongAccent
                        else -> glass.pointerGlow
                    }
                    val shape = rBox.preferredShape ?: SelectionShapeKind.resolveAdaptive(
                        category = rBox.category,
                        queryText = rBox.label,
                        boundsWidthPx = rBox.rect.width,
                        boundsHeightPx = rBox.rect.height,
                        density = density.density,
                        pointsNorm = if (rBox.pointsInOverlay.size >= 3) {
                            listOf(0f to 0f, 1f to 0f, 1f to 1f)
                        } else {
                            emptyList()
                        },
                        angleDeg = rBox.angleDeg,
                        granularity = rBox.targetGranularity
                    )
                    val mainStrokePx = (rBox.strokeWidthDp ?: 2.0f).dp.toPx()
                    val glowStrokePx = mainStrokePx * 2.1f
                    when (shape) {
                        SelectionShapeKind.CIRCLE -> {
                            val r = (maxOf(rBox.rect.width, rBox.rect.height) * 0.54f)
                                .coerceIn(14.dp.toPx(), 54.dp.toPx())
                            drawCircle(
                                color = baseColor.copy(alpha = rBox.alpha),
                                radius = r,
                                center = rBox.rect.center
                            )
                            drawCircle(
                                color = ringStrokeColor.copy(alpha = 0.24f),
                                radius = r + 2.5.dp.toPx(),
                                center = rBox.rect.center,
                                style = Stroke(width = 4.5.dp.toPx())
                            )
                            drawCircle(
                                color = ringStrokeColor.copy(alpha = 0.92f),
                                radius = r,
                                center = rBox.rect.center,
                                style = Stroke(width = 2.2.dp.toPx())
                            )
                        }
                        SelectionShapeKind.FOCUSED_DOT -> {
                            val r = 13.dp.toPx()
                            drawCircle(
                                color = ringStrokeColor.copy(alpha = 0.24f),
                                radius = r + 2.dp.toPx(),
                                center = rBox.rect.center,
                                style = Stroke(width = 4.dp.toPx())
                            )
                            drawCircle(
                                color = ringStrokeColor.copy(alpha = 0.94f),
                                radius = r,
                                center = rBox.rect.center,
                                style = Stroke(width = 2.1.dp.toPx())
                            )
                            drawCircle(
                                color = ringStrokeColor,
                                radius = 4.dp.toPx(),
                                center = rBox.rect.center
                            )
                        }
                        SelectionShapeKind.CAPSULE -> {
                            val cr = minOf(rBox.rect.width, rBox.rect.height) * 0.5f
                            rotate(degrees = rBox.angleDeg, pivot = rBox.rect.center) {
                                drawRoundRect(
                                    color = baseColor.copy(alpha = rBox.alpha),
                                    topLeft = rBox.rect.topLeft,
                                    size = rBox.rect.size,
                                    cornerRadius = CornerRadius(cr, cr)
                                )
                                drawRoundRect(
                                    color = ringStrokeColor.copy(alpha = 0.24f),
                                    topLeft = rBox.rect.topLeft,
                                    size = rBox.rect.size,
                                    cornerRadius = CornerRadius(cr, cr),
                                    style = Stroke(width = 4.5.dp.toPx())
                                )
                                drawRoundRect(
                                    color = ringStrokeColor.copy(alpha = 0.92f),
                                    topLeft = rBox.rect.topLeft,
                                    size = rBox.rect.size,
                                    cornerRadius = CornerRadius(cr, cr),
                                    style = Stroke(width = 2.1.dp.toPx())
                                )
                            }
                        }
                        SelectionShapeKind.POLYGON -> {
                            if (rBox.pointsInOverlay.size >= 3) {
                                val polyPath = Path().apply {
                                    moveTo(rBox.pointsInOverlay.first().x, rBox.pointsInOverlay.first().y)
                                    for (i in 1 until rBox.pointsInOverlay.size) {
                                        lineTo(rBox.pointsInOverlay[i].x, rBox.pointsInOverlay[i].y)
                                    }
                                    close()
                                }
                                drawPath(
                                    path = polyPath,
                                    color = baseColor.copy(alpha = rBox.alpha)
                                )
                                drawPath(
                                    path = polyPath,
                                    color = ringStrokeColor.copy(alpha = 0.24f),
                                    style = Stroke(width = 4.5.dp.toPx(), join = StrokeJoin.Round, cap = StrokeCap.Round)
                                )
                                drawPath(
                                    path = polyPath,
                                    color = ringStrokeColor.copy(alpha = 0.92f),
                                    style = Stroke(width = 2.1.dp.toPx(), join = StrokeJoin.Round, cap = StrokeCap.Round)
                                )
                                rBox.pointsInOverlay.forEach { v ->
                                    drawCircle(
                                        color = ringStrokeColor.copy(alpha = 0.92f),
                                        radius = 2.8.dp.toPx(),
                                        center = v
                                    )
                                }
                            } else {
                                drawRoundRect(
                                    color = baseColor.copy(alpha = rBox.alpha),
                                    topLeft = rBox.rect.topLeft,
                                    size = rBox.rect.size,
                                    cornerRadius = CornerRadius(rBox.cornerRadiusPx, rBox.cornerRadiusPx)
                                )
                                drawRoundRect(
                                    color = ringStrokeColor.copy(alpha = 0.22f),
                                    topLeft = rBox.rect.topLeft,
                                    size = rBox.rect.size,
                                    cornerRadius = CornerRadius(rBox.cornerRadiusPx, rBox.cornerRadiusPx),
                                    style = Stroke(width = 4.dp.toPx())
                                )
                                drawRoundRect(
                                    color = ringStrokeColor.copy(alpha = 0.88f),
                                    topLeft = rBox.rect.topLeft,
                                    size = rBox.rect.size,
                                    cornerRadius = CornerRadius(rBox.cornerRadiusPx, rBox.cornerRadiusPx),
                                    style = Stroke(width = 1.9.dp.toPx())
                                )
                            }
                        }
                        SelectionShapeKind.RECTANGLE -> {
                            drawRect(
                                color = baseColor.copy(alpha = rBox.alpha),
                                topLeft = rBox.rect.topLeft,
                                size = rBox.rect.size
                            )
                            drawRect(
                                color = ringStrokeColor.copy(alpha = 0.24f),
                                topLeft = rBox.rect.topLeft,
                                size = rBox.rect.size,
                                style = Stroke(width = glowStrokePx)
                            )
                            drawRect(
                                color = ringStrokeColor.copy(alpha = 0.92f),
                                topLeft = rBox.rect.topLeft,
                                size = rBox.rect.size,
                                style = Stroke(width = mainStrokePx)
                            )
                        }
                        SelectionShapeKind.ELLIPSE -> {
                            drawOval(
                                color = baseColor.copy(alpha = rBox.alpha),
                                topLeft = rBox.rect.topLeft,
                                size = rBox.rect.size
                            )
                            drawOval(
                                color = ringStrokeColor.copy(alpha = 0.24f),
                                topLeft = rBox.rect.topLeft,
                                size = rBox.rect.size,
                                style = Stroke(width = glowStrokePx)
                            )
                            drawOval(
                                color = ringStrokeColor.copy(alpha = 0.92f),
                                topLeft = rBox.rect.topLeft,
                                size = rBox.rect.size,
                                style = Stroke(width = mainStrokePx)
                            )
                        }
                        SelectionShapeKind.UNDERLINE -> {
                            val lineY = (rBox.rect.bottom - 1.5.dp.toPx()).coerceAtLeast(rBox.rect.top + 2f)
                            drawLine(
                                color = ringStrokeColor.copy(alpha = 0.26f),
                                start = Offset(rBox.rect.left, lineY),
                                end = Offset(rBox.rect.right, lineY),
                                strokeWidth = mainStrokePx * 2.2f,
                                cap = StrokeCap.Round
                            )
                            drawLine(
                                color = ringStrokeColor.copy(alpha = 0.96f),
                                start = Offset(rBox.rect.left, lineY),
                                end = Offset(rBox.rect.right, lineY),
                                strokeWidth = mainStrokePx.coerceAtLeast(2.2.dp.toPx()),
                                cap = StrokeCap.Round
                            )
                        }
                        SelectionShapeKind.ARROW -> {
                            val tip = rBox.rect.center
                            val tail = rBox.arrowTailInOverlay ?: Offset(
                                x = (tip.x + if (tip.x > size.width * 0.5f) -64.dp.toPx() else 64.dp.toPx())
                                    .coerceIn(12.dp.toPx(), size.width - 12.dp.toPx()),
                                y = (tip.y + if (tip.y > size.height * 0.35f) -56.dp.toPx() else 56.dp.toPx())
                                    .coerceIn(12.dp.toPx(), size.height - 12.dp.toPx())
                            )
                            val headAngle = atan2(tip.y - tail.y, tip.x - tail.x)
                            val headLen = 13.dp.toPx()
                            val wing1 = Offset(
                                x = tip.x - headLen * cos(headAngle - 0.48f),
                                y = tip.y - headLen * sin(headAngle - 0.48f)
                            )
                            val wing2 = Offset(
                                x = tip.x - headLen * cos(headAngle + 0.48f),
                                y = tip.y - headLen * sin(headAngle + 0.48f)
                            )
                            drawLine(
                                color = ringStrokeColor.copy(alpha = 0.28f),
                                start = tail,
                                end = tip,
                                strokeWidth = glowStrokePx,
                                cap = StrokeCap.Round
                            )
                            drawLine(
                                color = ringStrokeColor.copy(alpha = 0.96f),
                                start = tail,
                                end = tip,
                                strokeWidth = mainStrokePx.coerceAtLeast(2.6.dp.toPx()),
                                cap = StrokeCap.Round
                            )
                            drawLine(ringStrokeColor.copy(alpha = 0.96f), tip, wing1, mainStrokePx.coerceAtLeast(2.4.dp.toPx()), StrokeCap.Round)
                            drawLine(ringStrokeColor.copy(alpha = 0.96f), tip, wing2, mainStrokePx.coerceAtLeast(2.4.dp.toPx()), StrokeCap.Round)
                            drawCircle(ringStrokeColor.copy(alpha = 0.92f), radius = 4.dp.toPx(), center = tip)
                        }
                        SelectionShapeKind.ROUNDED_BOX -> {
                            drawRoundRect(
                                color = baseColor.copy(alpha = rBox.alpha),
                                topLeft = rBox.rect.topLeft,
                                size = rBox.rect.size,
                                cornerRadius = CornerRadius(rBox.cornerRadiusPx, rBox.cornerRadiusPx)
                            )
                            drawRoundRect(
                                color = ringStrokeColor.copy(alpha = 0.22f),
                                topLeft = rBox.rect.topLeft,
                                size = rBox.rect.size,
                                cornerRadius = CornerRadius(rBox.cornerRadiusPx, rBox.cornerRadiusPx),
                                style = Stroke(width = glowStrokePx)
                            )
                            drawRoundRect(
                                color = ringStrokeColor.copy(alpha = 0.90f),
                                topLeft = rBox.rect.topLeft,
                                size = rBox.rect.size,
                                cornerRadius = CornerRadius(rBox.cornerRadiusPx, rBox.cornerRadiusPx),
                                style = Stroke(width = mainStrokePx)
                            )
                            if (minOf(rBox.rect.width, rBox.rect.height) >= 28.dp.toPx()) {
                                val bl = minOf(12.dp.toPx(), minOf(rBox.rect.width, rBox.rect.height) * 0.24f)
                                val bs = 2.6.dp.toPx()
                                val cornerCol = ringStrokeColor.copy(alpha = 0.98f)
                                drawLine(cornerCol, Offset(rBox.rect.left, rBox.rect.top), Offset(rBox.rect.left + bl, rBox.rect.top), bs)
                                drawLine(cornerCol, Offset(rBox.rect.left, rBox.rect.top), Offset(rBox.rect.left, rBox.rect.top + bl), bs)
                                drawLine(cornerCol, Offset(rBox.rect.right - bl, rBox.rect.top), Offset(rBox.rect.right, rBox.rect.top), bs)
                                drawLine(cornerCol, Offset(rBox.rect.right, rBox.rect.top), Offset(rBox.rect.right, rBox.rect.top + bl), bs)
                                drawLine(cornerCol, Offset(rBox.rect.left, rBox.rect.bottom - bl), Offset(rBox.rect.left, rBox.rect.bottom), bs)
                                drawLine(cornerCol, Offset(rBox.rect.left, rBox.rect.bottom), Offset(rBox.rect.left + bl, rBox.rect.bottom), bs)
                                drawLine(cornerCol, Offset(rBox.rect.right - bl, rBox.rect.bottom), Offset(rBox.rect.right, rBox.rect.bottom), bs)
                                drawLine(cornerCol, Offset(rBox.rect.right, rBox.rect.bottom - bl), Offset(rBox.rect.right, rBox.rect.bottom), bs)
                            }
                        }
                    }

                    if (rBox.category == HighlightCategory.QUIZ_CORRECT || rBox.category == HighlightCategory.QUIZ_WRONG) {
                        val isCorrect = rBox.category == HighlightCategory.QUIZ_CORRECT
                        val badgeColor = if (isCorrect) glass.correctAccent else glass.wrongAccent
                        val badgePx = 22.dp.toPx()
                        val nudgedBadge = ValidationRecoveryEngine.nudgeBadgeAvoidingCollisions(
                            desiredBadgeSize = badgePx to badgePx,
                            anchorBounds = rBox.rect,
                            occupiedRects = occupied,
                            viewport = viewportRect
                        )
                        occupied += nudgedBadge
                        val c = nudgedBadge.center
                        val radius = badgePx * 0.45f
                        drawCircle(color = badgeColor, radius = radius, center = c)
                        val iconPath = Path().apply {
                            if (isCorrect) {
                                moveTo(c.x - radius * 0.44f, c.y + radius * 0.04f)
                                lineTo(c.x - radius * 0.10f, c.y + radius * 0.38f)
                                lineTo(c.x + radius * 0.48f, c.y - radius * 0.34f)
                            } else {
                                moveTo(c.x - radius * 0.34f, c.y - radius * 0.34f)
                                lineTo(c.x + radius * 0.34f, c.y + radius * 0.34f)
                                moveTo(c.x + radius * 0.34f, c.y - radius * 0.34f)
                                lineTo(c.x - radius * 0.34f, c.y + radius * 0.34f)
                            }
                        }
                        drawPath(
                            path = iconPath,
                            color = Color.White,
                            style = Stroke(width = 2.2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                        )
                    }
                }
                val activeFallback = activeRequest?.fallbackNormBounds
                if (activeFallback != null && currentTarget == null) {
                    CoordinateTransformPipeline.normalizedScreenToOverlayRect(
                        normRect = activeFallback,
                        screenSize = focusEngine.screenDimensionsPx,
                        overlayOriginInScreen = focusEngine.overlayScreenOriginPx,
                        overlaySize = viewportSize
                    )?.let { r ->
                        occupied += r
                        val tint = when (activeRequest?.category) {
                            HighlightCategory.VOCABULARY -> glass.accentCyan
                            HighlightCategory.GRAMMAR -> Color(0xFF8B5CF6)
                            HighlightCategory.QUIZ_CORRECT -> glass.correctAccent
                            HighlightCategory.QUIZ_WRONG -> glass.wrongAccent
                            else -> Color(0xFFFACC15)
                        }
                        drawRoundRect(
                            color = tint.copy(alpha = 0.24f),
                            topLeft = r.topLeft,
                            size = r.size,
                            cornerRadius = CornerRadius(12f, 12f),
                            style = Stroke(width = 4.2.dp.toPx())
                        )
                        drawRoundRect(
                            color = tint.copy(alpha = 0.90f),
                            topLeft = r.topLeft,
                            size = r.size,
                            cornerRadius = CornerRadius(12f, 12f),
                            style = Stroke(width = 2.0.dp.toPx())
                        )
                    }
                }
            }

            if (currentTarget != null && currentTarget.verifiedInsideBounds && activeAlpha > 0.01f) {
                val activeBounds = currentTarget.boundsInOverlay
                occupied += activeBounds
                val pt = if (isReturningToIsland) {
                    pointerPos.value
                } else {
                    ValidationRecoveryEngine.ensurePointerInsideBounds(
                        pointerPos.value,
                        activeBounds
                    )
                }

                val glowColor = when (currentTarget.category) {
                    HighlightCategory.QUIZ_CORRECT -> glass.correctAccent
                    HighlightCategory.QUIZ_WRONG -> glass.wrongAccent
                    HighlightCategory.GRAMMAR -> Color(0xFF8B5CF6)
                    HighlightCategory.VOCABULARY -> glass.accentCyan
                    else -> glass.pointerGlow
                }

                // Adaptive Geometric Selection Shape around target when actively focused
                if (!isReturningToIsland) {
                    val focusStrokePx = (currentTarget.strokeWidthDp ?: 2.4f).dp.toPx()
                    val focusGlowPx = focusStrokePx * 2.0f
                    when (currentTarget.selectionShape) {
                        SelectionShapeKind.ROUNDED_BOX -> {
                            drawRoundRect(
                                color = glowColor.copy(alpha = 0.24f * activeAlpha),
                                topLeft = activeBounds.topLeft,
                                size = activeBounds.size,
                                cornerRadius = CornerRadius(14f, 14f),
                                style = Stroke(width = focusGlowPx)
                            )
                            drawRoundRect(
                                color = glowColor.copy(alpha = 0.92f * activeAlpha),
                                topLeft = activeBounds.topLeft,
                                size = activeBounds.size,
                                cornerRadius = CornerRadius(14f, 14f),
                                style = Stroke(width = focusStrokePx)
                            )
                        }
                        SelectionShapeKind.RECTANGLE -> {
                            drawRect(
                                color = glowColor.copy(alpha = 0.24f * activeAlpha),
                                topLeft = activeBounds.topLeft,
                                size = activeBounds.size,
                                style = Stroke(width = focusGlowPx)
                            )
                            drawRect(
                                color = glowColor.copy(alpha = 0.92f * activeAlpha),
                                topLeft = activeBounds.topLeft,
                                size = activeBounds.size,
                                style = Stroke(width = focusStrokePx)
                            )
                        }
                        SelectionShapeKind.ELLIPSE -> {
                            drawOval(
                                color = glowColor.copy(alpha = 0.24f * activeAlpha),
                                topLeft = activeBounds.topLeft,
                                size = activeBounds.size,
                                style = Stroke(width = focusGlowPx)
                            )
                            drawOval(
                                color = glowColor.copy(alpha = 0.92f * activeAlpha),
                                topLeft = activeBounds.topLeft,
                                size = activeBounds.size,
                                style = Stroke(width = focusStrokePx)
                            )
                        }
                        SelectionShapeKind.UNDERLINE -> {
                            val lineY = (activeBounds.bottom - 1.5.dp.toPx()).coerceAtLeast(activeBounds.top + 2f)
                            drawLine(
                                color = glowColor.copy(alpha = 0.26f * activeAlpha),
                                start = Offset(activeBounds.left, lineY),
                                end = Offset(activeBounds.right, lineY),
                                strokeWidth = focusStrokePx * 2.1f,
                                cap = StrokeCap.Round
                            )
                            drawLine(
                                color = glowColor.copy(alpha = 0.96f * activeAlpha),
                                start = Offset(activeBounds.left, lineY),
                                end = Offset(activeBounds.right, lineY),
                                strokeWidth = focusStrokePx.coerceAtLeast(2.2.dp.toPx()),
                                cap = StrokeCap.Round
                            )
                        }
                        SelectionShapeKind.ARROW -> {
                            val tip = activeBounds.center
                            val tail = currentTarget.arrowTailInOverlay ?: Offset(
                                x = (tip.x + if (tip.x > size.width * 0.5f) -64.dp.toPx() else 64.dp.toPx())
                                    .coerceIn(12.dp.toPx(), size.width - 12.dp.toPx()),
                                y = (tip.y + if (tip.y > size.height * 0.35f) -56.dp.toPx() else 56.dp.toPx())
                                    .coerceIn(12.dp.toPx(), size.height - 12.dp.toPx())
                            )
                            val headAngle = atan2(tip.y - tail.y, tip.x - tail.x)
                            val headLen = 13.dp.toPx()
                            val wing1 = Offset(
                                x = tip.x - headLen * cos(headAngle - 0.48f),
                                y = tip.y - headLen * sin(headAngle - 0.48f)
                            )
                            val wing2 = Offset(
                                x = tip.x - headLen * cos(headAngle + 0.48f),
                                y = tip.y - headLen * sin(headAngle + 0.48f)
                            )
                            drawLine(
                                color = glowColor.copy(alpha = 0.26f * activeAlpha),
                                start = tail,
                                end = tip,
                                strokeWidth = focusGlowPx,
                                cap = StrokeCap.Round
                            )
                            drawLine(
                                color = glowColor.copy(alpha = 0.96f * activeAlpha),
                                start = tail,
                                end = tip,
                                strokeWidth = focusStrokePx.coerceAtLeast(2.6.dp.toPx()),
                                cap = StrokeCap.Round
                            )
                            drawLine(glowColor.copy(alpha = 0.96f * activeAlpha), tip, wing1, focusStrokePx, StrokeCap.Round)
                            drawLine(glowColor.copy(alpha = 0.96f * activeAlpha), tip, wing2, focusStrokePx, StrokeCap.Round)
                        }
                        SelectionShapeKind.CIRCLE -> {
                            val r = (maxOf(activeBounds.width, activeBounds.height) * 0.54f)
                                .coerceIn(15.dp.toPx(), 42.dp.toPx())
                            drawCircle(
                                color = glowColor.copy(alpha = 0.24f * activeAlpha),
                                radius = r + 2.dp.toPx(),
                                center = activeBounds.center,
                                style = Stroke(width = focusGlowPx)
                            )
                            drawCircle(
                                color = glowColor.copy(alpha = 0.92f * activeAlpha),
                                radius = r,
                                center = activeBounds.center,
                                style = Stroke(width = focusStrokePx)
                            )
                        }
                        SelectionShapeKind.FOCUSED_DOT -> {
                            val r = 13.dp.toPx()
                            drawCircle(
                                color = glowColor.copy(alpha = 0.26f * activeAlpha),
                                radius = r + 2.dp.toPx(),
                                center = activeBounds.center,
                                style = Stroke(width = focusGlowPx)
                            )
                            drawCircle(
                                color = glowColor.copy(alpha = 0.94f * activeAlpha),
                                radius = r,
                                center = activeBounds.center,
                                style = Stroke(width = focusStrokePx)
                            )
                            drawCircle(
                                color = glowColor.copy(alpha = activeAlpha),
                                radius = 4.dp.toPx(),
                                center = activeBounds.center
                            )
                        }
                        SelectionShapeKind.CAPSULE -> {
                            val cr = minOf(activeBounds.width, activeBounds.height) * 0.5f
                            rotate(degrees = currentTarget.angleDeg, pivot = activeBounds.center) {
                                drawRoundRect(
                                    color = glowColor.copy(alpha = 0.24f * activeAlpha),
                                    topLeft = activeBounds.topLeft,
                                    size = activeBounds.size,
                                    cornerRadius = CornerRadius(cr, cr),
                                    style = Stroke(width = focusGlowPx)
                                )
                                drawRoundRect(
                                    color = glowColor.copy(alpha = 0.92f * activeAlpha),
                                    topLeft = activeBounds.topLeft,
                                    size = activeBounds.size,
                                    cornerRadius = CornerRadius(cr, cr),
                                    style = Stroke(width = focusStrokePx)
                                )
                            }
                        }
                        SelectionShapeKind.POLYGON -> {
                            if (currentTarget.pointsInOverlay.size >= 3) {
                                val polyPath = Path().apply {
                                    moveTo(currentTarget.pointsInOverlay.first().x, currentTarget.pointsInOverlay.first().y)
                                    for (i in 1 until currentTarget.pointsInOverlay.size) {
                                        lineTo(currentTarget.pointsInOverlay[i].x, currentTarget.pointsInOverlay[i].y)
                                    }
                                    close()
                                }
                                drawPath(
                                    path = polyPath,
                                    color = glowColor.copy(alpha = 0.24f * activeAlpha),
                                    style = Stroke(
                                        width = focusGlowPx,
                                        cap = StrokeCap.Round,
                                        join = StrokeJoin.Round
                                    )
                                )
                                drawPath(
                                    path = polyPath,
                                    color = glowColor.copy(alpha = 0.92f * activeAlpha),
                                    style = Stroke(
                                        width = focusStrokePx,
                                        cap = StrokeCap.Round,
                                        join = StrokeJoin.Round
                                    )
                                )
                            } else {
                                drawRoundRect(
                                    color = glowColor.copy(alpha = 0.24f * activeAlpha),
                                    topLeft = activeBounds.topLeft,
                                    size = activeBounds.size,
                                    cornerRadius = CornerRadius(14f, 14f),
                                    style = Stroke(width = focusGlowPx)
                                )
                                drawRoundRect(
                                    color = glowColor.copy(alpha = 0.92f * activeAlpha),
                                    topLeft = activeBounds.topLeft,
                                    size = activeBounds.size,
                                    cornerRadius = CornerRadius(14f, 14f),
                                    style = Stroke(width = focusStrokePx)
                                )
                            }
                        }
                    }
                }

                // Curved Bezier hand-gesture tether from Dynamic Island orb ONLY in teaching mode
                if (currentTarget.showOrbTether && surfaceMode != TeachingSurfaceMode.VISION_CAMERA) {
                    val origin = orbOrigin ?: Offset(size.width * 0.5f, 38.dp.toPx())
                    val ctrl = Offset(
                        x = origin.x + (pt.x - origin.x) * 0.34f,
                        y = minOf(origin.y, pt.y) + abs(pt.y - origin.y) * 0.24f
                    )
                    val path = Path().apply {
                        moveTo(origin.x, origin.y)
                        quadraticTo(ctrl.x, ctrl.y, pt.x, pt.y)
                    }
                    drawPath(
                        path = path,
                        brush = Brush.linearGradient(
                            colors = listOf(
                                glass.accentCyan.copy(alpha = 0.48f * activeAlpha),
                                glowColor.copy(alpha = 0.75f * activeAlpha)
                            ),
                            start = origin,
                            end = pt
                        ),
                        style = Stroke(
                            width = 4.5f,
                            cap = StrokeCap.Round,
                            join = StrokeJoin.Round
                        )
                    )
                }

                // Soft radial halo + crisp pointer core
                drawCircle(
                    color = glowColor.copy(alpha = 0.28f * activeAlpha),
                    radius = 22f,
                    center = pt
                )
                drawCircle(
                    color = Color.White.copy(alpha = 0.95f * activeAlpha),
                    radius = 7f,
                    center = pt
                )
                drawCircle(
                    color = glowColor.copy(alpha = 0.92f * activeAlpha),
                    radius = 9.5f,
                    center = pt,
                    style = Stroke(width = 2.5f)
                )
            }
        }

        // Layer 1.2: Collision-free pill labels for labeled Screen Share highlights (strictly separated from Camera mode)
        if (surfaceMode == TeachingSurfaceMode.TEACHING_OVERLAY && viewportSize.width > 0 && viewportSize.height > 0) {
            val viewportRect = Rect(0f, 0f, viewportSize.width.toFloat(), viewportSize.height.toFloat())
            val resolvedExternal = externalBoxes.mapNotNull { box ->
                if (box.label.isBlank()) return@mapNotNull null
                val rect = CoordinateTransformPipeline.normalizedScreenToOverlayRect(
                    normRect = box.normBounds,
                    screenSize = focusEngine.screenDimensionsPx,
                    overlayOriginInScreen = focusEngine.overlayScreenOriginPx,
                    overlaySize = viewportSize
                ) ?: return@mapNotNull null
                Triple(box, rect, box.label.trim())
            }
            val occupiedLabels = resolvedExternal.map { it.second }.toMutableList()
            val labelPad = 6f * density.density
            val pillH = 22f * density.density
            resolvedExternal.forEach { (box, rect, text) ->
                val estW = ((text.length * 7f + 22f) * density.density).coerceIn(48f * density.density, 170f * density.density)
                val pillRect = ValidationRecoveryEngine.nudgeBadgeAvoidingCollisions(
                    desiredBadgeSize = estW to pillH,
                    anchorBounds = rect,
                    occupiedRects = occupiedLabels,
                    viewport = viewportRect,
                    paddingPx = labelPad
                )
                occupiedLabels += pillRect
                val pillTint = when (box.category) {
                    HighlightCategory.VOCABULARY -> glass.accentCyan
                    HighlightCategory.GRAMMAR -> Color(0xFF8B5CF6)
                    HighlightCategory.QUIZ_CORRECT -> glass.correctAccent
                    HighlightCategory.QUIZ_WRONG -> glass.wrongAccent
                    else -> glass.accentIndigo
                }
                Box(
                    modifier = Modifier
                        .offset {
                            androidx.compose.ui.unit.IntOffset(
                                kotlin.math.round(pillRect.left).toInt(),
                                kotlin.math.round(pillRect.top).toInt()
                            )
                        }
                        .graphicsLayer { alpha = highlightLayerAlpha }
                        .clip(RoundedCornerShape(12.dp))
                        .background(pillTint.copy(alpha = 0.90f))
                        .border(1.dp, Color.White.copy(alpha = 0.5f), RoundedCornerShape(12.dp))
                        .padding(horizontal = 8.dp, vertical = 3.dp)
                        .testTag("screen_mark_label_${box.id}")
                ) {
                    Text(
                        text = text,
                        color = Color.White,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1
                    )
                }
            }
        }

        // Layer 1.5: Bengali Friendly Error / Fallback Pill with Retry (Zero Crashes)
        val activeError = focusErrorBn ?: coordinatorNoticeBn
        AnimatedVisibility(
            visible = !activeError.isNullOrBlank(),
            enter = fadeIn(tween(if (reduceMotion) 0 else 180)),
            exit = fadeOut(tween(if (reduceMotion) 0 else 150)),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(top = 68.dp, start = 16.dp, end = 16.dp)
        ) {
            AppleGlassPillSurface(
                modifier = Modifier
                    .widthIn(max = 460.dp)
                    .testTag("teaching_error_banner"),
                cornerRadius = 22.dp,
                tonal = true
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = activeError.orEmpty(),
                        style = MaterialTheme.typography.bodyMedium,
                        color = glass.primaryInk,
                        modifier = Modifier.weight(1f)
                    )
                    AppleGlassCircleButtonSurface(
                        modifier = Modifier.size(48.dp),
                        activeTint = glass.accentCyan
                    ) {
                        IconButton(
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                focusEngine.retryLastFocus()
                            },
                            modifier = Modifier
                                .fillMaxSize()
                                .minimumInteractiveComponentSize()
                                .testTag("teaching_error_retry_btn")
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Refresh,
                                contentDescription = stringResource(R.string.desc_retry_action)
                            )
                        }
                    }
                    AppleGlassCircleButtonSurface(modifier = Modifier.size(48.dp)) {
                        IconButton(
                            onClick = { TeachingOverlayCoordinator.clearNotice() },
                            modifier = Modifier
                                .fillMaxSize()
                                .minimumInteractiveComponentSize()
                                .testTag("teaching_error_dismiss_btn")
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = stringResource(R.string.desc_dismiss_error)
                            )
                        }
                    }
                }
            }
        }

        // Layer 2: Apple-style Transparent Glass Quiz Card & Icon-only Controls
        val activeQuizView = quizState !is QuizState.Idle
        AnimatedVisibility(
            visible = activeQuizView,
            enter = if (reduceMotion) fadeIn(tween(0)) else fadeIn(tween(200)),
            exit = if (reduceMotion) fadeOut(tween(0)) else fadeOut(tween(160)),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(horizontal = 16.dp, vertical = 14.dp)
        ) {
            QuizGlassOverlayPanel(
                quizState = quizState,
                onSelectOption = { optId ->
                    val options = when (val q = quizState) {
                        is QuizState.ShowingOptions -> q.item.options
                        is QuizState.ContinuousRunning -> (q.subState as? QuizState.ShowingOptions)?.item?.options
                        else -> null
                    }
                    val chosen = options?.firstOrNull { it.id == optId }
                    haptic.performHapticFeedback(
                        if (chosen?.isCorrect == true) HapticFeedbackType.TextHandleMove
                        else HapticFeedbackType.LongPress
                    )
                    quizEngine.selectOption(optId)
                },
                onNextStep = {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    quizEngine.nextStep()
                },
                onSwitchContinuous = {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    quizEngine.switchToContinuous()
                },
                onPause = { quizEngine.pause() },
                onResume = { quizEngine.resume() },
                onStop = { quizEngine.stop() },
                onSkip = { quizEngine.skip() },
                onRepeat = { quizEngine.repeat() }
            )
        }
    }
}

@Composable
fun QuizGlassOverlayPanel(
    quizState: QuizState,
    onSelectOption: (String) -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onStop: () -> Unit,
    onSkip: () -> Unit,
    onRepeat: () -> Unit,
    modifier: Modifier = Modifier,
    onNextStep: () -> Unit = {},
    onSwitchContinuous: () -> Unit = {}
) {
    val glass = LocalJarvisGlass.current
    val innerState = when (quizState) {
        is QuizState.ContinuousRunning -> quizState.subState
        else -> quizState
    }
    val isContinuous = quizState is QuizState.ContinuousRunning
    val isPaused = when (quizState) {
        is QuizState.ContinuousRunning -> quizState.isPaused
        is QuizState.Explaining -> quizState.isPaused
        else -> false
    }
    val waitingForNext = (innerState as? QuizState.Explaining)?.waitingForNextCommand == true

    AppleGlassPillSurface(
        modifier = modifier
            .fillMaxWidth()
            .widthIn(max = 560.dp)
            .testTag("quiz_glass_panel"),
        cornerRadius = 26.dp,
        tonal = true
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // Top icon-only Apple glass control bar (no text labels on buttons, >= 48dp touch area)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                val modeBadge = if (isContinuous) {
                    "${stringResource(R.string.quiz_continuous_badge)} • ${(quizState as QuizState.ContinuousRunning).currentIndex + 1}/${quizState.queue.size}"
                } else {
                    stringResource(R.string.quiz_step_by_step_badge)
                }
                Text(
                    text = modeBadge,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (isContinuous) glass.accentCyan else glass.secondaryInk
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (!isContinuous) {
                        AppleGlassCircleButtonSurface(
                            modifier = Modifier.size(48.dp),
                            activeTint = glass.accentCyan
                        ) {
                            IconButton(
                                onClick = onSwitchContinuous,
                                modifier = Modifier
                                    .fillMaxSize()
                                    .minimumInteractiveComponentSize()
                                    .testTag("quiz_continuous_btn")
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.AllInclusive,
                                    contentDescription = stringResource(R.string.desc_quiz_continuous)
                                )
                            }
                        }
                    }

                    if (!isContinuous && (waitingForNext || innerState is QuizState.Explaining)) {
                        AppleGlassCircleButtonSurface(
                            modifier = Modifier.size(48.dp),
                            activeTint = glass.correctAccent
                        ) {
                            IconButton(
                                onClick = onNextStep,
                                modifier = Modifier
                                    .fillMaxSize()
                                    .minimumInteractiveComponentSize()
                                    .testTag("quiz_next_step_btn")
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.ArrowForward,
                                    contentDescription = stringResource(R.string.desc_quiz_next_step)
                                )
                            }
                        }
                    }

                    AppleGlassCircleButtonSurface(
                        modifier = Modifier.size(48.dp)
                    ) {
                        IconButton(
                            onClick = { if (isPaused) onResume() else onPause() },
                            modifier = Modifier
                                .fillMaxSize()
                                .minimumInteractiveComponentSize()
                                .testTag("quiz_pause_resume_btn")
                        ) {
                            Icon(
                                imageVector = if (isPaused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
                                contentDescription = stringResource(
                                    if (isPaused) R.string.desc_quiz_resume else R.string.desc_quiz_pause
                                )
                            )
                        }
                    }
                    AppleGlassCircleButtonSurface(
                        modifier = Modifier.size(48.dp)
                    ) {
                        IconButton(
                            onClick = onRepeat,
                            modifier = Modifier
                                .fillMaxSize()
                                .minimumInteractiveComponentSize()
                                .testTag("quiz_repeat_btn")
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Replay,
                                contentDescription = stringResource(R.string.desc_quiz_repeat)
                            )
                        }
                    }
                    AppleGlassCircleButtonSurface(
                        modifier = Modifier.size(48.dp)
                    ) {
                        IconButton(
                            onClick = onSkip,
                            modifier = Modifier
                                .fillMaxSize()
                                .minimumInteractiveComponentSize()
                                .testTag("quiz_skip_btn")
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.SkipNext,
                                contentDescription = stringResource(R.string.desc_quiz_skip)
                            )
                        }
                    }
                    AppleGlassCircleButtonSurface(
                        modifier = Modifier.size(48.dp),
                        activeTint = glass.wrongAccent
                    ) {
                        IconButton(
                            onClick = onStop,
                            modifier = Modifier
                                .fillMaxSize()
                                .minimumInteractiveComponentSize()
                                .testTag("quiz_stop_btn")
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Stop,
                                contentDescription = stringResource(R.string.desc_quiz_stop)
                            )
                        }
                    }
                }
            }

            when (innerState) {
                is QuizState.ShowingOptions -> {
                    Text(
                        text = innerState.item.prompt,
                        style = MaterialTheme.typography.titleMedium,
                        color = glass.primaryInk
                    )
                    innerState.item.options.forEach { opt ->
                        val isSelected = innerState.selectedOptionId == opt.id
                        val bg = when {
                            isSelected && opt.isCorrect -> glass.correctTint
                            isSelected && !opt.isCorrect -> glass.wrongTint
                            else -> Color.Transparent
                        }
                        val border = when {
                            isSelected && opt.isCorrect -> glass.correctAccent.copy(alpha = 0.65f)
                            isSelected && !opt.isCorrect -> glass.wrongAccent.copy(alpha = 0.65f)
                            else -> glass.glassBorder
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .minimumInteractiveComponentSize()
                                .clip(RoundedCornerShape(16.dp))
                                .background(bg)
                                .border(1.dp, border, RoundedCornerShape(16.dp))
                                .clickable(enabled = innerState.selectedOptionId == null) {
                                    onSelectOption(opt.id)
                                }
                                .padding(horizontal = 14.dp, vertical = 12.dp)
                                .testTag("quiz_option_${opt.id}"),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = opt.text,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = glass.primaryInk
                                )
                                if (isSelected && !opt.isCorrect && !innerState.feedbackReason.isNullOrBlank()) {
                                    Spacer(modifier = Modifier.height(2.dp))
                                    Text(
                                        text = innerState.feedbackReason,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = glass.wrongAccent
                                    )
                                }
                            }
                            if (isSelected) {
                                Box(
                                    modifier = Modifier
                                        .size(28.dp)
                                        .clip(CircleShape)
                                        .background(
                                            if (opt.isCorrect) glass.correctAccent else glass.wrongAccent
                                        ),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = if (opt.isCorrect) Icons.Rounded.Check else Icons.Rounded.Close,
                                        contentDescription = stringResource(
                                            if (opt.isCorrect) R.string.quiz_correct_feedback else R.string.quiz_wrong_feedback
                                        ),
                                        tint = Color.White,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                        }
                    }
                }

                is QuizState.Explaining -> {
                    Text(
                        text = innerState.item.prompt,
                        style = MaterialTheme.typography.titleMedium,
                        color = glass.primaryInk
                    )
                    // Enforced order pills: শব্দভাণ্ডার -> অর্থ -> ব্যাকরণ -> উদাহরণ
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        ExplanationStep.ORDERED.forEach { step ->
                            val isActive = innerState.currentStep == step
                            val isDone = step in innerState.completedSteps
                            val pillBg = when {
                                isActive -> glass.accentCyan.copy(alpha = 0.26f)
                                isDone -> glass.correctTint
                                else -> glass.glassSurface
                            }
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(pillBg)
                                    .border(0.75.dp, glass.glassBorder, RoundedCornerShape(12.dp))
                                    .padding(vertical = 6.dp, horizontal = 4.dp)
                                    .semantics { contentDescription = step.displayTitle }
                                    .testTag("explain_step_${step.name.lowercase()}"),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = step.displayTitle,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = if (isActive) FontWeight.Bold else FontWeight.Medium,
                                    color = glass.primaryInk,
                                    maxLines = 1
                                )
                            }
                        }
                    }
                    Text(
                        text = innerState.item.noteFor(innerState.currentStep),
                        style = MaterialTheme.typography.bodyMedium,
                        color = glass.secondaryInk,
                        modifier = Modifier.testTag("quiz_explanation_body")
                    )
                    if (waitingForNext && !isContinuous) {
                        Text(
                            text = stringResource(R.string.quiz_waiting_next_command),
                            style = MaterialTheme.typography.labelMedium,
                            color = glass.accentCyan,
                            modifier = Modifier.testTag("quiz_waiting_next_label")
                        )
                    }
                }

                else -> Unit
            }
        }
    }
}
