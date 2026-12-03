package com.jarvis.assistant.automation.session

import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.audio.AudioFrequencyData
import com.jarvis.assistant.automation.knowledge.KnowledgeGraphManager
import com.jarvis.assistant.automation.knowledge.LivingOrbState
import com.jarvis.assistant.automation.state.CentralTaskStateManager
import com.jarvis.assistant.background.JarvisConversationService
import com.jarvis.assistant.background.VoiceSessionService
import com.jarvis.assistant.data.model.ConversationState
import com.jarvis.assistant.orb.LivingOrbCoordinator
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
 * Voice interaction states synchronized across main UI and floating overlay.
 */
enum class VoiceSessionState {
    IDLE,
    CONNECTING,
    LISTENING,
    ACKNOWLEDGING,
    THINKING,
    SPEAKING,
    PAUSED,
    ENDED
}

/**
 * Central state coordinator for voice sessions.
 * Synchronizes voice interaction states between MainActivity/HomeFragment,
 * Living Orb / Knowledge Graph, and FloatingVoiceController.
 */
object SessionStateManager {

    private val stateScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _voiceState = MutableStateFlow(VoiceSessionState.IDLE)
    val voiceState: StateFlow<VoiceSessionState> = _voiceState.asStateFlow()

    private val _livingOrbState = MutableStateFlow(LivingOrbState.IDLE)
    val livingOrbState: StateFlow<LivingOrbState> = _livingOrbState.asStateFlow()

    private val _orbStatusDetail = MutableStateFlow("")
    val orbStatusDetail: StateFlow<String> = _orbStatusDetail.asStateFlow()

    private val _isPaused = MutableStateFlow(false)
    val isPaused: StateFlow<Boolean> = _isPaused.asStateFlow()

    private val _audioLevel = MutableStateFlow(0f)
    val audioLevel: StateFlow<Float> = _audioLevel.asStateFlow()

    private val _audioFrequency = MutableStateFlow(AudioFrequencyData())
    val audioFrequency: StateFlow<AudioFrequencyData> = _audioFrequency.asStateFlow()

    private val _connectionStatus = MutableStateFlow("READY")
    val connectionStatus: StateFlow<String> = _connectionStatus.asStateFlow()

    @Volatile
    private var activeToolSubState: LivingOrbState? = null
    @Volatile
    private var interruptionHoldUntilMs: Long = 0L
    @Volatile
    private var errorHoldUntilMs: Long = 0L
    private var transientResetJob: Job? = null

    data class WakeUiEvent(
        val sessionId: String,
        val phrase: String,
        val timestampMs: Long = System.currentTimeMillis()
    )

    private val _lastWakeEvent = MutableStateFlow<WakeUiEvent?>(null)
    val lastWakeEvent: StateFlow<WakeUiEvent?> = _lastWakeEvent.asStateFlow()

    fun notifyWakeWordDetected(sessionId: String, phrase: String) {
        _lastWakeEvent.value = WakeUiEvent(sessionId = sessionId, phrase = phrase)
        _connectionStatus.value = "WAKE"
        _voiceState.value = VoiceSessionState.CONNECTING
        _isPaused.value = false
        clearTransientSubStates()
        applyLivingOrbState(LivingOrbState.LISTENING, "Wake phrase detected")
    }

    /**
     * Updates the current voice state and handles internal paused status.
     */
    fun updateState(state: VoiceSessionState) {
        _voiceState.value = state
        if (state == VoiceSessionState.PAUSED) {
            _isPaused.value = true
            clearTransientSubStates()
            applyLivingOrbState(LivingOrbState.PAUSED, "Microphone muted")
        } else {
            if (state != VoiceSessionState.IDLE && state != VoiceSessionState.ENDED) {
                _isPaused.value = false
            }
            val mapped = mapVoiceToLivingState(state)
            if (mapped != null) {
                applyLivingOrbState(mapped, _orbStatusDetail.value)
            }
        }
    }

    /**
     * Bridges raw ConversationState + mute flag to VoiceSessionState, LivingOrbState, and LivingOrbCoordinator.
     */
    fun syncFromService(
        convState: ConversationState,
        isMuted: Boolean,
        isSessionOn: Boolean,
        status: String,
        isStandby: Boolean = false,
        hasActiveTask: Boolean = CentralTaskStateManager.activeTask.value?.state?.isActiveWork == true,
        taskLabel: String = CentralTaskStateManager.activeTask.value?.command.orEmpty(),
        hasError: Boolean = false
    ) {
        _connectionStatus.value = status
        LivingOrbCoordinator.controller.syncVoiceAndServiceState(
            isSessionOn = isSessionOn,
            isMuted = isMuted,
            isStandby = isStandby,
            conversationState = convState,
            hasActiveTask = hasActiveTask,
            taskLabel = taskLabel,
            hasError = hasError
        )
        if (!isSessionOn) {
            _voiceState.value = VoiceSessionState.IDLE
            _isPaused.value = false
            clearTransientSubStates()
            if (System.currentTimeMillis() >= errorHoldUntilMs) {
                applyLivingOrbState(LivingOrbState.IDLE, "")
            }
            return
        }

        if (isMuted) {
            _voiceState.value = VoiceSessionState.PAUSED
            _isPaused.value = true
            clearTransientSubStates()
            applyLivingOrbState(LivingOrbState.PAUSED, "Microphone muted")
            return
        }

        _isPaused.value = false
        val nextVoiceState = when (convState) {
            ConversationState.LISTENING -> VoiceSessionState.LISTENING
            ConversationState.ACKNOWLEDGING -> VoiceSessionState.ACKNOWLEDGING
            ConversationState.THINKING -> VoiceSessionState.THINKING
            ConversationState.SPEAKING -> VoiceSessionState.SPEAKING
            ConversationState.IDLE -> if (status == "CONNECTING") VoiceSessionState.CONNECTING else VoiceSessionState.LISTENING
        }
        _voiceState.value = nextVoiceState

        val now = System.currentTimeMillis()
        if (now < interruptionHoldUntilMs && convState != ConversationState.SPEAKING) {
            return
        }
        if (now < errorHoldUntilMs && convState == ConversationState.IDLE) {
            return
        }

        val resolvedLiving = when {
            activeToolSubState == LivingOrbState.SEARCHING &&
                (nextVoiceState == VoiceSessionState.ACKNOWLEDGING || nextVoiceState == VoiceSessionState.THINKING || nextVoiceState == VoiceSessionState.CONNECTING || nextVoiceState == VoiceSessionState.LISTENING) -> {
                LivingOrbState.SEARCHING
            }
            nextVoiceState == VoiceSessionState.SPEAKING -> {
                activeToolSubState = null
                LivingOrbState.SPEAKING
            }
            nextVoiceState == VoiceSessionState.ACKNOWLEDGING || nextVoiceState == VoiceSessionState.THINKING -> LivingOrbState.PROCESSING
            nextVoiceState == VoiceSessionState.LISTENING -> {
                if (activeToolSubState == null) LivingOrbState.LISTENING else activeToolSubState!!
            }
            nextVoiceState == VoiceSessionState.CONNECTING -> LivingOrbState.PROCESSING
            nextVoiceState == VoiceSessionState.PAUSED -> LivingOrbState.PAUSED
            else -> LivingOrbState.IDLE
        }
        applyLivingOrbState(resolvedLiving, _orbStatusDetail.value)
    }

    fun notifyAcknowledging(detail: String = "Got it…") {
        _voiceState.value = VoiceSessionState.ACKNOWLEDGING
        applyLivingOrbState(LivingOrbState.PROCESSING, detail.take(56))
    }

    fun notifySearching(query: String) {
        val clean = query.trim().take(48)
        activeToolSubState = LivingOrbState.SEARCHING
        val detail = if (clean.isNotEmpty()) "Searching: $clean" else "Searching live web..."
        applyLivingOrbState(LivingOrbState.SEARCHING, detail)
    }

    fun notifyProcessingTool(toolDetail: String) {
        if (activeToolSubState != LivingOrbState.SEARCHING) {
            activeToolSubState = LivingOrbState.PROCESSING
        }
        applyLivingOrbState(activeToolSubState ?: LivingOrbState.PROCESSING, toolDetail.take(56))
    }

    fun clearToolSubState() {
        activeToolSubState = null
        val mapped = mapVoiceToLivingState(_voiceState.value) ?: LivingOrbState.IDLE
        applyLivingOrbState(mapped, "")
    }

    fun notifyInterrupted(reason: String = "Interrupted") {
        activeToolSubState = null
        val now = System.currentTimeMillis()
        interruptionHoldUntilMs = now + 680L
        errorHoldUntilMs = 0L
        applyLivingOrbState(LivingOrbState.INTERRUPTED, reason.take(48))
        KnowledgeGraphManager.onInterrupted(reason)
        LivingOrbCoordinator.controller.notifyBargeInInterrupt(reason)

        transientResetJob?.cancel()
        transientResetJob = stateScope.launch {
            delay(700L)
            if (_livingOrbState.value == LivingOrbState.INTERRUPTED) {
                val settled = mapVoiceToLivingState(_voiceState.value) ?: LivingOrbState.IDLE
                applyLivingOrbState(settled, "")
            }
        }
    }

    fun notifyError(message: String) {
        activeToolSubState = null
        errorHoldUntilMs = System.currentTimeMillis() + 3500L
        applyLivingOrbState(LivingOrbState.ERROR, message.take(64))

        transientResetJob?.cancel()
        transientResetJob = stateScope.launch {
            delay(3600L)
            if (_livingOrbState.value == LivingOrbState.ERROR) {
                val settled = mapVoiceToLivingState(_voiceState.value) ?: LivingOrbState.IDLE
                applyLivingOrbState(settled, "")
            }
        }
    }

    fun clearTransientErrorIfRecovered() {
        errorHoldUntilMs = 0L
        transientResetJob?.cancel()
        transientResetJob = null
        if (_livingOrbState.value == LivingOrbState.ERROR) {
            val settled = mapVoiceToLivingState(_voiceState.value) ?: LivingOrbState.IDLE
            applyLivingOrbState(settled, "")
        }
    }

    fun updateAudioLevel(level: Float) {
        _audioLevel.value = level.coerceIn(0f, 1f)
    }

    fun updateAudioFrequency(frequencyData: AudioFrequencyData) {
        _audioFrequency.value = frequencyData
        _audioLevel.value = frequencyData.amplitude.coerceIn(0f, 1f)
    }

    /**
     * Pause action: Mutes audio input stream and pauses audio playback
     * without severing the Gemini Live connection.
     */
    fun requestPause() {
        JarvisConversationService.setMicMuted(true)
        JarvisConversationService.interruptPlayback()
        updateState(VoiceSessionState.PAUSED)
    }

    /**
     * Resume action: Unmutes audio input stream and returns to LISTENING.
     */
    fun requestResume() {
        JarvisConversationService.setMicMuted(false)
        updateState(VoiceSessionState.LISTENING)
    }

    /**
     * Toggles Pause/Resume.
     * @return true if now paused, false if resumed.
     */
    fun togglePauseResume(): Boolean {
        if (_isPaused.value || _voiceState.value == VoiceSessionState.PAUSED) {
            requestResume()
            return false
        } else {
            requestPause()
            return true
        }
    }

    /**
     * Hang Up action: Cleanly closes the active voice session + floating overlays and drops into
     * silent offline wake-word standby mode ("Hey Jarvis") without leaving background controls alive.
     */
    fun requestHangUp() {
        CentralTaskStateManager.clearOnHangUp("Session ended by user")
        JarvisConversationService.hangUpToStandby(fromUserHangUp = true)
        try {
            VoiceSessionService.stopOnHangUp(JarvisApp.instance)
        } catch (_: Exception) {}
        clearTransientSubStates()
        updateState(VoiceSessionState.IDLE)
        _isPaused.value = false
    }

    private fun clearTransientSubStates() {
        activeToolSubState = null
        interruptionHoldUntilMs = 0L
        transientResetJob?.cancel()
        transientResetJob = null
    }

    internal fun resetForTests() {
        clearTransientSubStates()
        errorHoldUntilMs = 0L
        _connectionStatus.value = "READY"
        _voiceState.value = VoiceSessionState.IDLE
        _isPaused.value = false
        _audioLevel.value = 0f
        _audioFrequency.value = AudioFrequencyData()
        applyLivingOrbState(LivingOrbState.IDLE, "")
    }

    private fun mapVoiceToLivingState(state: VoiceSessionState): LivingOrbState? = when (state) {
        VoiceSessionState.IDLE, VoiceSessionState.ENDED -> LivingOrbState.IDLE
        VoiceSessionState.CONNECTING, VoiceSessionState.ACKNOWLEDGING, VoiceSessionState.THINKING -> LivingOrbState.PROCESSING
        VoiceSessionState.LISTENING -> LivingOrbState.LISTENING
        VoiceSessionState.SPEAKING -> LivingOrbState.SPEAKING
        VoiceSessionState.PAUSED -> LivingOrbState.PAUSED
    }

    private fun applyLivingOrbState(state: LivingOrbState, detail: String) {
        _livingOrbState.value = state
        _orbStatusDetail.value = detail
        KnowledgeGraphManager.setOrbState(state, detail)
    }
}
