package com.jarvis.assistant.teaching

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.compose.ui.text.TextRange
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.audio.AudioPlayer
import com.jarvis.assistant.audio.ElevenLabsTtsClient
import com.jarvis.assistant.ui.teaching.StudyTeachingActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Unified coordinator connecting the 7 Teaching & Vision modules to:
 *  - In-app Compose Study View (LayoutCoordinates + TextRange)
 *  - System WindowManager Compose Overlay (Screen Share)
 *  - Gemini Live / ElevenLabs Audio Sync
 */
object TeachingOverlayCoordinator {

    private const val TAG = "TeachingCoordinator"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val focusEngine = SmartFocusEngine()
    val highlightEngine = HighlightEngine()
    val audioSyncEngine = AudioSyncEngine(scope, highlightEngine)

    @Volatile
    var onSpeakStepRequest: (suspend (text: String, step: ExplanationStep?) -> Unit)? = null

    val quizEngine = QuizEngine(
        scope = scope,
        onSpeakSegment = { text, step ->
            speakAndSyncSegment(text, step)
        },
        onFocusTarget = { targetId, category ->
            focusEngine.requestFocus(
                FocusTargetRequest(
                    targetId = targetId,
                    category = category,
                    autoScroll = true,
                    showOrbTether = _surfaceMode.value != TeachingSurfaceMode.VISION_CAMERA
                )
            )
        }
    )

    private val _surfaceMode = MutableStateFlow(TeachingSurfaceMode.NONE)
    val surfaceMode: StateFlow<TeachingSurfaceMode> = _surfaceMode.asStateFlow()

    private val _studyTitle = MutableStateFlow("অধ্যয়ন সেশন")
    val studyTitle: StateFlow<String> = _studyTitle.asStateFlow()

    private val _studyBodyText = MutableStateFlow("")
    val studyBodyText: StateFlow<String> = _studyBodyText.asStateFlow()

    private val _isOverlayVisible = MutableStateFlow(false)
    val isOverlayVisible: StateFlow<Boolean> = _isOverlayVisible.asStateFlow()

    private val _overlayNoticeBn = MutableStateFlow<String?>(null)
    val overlayNoticeBn: StateFlow<String?> = _overlayNoticeBn.asStateFlow()

    private var elevenLabsPlayer: AudioPlayer? = null
    private var noticeDismissJob: Job? = null

    fun configureAutoDismissDuration(durationMs: Long) {
        val clamped = durationMs.coerceIn(1_500L, 10_000L)
        highlightEngine.autoDismissDurationMs = clamped
        focusEngine.autoDismissDurationMs = clamped
    }

    fun setSurfaceMode(mode: TeachingSurfaceMode) {
        _surfaceMode.value = mode
        if (mode == TeachingSurfaceMode.VISION_CAMERA) {
            // Never draw orb tether in camera mode
            focusEngine.clearFocus()
        }
    }

    private fun postAutoDismissNotice(message: String, durationMs: Long = highlightEngine.autoDismissDurationMs) {
        noticeDismissJob?.cancel()
        _overlayNoticeBn.value = message
        noticeDismissJob = scope.launch {
            delay(durationMs)
            _overlayNoticeBn.value = null
        }
    }

    fun clearNotice() {
        noticeDismissJob?.cancel()
        noticeDismissJob = null
        _overlayNoticeBn.value = null
        focusEngine.clearError()
    }

    fun setStudyContent(title: String, bodyText: String) {
        if (title.isNotBlank()) _studyTitle.value = title
        if (bodyText.isNotBlank()) _studyBodyText.value = bodyText
    }

    fun openStudyView(context: Context, title: String? = null, bodyText: String? = null) {
        if (!title.isNullOrBlank()) _studyTitle.value = title
        if (!bodyText.isNullOrBlank()) _studyBodyText.value = bodyText
        val intent = Intent(context, StudyTeachingActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        runCatching { context.startActivity(intent) }
            .onFailure {
                Log.w(TAG, "Unable to launch StudyTeachingActivity: ${it.message}")
                postAutoDismissNotice("স্টাডি ভিউ খোলা যায়নি। অনুগ্রহ করে আবার চেষ্টা করুন।")
            }
    }

    const val SCREEN_HIGHLIGHT_FEATURE_ENABLED = false

    fun showSystemOverlay(context: Context) {
        val quizActive = quizEngine.state.value !is QuizState.Idle
        if (!SCREEN_HIGHLIGHT_FEATURE_ENABLED && !quizActive) {
            hideSystemOverlay()
            return
        }
        if (!android.provider.Settings.canDrawOverlays(context)) {
            _isOverlayVisible.value = false
            postAutoDismissNotice(context.getString(com.jarvis.assistant.R.string.perm_overlay_rationale_bn))
            return
        }
        noticeDismissJob?.cancel()
        _overlayNoticeBn.value = null
        _isOverlayVisible.value = true
        if (_surfaceMode.value == TeachingSurfaceMode.NONE) {
            _surfaceMode.value = TeachingSurfaceMode.TEACHING_OVERLAY
        }
        ComposeWindowOverlayHost.show(context.applicationContext)
    }

    fun hideSystemOverlay() {
        _isOverlayVisible.value = false
        ComposeWindowOverlayHost.hide()
    }

    fun stopScreenHighlightsAndHideOverlay() {
        highlightEngine.clearAll()
        focusEngine.clearFocus()
        if (_surfaceMode.value == TeachingSurfaceMode.TEACHING_OVERLAY) {
            _surfaceMode.value = TeachingSurfaceMode.NONE
        }
        hideSystemOverlay()
    }

    fun focusTarget(request: FocusTargetRequest, context: Context? = null) {
        if (!SCREEN_HIGHLIGHT_FEATURE_ENABLED) {
            stopScreenHighlightsAndHideOverlay()
            return
        }
        focusEngine.requestFocus(request)
        if (_surfaceMode.value != TeachingSurfaceMode.TEACHING_IN_APP && context != null) {
            showSystemOverlay(context)
        }
    }

    fun applyHighlightRanges(
        specs: List<HighlightRangeSpec>,
        studyTextUpdate: String? = null,
        context: Context? = null
    ) {
        if (!studyTextUpdate.isNullOrBlank()) {
            _studyBodyText.value = studyTextUpdate
        }
        if (!SCREEN_HIGHLIGHT_FEATURE_ENABLED) {
            stopScreenHighlightsAndHideOverlay()
            return
        }
        highlightEngine.setHighlights(specs)
        if (_surfaceMode.value != TeachingSurfaceMode.TEACHING_IN_APP && context != null) {
            showSystemOverlay(context)
        }
    }

    fun startQuiz(
        items: List<QuizItem>,
        continuous: Boolean,
        context: Context? = null,
        waitForNextCommandInSingleMode: Boolean = !continuous
    ) {
        if (items.isEmpty()) return
        if (continuous) {
            quizEngine.startContinuous(items)
        } else {
            quizEngine.startSingleQuiz(items.first(), waitForNextCommand = waitForNextCommandInSingleMode)
        }
        if (_surfaceMode.value != TeachingSurfaceMode.TEACHING_IN_APP && context != null) {
            showSystemOverlay(context)
        }
    }

    fun syncAudioToText(text: String) {
        val clean = text.trim()
        if (clean.isBlank()) return
        val prefs = runCatching { JarvisApp.instance.preferences }.getOrNull()
        val elevenKey = prefs?.elevenLabsApiKey?.trim().orEmpty()
        val elevenVoiceId = prefs?.elevenLabsVoiceId?.trim().orEmpty()
        if (elevenKey.isNotBlank()) {
            scope.launch {
                val aligned = ElevenLabsTtsClient.synthesizeWithTimestamps(
                    text = clean,
                    apiKey = elevenKey,
                    voiceId = elevenVoiceId
                )
                if (aligned != null) {
                    playElevenLabsAligned(clean, aligned)
                } else {
                    audioSyncEngine.startEstimatedTiming(clean)
                }
            }
        } else {
            audioSyncEngine.startEstimatedTiming(clean)
        }
    }

    private suspend fun speakAndSyncSegment(text: String, step: ExplanationStep?) {
        val clean = text.trim()
        if (clean.isBlank()) return
        val prefs = runCatching { JarvisApp.instance.preferences }.getOrNull()
        val elevenKey = prefs?.elevenLabsApiKey?.trim().orEmpty()
        val elevenVoiceId = prefs?.elevenLabsVoiceId?.trim().orEmpty()
        if (elevenKey.isNotBlank()) {
            val aligned = ElevenLabsTtsClient.synthesizeWithTimestamps(
                text = clean,
                apiKey = elevenKey,
                voiceId = elevenVoiceId
            )
            if (aligned != null) {
                playElevenLabsAligned(clean, aligned)
                val durationMs = (aligned.endTimesSec.lastOrNull()?.times(1000.0)?.toLong() ?: 1400L)
                    .coerceIn(700L, 12_000L)
                kotlinx.coroutines.delay(durationMs)
                return
            }
        }
        onSpeakStepRequest?.invoke(clean, step)
        audioSyncEngine.startEstimatedTiming(clean)
        val estimatedMs = ((clean.split(Regex("\\s+")).size * 380L)).coerceIn(1_100L, 8_000L)
        kotlinx.coroutines.delay(estimatedMs)
    }

    private fun playElevenLabsAligned(
        text: String,
        aligned: com.jarvis.assistant.audio.ElevenLabsAlignmentResult
    ) {
        val player = elevenLabsPlayer ?: AudioPlayer(
            onPlaybackStateChanged = {},
            onPlaybackAmplitude = {}
        ).also {
            it.start()
            elevenLabsPlayer = it
        }
        player.flush()
        player.enqueueAudio(aligned.audioBytes)
        player.notifyTurnComplete()
        audioSyncEngine.startFromElevenLabsAlignment(text, aligned)
    }

    fun stopAllWork() {
        quizEngine.stop()
        audioSyncEngine.stop()
        highlightEngine.clearAll()
        focusEngine.clearFocus()
        elevenLabsPlayer?.flush()
    }

    fun resolveRangesFromPhrases(
        fullText: String,
        entries: List<Triple<String, HighlightCategory, String>>
    ): List<HighlightRangeSpec> {
        val out = mutableListOf<HighlightRangeSpec>()
        entries.forEachIndexed { idx, (phrase, category, label) ->
            val range: TextRange? = HighlightEngine.findRangeForPhrase(fullText, phrase)
            if (range != null) {
                out += HighlightRangeSpec(
                    id = "range_$idx",
                    range = range,
                    category = category,
                    label = label
                )
            }
        }
        return out
    }
}
