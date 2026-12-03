package com.jarvis.assistant.vision.camera

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AllInclusive
import androidx.compose.material.icons.rounded.AutoFixHigh
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material.icons.rounded.Cancel
import androidx.compose.material.icons.rounded.Category
import androidx.compose.material.icons.rounded.CenterFocusStrong
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CropFree
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.FlashOff
import androidx.compose.material.icons.rounded.FlashOn
import androidx.compose.material.icons.rounded.FlipCameraAndroid
import androidx.compose.material.icons.rounded.GpsFixed
import androidx.compose.material.icons.rounded.PanTool
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jarvis.assistant.R
import com.jarvis.assistant.teaching.ValidationRecoveryEngine
import com.jarvis.assistant.ui.theme.AppleGlassCircleButtonSurface
import com.jarvis.assistant.ui.theme.AppleGlassPillSurface
import com.jarvis.assistant.ui.theme.LocalJarvisGlass
import com.jarvis.assistant.ui.theme.LocalReduceMotion
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

private val SpatialCyan = Color(0xFF06B6D4)
private val SpatialPurple = Color(0xFFA855F7)
private val SpatialGreen = Color(0xFF22C55E)
private val SpatialAmber = Color(0xFFF59E0B)
private val SpatialRed = Color(0xFFEF4444)
private val YellowCircleFill = Color(0xFFFFE600).copy(alpha = 0.14f)
private val YellowCircleGlow = Color(0xFFFFE600).copy(alpha = 0.24f)
private val YellowCircleStroke = Color(0xFFFFE600).copy(alpha = 0.88f)

/**
 * Real-Time Spatial Vision glassmorphic overlay + adaptive shape, contour, and landmark renderer.
 * - Pure transparent camera preview (zero fullscreen dim/blur)
 * - Left vertical filter rail (All, Hand, Pen, Objects, Clear)
 * - Top compact Vision Active status pill + tracking notice chip
 * - Color Intelligence: Cyan (detection), Purple (selected), Green (verified), Amber (uncertain/occluded), Red (lost/error)
 * - Never draws an orb tether line in camera mode.
 */
@Composable
fun VisionCameraOverlayCompose(
    marks: List<VisionMark>,
    selectedMarkIds: Set<String>,
    mathSteps: List<MathStep>,
    analysisSummary: String,
    previewMetrics: CameraPreviewMetrics,
    isPaused: Boolean,
    isAnalyzing: Boolean,
    flashEnabled: Boolean,
    onSelectMark: (markId: String) -> Unit,
    onCapture: () -> Unit,
    onFlipCamera: () -> Unit,
    onToggleFlash: () -> Unit,
    onTogglePause: () -> Unit,
    onClearMarks: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    errorMessageBn: String? = null,
    onRetryError: () -> Unit = {},
    onDismissError: () -> Unit = {},
    onCorrectSelected: () -> Unit = {},
    isBookContinuous: Boolean = false,
    onToggleBookContinuous: () -> Unit = {},
    onNextBookLine: () -> Unit = {},
    activeFilter: VisionFilterCategory = VisionFilterCategory.ALL,
    onSelectFilter: (VisionFilterCategory) -> Unit = {},
    isContinuousTrackingEnabled: Boolean = true,
    onToggleContinuousTracking: () -> Unit = {},
    trackingStatusNoticeBn: String? = null,
    yellowCircle: YellowCircleAnnotation? = null,
    onDrawYellowCircle: (YellowCircleAnnotation) -> Unit = {}
) {
    val glass = LocalJarvisGlass.current
    val reduceMotion = LocalReduceMotion.current
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    val hasReadingLines = marks.any {
        it.type == VisionObjectType.LINE || it.type == VisionObjectType.MATH_EXPRESSION
    }
    val activeDragPointsPx = remember { mutableStateListOf<Pair<Float, Float>>() }
    var yellowCircleAlpha by remember(yellowCircle?.id) {
        mutableFloatStateOf(yellowCircle?.visualAlpha() ?: 0f)
    }

    LaunchedEffect(yellowCircle?.id, yellowCircle?.createdAtMs) {
        val current = yellowCircle
        if (current == null) {
            yellowCircleAlpha = 0f
            return@LaunchedEffect
        }
        while (current.isVisualVisible()) {
            yellowCircleAlpha = current.visualAlpha()
            delay(24L)
        }
        yellowCircleAlpha = 0f
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .testTag("vision_camera_overlay_root")
    ) {
        val widthPx = with(density) { maxWidth.toPx() }
        val heightPx = with(density) { maxHeight.toPx() }
        val activeMetrics = previewMetrics.copy(
            previewWidthPx = widthPx,
            previewHeightPx = heightPx,
            density = density.density
        )
        val latestMetrics by rememberUpdatedState(activeMetrics)
        val latestOnDrawYellowCircle by rememberUpdatedState(onDrawYellowCircle)
        val viewportRect = Rect(
            left = with(density) { 78.dp.toPx() },
            top = with(density) { 64.dp.toPx() },
            right = (widthPx - with(density) { 12.dp.toPx() }).coerceAtLeast(120f),
            bottom = (heightPx - with(density) { 120.dp.toPx() }).coerceAtLeast(180f)
        )

        val mappedMarks = marks.map { mark ->
            val rect = CameraTransformMath.normalizedToPreviewPixels(
                leftNorm = mark.leftNorm,
                topNorm = mark.topNorm,
                rightNorm = mark.rightNorm,
                bottomNorm = mark.bottomNorm,
                metrics = activeMetrics,
                applyRotation = false
            )
            val effectivePolyNorm = if (mark.type == VisionObjectType.PERSON && mark.pointsNorm.size < 3) {
                PersonContourBuilder.fallbackSilhouettePoints(
                    mark.leftNorm,
                    mark.topNorm,
                    mark.rightNorm,
                    mark.bottomNorm
                )
            } else {
                mark.pointsNorm
            }
            val polyPx = CameraTransformMath.normalizedPointsToPreviewPixels(
                pointsNorm = effectivePolyNorm,
                metrics = activeMetrics,
                applyRotation = false
            )
            val landmarksPx = CameraTransformMath.normalizedLandmarksToPreviewPixels(
                landmarks = mark.landmarks,
                metrics = activeMetrics,
                applyRotation = false
            )
            MappedSpatialMark(mark, rect, polyPx, landmarksPx)
        }

        // Compute non-overlapping compact floating pill label rects anchored cleanly on each target
        val labelPlacements = computeLabelPlacements(
            mappedMarks = mappedMarks,
            viewport = viewportRect,
            densityPx = density.density
        )

        // Interactive mark tap + transparent yellow circle ("গোল দাগ") draw-to-ask canvas
        Box(
            modifier = Modifier
                .fillMaxSize()
                .testTag("vision_yellow_circle_canvas")
                .pointerInput(mappedMarks) {
                    detectTapGestures { tapOffset ->
                        val hit = mappedMarks.lastOrNull { item ->
                            val pad = 28f
                            tapOffset.x in (item.rect.left - pad)..(item.rect.right + pad) &&
                                tapOffset.y in (item.rect.top - pad)..(item.rect.bottom + pad)
                        }
                        if (hit != null) {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onSelectMark(hit.mark.id)
                        }
                    }
                }
                .pointerInput(Unit) {
                    detectDragGestures(
                        onDragStart = { start ->
                            activeDragPointsPx.clear()
                            activeDragPointsPx.add(start.x to start.y)
                        },
                        onDrag = { change, _ ->
                            change.consume()
                            val pos = change.position
                            val prev = activeDragPointsPx.lastOrNull()
                            if (prev == null || hypot(pos.x - prev.first, pos.y - prev.second) >= 3f) {
                                activeDragPointsPx.add(pos.x to pos.y)
                            }
                        },
                        onDragEnd = {
                            val stroke = activeDragPointsPx.toList()
                            activeDragPointsPx.clear()
                            val annotation = YellowCircleGestureMath.fromPreviewStroke(
                                strokePointsPx = stroke,
                                metrics = latestMetrics
                            )
                            if (annotation != null) {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                latestOnDrawYellowCircle(annotation)
                            }
                        },
                        onDragCancel = {
                            activeDragPointsPx.clear()
                        }
                    )
                }
        ) {
            mappedMarks.forEachIndexed { idx, item ->
                val isSelected = selectedMarkIds.contains(item.mark.id)
                val accentColor = resolveColorIntelligence(item.mark, isSelected)
                AdaptiveMorphingMarkItem(
                    mark = item.mark,
                    index = idx,
                    rect = item.rect,
                    pointsPx = item.pointsPx,
                    landmarksPx = item.landmarksPx,
                    isSelected = isSelected,
                    accentColor = accentColor,
                    reduceMotion = reduceMotion,
                    labelRect = labelPlacements[item.mark.id]
                )
            }

            // Isolated Canvas layer reads mutableStateListOf inside draw scope only -> zero overlay recomposition
            Canvas(modifier = Modifier.fillMaxSize()) {
                if (activeDragPointsPx.size >= 2) {
                    drawYellowFreehandOverlay(
                        pointsPx = activeDragPointsPx,
                        alpha = 0.92f,
                        closePath = false
                    )
                }
            }

            // Committed semi-transparent yellow circle ("গোল দাগ") smoothly auto-fading over time
            val committedCircle = yellowCircle
            if (committedCircle != null && yellowCircleAlpha > 0.01f) {
                val mappedCirclePts = CameraTransformMath.normalizedPointsToPreviewPixels(
                    pointsNorm = committedCircle.strokePointsNorm,
                    metrics = activeMetrics,
                    applyRotation = false
                )
                val ovalRect = CameraTransformMath.normalizedToPreviewPixels(
                    leftNorm = committedCircle.leftNorm,
                    topNorm = committedCircle.topNorm,
                    rightNorm = committedCircle.rightNorm,
                    bottomNorm = committedCircle.bottomNorm,
                    metrics = activeMetrics,
                    applyRotation = false
                )
                Canvas(
                    modifier = Modifier
                        .fillMaxSize()
                        .testTag("vision_yellow_circle_active")
                ) {
                    if (mappedCirclePts.size >= 4) {
                        drawYellowFreehandOverlay(
                            pointsPx = mappedCirclePts,
                            alpha = yellowCircleAlpha,
                            closePath = true
                        )
                    } else {
                        drawOval(
                            color = YellowCircleFill.copy(alpha = 0.14f * yellowCircleAlpha),
                            topLeft = Offset(ovalRect.left, ovalRect.top),
                            size = Size(ovalRect.width.coerceAtLeast(24f), ovalRect.height.coerceAtLeast(24f))
                        )
                        drawOval(
                            color = YellowCircleGlow.copy(alpha = 0.40f * yellowCircleAlpha),
                            topLeft = Offset(ovalRect.left, ovalRect.top),
                            size = Size(ovalRect.width.coerceAtLeast(24f), ovalRect.height.coerceAtLeast(24f)),
                            style = Stroke(width = 6.dp.toPx())
                        )
                        drawOval(
                            color = YellowCircleStroke.copy(alpha = 0.96f * yellowCircleAlpha),
                            topLeft = Offset(ovalRect.left, ovalRect.top),
                            size = Size(ovalRect.width.coerceAtLeast(24f), ovalRect.height.coerceAtLeast(24f)),
                            style = Stroke(width = 2.6.dp.toPx())
                        )
                    }
                }
            }

            // Compact non-intrusive collision-free pill labels ("ছোট ছোট করে")
            mappedMarks.forEach { item ->
                val labelRect = labelPlacements[item.mark.id] ?: return@forEach
                val cleanLabel = item.mark.label.trim()
                if (cleanLabel.isBlank()) return@forEach
                val isSelected = selectedMarkIds.contains(item.mark.id)
                val pillTint = resolveColorIntelligence(item.mark, isSelected)
                val compact = item.mark.isCompactObject && !isSelected
                val pillAlpha = if (item.mark.trackingState == TrackingLifecycleState.TEMPORARILY_OCCLUDED ||
                    item.mark.trackingState == TrackingLifecycleState.REACQUIRING
                ) 0.72f else if (compact) 0.86f else 0.92f
                val cornerDp = if (compact) 10.dp else 13.dp

                Box(
                    modifier = Modifier
                        .offset {
                            IntOffset(
                                labelRect.left.roundToInt(),
                                labelRect.top.roundToInt()
                            )
                        }
                        .widthIn(max = if (compact) 128.dp else 172.dp)
                        .clip(RoundedCornerShape(cornerDp))
                        .background(pillTint.copy(alpha = pillAlpha))
                        .border(
                            width = 0.8.dp,
                            color = Color.White.copy(alpha = 0.50f),
                            shape = RoundedCornerShape(cornerDp)
                        )
                        .clickable {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onSelectMark(item.mark.id)
                        }
                        .padding(
                            horizontal = if (compact) 7.dp else 9.dp,
                            vertical = if (compact) 2.5.dp else 4.dp
                        )
                        .testTag("vision_mark_label_${item.mark.id}")
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Text(
                            text = cleanLabel,
                            color = Color.White,
                            fontSize = if (compact) 9.5.sp else 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (item.mark.verificationStatus == VerificationStatus.VERIFIED) {
                            Box(
                                modifier = Modifier
                                    .size(if (compact) 5.dp else 6.dp)
                                    .clip(CircleShape)
                                    .background(Color.White)
                            )
                        }
                    }
                }
            }
        }

        // Sleek left vertical glass filter rail (All, Hand, Pen, Objects, Clear)
        SpatialFilterRail(
            activeFilter = activeFilter,
            onSelectFilter = { cat ->
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onSelectFilter(cat)
            },
            onClearAll = {
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onClearMarks()
            },
            modifier = Modifier
                .align(Alignment.CenterStart)
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(start = 10.dp)
                .testTag("vision_filter_rail")
        )

        // Floating glass top status + bottom controls + math/summary sheet
        Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            // Top bar: Close button | Vision Active Status Pill | Flash + Flip
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                AppleGlassCircleButtonSurface(modifier = Modifier.size(48.dp)) {
                    IconButton(
                        onClick = onClose,
                        modifier = Modifier
                            .fillMaxSize()
                            .minimumInteractiveComponentSize()
                            .testTag("vision_close_btn")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = stringResource(R.string.desc_close_camera)
                        )
                    }
                }

                // Top Vision Active Pill with live Color Intelligence status dot
                val pillStatusColor = resolveSceneStatusColor(
                    marks = marks,
                    isPaused = isPaused,
                    hasError = !errorMessageBn.isNullOrBlank()
                )
                AppleGlassPillSurface(
                    modifier = Modifier.testTag("vision_status_pill"),
                    cornerRadius = 22.dp,
                    tonal = true
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(7.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(9.dp)
                                .clip(CircleShape)
                                .background(pillStatusColor)
                        )
                        Text(
                            text = if (isPaused) {
                                stringResource(R.string.vision_status_paused)
                            } else {
                                stringResource(R.string.vision_status_active)
                            },
                            style = MaterialTheme.typography.labelLarge,
                            color = glass.primaryInk,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1
                        )
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AppleGlassCircleButtonSurface(
                        modifier = Modifier.size(48.dp),
                        activeTint = if (flashEnabled) glass.accentAmber else null
                    ) {
                        IconButton(
                            onClick = onToggleFlash,
                            modifier = Modifier
                                .fillMaxSize()
                                .minimumInteractiveComponentSize()
                                .testTag("vision_flash_btn")
                        ) {
                            Icon(
                                imageVector = if (flashEnabled) Icons.Rounded.FlashOn else Icons.Rounded.FlashOff,
                                contentDescription = stringResource(R.string.desc_toggle_flash)
                            )
                        }
                    }

                    AppleGlassCircleButtonSurface(modifier = Modifier.size(48.dp)) {
                        IconButton(
                            onClick = onFlipCamera,
                            modifier = Modifier
                                .fillMaxSize()
                                .minimumInteractiveComponentSize()
                                .testTag("vision_flip_btn")
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.FlipCameraAndroid,
                                contentDescription = stringResource(R.string.desc_switch_camera)
                            )
                        }
                    }
                }
            }

            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // Honest tracking / occlusion / lost state pill when active
                AnimatedVisibility(
                    visible = !trackingStatusNoticeBn.isNullOrBlank() && errorMessageBn.isNullOrBlank(),
                    enter = fadeIn(animationSpec = tween(if (reduceMotion) 0 else 160)),
                    exit = fadeOut(animationSpec = tween(if (reduceMotion) 0 else 140))
                ) {
                    AppleGlassPillSurface(
                        modifier = Modifier
                            .widthIn(max = 460.dp)
                            .testTag("vision_tracking_notice_pill"),
                        cornerRadius = 18.dp,
                        tonal = true
                    ) {
                        Text(
                            text = trackingStatusNoticeBn.orEmpty(),
                            style = MaterialTheme.typography.labelMedium,
                            color = glass.primaryInk,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                AnimatedVisibility(
                    visible = !errorMessageBn.isNullOrBlank(),
                    enter = fadeIn(animationSpec = tween(if (reduceMotion) 0 else 180)),
                    exit = fadeOut(animationSpec = tween(if (reduceMotion) 0 else 150))
                ) {
                    AppleGlassPillSurface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .widthIn(max = 520.dp)
                            .testTag("vision_error_banner"),
                        cornerRadius = 22.dp,
                        tonal = true
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = errorMessageBn.orEmpty(),
                                style = MaterialTheme.typography.bodyMedium,
                                color = glass.primaryInk,
                                modifier = Modifier.weight(1f)
                            )
                            AppleGlassCircleButtonSurface(
                                modifier = Modifier.size(48.dp),
                                activeTint = glass.accentCyan
                            ) {
                                IconButton(
                                    onClick = onRetryError,
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .minimumInteractiveComponentSize()
                                        .testTag("vision_error_retry_btn")
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Refresh,
                                        contentDescription = stringResource(R.string.desc_retry_action)
                                    )
                                }
                            }
                            AppleGlassCircleButtonSurface(modifier = Modifier.size(48.dp)) {
                                IconButton(
                                    onClick = onDismissError,
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .minimumInteractiveComponentSize()
                                        .testTag("vision_error_dismiss_btn")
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

                // Step-by-step math solving / analysis glass panel when available
                AnimatedVisibility(
                    visible = mathSteps.isNotEmpty() || analysisSummary.isNotBlank(),
                    enter = fadeIn(animationSpec = tween(if (reduceMotion) 0 else 180)),
                    exit = fadeOut(animationSpec = tween(if (reduceMotion) 0 else 150))
                ) {
                    AppleGlassPillSurface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .widthIn(max = 540.dp)
                            .heightIn(max = 200.dp)
                            .testTag("vision_math_steps_panel"),
                        cornerRadius = 24.dp,
                        tonal = true
                    ) {
                        LazyColumn(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            if (analysisSummary.isNotBlank()) {
                                item {
                                    Text(
                                        text = analysisSummary,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = glass.primaryInk
                                    )
                                }
                            }
                            items(mathSteps, key = { it.stepNumber }) { step ->
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    if (step.expression.isNotBlank()) {
                                        Text(
                                            text = "${step.stepNumber}. ${step.expression}",
                                            style = MaterialTheme.typography.labelLarge,
                                            color = glass.accentCyan
                                        )
                                    }
                                    if (step.explanation.isNotBlank()) {
                                        Text(
                                            text = step.explanation,
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = glass.secondaryInk
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // Bottom floating Apple glass action pill
                AppleGlassPillSurface(
                    modifier = Modifier.testTag("vision_bottom_controls"),
                    cornerRadius = 32.dp
                ) {
                    Row(
                        modifier = Modifier
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        AppleGlassCircleButtonSurface(
                            modifier = Modifier.size(48.dp),
                            activeTint = if (isPaused) glass.accentAmber else null
                        ) {
                            IconButton(
                                onClick = {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    onTogglePause()
                                },
                                modifier = Modifier
                                    .fillMaxSize()
                                    .minimumInteractiveComponentSize()
                                    .testTag("vision_pause_btn")
                            ) {
                                Icon(
                                    imageVector = if (isPaused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
                                    contentDescription = if (isPaused) stringResource(R.string.desc_quiz_resume) else stringResource(R.string.desc_quiz_pause)
                                )
                            }
                        }

                        AppleGlassCircleButtonSurface(
                            modifier = Modifier.size(48.dp),
                            activeTint = if (isContinuousTrackingEnabled) SpatialGreen else null
                        ) {
                            IconButton(
                                onClick = {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    onToggleContinuousTracking()
                                },
                                modifier = Modifier
                                    .fillMaxSize()
                                    .minimumInteractiveComponentSize()
                                    .testTag("vision_track_toggle_btn")
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.GpsFixed,
                                    contentDescription = stringResource(R.string.desc_vision_track_toggle)
                                )
                            }
                        }

                        AppleGlassCircleButtonSurface(
                            modifier = Modifier.size(52.dp),
                            activeTint = if (isAnalyzing) glass.accentIndigo else glass.accentCyan
                        ) {
                            IconButton(
                                onClick = {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    onCapture()
                                },
                                modifier = Modifier
                                    .fillMaxSize()
                                    .minimumInteractiveComponentSize()
                                    .testTag("vision_capture_btn")
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.CameraAlt,
                                    contentDescription = stringResource(R.string.desc_capture_vision)
                                )
                            }
                        }

                        AppleGlassCircleButtonSurface(modifier = Modifier.size(48.dp)) {
                            IconButton(
                                onClick = {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    onClearMarks()
                                },
                                modifier = Modifier
                                    .fillMaxSize()
                                    .minimumInteractiveComponentSize()
                                    .testTag("vision_clear_btn")
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.DeleteOutline,
                                    contentDescription = stringResource(R.string.desc_clear_marks)
                                )
                            }
                        }

                        if (hasReadingLines) {
                            AppleGlassCircleButtonSurface(
                                modifier = Modifier.size(48.dp),
                                activeTint = if (isBookContinuous) glass.accentCyan else null
                            ) {
                                IconButton(
                                    onClick = {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        onToggleBookContinuous()
                                    },
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .minimumInteractiveComponentSize()
                                        .testTag("vision_book_continuous_btn")
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.AllInclusive,
                                        contentDescription = stringResource(R.string.desc_book_continuous_bn)
                                    )
                                }
                            }
                            AppleGlassCircleButtonSurface(modifier = Modifier.size(48.dp)) {
                                IconButton(
                                    onClick = {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        onNextBookLine()
                                    },
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .minimumInteractiveComponentSize()
                                        .testTag("vision_book_next_line_btn")
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.SkipNext,
                                        contentDescription = stringResource(R.string.desc_book_next_line_bn)
                                    )
                                }
                            }
                        }

                        if (selectedMarkIds.isNotEmpty()) {
                            AppleGlassCircleButtonSurface(
                                modifier = Modifier.size(48.dp),
                                activeTint = glass.accentAmber
                            ) {
                                IconButton(
                                    onClick = {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        onCorrectSelected()
                                    },
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .minimumInteractiveComponentSize()
                                        .testTag("vision_correct_btn")
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.AutoFixHigh,
                                        contentDescription = stringResource(R.string.desc_correct_selected_marks)
                                    )
                                }
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.size(2.dp))
            }
        }
    }
}

private data class MappedSpatialMark(
    val mark: VisionMark,
    val rect: CameraTransformMath.PixelRect,
    val pointsPx: List<Pair<Float, Float>>,
    val landmarksPx: List<Pair<Float, Float>>
)

@Composable
private fun SpatialFilterRail(
    activeFilter: VisionFilterCategory,
    onSelectFilter: (VisionFilterCategory) -> Unit,
    onClearAll: () -> Unit,
    modifier: Modifier = Modifier
) {
    val glass = LocalJarvisGlass.current
    AppleGlassPillSurface(
        modifier = modifier,
        cornerRadius = 26.dp,
        tonal = true
    ) {
        Column(
            modifier = Modifier
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 6.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            FilterRailButton(
                label = stringResource(R.string.vision_filter_all),
                icon = Icons.Rounded.CropFree,
                selected = activeFilter == VisionFilterCategory.ALL,
                accentColor = SpatialCyan,
                testTagName = "vision_filter_all",
                onClick = { onSelectFilter(VisionFilterCategory.ALL) },
                inkColor = glass.primaryInk
            )
            FilterRailButton(
                label = stringResource(R.string.vision_filter_hand),
                icon = Icons.Rounded.PanTool,
                selected = activeFilter == VisionFilterCategory.HAND,
                accentColor = SpatialCyan,
                testTagName = "vision_filter_hand",
                onClick = { onSelectFilter(VisionFilterCategory.HAND) },
                inkColor = glass.primaryInk
            )
            FilterRailButton(
                label = stringResource(R.string.vision_filter_pen),
                icon = Icons.Rounded.Edit,
                selected = activeFilter == VisionFilterCategory.PEN,
                accentColor = SpatialPurple,
                testTagName = "vision_filter_pen",
                onClick = { onSelectFilter(VisionFilterCategory.PEN) },
                inkColor = glass.primaryInk
            )
            FilterRailButton(
                label = stringResource(R.string.vision_filter_objects),
                icon = Icons.Rounded.Category,
                selected = activeFilter == VisionFilterCategory.OBJECTS,
                accentColor = SpatialGreen,
                testTagName = "vision_filter_objects",
                onClick = { onSelectFilter(VisionFilterCategory.OBJECTS) },
                inkColor = glass.primaryInk
            )
            FilterRailButton(
                label = stringResource(R.string.vision_filter_clear),
                icon = Icons.Rounded.Cancel,
                selected = false,
                accentColor = SpatialAmber,
                testTagName = "vision_filter_clear",
                onClick = onClearAll,
                inkColor = glass.primaryInk
            )
        }
    }
}

@Composable
private fun FilterRailButton(
    label: String,
    icon: ImageVector,
    selected: Boolean,
    accentColor: Color,
    testTagName: String,
    onClick: () -> Unit,
    inkColor: Color
) {
    Column(
        modifier = Modifier
            .minimumInteractiveComponentSize()
            .widthIn(min = 48.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(
                if (selected) accentColor.copy(alpha = 0.24f) else Color.Transparent
            )
            .border(
                width = if (selected) 1.dp else 0.dp,
                color = if (selected) accentColor.copy(alpha = 0.72f) else Color.Transparent,
                shape = RoundedCornerShape(16.dp)
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 6.dp)
            .testTag(testTagName),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = if (selected) accentColor else inkColor,
            modifier = Modifier.size(20.dp)
        )
        Text(
            text = label,
            fontSize = 10.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            color = if (selected) Color.White else inkColor.copy(alpha = 0.88f),
            maxLines = 1
        )
    }
}

private fun resolveColorIntelligence(mark: VisionMark, isSelected: Boolean): Color {
    if (mark.trackingState == TrackingLifecycleState.LOST || mark.verificationStatus == VerificationStatus.LOST) {
        return SpatialRed
    }
    if (isSelected) {
        return SpatialPurple
    }
    if (mark.trackingState == TrackingLifecycleState.TEMPORARILY_OCCLUDED ||
        mark.trackingState == TrackingLifecycleState.REACQUIRING ||
        mark.verificationStatus == VerificationStatus.UNCERTAIN
    ) {
        return SpatialAmber
    }
    if (mark.verificationStatus == VerificationStatus.VERIFIED ||
        mark.trackingState == TrackingLifecycleState.TRACKING_CONFIRMED ||
        mark.trackingState == TrackingLifecycleState.TRACKING_RESTORED
    ) {
        return SpatialGreen
    }
    return SpatialCyan
}

private fun resolveSceneStatusColor(
    marks: List<VisionMark>,
    isPaused: Boolean,
    hasError: Boolean
): Color {
    if (hasError || marks.any { it.trackingState == TrackingLifecycleState.LOST }) return SpatialRed
    if (isPaused || marks.any {
            it.trackingState == TrackingLifecycleState.TEMPORARILY_OCCLUDED ||
                it.trackingState == TrackingLifecycleState.REACQUIRING
        }
    ) return SpatialAmber
    if (marks.any { it.verificationStatus == VerificationStatus.VERIFIED }) return SpatialGreen
    return SpatialCyan
}

private fun computeLabelPlacements(
    mappedMarks: List<MappedSpatialMark>,
    viewport: Rect,
    densityPx: Float
): Map<String, Rect> {
    if (mappedMarks.isEmpty()) return emptyMap()
    val occupied = mutableListOf<Rect>()
    val placements = LinkedHashMap<String, Rect>()
    val pad = (4f * densityPx).coerceAtLeast(4f)

    for (item in mappedMarks) {
        val text = item.mark.label.trim()
        if (text.isBlank()) continue
        val compact = item.mark.isCompactObject
        val pillH = ((if (compact) 19f else 23f) * densityPx).coerceAtLeast(18f)
        val estW = ((text.length * (if (compact) 6.2f else 7.0f) + if (compact) 18f else 22f) * densityPx)
            .coerceIn(38f * densityPx, (if (compact) 126f else 168f) * densityPx)
        val anchor = if (item.mark.type == VisionObjectType.PERSON) {
            // Anchor Person badge neatly at the head/shoulder region inside viewport
            val headBottom = (item.rect.top + item.rect.height * 0.16f).coerceAtLeast(item.rect.top + 8f)
            Rect(item.rect.left, item.rect.top, item.rect.right, headBottom)
        } else {
            Rect(item.rect.left, item.rect.top, item.rect.right, item.rect.bottom)
        }
        val resolved = ValidationRecoveryEngine.nudgeBadgeAvoidingCollisions(
            desiredBadgeSize = estW to pillH,
            anchorBounds = anchor,
            occupiedRects = occupied,
            viewport = viewport,
            paddingPx = pad
        )
        occupied += resolved
        placements[item.mark.id] = resolved
    }
    return placements
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawYellowFreehandOverlay(
    pointsPx: List<Pair<Float, Float>>,
    alpha: Float,
    closePath: Boolean
) {
    if (pointsPx.size < 2 || alpha <= 0.01f) return
    val path = Path().apply {
        moveTo(pointsPx.first().first, pointsPx.first().second)
        for (i in 1 until pointsPx.size) {
            val prev = pointsPx[i - 1]
            val curr = pointsPx[i]
            val midX = (prev.first + curr.first) * 0.5f
            val midY = (prev.second + curr.second) * 0.5f
            quadraticTo(prev.first, prev.second, midX, midY)
        }
        lineTo(pointsPx.last().first, pointsPx.last().second)
        if (closePath) close()
    }
    if (closePath) {
        drawPath(
            path = path,
            color = YellowCircleFill.copy(alpha = 0.14f * alpha)
        )
    } else if (pointsPx.size >= 4) {
        val fillPreview = Path().apply {
            addPath(path)
            close()
        }
        drawPath(
            path = fillPreview,
            color = YellowCircleFill.copy(alpha = 0.12f * alpha)
        )
    }
    drawPath(
        path = path,
        color = YellowCircleGlow.copy(alpha = 0.42f * alpha),
        style = Stroke(width = 6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
    )
    drawPath(
        path = path,
        color = YellowCircleStroke.copy(alpha = 0.96f * alpha),
        style = Stroke(width = 2.6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
    )
}

@Composable
private fun AdaptiveMorphingMarkItem(
    mark: VisionMark,
    index: Int,
    rect: CameraTransformMath.PixelRect,
    pointsPx: List<Pair<Float, Float>>,
    landmarksPx: List<Pair<Float, Float>>,
    isSelected: Boolean,
    accentColor: Color,
    reduceMotion: Boolean,
    labelRect: Rect?
) {
    val effectiveShape = when {
        (mark.shape == VisionShapeKind.POLYGON || mark.type == VisionObjectType.PERSON) && pointsPx.size >= 3 ->
            VisionShapeKind.POLYGON
        mark.shape == VisionShapeKind.CAPSULE || kotlin.math.abs(mark.angleDeg) > 6f -> VisionShapeKind.CAPSULE
        mark.shape == VisionShapeKind.CIRCLE &&
            (rect.width > rect.height * 2.2f || maxOf(rect.width, rect.height) > with(LocalDensity.current) { 128.dp.toPx() }) ->
            VisionShapeKind.ROUNDED_RECT
        else -> mark.shape
    }

    val isOccluded = mark.trackingState == TrackingLifecycleState.TEMPORARILY_OCCLUDED ||
        mark.trackingState == TrackingLifecycleState.REACQUIRING
    val targetAlpha = if (isOccluded) 0.56f else 1f

    val targetCornerFactor = when (effectiveShape) {
        VisionShapeKind.CIRCLE, VisionShapeKind.DOT_WITH_RING, VisionShapeKind.CAPSULE -> 1f
        VisionShapeKind.ROUNDED_RECT, VisionShapeKind.POLYGON -> 0.16f
        VisionShapeKind.LINE_HIGHLIGHT -> 0.12f
    }

    val staggerDelay = if (reduceMotion) 0 else (index * 16).coerceAtMost(96)
    val specFloat = if (reduceMotion) tween<Float>(0) else spring<Float>(
        dampingRatio = 0.88f,
        stiffness = 780f
    )
    val left by animateFloatAsState(rect.left, animationSpec = specFloat, label = "markLeft")
    val top by animateFloatAsState(rect.top, animationSpec = specFloat, label = "markTop")
    val width by animateFloatAsState(rect.width, animationSpec = specFloat, label = "markWidth")
    val height by animateFloatAsState(rect.height, animationSpec = specFloat, label = "markHeight")
    val angle by animateFloatAsState(mark.angleDeg, animationSpec = specFloat, label = "markAngle")
    val revealAlpha by animateFloatAsState(
        targetValue = targetAlpha,
        animationSpec = tween(durationMillis = if (reduceMotion) 0 else 120, delayMillis = staggerDelay),
        label = "markRevealAlpha"
    )
    val cornerFactor by animateFloatAsState(
        targetCornerFactor,
        animationSpec = if (reduceMotion) tween(0) else tween(140, easing = FastOutSlowInEasing),
        label = "markCorner"
    )
    val baseStrokeDp = if (mark.isCompactObject && !isSelected) 1.4.dp else 1.8.dp
    val strokeDp by animateDpAsState(
        targetValue = if (isSelected) 2.5.dp else baseStrokeDp,
        animationSpec = if (reduceMotion) tween(0) else tween(130),
        label = "markStroke"
    )

    Canvas(
        modifier = Modifier
            .fillMaxSize()
            .testTag("vision_mark_${mark.id}")
    ) {
        val strokePx = strokeDp.toPx()
        val cx = left + width * 0.5f
        val cy = top + height * 0.5f
        val effectiveTint = accentColor.copy(alpha = revealAlpha)
        val fillAlphaBase = when {
            isSelected -> 0.22f
            mark.isCompactObject -> 0.09f
            else -> 0.14f
        }
        val fillTint = accentColor.copy(alpha = fillAlphaBase * revealAlpha)
        val dashEffect = if (isOccluded) {
            PathEffect.dashPathEffect(floatArrayOf(12f, 9f), 0f)
        } else {
            null
        }

        // Lockstep coordinate mapping so polygon vertices & pose skeleton joints animate identically with bounding box
        val scaleX = if (rect.width > 1f) width / rect.width else 1f
        val scaleY = if (rect.height > 1f) height / rect.height else 1f
        val syncedPolyPx = if (pointsPx.isNotEmpty()) {
            pointsPx.map { (px, py) ->
                (left + (px - rect.left) * scaleX) to (top + (py - rect.top) * scaleY)
            }
        } else emptyList()
        val syncedLandmarksPx = if (landmarksPx.isNotEmpty()) {
            landmarksPx.map { (lx, ly) ->
                (left + (lx - rect.left) * scaleX) to (top + (ly - rect.top) * scaleY)
            }
        } else emptyList()

        when (effectiveShape) {
            VisionShapeKind.DOT_WITH_RING -> {
                val radius = (minOf(width, height) * 0.28f).coerceIn(5.dp.toPx(), 10.dp.toPx())
                drawCircle(
                    color = effectiveTint.copy(alpha = 0.24f * revealAlpha),
                    radius = radius + 2.dp.toPx(),
                    center = Offset(cx, cy),
                    style = Stroke(width = strokePx * 1.8f, pathEffect = dashEffect)
                )
                drawCircle(
                    color = effectiveTint.copy(alpha = 0.95f * revealAlpha),
                    radius = radius,
                    center = Offset(cx, cy),
                    style = Stroke(width = strokePx, pathEffect = dashEffect)
                )
                drawCircle(
                    color = Color.White.copy(alpha = 0.92f * revealAlpha),
                    radius = 2.6.dp.toPx(),
                    center = Offset(cx, cy)
                )
                drawCircle(
                    color = accentColor.copy(alpha = revealAlpha),
                    radius = 1.6.dp.toPx(),
                    center = Offset(cx, cy)
                )
            }
            VisionShapeKind.CIRCLE -> {
                val diameter = maxOf(width, height).coerceIn(22.dp.toPx(), 110.dp.toPx())
                val radius = diameter * 0.5f
                drawCircle(
                    color = fillTint,
                    radius = radius,
                    center = Offset(cx, cy)
                )
                drawCircle(
                    color = accentColor.copy(alpha = 0.22f * revealAlpha),
                    radius = radius + 1.8.dp.toPx(),
                    center = Offset(cx, cy),
                    style = Stroke(width = strokePx * 1.8f, pathEffect = dashEffect)
                )
                drawCircle(
                    color = accentColor.copy(alpha = 0.94f * revealAlpha),
                    radius = radius,
                    center = Offset(cx, cy),
                    style = Stroke(width = strokePx, pathEffect = dashEffect)
                )
            }
            VisionShapeKind.LINE_HIGHLIGHT -> {
                drawRoundRect(
                    color = fillTint,
                    topLeft = Offset(left, top),
                    size = Size(width, height),
                    cornerRadius = CornerRadius(6.dp.toPx(), 6.dp.toPx())
                )
                val underlineY = top + height
                drawLine(
                    color = effectiveTint.copy(alpha = 0.28f * revealAlpha),
                    start = Offset(left, underlineY),
                    end = Offset(left + width, underlineY),
                    strokeWidth = strokePx * 2.6f,
                    cap = StrokeCap.Round
                )
                drawLine(
                    color = effectiveTint.copy(alpha = 0.96f * revealAlpha),
                    start = Offset(left, underlineY),
                    end = Offset(left + width, underlineY),
                    strokeWidth = strokePx * 1.4f,
                    cap = StrokeCap.Round
                )
            }
            VisionShapeKind.CAPSULE -> {
                val cr = CornerRadius(minOf(width, height) * 0.5f, minOf(width, height) * 0.5f)
                rotate(degrees = angle, pivot = Offset(cx, cy)) {
                    drawRoundRect(
                        color = fillTint,
                        topLeft = Offset(left, top),
                        size = Size(width, height),
                        cornerRadius = cr
                    )
                    drawRoundRect(
                        color = effectiveTint.copy(alpha = 0.24f * revealAlpha),
                        topLeft = Offset(left, top),
                        size = Size(width, height),
                        cornerRadius = cr,
                        style = Stroke(width = strokePx * 2.0f, pathEffect = dashEffect)
                    )
                    drawRoundRect(
                        color = effectiveTint.copy(alpha = 0.96f * revealAlpha),
                        topLeft = Offset(left, top),
                        size = Size(width, height),
                        cornerRadius = cr,
                        style = Stroke(width = strokePx, pathEffect = dashEffect)
                    )
                }
            }
            VisionShapeKind.POLYGON -> {
                if (syncedPolyPx.size >= 3) {
                    val isSmoothBody = mark.type == VisionObjectType.PERSON || mark.type == VisionObjectType.HAND
                    val polyPath = Path().apply {
                        if (isSmoothBody && syncedPolyPx.size >= 6) {
                            val firstMidX = (syncedPolyPx.last().first + syncedPolyPx.first().first) * 0.5f
                            val firstMidY = (syncedPolyPx.last().second + syncedPolyPx.first().second) * 0.5f
                            moveTo(firstMidX, firstMidY)
                            for (i in syncedPolyPx.indices) {
                                val curr = syncedPolyPx[i]
                                val next = syncedPolyPx[(i + 1) % syncedPolyPx.size]
                                val midX = (curr.first + next.first) * 0.5f
                                val midY = (curr.second + next.second) * 0.5f
                                quadraticTo(curr.first, curr.second, midX, midY)
                            }
                            close()
                        } else {
                            moveTo(syncedPolyPx.first().first, syncedPolyPx.first().second)
                            for (i in 1 until syncedPolyPx.size) {
                                lineTo(syncedPolyPx[i].first, syncedPolyPx[i].second)
                            }
                            close()
                        }
                    }
                    drawPath(
                        path = polyPath,
                        color = fillTint
                    )
                    drawPath(
                        path = polyPath,
                        color = effectiveTint.copy(alpha = 0.24f * revealAlpha),
                        style = Stroke(width = strokePx * 2.0f, cap = StrokeCap.Round, join = StrokeJoin.Round, pathEffect = dashEffect)
                    )
                    drawPath(
                        path = polyPath,
                        color = effectiveTint.copy(alpha = 0.95f * revealAlpha),
                        style = Stroke(width = strokePx, cap = StrokeCap.Round, join = StrokeJoin.Round, pathEffect = dashEffect)
                    )
                    if (mark.type != VisionObjectType.PERSON) {
                        syncedPolyPx.forEach { (px, py) ->
                            drawCircle(
                                color = effectiveTint.copy(alpha = 0.85f * revealAlpha),
                                radius = 2.0.dp.toPx(),
                                center = Offset(px, py)
                            )
                        }
                    }
                } else {
                    val maxSide = minOf(width, height).coerceAtLeast(16.dp.toPx())
                    val cr = CornerRadius(maxSide * 0.40f * cornerFactor, maxSide * 0.40f * cornerFactor)
                    drawRoundRect(
                        color = fillTint,
                        topLeft = Offset(left, top),
                        size = Size(width, height),
                        cornerRadius = cr
                    )
                    drawRoundRect(
                        color = accentColor.copy(alpha = 0.22f * revealAlpha),
                        topLeft = Offset(left, top),
                        size = Size(width, height),
                        cornerRadius = cr,
                        style = Stroke(width = strokePx * 1.8f, pathEffect = dashEffect)
                    )
                    drawRoundRect(
                        color = accentColor.copy(alpha = 0.94f * revealAlpha),
                        topLeft = Offset(left, top),
                        size = Size(width, height),
                        cornerRadius = cr,
                        style = Stroke(width = strokePx, pathEffect = dashEffect)
                    )
                }
            }
            VisionShapeKind.ROUNDED_RECT -> {
                val maxSide = minOf(width, height).coerceAtLeast(16.dp.toPx())
                val cr = CornerRadius(maxSide * 0.36f * cornerFactor, maxSide * 0.36f * cornerFactor)
                drawRoundRect(
                    color = fillTint,
                    topLeft = Offset(left, top),
                    size = Size(width, height),
                    cornerRadius = cr
                )
                drawRoundRect(
                    color = accentColor.copy(alpha = 0.20f * revealAlpha),
                    topLeft = Offset(left - 1.5.dp.toPx(), top - 1.5.dp.toPx()),
                    size = Size(width + 3.dp.toPx(), height + 3.dp.toPx()),
                    cornerRadius = cr,
                    style = Stroke(width = strokePx * 1.7f, pathEffect = dashEffect)
                )
                drawRoundRect(
                    color = accentColor.copy(alpha = 0.92f * revealAlpha),
                    topLeft = Offset(left, top),
                    size = Size(width, height),
                    cornerRadius = cr,
                    style = Stroke(width = strokePx, pathEffect = dashEffect)
                )
                if (!mark.isCompactObject && mark.type in setOf(
                        VisionObjectType.BOOK,
                        VisionObjectType.TABLE,
                        VisionObjectType.OBJECT_BOX,
                        VisionObjectType.PAGE_NUMBER
                    ) && minOf(width, height) >= 36.dp.toPx()
                ) {
                    val bracketLen = minOf(11.dp.toPx(), minOf(width, height) * 0.20f)
                    val bracketStroke = strokePx * 1.3f
                    val cornerColor = accentColor.copy(alpha = 0.96f * revealAlpha)
                    val right = left + width
                    val bottom = top + height
                    drawLine(cornerColor, Offset(left, top), Offset(left + bracketLen, top), bracketStroke)
                    drawLine(cornerColor, Offset(left, top), Offset(left, top + bracketLen), bracketStroke)
                    drawLine(cornerColor, Offset(right - bracketLen, top), Offset(right, top), bracketStroke)
                    drawLine(cornerColor, Offset(right, top), Offset(right, top + bracketLen), bracketStroke)
                    drawLine(cornerColor, Offset(left, bottom - bracketLen), Offset(left, bottom), bracketStroke)
                    drawLine(cornerColor, Offset(left, bottom), Offset(left + bracketLen, bottom), bracketStroke)
                    drawLine(cornerColor, Offset(right - bracketLen, bottom), Offset(right, bottom), bracketStroke)
                    drawLine(cornerColor, Offset(right, bottom - bracketLen), Offset(right, bottom), bracketStroke)
                }
            }
        }

        // Level 3: Hand / person skeleton articulated landmark joints & bones (synced in lockstep)
        if (syncedLandmarksPx.isNotEmpty()) {
            mark.landmarkEdges.forEach { edge ->
                if (edge.fromIndex in syncedLandmarksPx.indices && edge.toIndex in syncedLandmarksPx.indices) {
                    val p0 = syncedLandmarksPx[edge.fromIndex]
                    val p1 = syncedLandmarksPx[edge.toIndex]
                    drawLine(
                        color = effectiveTint.copy(alpha = 0.28f * revealAlpha),
                        start = Offset(p0.first, p0.second),
                        end = Offset(p1.first, p1.second),
                        strokeWidth = 2.8.dp.toPx(),
                        cap = StrokeCap.Round
                    )
                    drawLine(
                        color = effectiveTint.copy(alpha = 0.88f * revealAlpha),
                        start = Offset(p0.first, p0.second),
                        end = Offset(p1.first, p1.second),
                        strokeWidth = 1.4.dp.toPx(),
                        cap = StrokeCap.Round
                    )
                }
            }
            syncedLandmarksPx.forEach { (lx, ly) ->
                drawCircle(
                    color = effectiveTint.copy(alpha = 0.28f * revealAlpha),
                    radius = 4.0.dp.toPx(),
                    center = Offset(lx, ly)
                )
                drawCircle(
                    color = Color.White.copy(alpha = 0.92f * revealAlpha),
                    radius = 2.1.dp.toPx(),
                    center = Offset(lx, ly)
                )
                drawCircle(
                    color = accentColor.copy(alpha = revealAlpha),
                    radius = 1.3.dp.toPx(),
                    center = Offset(lx, ly)
                )
            }
        }

        // Subtle short leader tick only when a pill is significantly displaced from its target bounds
        if (labelRect != null) {
            val anchorX = cx.coerceIn(left, left + width)
            val anchorY = top.coerceIn(top, top + height)
            val pillCenter = labelRect.center
            val distPx = hypot(pillCenter.x - anchorX, pillCenter.y - anchorY)
            val farOutside = labelRect.bottom < top - 8.dp.toPx() || labelRect.top > top + height + 8.dp.toPx()
            if (distPx > 24.dp.toPx() && farOutside) {
                drawLine(
                    color = effectiveTint.copy(alpha = 0.44f * revealAlpha),
                    start = Offset(anchorX, anchorY),
                    end = pillCenter,
                    strokeWidth = 1.0.dp.toPx(),
                    cap = StrokeCap.Round
                )
            }
        }
    }
}
