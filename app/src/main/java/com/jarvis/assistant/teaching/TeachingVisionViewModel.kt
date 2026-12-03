package com.jarvis.assistant.teaching

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.jarvis.assistant.vision.camera.CameraControlAction
import com.jarvis.assistant.vision.camera.MathStep
import com.jarvis.assistant.vision.camera.VisionCameraCoordinator
import com.jarvis.assistant.vision.camera.VisionFilterCategory
import com.jarvis.assistant.vision.camera.VisionMark
import com.jarvis.assistant.vision.camera.YellowCircleAnnotation
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

data class TeachingVisionUiState(
    val surfaceMode: TeachingSurfaceMode = TeachingSurfaceMode.NONE,
    val studyTitle: String = "অধ্যয়ন সেশন",
    val studyBodyText: String = "",
    val activeRequest: FocusTargetRequest? = null,
    val resolvedTarget: ResolvedFocusTarget? = null,
    val highlights: List<HighlightRangeSpec> = emptyList(),
    val externalBoxes: List<ExternalHighlightBox> = emptyList(),
    val quizState: QuizState = QuizState.Idle,
    val audioSyncState: AudioSyncState = AudioSyncState(),
    val isCameraOpen: Boolean = false,
    val cameraMarks: List<VisionMark> = emptyList(),
    val selectedCameraMarkIds: Set<String> = emptySet(),
    val mathSteps: List<MathStep> = emptyList(),
    val analysisSummary: String = "",
    val isCameraAnalyzing: Boolean = false,
    val isCameraPaused: Boolean = false,
    val errorMessageBn: String? = null,
    val activeFilterCategory: VisionFilterCategory = VisionFilterCategory.ALL,
    val isContinuousTrackingEnabled: Boolean = true,
    val trackingStatusNoticeBn: String? = null,
    val yellowCircle: YellowCircleAnnotation? = null
)

/**
 * Clean MVVM ViewModel unifying Smart Teaching, Pointer, Multi-Highlight,
 * Quiz State Machine, Audio Sync, and Real-Time Spatial Vision state into a single StateFlow.
 */
class TeachingVisionViewModel : ViewModel() {

    private val focusStateFlow = combine(
        TeachingOverlayCoordinator.focusEngine.activeRequest,
        TeachingOverlayCoordinator.focusEngine.resolvedTarget,
        TeachingOverlayCoordinator.focusEngine.lastErrorBn
    ) { req, resolved, focusErr ->
        Triple(req, resolved, focusErr)
    }

    private val studyMetaFlow = combine(
        TeachingOverlayCoordinator.surfaceMode,
        TeachingOverlayCoordinator.studyTitle,
        TeachingOverlayCoordinator.studyBodyText,
        TeachingOverlayCoordinator.overlayNoticeBn
    ) { mode, title, body, notice ->
        Quadruple(mode, title, body, notice)
    }

    private val highlightAndQuizFlow = combine(
        TeachingOverlayCoordinator.highlightEngine.highlights,
        TeachingOverlayCoordinator.highlightEngine.externalBoxes,
        TeachingOverlayCoordinator.quizEngine.state,
        TeachingOverlayCoordinator.audioSyncEngine.syncState
    ) { highlights, externalBoxes, quiz, sync ->
        Quadruple(highlights, externalBoxes, quiz, sync)
    }

    private val cameraCoreFlow = combine(
        VisionCameraCoordinator.isCameraOpen,
        VisionCameraCoordinator.marks,
        VisionCameraCoordinator.selectedMarkIds,
        VisionCameraCoordinator.mathSteps
    ) { open, marks, selected, steps ->
        Quadruple(open, marks, selected, steps)
    }

    private val cameraStatusFlow = combine(
        VisionCameraCoordinator.analysisSummary,
        VisionCameraCoordinator.isAnalyzing,
        VisionCameraCoordinator.isPaused,
        VisionCameraCoordinator.errorMessageBn,
        VisionCameraCoordinator.activeFilterCategory,
        VisionCameraCoordinator.isContinuousTrackingEnabled,
        VisionCameraCoordinator.trackingStatusNoticeBn,
        VisionCameraCoordinator.yellowCircle
    ) { values ->
        CameraStatusBundle(
            summary = values[0] as String,
            analyzing = values[1] as Boolean,
            paused = values[2] as Boolean,
            camErr = values[3] as String?,
            filter = values[4] as VisionFilterCategory,
            trackingEnabled = values[5] as Boolean,
            trackingNotice = values[6] as String?,
            yellowCircle = values[7] as YellowCircleAnnotation?
        )
    }

    val uiState: StateFlow<TeachingVisionUiState> = combine(
        studyMetaFlow,
        focusStateFlow,
        highlightAndQuizFlow,
        cameraCoreFlow,
        cameraStatusFlow
    ) { meta, focus, hlQuiz, camCore, camStatus ->
        val mergedError = camStatus.camErr ?: focus.third ?: meta.fourth
        TeachingVisionUiState(
            surfaceMode = meta.first,
            studyTitle = meta.second,
            studyBodyText = meta.third,
            activeRequest = focus.first,
            resolvedTarget = focus.second,
            highlights = hlQuiz.first,
            externalBoxes = hlQuiz.second,
            quizState = hlQuiz.third,
            audioSyncState = hlQuiz.fourth,
            isCameraOpen = camCore.first,
            cameraMarks = camCore.second,
            selectedCameraMarkIds = camCore.third,
            mathSteps = camCore.fourth,
            analysisSummary = camStatus.summary,
            isCameraAnalyzing = camStatus.analyzing,
            isCameraPaused = camStatus.paused,
            errorMessageBn = mergedError,
            activeFilterCategory = camStatus.filter,
            isContinuousTrackingEnabled = camStatus.trackingEnabled,
            trackingStatusNoticeBn = camStatus.trackingNotice,
            yellowCircle = camStatus.yellowCircle
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = TeachingVisionUiState()
    )

    fun startAudioSync(text: String) {
        if (TeachingOverlayCoordinator.audioSyncEngine.syncState.value.isPlaying) {
            TeachingOverlayCoordinator.audioSyncEngine.stop()
        } else {
            TeachingOverlayCoordinator.syncAudioToText(text)
        }
    }

    fun startQuiz(items: List<QuizItem>, continuous: Boolean) {
        TeachingOverlayCoordinator.startQuiz(items, continuous = continuous)
    }

    fun selectQuizOption(optionId: String) {
        TeachingOverlayCoordinator.quizEngine.selectOption(optionId)
    }

    fun nextQuizStep() {
        TeachingOverlayCoordinator.quizEngine.nextStep()
    }

    fun switchToContinuous() {
        TeachingOverlayCoordinator.quizEngine.switchToContinuous()
    }

    fun pauseQuiz() = TeachingOverlayCoordinator.quizEngine.pause()

    fun resumeQuiz() = TeachingOverlayCoordinator.quizEngine.resume()

    fun skipQuiz() = TeachingOverlayCoordinator.quizEngine.skip()

    fun repeatQuiz() = TeachingOverlayCoordinator.quizEngine.repeat()

    fun stopAll() = TeachingOverlayCoordinator.stopAllWork()

    fun retryError(context: Context) {
        if (VisionCameraCoordinator.errorMessageBn.value != null) {
            VisionCameraCoordinator.clearError()
            VisionCameraCoordinator.captureAndAnalyze()
            return
        }
        if (!TeachingOverlayCoordinator.focusEngine.retryLastFocus()) {
            TeachingOverlayCoordinator.clearNotice()
            TeachingOverlayCoordinator.openStudyView(context)
        }
    }

    fun dismissError() {
        TeachingOverlayCoordinator.clearNotice()
        VisionCameraCoordinator.clearError()
    }

    fun openCamera(context: Context, hint: String = "") {
        VisionCameraCoordinator.handleCameraControlTool(context, CameraControlAction.OPEN, hint)
    }

    fun captureCamera() = VisionCameraCoordinator.captureAndAnalyze()

    fun toggleCameraMark(markId: String) {
        VisionCameraCoordinator.toggleMarkSelection(markId, multiSelect = true)
    }

    fun toggleCameraPause() = VisionCameraCoordinator.togglePause()

    fun clearCameraMarks() = VisionCameraCoordinator.clearMarks()

    fun correctSelectedCameraMarks() = VisionCameraCoordinator.requestCorrectionForSelectedMarks()

    fun submitYellowCircle(annotation: YellowCircleAnnotation, userQuestion: String = "") {
        VisionCameraCoordinator.submitYellowCircle(annotation, userQuestion)
    }

    fun setFilterCategory(category: VisionFilterCategory) {
        VisionCameraCoordinator.setFilterCategory(category)
    }

    fun toggleContinuousTracking() {
        VisionCameraCoordinator.toggleContinuousTracking()
    }

    fun closeCamera(context: Context) {
        VisionCameraCoordinator.handleCameraControlTool(context, CameraControlAction.CLOSE)
    }

    private data class CameraStatusBundle(
        val summary: String,
        val analyzing: Boolean,
        val paused: Boolean,
        val camErr: String?,
        val filter: VisionFilterCategory,
        val trackingEnabled: Boolean,
        val trackingNotice: String?,
        val yellowCircle: YellowCircleAnnotation?
    )

    private data class Quadruple<A, B, C, D>(
        val first: A,
        val second: B,
        val third: C,
        val fourth: D
    )
}
