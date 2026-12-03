package com.jarvis.assistant.vision.camera

import android.content.Context
import android.util.Log
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.data.preferences.GeminiApiKeyManager
import com.jarvis.assistant.teaching.TeachingOverlayCoordinator
import com.jarvis.assistant.teaching.TeachingSurfaceMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Coordinates Module 6 (Real-Time Shape-Aware Spatial Vision & Persistent Tracking Engine):
 *  - Decouples real-time local YUV + Gyro camera-motion tracking from Gemini Vision inference
 *  - Maintains persistent object identities across frames, temporary occlusion, and recovery
 *  - Strictly rejects stale frameId / cameraSessionEpoch model responses
 *  - Supports category filters, cycle-next selection, shape-aware marking, and duplex voice narration
 */
data class CapturedStudyPage(
    val pageNumber: Int,
    val text: String,
    val summary: String,
    val capturedAtMs: Long
)

object VisionCameraCoordinator {

    private const val TAG = "VisionCameraCoordinator"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val spatialTracker = SpatialObjectTracker()
    private val frameIdCounter = AtomicLong(0L)
    private val sessionEpochCounter = AtomicLong(1L)

    @Volatile
    var onSendFrameToLive: ((jpegBytes: ByteArray, forceImmediate: Boolean) -> Boolean)? = null

    @Volatile
    var onSendVisionContextToLive: ((contextPrompt: String, jpegBytes: ByteArray?, triggerTurn: Boolean) -> Boolean)? = null

    @Volatile
    var onCaptureRequested: (() -> Unit)? = null

    @Volatile
    var onCloseRequested: (() -> Unit)? = null

    @Volatile
    var onSpeakBookLine: ((String) -> Unit)? = null

    @Volatile
    var onTrackingNarration: ((String) -> Unit)? = null

    @Volatile
    var onLocateRequested: ((query: String) -> Unit)? = null

    @Volatile
    var onClearEngineRequested: (() -> Unit)? = null

    private val _isCameraOpen = MutableStateFlow(false)
    val isCameraOpen: StateFlow<Boolean> = _isCameraOpen.asStateFlow()

    private val _marks = MutableStateFlow<List<VisionMark>>(emptyList())
    val marks: StateFlow<List<VisionMark>> = _marks.asStateFlow()

    private val _selectedMarkIds = MutableStateFlow<Set<String>>(emptySet())
    val selectedMarkIds: StateFlow<Set<String>> = _selectedMarkIds.asStateFlow()

    private val _activeFilterCategory = MutableStateFlow(VisionFilterCategory.ALL)
    val activeFilterCategory: StateFlow<VisionFilterCategory> = _activeFilterCategory.asStateFlow()

    private val _isContinuousTrackingEnabled = MutableStateFlow(true)
    val isContinuousTrackingEnabled: StateFlow<Boolean> = _isContinuousTrackingEnabled.asStateFlow()

    private val _trackingStatusNoticeBn = MutableStateFlow<String?>(null)
    val trackingStatusNoticeBn: StateFlow<String?> = _trackingStatusNoticeBn.asStateFlow()

    private val _mathSteps = MutableStateFlow<List<MathStep>>(emptyList())
    val mathSteps: StateFlow<List<MathStep>> = _mathSteps.asStateFlow()

    private val _analysisSummary = MutableStateFlow("")
    val analysisSummary: StateFlow<String> = _analysisSummary.asStateFlow()

    private val _isPaused = MutableStateFlow(false)
    val isPaused: StateFlow<Boolean> = _isPaused.asStateFlow()

    private val _isAnalyzing = MutableStateFlow(false)
    val isAnalyzing: StateFlow<Boolean> = _isAnalyzing.asStateFlow()

    private val _errorMessageBn = MutableStateFlow<String?>(null)
    val errorMessageBn: StateFlow<String?> = _errorMessageBn.asStateFlow()

    private val _activeFocusHint = MutableStateFlow("")
    val activeFocusHint: StateFlow<String> = _activeFocusHint.asStateFlow()

    private val _isBookContinuous = MutableStateFlow(false)
    val isBookContinuous: StateFlow<Boolean> = _isBookContinuous.asStateFlow()

    private val _bookReadingIndex = MutableStateFlow(0)
    val bookReadingIndex: StateFlow<Int> = _bookReadingIndex.asStateFlow()

    private val _previewMetrics = MutableStateFlow(
        CameraPreviewMetrics(
            previewWidthPx = 1080f,
            previewHeightPx = 1920f,
            sourceImageWidthPx = 720f,
            sourceImageHeightPx = 1280f
        )
    )
    val previewMetrics: StateFlow<CameraPreviewMetrics> = _previewMetrics.asStateFlow()

    private val _yellowCircle = MutableStateFlow<YellowCircleAnnotation?>(null)
    val yellowCircle: StateFlow<YellowCircleAnnotation?> = _yellowCircle.asStateFlow()

    @Volatile
    private var lastCircledContext: YellowCircleAnnotation? = null

    private var yellowCircleFadeJob: Job? = null

    @Volatile
    private var lastFrameJpeg: ByteArray? = null

    @Volatile
    private var lastLumaGrid: FloatArray? = null

    @Volatile
    private var lastLumaW: Int = CameraMotionEstimator.DEFAULT_GRID_W

    @Volatile
    private var lastLumaH: Int = CameraMotionEstimator.DEFAULT_GRID_H

    @Volatile
    private var lastLiveSendMs = 0L

    @Volatile
    private var lastLiveMarkMs = 0L

    @Volatile
    private var lastRestAnalysisMs = 0L

    @Volatile
    private var lastAcceptedModelFrameId = 0L

    @Volatile
    private var lastNarrationMs = 0L

    @Volatile
    private var lastAutoRedetectMs = 0L

    @Volatile
    private var initialAutoTriggered = false

    @Volatile
    private var lastSignificantMotionMs = 0L

    @Volatile
    private var lastMotionLogMs = 0L

    private var activeRestJob: Job? = null
    private var bookLoopJob: Job? = null

    fun currentFrameId(): Long = frameIdCounter.get()

    fun currentSessionEpoch(): Long = sessionEpochCounter.get()

    fun nextFrameSyncMetadata(
        rotationDegrees: Int = _previewMetrics.value.rotationDegrees,
        isFrontCamera: Boolean = _previewMetrics.value.isFrontCamera,
        sourceWidthPx: Int = _previewMetrics.value.sourceImageWidthPx.toInt(),
        sourceHeightPx: Int = _previewMetrics.value.sourceImageHeightPx.toInt()
    ): FrameSyncMetadata {
        return FrameSyncMetadata(
            frameId = frameIdCounter.incrementAndGet(),
            timestampNs = System.nanoTime(),
            cameraSessionEpoch = sessionEpochCounter.get(),
            rotationDegrees = rotationDegrees,
            isFrontCamera = isFrontCamera,
            sourceWidthPx = sourceWidthPx,
            sourceHeightPx = sourceHeightPx
        )
    }

    private val capturedStudyPages = java.util.concurrent.CopyOnWriteArrayList<CapturedStudyPage>()

    fun getCapturedStudyPages(): List<CapturedStudyPage> = capturedStudyPages.toList()

    fun clearCapturedStudyPages() {
        capturedStudyPages.clear()
    }

    fun recordCapturedStudyPage(rawText: String, summary: String = "") {
        val cleanText = rawText.trim()
        val cleanSummary = summary.trim()
        if (cleanText.length < 12 && cleanSummary.length < 15) return
        val combined = if (cleanText.isNotBlank()) cleanText else cleanSummary
        val tokens = combined.lowercase().split(Regex("\\s+")).filter { it.length >= 2 }.toSet()
        if (tokens.isEmpty()) return

        val last = capturedStudyPages.lastOrNull()
        if (last != null) {
            val lastTokens = (last.text.ifBlank { last.summary }).lowercase()
                .split(Regex("\\s+")).filter { it.length >= 2 }.toSet()
            val unionSize = (tokens + lastTokens).size.coerceAtLeast(1)
            val overlap = tokens.intersect(lastTokens).size.toFloat() / unionSize.toFloat()
            if (overlap >= 0.72f) {
                // Same page viewed slightly longer — keep whichever version has richer text
                if (combined.length > last.text.length) {
                    val idx = capturedStudyPages.lastIndex
                    if (idx >= 0) {
                        capturedStudyPages[idx] = last.copy(
                            text = cleanText.ifBlank { last.text },
                            summary = cleanSummary.ifBlank { last.summary },
                            capturedAtMs = System.currentTimeMillis()
                        )
                    }
                }
                return
            }
        }
        if (capturedStudyPages.size >= 6) {
            capturedStudyPages.removeAt(0)
        }
        val nextPageNum = (capturedStudyPages.lastOrNull()?.pageNumber ?: 0) + 1
        capturedStudyPages.add(
            CapturedStudyPage(
                pageNumber = nextPageNum,
                text = cleanText,
                summary = cleanSummary,
                capturedAtMs = System.currentTimeMillis()
            )
        )
    }

    fun setCameraOpen(open: Boolean) {
        if (!open) {
            val ocrText = OnDeviceVisionEngine.lastRecognizedPageText
            if (ocrText.isNotBlank()) {
                recordCapturedStudyPage(ocrText, _analysisSummary.value)
            }
        }
        _isCameraOpen.value = open
        if (open) {
            sessionEpochCounter.incrementAndGet()
            CameraMotionEstimator.reset()
            _errorMessageBn.value = null
            _trackingStatusNoticeBn.value = null
            initialAutoTriggered = false
            lastRestAnalysisMs = 0L
            lastLiveMarkMs = 0L
            lastAcceptedModelFrameId = 0L
            _bookReadingIndex.value = 0
            _isBookContinuous.value = false
            TeachingOverlayCoordinator.setSurfaceMode(TeachingSurfaceMode.VISION_CAMERA)
        } else {
            _activeFocusHint.value = ""
            _trackingStatusNoticeBn.value = null
            clearYellowCircle()
            stopBookContinuous()
            CameraMotionEstimator.reset()
            if (TeachingOverlayCoordinator.surfaceMode.value == TeachingSurfaceMode.VISION_CAMERA) {
                TeachingOverlayCoordinator.setSurfaceMode(TeachingSurfaceMode.NONE)
                clearMarks()
            }
        }
    }

    /**
     * Must be called whenever the camera flips (front <-> back) so frames from the previous sensor
     * never overwrite the newly opened camera stream.
     */
    fun onCameraSessionFlip() {
        sessionEpochCounter.incrementAndGet()
        activeRestJob?.cancel()
        _isAnalyzing.value = false
        CameraMotionEstimator.reset()
        lastLumaGrid = null
        lastFrameJpeg = null
        lastRestAnalysisMs = 0L
        initialAutoTriggered = false
        clearYellowCircle()
        spatialTracker.clear()
        _marks.value = emptyList()
        _selectedMarkIds.value = emptySet()
        _trackingStatusNoticeBn.value = null
    }

    fun markLiveMarkReceived() {
        lastLiveMarkMs = System.currentTimeMillis()
    }

    fun setFocusHint(hint: String) {
        _activeFocusHint.value = hint.trim()
    }

    fun setFilterCategory(category: VisionFilterCategory) {
        _activeFilterCategory.value = category
        publishTrackedMarks(spatialTracker.currentMarks())
        if (onLocateRequested != null && lastFrameJpeg == null) {
            return
        }
        if (_isCameraOpen.value && category != VisionFilterCategory.ALL && _marks.value.isEmpty()) {
            val hint = when (category) {
                VisionFilterCategory.HAND -> "Detect visible hand silhouette (type='hand', shape='polygon') with joint landmarks and all 5 fingertips."
                VisionFilterCategory.PEN -> "Detect pens, pencils, or elongated writing tools as type='elongated_object' shape='capsule' with angle_deg."
                VisionFilterCategory.PERSON -> "Detect visible people or faces as type='person' with tight bounds or polygon."
                VisionFilterCategory.TEXT -> "Detect readable text lines, words, digits, and equations."
                VisionFilterCategory.OBJECTS -> "Detect visible physical objects (books, phones, keys, plants, boxes, cups) with tight contour polygons."
                VisionFilterCategory.ALL -> ""
            }
            if (hint.isNotBlank()) {
                _activeFocusHint.value = hint
                captureAndAnalyze(focusHint = hint)
            }
        }
    }

    fun setContinuousTracking(enabled: Boolean): Boolean {
        _isContinuousTrackingEnabled.value = enabled
        _trackingStatusNoticeBn.value = if (enabled) {
            "রিয়েল-টাইম অবজেক্ট ট্র্যাকিং চালু আছে"
        } else {
            "রিয়েল-টাইম ট্র্যাকিং বিরত রাখা হয়েছে"
        }
        return enabled
    }

    fun toggleContinuousTracking(): Boolean {
        return setContinuousTracking(!_isContinuousTrackingEnabled.value)
    }

    fun clearError() {
        _errorMessageBn.value = null
    }

    fun reportErrorBn(message: String) {
        _errorMessageBn.value = message
    }

    fun updatePreviewMetrics(metrics: CameraPreviewMetrics) {
        _previewMetrics.value = metrics
    }

    fun handleCameraControlTool(
        context: Context,
        action: CameraControlAction,
        focusHint: String = ""
    ): String {
        if (focusHint.isNotBlank()) {
            _activeFocusHint.value = focusHint.trim()
        }
        return when (action) {
            CameraControlAction.OPEN -> {
                _isPaused.value = false
                _errorMessageBn.value = null
                if (_isCameraOpen.value && focusHint.isNotBlank()) {
                    onLocateRequested?.invoke(focusHint.trim())
                }
                VisionCameraActivity.start(context, focusHint)
                "ভিশন ক্যামেরা চালু করা হয়েছে"
            }
            CameraControlAction.CLOSE -> {
                onCloseRequested?.invoke()
                setCameraOpen(false)
                "ভিশন ক্যামেরা বন্ধ করা হয়েছে"
            }
            CameraControlAction.CAPTURE -> {
                if (!_isCameraOpen.value) {
                    VisionCameraActivity.start(context, focusHint)
                    "ছবি বিশ্লেষণের জন্য ভিশন ক্যামেরা খোলা হয়েছে"
                } else {
                    onCaptureRequested?.invoke()
                    val locateTarget = focusHint.trim().ifBlank {
                        _activeFocusHint.value.ifBlank { "all prominent objects in view" }
                    }
                    onLocateRequested?.invoke(locateTarget)
                    if (onLocateRequested == null || lastFrameJpeg != null) {
                        captureAndAnalyze(focusHint = focusHint)
                    }
                    "বর্তমান ফ্রেম বিশ্লেষণ করা হচ্ছে"
                }
            }
        }
    }

    /**
     * Real-time 15-30fps YUV + IMU frame hook from CameraX ImageAnalysis.
     * Estimates global camera motion separately from local object patch motion,
     * updates Kalman predictions, detects occlusion / reacquisition / lost state transitions,
     * and preserves selected object identities without blocking the main thread.
     */
    fun onYuvAnalysisFrame(
        yGrid: FloatArray,
        gridW: Int,
        gridH: Int,
        frameMeta: FrameSyncMetadata,
        gyroDxNorm: Float = 0f,
        gyroDyNorm: Float = 0f,
        thermalIntervalMultiplier: Float = 1f
    ) {
        if (frameMeta.cameraSessionEpoch != sessionEpochCounter.get()) return
        lastLumaGrid = yGrid.copyOf(gridW * gridH)
        lastLumaW = gridW
        lastLumaH = gridH
        if (_isPaused.value || !_isContinuousTrackingEnabled.value) return

        val motionEst = CameraMotionEstimator.updateAndEstimate(
            currGrid = yGrid,
            gridW = gridW,
            gridH = gridH,
            gyroDxNorm = gyroDxNorm,
            gyroDyNorm = gyroDyNorm
        )
        val camMag = hypot(motionEst.camDxNorm, motionEst.camDyNorm)
        val now = System.currentTimeMillis()
        if (camMag >= 0.003f) {
            lastSignificantMotionMs = now
            if (now - lastMotionLogMs >= 1_500L) {
                lastMotionLogMs = now
                com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logUiPerf(
                    action = "camera_motion_track",
                    detail = "marks=${_marks.value.size} dx=${"%.3f".format(motionEst.camDxNorm)} dy=${"%.3f".format(motionEst.camDyNorm)} inliers=${motionEst.inlierBlocks}"
                )
            }
        }

        val outcome = spatialTracker.trackFrame(
            yGrid = yGrid,
            gridW = gridW,
            gridH = gridH,
            frameMeta = frameMeta,
            motionEstimate = motionEst,
            nowMs = now
        )
        if (outcome.marks.isNotEmpty() || _marks.value.isNotEmpty()) {
            publishTrackedMarks(outcome.marks)
        }
        handleTrackingNotifications(outcome, now)

        if (outcome.shouldRequestModelRedetect &&
            activeRestJob?.isActive != true &&
            (now - lastAutoRedetectMs) >= (1_100L * thermalIntervalMultiplier).toLong()
        ) {
            val frame = lastFrameJpeg
            if (frame != null && frame.isNotEmpty()) {
                lastAutoRedetectMs = now
                lastRestAnalysisMs = now
                runRestAnalysis(
                    jpegBytes = frame,
                    focusHint = _activeFocusHint.value,
                    isManualCapture = false,
                    frameId = frameMeta.frameId,
                    sessionEpoch = frameMeta.cameraSessionEpoch
                )
            }
        }
    }

    /**
     * Receives real-time on-device ML Kit Person body contour/pose + object detections (~15-25fps)
     * and fuses them seamlessly into active tracks without blocking YUV motion or overwriting
     * richer Gemini semantic labels.
     */
    fun onOnDeviceMarksFrame(
        proposals: List<VisionMark>,
        frameMeta: FrameSyncMetadata
    ) {
        if (!_isCameraOpen.value) return
        if (frameMeta.cameraSessionEpoch != sessionEpochCounter.get()) return
        if (_isPaused.value || !_isContinuousTrackingEnabled.value) return

        val now = System.currentTimeMillis()
        if (proposals.isEmpty()) {
            val pruned = spatialTracker.pruneStaleUnconfirmedProposals(emptySet(), now)
            if (pruned) {
                publishTrackedMarks(spatialTracker.currentMarks())
            }
            return
        }

        val merged = spatialTracker.mergeOnDeviceProposals(
            proposals = proposals,
            frameMeta = frameMeta,
            yGrid = lastLumaGrid,
            gridW = lastLumaW,
            gridH = lastLumaH,
            nowMs = now
        )
        val mergedIds = proposals.mapNotNull { it.stableId.takeIf(String::isNotBlank) }.toSet()
        spatialTracker.pruneStaleUnconfirmedProposals(mergedIds, now)
        publishTrackedMarks(spatialTracker.currentMarks().ifEmpty { merged })
    }

    fun activeOrRecentYellowCircle(nowMs: Long = System.currentTimeMillis()): YellowCircleAnnotation? {
        return _yellowCircle.value?.takeIf { it.isContextActive(nowMs) }
            ?: lastCircledContext?.takeIf { it.isContextActive(nowMs) }
    }

    fun clearYellowCircle() {
        yellowCircleFadeJob?.cancel()
        yellowCircleFadeJob = null
        _yellowCircle.value = null
        lastCircledContext = null
    }

    /**
     * Commits a user-drawn semi-transparent yellow circle ("গোল দাগ") on screen,
     * selects any enclosed target immediately, schedules smooth auto-fade removal,
     * and forwards the exact circled normalized region to Live & Vision REST analysis.
     */
    fun submitYellowCircle(annotation: YellowCircleAnnotation, userQuestion: String = "") {
        val currentMarks = spatialTracker.currentMarks()
        val matched = YellowCircleGestureMath.findEnclosedOrNearestMark(annotation, currentMarks)
        val enriched = annotation.copy(
            questionText = userQuestion.trim().ifBlank { annotation.questionText },
            targetHintLabel = matched?.label.orEmpty()
        )
        yellowCircleFadeJob?.cancel()
        _yellowCircle.value = enriched
        lastCircledContext = enriched

        if (matched != null) {
            _selectedMarkIds.value = setOf(matched.id)
            if (_activeFilterCategory.value != VisionFilterCategory.ALL &&
                !_activeFilterCategory.value.matches(matched)
            ) {
                _activeFilterCategory.value = VisionFilterCategory.ALL
                publishTrackedMarks(currentMarks)
            }
            _trackingStatusNoticeBn.value = "${matched.label.ifBlank { matched.type.wireName }} গোল দাগে চিহ্নিত হয়েছে"
        } else {
            _trackingStatusNoticeBn.value = "গোল দাগের অংশটি শনাক্ত করা হচ্ছে…"
        }

        val hintPrompt = enriched.focusHintPrompt()
        _activeFocusHint.value = hintPrompt

        val totalVisualLifeMs = (enriched.fadeDelayMs + enriched.fadeDurationMs + 90L).coerceAtLeast(300L)
        yellowCircleFadeJob = scope.launch {
            delay(totalVisualLifeMs)
            if (_yellowCircle.value?.id == enriched.id) {
                _yellowCircle.value = null
            }
        }

        val frame = lastFrameJpeg
        onSendVisionContextToLive?.invoke(hintPrompt, frame, userQuestion.isNotBlank())
        if (frame != null && frame.isNotEmpty()) {
            val epochNow = sessionEpochCounter.get()
            val fidNow = frameIdCounter.incrementAndGet()
            lastRestAnalysisMs = System.currentTimeMillis()
            runRestAnalysis(
                jpegBytes = frame,
                focusHint = hintPrompt,
                isManualCapture = true,
                frameId = fidNow,
                sessionEpoch = epochNow,
                yellowCircle = enriched
            )
        } else {
            val query = enriched.questionText.ifBlank {
                matched?.label?.takeIf(String::isNotBlank) ?: enriched.focusHintPrompt()
            }
            onLocateRequested?.invoke(query)
        }
    }

    /**
     * Called continuously by CameraX ImageAnalysis for periodic JPEG Live/REST inference.
     */
    fun onCameraFrameAvailable(
        jpegBytes: ByteArray,
        frameId: Long = frameIdCounter.get(),
        sessionEpoch: Long = sessionEpochCounter.get(),
        thermalIntervalMultiplier: Float = 1f
    ) {
        if (jpegBytes.isEmpty() || sessionEpoch != sessionEpochCounter.get()) return
        lastFrameJpeg = jpegBytes
        if (_isPaused.value) return

        val now = System.currentTimeMillis()
        val liveCooldown = (480L * thermalIntervalMultiplier).toLong()
        if (now - lastLiveSendMs >= liveCooldown) {
            val sent = onSendFrameToLive?.invoke(jpegBytes, !initialAutoTriggered) == true
            if (sent) lastLiveSendMs = now
        }

        if (!_isContinuousTrackingEnabled.value && initialAutoTriggered) return

        val isActiveMotion = (now - lastSignificantMotionMs) < 1_800L
        val baseIntervalMs = if (isActiveMotion) 680L else 1_750L
        val periodicIntervalMs = (baseIntervalMs * thermalIntervalMultiplier).toLong()
        val liveEmittedRecently = (now - lastLiveMarkMs) < 1_500L
        val shouldTriggerImmediate = !initialAutoTriggered && activeRestJob?.isActive != true
        val shouldTriggerPeriodic = !liveEmittedRecently &&
            (now - lastRestAnalysisMs >= periodicIntervalMs) &&
            activeRestJob?.isActive != true

        if (shouldTriggerImmediate || shouldTriggerPeriodic) {
            initialAutoTriggered = true
            lastRestAnalysisMs = now
            runRestAnalysis(
                jpegBytes = jpegBytes,
                focusHint = _activeFocusHint.value,
                isManualCapture = false,
                frameId = frameId,
                sessionEpoch = sessionEpoch,
                yellowCircle = activeOrRecentYellowCircle(now)
            )
        }
    }

    fun captureAndAnalyze(jpegOverride: ByteArray? = null, focusHint: String = "") {
        val effectiveHint = focusHint.trim().ifBlank { _activeFocusHint.value }
        if (focusHint.isNotBlank()) {
            _activeFocusHint.value = focusHint.trim()
        }
        val frame = jpegOverride ?: lastFrameJpeg
        if (frame == null || frame.isEmpty()) {
            val locateHook = onLocateRequested
            if (locateHook != null) {
                locateHook(effectiveHint.ifBlank { "all prominent objects in view" })
                return
            }
            _errorMessageBn.value = "ক্যামেরা ফ্রেম প্রস্তুত নয়। অনুগ্রহ করে আবার চেষ্টা করুন।"
            return
        }
        val epochNow = sessionEpochCounter.get()
        val fidNow = frameIdCounter.incrementAndGet()
        _errorMessageBn.value = null
        lastFrameJpeg = frame
        lastLiveSendMs = System.currentTimeMillis()
        lastRestAnalysisMs = System.currentTimeMillis()
        val liveSent = onSendFrameToLive?.invoke(frame, true) == true
        runRestAnalysis(
            jpegBytes = frame,
            focusHint = effectiveHint,
            isManualCapture = !liveSent,
            frameId = fidNow,
            sessionEpoch = epochNow,
            yellowCircle = activeOrRecentYellowCircle()
        )
    }

    private fun runRestAnalysis(
        jpegBytes: ByteArray,
        focusHint: String,
        isManualCapture: Boolean,
        frameId: Long,
        sessionEpoch: Long,
        yellowCircle: YellowCircleAnnotation? = activeOrRecentYellowCircle()
    ) {
        activeRestJob?.cancel()
        activeRestJob = scope.launch {
            _isAnalyzing.value = true
            try {
                val apiKey = resolveApiKey()
                if (apiKey.isBlank()) {
                    Log.w(TAG, "No Gemini API key available for Vision REST fallback")
                    if (isManualCapture) {
                        _errorMessageBn.value = "ভিশন বিশ্লেষণের জন্য জেমিনি API কী সেট করা নেই। সেটিংস থেকে কী যোগ করুন।"
                    }
                    return@launch
                }
                val result = GeminiVisionRestClient.analyzeFrame(
                    jpegBytes = jpegBytes,
                    apiKey = apiKey,
                    focusHint = focusHint,
                    yellowCircle = yellowCircle
                )
                // Discard stale async results if camera switched/closed/cleared while waiting
                if (sessionEpoch != sessionEpochCounter.get()) return@launch
                if (result == null) {
                    if (isManualCapture) {
                        _errorMessageBn.value = "ছবি বিশ্লেষণ করা যায়নি। পরিষ্কার আলোতে আবার চেষ্টা করুন।"
                    }
                    return@launch
                }
                _errorMessageBn.value = null
                val ocrSnapshot = OnDeviceVisionEngine.lastRecognizedPageText
                val textMarksCombined = result.marks
                    .filter { it.type == VisionObjectType.LINE || it.type == VisionObjectType.WORD || it.type == VisionObjectType.MATH_EXPRESSION }
                    .joinToString(" | ") { it.label }
                val pageTextToSave = listOf(ocrSnapshot, textMarksCombined).firstOrNull { it.isNotBlank() }.orEmpty()
                if (pageTextToSave.isNotBlank() || result.summary.isNotBlank()) {
                    recordCapturedStudyPage(pageTextToSave, result.summary)
                }
                if (result.marks.isNotEmpty()) {
                    updateMarksFromModel(
                        incoming = result.marks,
                        replaceExisting = true,
                        mathSteps = result.mathSteps,
                        summary = result.summary,
                        frameId = frameId,
                        sessionEpoch = sessionEpoch
                    )
                } else {
                    if (focusHint.isBlank()) {
                        spatialTracker.clearUnconfirmedProposals()
                        publishTrackedMarks(spatialTracker.currentMarks())
                    }
                    if (result.mathSteps.isNotEmpty()) _mathSteps.value = result.mathSteps
                    if (result.summary.isNotBlank()) _analysisSummary.value = result.summary
                }
            } finally {
                _isAnalyzing.value = false
            }
        }
    }

    /**
     * Applies user spoken instructions in real time while camera is open (non-blocking).
     */
    fun applySpokenInstruction(rawSpeech: String): Boolean {
        if (!_isCameraOpen.value) return false
        val clean = rawSpeech.trim()
        if (clean.isBlank()) return false
        val lower = clean.lowercase()

        if (lower.contains("থামো") || lower.contains("থামাও") || lower.contains("stop reading")) {
            stopBookContinuous()
            return true
        }
        if (lower.contains("continuous") || lower.contains("কন্টিনিউয়াস") ||
            lower.contains("ধারাবাহিক") || lower.contains("পড়তে থাকো") || lower.contains("পড়তে থাকো")
        ) {
            toggleBookContinuous(forceOn = true)
            return true
        }
        if (lower.contains("পরের লাইন") || lower.contains("next line") || lower.contains("পরেরটা")) {
            stepBookLineNext()
            return true
        }
        if (lower.contains("সব কিছু") || lower.contains("সবকিছু") ||
            lower.contains("সব অবজেক্ট") || lower.contains("mark all") ||
            lower.contains("everything") || lower.contains("reset") || lower.contains("রিসেট")
        ) {
            _activeFilterCategory.value = VisionFilterCategory.ALL
            _activeFocusHint.value = ""
            clearYellowCircle()
            onLocateRequested?.invoke("all prominent objects in view")
            if (onLocateRequested == null || lastFrameJpeg != null) {
                captureAndAnalyze(focusHint = "")
            }
            return true
        }

        // Tracking enable/disable
        if (lower.contains("ট্র্যাকিং বন্ধ") || lower.contains("stop tracking") || lower.contains("disable tracking")) {
            setContinuousTracking(false)
            return true
        }
        if (lower.contains("ট্র্যাকিং চালু") || lower.contains("start tracking") || lower.contains("enable tracking")) {
            setContinuousTracking(true)
            return true
        }

        // Remove / clear marks
        if (lower.contains("মার্ক সরাও") || lower.contains("remove mark") || lower.contains("unmark")) {
            unmarkSelectedOrQuery(clean)
            return true
        }
        if (lower.contains("মার্ক ক্লিয়ার") || lower.contains("মার্কটা ক্লিয়ার") ||
            lower.contains("মার্ক ক্লিয়ার") || lower.contains("clear mark")
        ) {
            clearMarks()
            return true
        }

        // Cycle to other similar object ("অন্য পেনটা সিলেক্ট করো")
        if (lower.contains("অন্য ") || lower.contains("other ") || lower.contains("another ")) {
            selectOtherMatching(clean)
            return true
        }

        // Category-only filters ("শুধু মানুষগুলো মার্ক করো")
        if (lower.contains("শুধু মানুষ") || lower.contains("only people") || lower.contains("only person")) {
            setFilterCategory(VisionFilterCategory.PERSON)
            return true
        }
        if (lower.contains("শুধু হাত") || lower.contains("আমার হাত") || lower.contains("only hand")) {
            setFilterCategory(VisionFilterCategory.HAND)
            return true
        }

        // Try immediate local selection on already tracked objects before requesting fresh vision pass
        val localMatches = ObjectIdentityManager.findMatchingMarks(spatialTracker.currentMarks(), clean)
        if (localMatches.isNotEmpty() &&
            (lower.contains("সিলেক্ট") || lower.contains("select") || lower.contains("ফলো") || lower.contains("follow") || lower.contains("ট্র্যাক") || lower.contains("track"))
        ) {
            val pick = localMatches.first()
            _selectedMarkIds.value = setOf(pick.id)
            if (lower.contains("ট্র্যাক") || lower.contains("track") || lower.contains("ফলো") || lower.contains("follow")) {
                setContinuousTracking(true)
            }
            _trackingStatusNoticeBn.value = "${pick.label.ifBlank { pick.type.wireName }} সিলেক্ট করা হয়েছে"
            return true
        }

        val activeCircle = activeOrRecentYellowCircle()
        val isDeicticQuery = listOf(
            "ওইটা কী", "ওইটা কি", "এটা কী", "এটা কি", "এইটা কী", "এইটা কি",
            "যা বলছি", "what is that", "what's that", "what is this", "what's this",
            "mark what i'm talking", "mark what i am talking", "গোল দাগ"
        ).any { lower.contains(it) }

        if (isDeicticQuery) {
            if (activeCircle != null) {
                val combinedPrompt = "${activeCircle.focusHintPrompt()} User voice query: \"$clean\""
                _activeFocusHint.value = combinedPrompt
                val enclosed = YellowCircleGestureMath.findEnclosedOrNearestMark(activeCircle, spatialTracker.currentMarks())
                if (enclosed != null) {
                    _selectedMarkIds.value = setOf(enclosed.id)
                }
                onSendVisionContextToLive?.invoke(combinedPrompt, lastFrameJpeg, false)
                if (lastFrameJpeg != null) {
                    captureAndAnalyze(focusHint = combinedPrompt)
                } else {
                    onLocateRequested?.invoke(combinedPrompt)
                }
                return true
            }
        }

        val visualKeywords = listOf(
            "মার্ক", "mark", "দেখাও", "show", "পয়েন্ট", "point", "হাইলাইট", "highlight",
            "আঙ্গুল", "আঙুল", "finger", "হাত", "hand", "কলম", "পেন", "pen", "pencil",
            "ফোন", "phone", "বই", "book", "পৃষ্ঠা", "page", "লাইন", "line",
            "অঙ্ক", "অংক", "math", "শুধু", "only", "কোথায়", "কোথায়", "where",
            "আকৃতি", "shape", "মানুষ", "person", "ট্র্যাক", "track", "ফলো", "follow",
            "ওইটা", "এটা", "এইটা", "বলছি", "circle", "গোল",
            "word", "শব্দ", "বাক্য", "sentence", "vocabulary", "ভোকাবুলারি",
            "meaning", "অর্থ", "text", "লেখা"
        )
        if (visualKeywords.any { lower.contains(it) }) {
            if (lower.contains("ট্র্যাক") || lower.contains("track") || lower.contains("ফলো") || lower.contains("follow")) {
                setContinuousTracking(true)
            }
            val effectiveHint = if (activeCircle != null) {
                "${activeCircle.focusHintPrompt()} User voice request: \"$clean\""
            } else {
                clean
            }
            _activeFocusHint.value = effectiveHint
            OnDeviceVisionEngine.setFocusTextQuery(clean)
            selectByQuery(clean)
            onSendVisionContextToLive?.invoke(effectiveHint, lastFrameJpeg, false)
            if (lastFrameJpeg != null) {
                captureAndAnalyze(focusHint = effectiveHint)
            } else {
                onLocateRequested?.invoke(effectiveHint)
            }
            return true
        }
        return false
    }

    fun selectByQuery(query: String): VisionMark? {
        val all = spatialTracker.currentMarks()
        val matches = ObjectIdentityManager.findMatchingMarks(all, query)
        val picked = matches.firstOrNull() ?: return null
        _selectedMarkIds.value = setOf(picked.id)
        if (_activeFilterCategory.value != VisionFilterCategory.ALL &&
            !_activeFilterCategory.value.matches(picked)
        ) {
            _activeFilterCategory.value = VisionFilterCategory.ALL
        }
        publishTrackedMarks(all)
        _trackingStatusNoticeBn.value = "${picked.label.ifBlank { picked.type.wireName }} মার্ক ও সিলেক্ট করা হয়েছে"
        return picked
    }

    fun selectOtherMatching(query: String): VisionMark? {
        val all = spatialTracker.currentMarks()
        val next = ObjectIdentityManager.findNextSimilarMark(all, _selectedMarkIds.value, query) ?: return null
        _selectedMarkIds.value = setOf(next.id)
        publishTrackedMarks(all)
        _trackingStatusNoticeBn.value = "পরবর্তী ${next.label.ifBlank { next.type.wireName }} সিলেক্ট করা হয়েছে"
        return next
    }

    fun unmarkSelectedOrQuery(query: String = ""): Boolean {
        val selected = _selectedMarkIds.value
        val all = spatialTracker.currentMarks()
        val matched = if (query.isNotBlank()) {
            ObjectIdentityManager.findMatchingMarks(all, query).map { it.id }.toSet()
        } else {
            emptySet()
        }
        val targetsToDrop = when {
            matched.isNotEmpty() -> matched
            selected.isNotEmpty() -> selected
            else -> emptySet()
        }
        if (targetsToDrop.isEmpty()) {
            clearMarks()
            return true
        }
        _selectedMarkIds.value = _selectedMarkIds.value - targetsToDrop
        val remaining = all.filterNot { it.id in targetsToDrop || it.stableId in targetsToDrop }
        val meta = nextFrameSyncMetadata()
        spatialTracker.clear()
        if (remaining.isNotEmpty()) {
            spatialTracker.reconcileDetections(
                incoming = remaining,
                frameMeta = meta,
                replaceExisting = true,
                yGrid = lastLumaGrid,
                gridW = lastLumaW,
                gridH = lastLumaH
            )
        }
        publishTrackedMarks(spatialTracker.currentMarks())
        _trackingStatusNoticeBn.value = "নির্বাচিত মার্ক সরানো হয়েছে"
        return true
    }

    fun describeSelectedOrScene(): String {
        val selected = _selectedMarkIds.value
        val current = _marks.value
        val circle = activeOrRecentYellowCircle()
        val circleMatch = if (circle != null) {
            YellowCircleGestureMath.findEnclosedOrNearestMark(circle, current)
        } else null
        val focused = circleMatch
            ?: current.firstOrNull { it.id in selected }
            ?: current.firstOrNull()
        val summary = _analysisSummary.value.trim()
        return when {
            focused != null && summary.isNotBlank() ->
                "এটি ${focused.label.ifBlank { focused.type.wireName }}। $summary"
            focused != null ->
                "এটি একটি ${focused.label.ifBlank { focused.type.wireName }} (আস্থা ${(focused.trackingConfidence * 100).toInt()}%)।"
            circle != null && circle.targetHintLabel.isNotBlank() ->
                "গোল দাগে চিহ্নিত অংশটি ${circle.targetHintLabel}। $summary".trim()
            summary.isNotBlank() -> summary
            else -> "ক্যামেরার সামনে থাকা বস্তু বিশ্লেষণ করা হচ্ছে।"
        }
    }

    fun stepBookLineNext(): Boolean {
        val lines = orderedReadingLines()
        if (lines.isEmpty()) {
            captureAndAnalyze(focusHint = "Detect all readable text lines in sequence from top to bottom as type='line' shape='line_highlight'.")
            return false
        }
        val idx = (_bookReadingIndex.value).coerceIn(0, lines.lastIndex)
        val target = lines[idx]
        _selectedMarkIds.value = setOf(target.id)
        if (target.label.isNotBlank()) {
            _analysisSummary.value = target.label
            onSpeakBookLine?.invoke(target.label)
        }
        _bookReadingIndex.value = (idx + 1) % lines.size
        return true
    }

    fun toggleBookContinuous(forceOn: Boolean? = null): Boolean {
        val next = forceOn ?: !_isBookContinuous.value
        _isBookContinuous.value = next
        bookLoopJob?.cancel()
        if (!next) return false

        bookLoopJob = scope.launch {
            while (isActive && _isBookContinuous.value && _isCameraOpen.value) {
                if (!_isPaused.value) {
                    val lines = orderedReadingLines()
                    if (lines.isEmpty()) {
                        captureAndAnalyze(focusHint = "Detect all readable text lines from top to bottom as type='line' shape='line_highlight'.")
                        delay(2_200L)
                        continue
                    }
                    val idx = _bookReadingIndex.value.coerceIn(0, lines.lastIndex)
                    val target = lines[idx]
                    _selectedMarkIds.value = setOf(target.id)
                    if (target.label.isNotBlank()) {
                        _analysisSummary.value = target.label
                        onSpeakBookLine?.invoke(target.label)
                    }
                    val wordsCount = target.label.split(Regex("\\s+")).count { it.isNotBlank() }.coerceAtLeast(2)
                    val delayMs = (wordsCount * 420L).coerceIn(1_600L, 6_500L)
                    if (idx >= lines.lastIndex) {
                        delay(delayMs)
                        _isBookContinuous.value = false
                        _bookReadingIndex.value = 0
                        break
                    } else {
                        _bookReadingIndex.value = idx + 1
                        delay(delayMs)
                    }
                } else {
                    delay(350L)
                }
            }
        }
        return true
    }

    fun stopBookContinuous() {
        _isBookContinuous.value = false
        bookLoopJob?.cancel()
        bookLoopJob = null
    }

    private fun orderedReadingLines(): List<VisionMark> {
        return _marks.value
            .filter { it.type == VisionObjectType.LINE || it.type == VisionObjectType.MATH_EXPRESSION }
            .sortedWith(compareBy({ it.topNorm }, { it.leftNorm }))
    }

    /**
     * Receives vision_mark tool calls from Gemini Live or Vision REST, rejects stale frames/epochs,
     * preserves persistent identities via SpatialObjectTracker, and publishes filtered marks.
     */
    fun updateMarksFromModel(
        incoming: List<VisionMark>,
        replaceExisting: Boolean = true,
        mathSteps: List<MathStep> = emptyList(),
        summary: String = "",
        frameId: Long = currentFrameId(),
        sessionEpoch: Long = currentSessionEpoch()
    ) {
        if (sessionEpoch != sessionEpochCounter.get()) return
        if (frameId > 0L && frameId < lastAcceptedModelFrameId) {
            Log.d(TAG, "Ignoring stale model frame $frameId < $lastAcceptedModelFrameId")
            return
        }
        if (frameId > 0L) lastAcceptedModelFrameId = frameId

        if (TeachingOverlayCoordinator.surfaceMode.value != TeachingSurfaceMode.VISION_CAMERA && _isCameraOpen.value) {
            TeachingOverlayCoordinator.setSurfaceMode(TeachingSurfaceMode.VISION_CAMERA)
        }

        onLocateRequested?.let { locate ->
            val locateQuery = incoming
                .mapNotNull { it.label.trim().takeIf(String::isNotBlank) }
                .distinct()
                .joinToString(", ")
                .ifBlank { summary.trim() }
            if (locateQuery.isNotBlank()) {
                locate(locateQuery)
            } else if (replaceExisting && incoming.isEmpty()) {
                onClearEngineRequested?.invoke()
            }
        }

        val frameMeta = FrameSyncMetadata(
            frameId = frameId,
            timestampNs = System.nanoTime(),
            cameraSessionEpoch = sessionEpoch,
            rotationDegrees = _previewMetrics.value.rotationDegrees,
            isFrontCamera = _previewMetrics.value.isFrontCamera,
            sourceWidthPx = _previewMetrics.value.sourceImageWidthPx.toInt(),
            sourceHeightPx = _previewMetrics.value.sourceImageHeightPx.toInt()
        )
        val outcome = spatialTracker.reconcileDetections(
            incoming = incoming,
            frameMeta = frameMeta,
            replaceExisting = replaceExisting,
            yGrid = lastLumaGrid,
            gridW = lastLumaW,
            gridH = lastLumaH
        )
        val currentSelection = _selectedMarkIds.value
        if (currentSelection.isNotEmpty()) {
            var updatedSelection = currentSelection
            for (det in incoming) {
                val oldId = det.correctionOfId
                if (oldId.isNotBlank() && oldId in updatedSelection && det.id.isNotBlank()) {
                    updatedSelection = (updatedSelection - oldId) + det.id
                }
            }
            if (updatedSelection != currentSelection) {
                _selectedMarkIds.value = updatedSelection
            }
        }
        publishTrackedMarks(outcome.marks)
        handleTrackingNotifications(outcome, System.currentTimeMillis())

        if (mathSteps.isNotEmpty()) {
            _mathSteps.value = mathSteps
        }
        if (summary.isNotBlank()) {
            _analysisSummary.value = summary
        }
    }

    private fun publishTrackedMarks(allMarks: List<VisionMark>) {
        val filter = _activeFilterCategory.value
        val visible = if (filter == VisionFilterCategory.ALL) {
            allMarks
        } else {
            allMarks.filter { filter.matches(it) }
        }
        _marks.value = visible
        val validIds = allMarks.map { it.id }.toSet()
        val cleanedSel = _selectedMarkIds.value.filter { it in validIds }.toSet()
        if (cleanedSel != _selectedMarkIds.value) {
            _selectedMarkIds.value = cleanedSel
        }
    }

    private fun handleTrackingNotifications(
        outcome: SpatialObjectTracker.TrackingStepOutcome,
        nowMs: Long
    ) {
        val restored = outcome.restoredIds.firstOrNull()
        val lost = outcome.lostLabels.firstOrNull()
        when {
            lost != null -> {
                val msg = "$lost দৃশ্য থেকে সরে গেছে"
                _trackingStatusNoticeBn.value = msg
                emitDuplexNarration(msg, nowMs)
            }
            restored != null -> {
                val item = outcome.marks.firstOrNull { it.id == restored }
                val label = item?.label?.ifBlank { item.type.wireName } ?: "লক্ষ্যবস্তু"
                val msg = "$label আবার শনাক্ত হয়েছে"
                _trackingStatusNoticeBn.value = msg
                emitDuplexNarration(msg, nowMs)
            }
            else -> {
                val occluded = outcome.marks.firstOrNull {
                    it.id in _selectedMarkIds.value &&
                        (it.trackingState == TrackingLifecycleState.TEMPORARILY_OCCLUDED ||
                            it.trackingState == TrackingLifecycleState.REACQUIRING)
                }
                if (occluded != null) {
                    _trackingStatusNoticeBn.value = "${occluded.label.ifBlank { "লক্ষ্যবস্তু" }} সাময়িক আড়াল হয়েছে — খোঁজা হচ্ছে"
                } else if (_trackingStatusNoticeBn.value?.contains("খোঁজা হচ্ছে") == true) {
                    _trackingStatusNoticeBn.value = null
                }
            }
        }
    }

    private fun emitDuplexNarration(text: String, nowMs: Long) {
        if (text.isBlank() || (nowMs - lastNarrationMs) < 2_500L) return
        lastNarrationMs = nowMs
        onTrackingNarration?.invoke(text)
    }

    /**
     * Triggers an immediate focused re-analysis/self-correction around user-selected marks.
     */
    fun requestCorrectionForSelectedMarks() {
        val selected = _selectedMarkIds.value
        val targets = _marks.value.filter { it.id in selected }
        if (targets.isEmpty()) {
            captureAndAnalyze(focusHint = "Re-check all objects and align every mark cleanly onto exact physical object boundaries")
            return
        }
        val desc = targets.joinToString("; ") { m ->
            "${m.label.ifBlank { m.type.wireName }}(id=${m.id}, type=${m.type.wireName}, box=[${"%.2f".format(m.leftNorm)},${"%.2f".format(m.topNorm)},${"%.2f".format(m.rightNorm)},${"%.2f".format(m.bottomNorm)}])"
        }
        captureAndAnalyze(
            focusHint = "Self-correct and tightly align marks for: $desc. Return corrected marks keeping accurate physical shape and landmarks per object."
        )
    }

    /**
     * Backward-compatible motion compensation API used directly by tests or fallback motion callers.
     */
    fun compensateDeviceMotion(deltaXNorm: Float, deltaYNorm: Float) {
        if (_isPaused.value) return
        val mag = hypot(deltaXNorm, deltaYNorm)
        val now = System.currentTimeMillis()
        if (mag >= 0.004f) {
            lastSignificantMotionMs = now
            if (now - lastMotionLogMs >= 1_200L) {
                lastMotionLogMs = now
                com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logUiPerf(
                    action = "camera_motion_track",
                    detail = "marks=${_marks.value.size} dx=${"%.3f".format(deltaXNorm)} dy=${"%.3f".format(deltaYNorm)}"
                )
            }
        }
        val meta = nextFrameSyncMetadata()
        val outcome = spatialTracker.trackFrame(
            yGrid = null,
            gridW = lastLumaW,
            gridH = lastLumaH,
            frameMeta = meta,
            motionEstimate = CameraMotionEstimator.CameraMotionEstimate(
                camDxNorm = deltaXNorm,
                camDyNorm = deltaYNorm,
                confidence = 0.85f
            ),
            nowMs = now
        )
        if (outcome.marks.isNotEmpty()) {
            publishTrackedMarks(outcome.marks)
        } else if (_marks.value.isNotEmpty()) {
            _marks.value = CameraTransformMath.applyMotionShift(_marks.value, deltaXNorm, deltaYNorm)
        }
    }

    fun toggleMarkSelection(markId: String, multiSelect: Boolean = true) {
        val cur = _selectedMarkIds.value
        _selectedMarkIds.value = if (multiSelect) {
            if (cur.contains(markId)) cur - markId else cur + markId
        } else {
            if (cur.contains(markId)) emptySet() else setOf(markId)
        }
    }

    fun togglePause(): Boolean {
        val next = !_isPaused.value
        _isPaused.value = next
        if (next) {
            activeRestJob?.cancel()
            _isAnalyzing.value = false
        }
        return next
    }

    fun clearMarks() {
        onClearEngineRequested?.invoke()
        activeRestJob?.cancel()
        stopBookContinuous()
        clearYellowCircle()
        spatialTracker.clear()
        _isAnalyzing.value = false
        _marks.value = emptyList()
        _selectedMarkIds.value = emptySet()
        _mathSteps.value = emptyList()
        _analysisSummary.value = ""
        _trackingStatusNoticeBn.value = null
        _bookReadingIndex.value = 0
        _activeFocusHint.value = ""
    }

    private fun resolveApiKey(): String {
        return runCatching {
            val prefs = JarvisApp.instance.preferences
            GeminiApiKeyManager.getPool(prefs).getActiveKey().ifBlank { prefs.apiKey }
        }.getOrDefault("")
    }
}
