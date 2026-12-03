package com.jarvis.assistant.background

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import androidx.core.app.NotificationCompat
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.audio.OfflineVoiceModelManager
import com.jarvis.assistant.audio.PcmWakeWordEngine
import com.jarvis.assistant.audio.VoiceActivityDetector
import com.jarvis.assistant.audio.VoskModelManager
import com.jarvis.assistant.audio.WakeWordMatcher
import org.json.JSONObject
import com.jarvis.assistant.audio.AudioPlayer
import com.jarvis.assistant.audio.AudioRecorder
import com.jarvis.assistant.data.model.ConversationState
import com.jarvis.assistant.network.GeminiLiveWebSocket
import com.jarvis.assistant.ui.home.MainActivity
import com.jarvis.assistant.util.PermissionHelper
import com.jarvis.assistant.util.PromptGenerator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import com.jarvis.assistant.offline.audio.streamClausesForTts
import com.jarvis.assistant.offline.audio.streamSentencesForTts
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CopyOnWriteArrayList
import java.util.Locale

data class JarvisLiveError(
    val title: String,
    val message: String,
    val errorCode: String,
    val actionText: String = "FIX IN SETTINGS"
)

/**
 * Owns the *entire* Jarvis conversation lifecycle: the microphone, the audio
 * player, the Gemini Live WebSocket, the 120-second inactivity timer, and the
 * wake-word standby listener.
 *
 * This intentionally does NOT live inside the Activity/ViewModel. When the
 * user removes the app from Recents (or the screen turns off), Android
 * destroys the Activity and its ViewModel - if the live session lived there,
 * the conversation would die with it. Because everything here is owned by a
 * foreground service instead, the mic stays on and Jarvis keeps talking
 * normally even with the app closed. The Activity/ViewModel only *observes*
 * this service's state through the companion StateFlows below; they never
 * own the audio pipeline.
 */
class JarvisConversationService : Service() {

    companion object {
        const val ACTION_START_CONVERSATION = "com.jarvis.assistant.START_CONVERSATION"
        const val ACTION_STOP_ALL = "com.jarvis.assistant.STOP_ALL"
        const val ACTION_ENTER_STANDBY = "com.jarvis.assistant.ENTER_STANDBY"
        const val ACTION_HANG_UP_TO_STANDBY = "com.jarvis.assistant.HANG_UP_TO_STANDBY"
        const val ACTION_TOGGLE_MIC = "com.jarvis.assistant.TOGGLE_MIC"
        const val ACTION_ELEVATE_SCREEN_SHARE = "com.jarvis.assistant.ELEVATE_SCREEN_SHARE"
        const val EXTRA_WAKE_TRIGGERED = "extra_wake_triggered"
        const val EXTRA_WAKE_SESSION_ID = "extra_wake_session_id"
        const val EXTRA_WAKE_PHRASE = "extra_wake_phrase"

        private const val CHANNEL_ID = "jarvis_conversation"
        private const val NOTIFICATION_ID = 41
        private const val INACTIVITY_TIMEOUT_MS = 30 * 60 * 1000L // 30 minutes before standby
        private const val STANDBY_COOLDOWN_MS = 2500L
        private const val SPEECH_END_SILENCE_MS = 480L
        private const val MAX_UTTERANCE_AUDIO_BUFFER_BYTES = 3_840_000 // ~120s @ 16kHz PCM16 mono
        private const val ECHO_DECAY_SPEAKER_MS = 650L
        private const val ECHO_DECAY_HEADSET_MS = 220L

        @Volatile private var activeInstance: JarvisConversationService? = null

        private val _isSessionOn = MutableStateFlow(false)
        val isSessionOn: StateFlow<Boolean> = _isSessionOn.asStateFlow()

        private val _isStandby = MutableStateFlow(false)
        val isStandby: StateFlow<Boolean> = _isStandby.asStateFlow()

        private val _liveError = MutableStateFlow<JarvisLiveError?>(null)
        val liveError: StateFlow<JarvisLiveError?> = _liveError.asStateFlow()

        fun clearLiveError() {
            _liveError.value = null
        }

        fun setLiveError(error: JarvisLiveError) {
            _liveError.value = error
        }

        private val _conversationState = MutableStateFlow(ConversationState.IDLE)
        val conversationState: StateFlow<ConversationState> = _conversationState.asStateFlow()

        private val _connectionStatus = MutableStateFlow("READY")
        val connectionStatus: StateFlow<String> = _connectionStatus.asStateFlow()

        private val _audioLevel = MutableStateFlow(0f)
        val audioLevel: StateFlow<Float> = _audioLevel.asStateFlow()

        private val _audioFrequency = MutableStateFlow(com.jarvis.assistant.audio.AudioFrequencyData())
        val audioFrequency: StateFlow<com.jarvis.assistant.audio.AudioFrequencyData> = _audioFrequency.asStateFlow()

        private val _liveUserTranscript = MutableStateFlow("")
        val liveUserTranscript: StateFlow<String> = _liveUserTranscript.asStateFlow()

        private val _liveAssistantResponse = MutableStateFlow("")
        val liveAssistantResponse: StateFlow<String> = _liveAssistantResponse.asStateFlow()

        private val _events = MutableSharedFlow<String>(extraBufferCapacity = 8)
        val events: SharedFlow<String> = _events.asSharedFlow()

        /** True once a wake word has just brought the conversation back, for a one-off UI toast. */
        private val _wakeEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
        val wakeEvents: SharedFlow<Unit> = _wakeEvents.asSharedFlow()

        private val _isMicMuted = MutableStateFlow(false)
        val isMicMuted: StateFlow<Boolean> = _isMicMuted.asStateFlow()

        fun setMicMuted(muted: Boolean) {
            _isMicMuted.value = muted
            activeInstance?.audioRecorder?.setMuted(muted)
            activeInstance?.preferences?.isMicMuted = muted
        }

        fun toggleMicMute(): Boolean {
            val newMuted = !_isMicMuted.value
            setMicMuted(newMuted)
            return newMuted
        }

        fun stopAll() {
            activeInstance?.fullStop()
        }

        fun hangUpToStandby(fromUserHangUp: Boolean = true) {
            val instance = activeInstance
            if (instance != null) {
                val action = Runnable { instance.enterStandby(announce = false, forceCloseAllOverlays = fromUserHangUp) }
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    action.run()
                } else {
                    Handler(Looper.getMainLooper()).post(action)
                }
            } else {
                _isSessionOn.value = false
                _conversationState.value = ConversationState.IDLE
                _connectionStatus.value = "READY"
                val ctx = com.jarvis.assistant.JarvisApp.instance.applicationContext
                if (com.jarvis.assistant.wake.WakeWordRuntimeController.isBackgroundMonitoringEnabled(ctx)) {
                    com.jarvis.assistant.wake.WakeWordRuntimeController.ensureBackgroundWakeWordRunning(
                        ctx,
                        reason = "hangup_no_active_instance"
                    )
                }
            }
        }

        fun restartWakeWordIfStandby() {
            val ctx = com.jarvis.assistant.JarvisApp.instance.applicationContext
            com.jarvis.assistant.wake.WakeWordRuntimeController.refreshStatus(ctx)
            val modelInstalled = com.jarvis.assistant.audio.OfflineVoiceModelManager.isModelDownloaded(ctx)
            val prefs = (ctx as? JarvisApp)?.preferences
            if (modelInstalled && prefs?.continueListeningWhenUiClosed == true) {
                prefs.wakeWordDesiredActive = true
            }
            if (!_isSessionOn.value &&
                modelInstalled &&
                com.jarvis.assistant.wake.WakeWordRuntimeController.isBackgroundMonitoringEnabled(ctx) &&
                PermissionHelper.hasRecordAudioPermission(ctx)
            ) {
                com.jarvis.assistant.wake.WakeWordRuntimeController.ensureBackgroundWakeWordRunning(
                    ctx,
                    reason = "model_updated_restart"
                )
            }
        }

        fun resumePausedTaskExplicitly(reason: String = "Explicit user command"): Boolean =
            activeInstance?.resumeNextPausedTaskFromStack(reason, explicitUserResume = true) == true

        fun updateVadConfig(sensitivityName: String) {
            activeInstance?.vad?.setSensitivity(sensitivityName)
        }

        fun speakNotification(message: String) {
            val clean = message.trim()
            if (clean.isBlank()) return
            _liveAssistantResponse.value = clean
            val activeTaskId = com.jarvis.assistant.automation.state.CentralTaskStateManager.activeTask.value?.taskId
                ?: "notify_${System.currentTimeMillis()}"
            com.jarvis.assistant.automation.voice.VoiceResponseManager.enqueue(
                taskId = activeTaskId,
                sessionId = "notify",
                text = clean,
                type = com.jarvis.assistant.automation.voice.VoiceResponseType.PROGRESS
            )
        }

        fun interruptPlayback() {
            activeInstance?.let { service ->
                if (_conversationState.value == ConversationState.SPEAKING) {
                    Log.i("JarvisService", "Manual interruption: stopping audio playback")
                    service.bargeInFlushInProgress = true
                    service.audioPlayer?.flush()
                    service.bargeInFlushInProgress = false
                    service.vad.resetPlaybackTracking()
                    com.jarvis.assistant.teaching.TeachingOverlayCoordinator.audioSyncEngine.stop()
                    service.setConversationState(ConversationState.LISTENING)
                }
            }
        }

        @Volatile
        private var pendingRestartRunnable: Runnable? = null
        private val mainRestartHandler by lazy { Handler(Looper.getMainLooper()) }

        fun restartSession(delayMs: Long = 0L) {
            activeInstance?.let { service ->
                pendingRestartRunnable?.let { mainRestartHandler.removeCallbacks(it) }
                val runnable = Runnable {
                    pendingRestartRunnable = null
                    if (_isSessionOn.value) {
                        service.stopActiveConversation()
                        service.beginActiveConversation()
                    }
                }
                pendingRestartRunnable = runnable
                if (delayMs > 0L) {
                    mainRestartHandler.postDelayed(runnable, delayMs)
                } else {
                    mainRestartHandler.post(runnable)
                }
            }
        }

        /**
         * Called when Accessibility is enabled live; clears any stopped automation state,
         * speaks Bengali confirmation aloud, and resumes pending/paused automation tasks.
         */
        fun notifyAccessibilityEnabledAndMaybeResume(): Boolean {
            val service = activeInstance ?: return false
            val hasPendingAuto = service.isAutonomousTaskRunning ||
                service.autonomousHardStop ||
                com.jarvis.assistant.automation.agent.AgentTaskEngine.hasPausedTasks() ||
                service.autonomousTaskGoal.isNotBlank()
            if (!hasPendingAuto) return false

            service.autonomousHardStop = false
            service.autonomousWaitingForUser = false
            service.consecutiveToolFailures = 0

            if (!service.preferences.isSilentExecutionMode) {
                speakNotification("অ্যাক্সেসিবিলিটি পারমিশন চালু হয়েছে, স্যার। আমি এখনি আগের কাজটি চালিয়ে যাচ্ছি।")
            }

            service.serviceScope.launch {
                delay(60L)
                if (!service.isAutonomousTaskRunning &&
                    com.jarvis.assistant.automation.agent.AgentTaskEngine.hasPausedTasks()
                ) {
                    service.resumeNextPausedTaskFromStack("Accessibility permission enabled")
                } else if (service.liveWebSocket?.isSessionReady() == true) {
                    val goal = service.autonomousTaskGoal.ifBlank { "previous user task" }
                    val observed = try {
                        com.jarvis.assistant.vision.VisualTaskOrchestrator.getInstance().inspectScreen(waitForContent = false)
                    } catch (_: Exception) {
                        ""
                    }
                    service.liveWebSocket?.sendClientContent(
                        "ACCESSIBILITY PERMISSION IS NOW ENABLED. Resume and complete the waiting task '$goal' immediately from the current screen. " +
                            "Observed screen: ${observed.take(3500)}"
                    )
                }
            }
            return true
        }

        val isScreenSharing: StateFlow<Boolean> = com.jarvis.assistant.vision.ScreenCaptureManager.getInstance().isSharing

        fun ensureElevatedScreenShareForeground(context: Context): Boolean {
            val appCtx = context.applicationContext
            if (activeInstance == null) {
                runCatching {
                    val intent = Intent(appCtx, JarvisConversationService::class.java).apply {
                        action = ACTION_ELEVATE_SCREEN_SHARE
                    }
                    androidx.core.content.ContextCompat.startForegroundService(appCtx, intent)
                }
                val deadline = System.currentTimeMillis() + 600L
                while (activeInstance == null && System.currentTimeMillis() < deadline) {
                    try { Thread.sleep(25L) } catch (_: Exception) { break }
                }
            }
            return activeInstance?.elevateToMediaProjection() == true
        }

        fun elevateToMediaProjection(): Boolean {
            return activeInstance?.elevateToMediaProjection() == true
        }

        fun demoteFromMediaProjection() {
            activeInstance?.demoteFromMediaProjection()
        }

        fun startScreenCapture(projection: android.media.projection.MediaProjection, metrics: android.util.DisplayMetrics): Boolean {
            val instance = activeInstance ?: run {
                projection.stop()
                return false
            }
            if (!_isSessionOn.value) {
                projection.stop()
                return false
            }
            val captureManager = com.jarvis.assistant.vision.ScreenCaptureManager.getInstance()
            if (captureManager.isScreenShareActive()) {
                captureManager.onStoppedListener = null
                captureManager.stopCapture()
            }
            captureManager.onStoppedListener = {
                activeInstance?.demoteFromMediaProjection()
            }
            return captureManager.startCapture(projection, metrics) { jpegBytes ->
                val frameInstance = activeInstance ?: return@startCapture
                if (frameInstance.canSendVideoFrame()) {
                    frameInstance.liveWebSocket?.sendMediaChunk(jpegBytes)
                }
            }
        }

        private fun liveWebSocketReady(instance: JarvisConversationService): Boolean =
            _isSessionOn.value && instance.liveWebSocket?.isSessionReady() == true

        fun sendImmediateVideoFrame(jpegBytes: ByteArray, forceImmediate: Boolean = false) {
            val instance = activeInstance ?: return
            val ws = instance.liveWebSocket ?: return
            // Screen imagery is opt-in. Gemini Live accepts concurrent real-time modalities,
            // including while a response or tool action is in progress.
            if (!com.jarvis.assistant.vision.ScreenCaptureManager.getInstance().isSharing.value ||
                !ws.isSessionReady() || jpegBytes.isEmpty()) return
            ws.sendMediaChunk(jpegBytes, forceImmediate = forceImmediate)
        }

        fun stopScreenCapture() {
            com.jarvis.assistant.teaching.TeachingOverlayCoordinator.stopAllWork()
            com.jarvis.assistant.teaching.TeachingOverlayCoordinator.hideSystemOverlay()
            com.jarvis.assistant.vision.ScreenCaptureManager.getInstance().stopCapture()
            activeInstance?.demoteFromMediaProjection()
        }

        /** True while a foreground instance of this service exists in any mode. */
        fun isServiceRunning(): Boolean = activeInstance != null

        internal fun shouldShowFloatingTaskOverlay(
            appForeground: Boolean,
            sessionOn: Boolean,
            isTaskOverlayEnabled: Boolean,
            taskOverlayMode: String,
            hasRunningTask: Boolean
        ): Boolean {
            if (appForeground || !isTaskOverlayEnabled) return false
            if (hasRunningTask) return true
            return sessionOn && taskOverlayMode == "always"
        }

        fun refreshOverlayAvatar() {
            val instance = activeInstance ?: return
            val action = Runnable {
                val overlay = instance.taskProgressOverlay ?: return@Runnable
                overlay.reloadAvatar()
                val prefs = (instance.application as JarvisApp).preferences
                val appForeground = JarvisApp.isAppForeground.value
                val snap = com.jarvis.assistant.automation.agent.AgentTaskEngine.taskState.value
                val hasRunningTask = snap != null && snap.currentStatus !in setOf("COMPLETED", "FAILED", "CANCELLED")
                val showOverlay = shouldShowFloatingTaskOverlay(
                    appForeground = appForeground,
                    sessionOn = _isSessionOn.value,
                    isTaskOverlayEnabled = prefs.isTaskOverlayEnabled,
                    taskOverlayMode = prefs.taskOverlayMode,
                    hasRunningTask = hasRunningTask
                )
                overlay.update(if (showOverlay && hasRunningTask) snap else null, showOverlay)
            }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                action.run()
            } else {
                Handler(Looper.getMainLooper()).post(action)
            }
        }

        @Volatile
        private var pendingQueuedTextTurn: Pair<String, String>? = null

        fun sendTextMessage(text: String) {
            val rawClean = text.trim()
            if (rawClean.isEmpty()) return
            val repo = JarvisApp.instance.chatRepository
            val instance = activeInstance
            if (instance == null) {
                val turnId = repo.addTurn(
                    userText = rawClean,
                    jarvisText = "",
                    source = com.jarvis.assistant.data.model.ChatTurn.SOURCE_TEXT
                )
                pendingQueuedTextTurn = rawClean to turnId
                return
            }
            if (instance.currentTurnUserText.isNotEmpty() || instance.currentTurnAssistantText.isNotEmpty()) {
                instance.commitPendingVoiceTurnAndResetId()
                instance.currentTurnUserText.clear()
                instance.currentTurnAssistantText.clear()
            }
            instance.currentTurnSource = com.jarvis.assistant.data.model.ChatTurn.SOURCE_TEXT
            instance.currentTurnUserText.append(rawClean)
            _liveUserTranscript.value = rawClean
            _liveAssistantResponse.value = ""
            val turnId = repo.upsertVoiceTurn(
                turnId = null,
                userText = rawClean,
                jarvisText = "",
                source = com.jarvis.assistant.data.model.ChatTurn.SOURCE_TEXT,
                sessionId = instance.currentUtteranceSessionId
            )
            instance.currentVoiceTurnId = turnId
            val socket = instance.liveWebSocket
            val routeOffline = com.jarvis.assistant.offline.OfflineBrainRouter.shouldRouteToOffline(instance.applicationContext)
            val brainStatus = com.jarvis.assistant.offline.OfflineBrainRouter.brainStatus.value
            val isOfflineNetwork = !brainStatus.isNetworkAvailable &&
                brainStatus.routingMode != com.jarvis.assistant.offline.AiRoutingMode.FORCE_ONLINE &&
                com.jarvis.assistant.offline.llm.OfflineLlmManager.isModelAvailable(instance.applicationContext)
            if (routeOffline || isOfflineNetwork) {
                instance.runOfflineVoiceTurn(pcmAudioBytes = null, explicitTextPrompt = rawClean)
            } else if (socket != null && socket.isSessionReady()) {
                socket.sendClientContent(rawClean)
            } else {
                pendingQueuedTextTurn = rawClean to turnId
                com.jarvis.assistant.offline.OfflineBrainRouter.enqueueUnansweredPrompt(
                    promptText = rawClean,
                    screenShareWasActive = com.jarvis.assistant.vision.ScreenCaptureManager.getInstance().isSharing.value
                )
                instance.serviceScope.launch {
                    delay(4_500L)
                    val stillPending = pendingQueuedTextTurn?.second == turnId
                    val stillNotReady = instance.liveWebSocket?.isSessionReady() != true
                    if (stillPending && stillNotReady &&
                        com.jarvis.assistant.offline.OfflineBrainRouter.getRoutingMode(instance.applicationContext) != com.jarvis.assistant.offline.AiRoutingMode.FORCE_ONLINE &&
                        com.jarvis.assistant.offline.llm.OfflineLlmManager.isModelAvailable(instance.applicationContext)
                    ) {
                        pendingQueuedTextTurn = null
                        instance.runOfflineVoiceTurn(pcmAudioBytes = null, explicitTextPrompt = rawClean)
                    }
                }
            }
        }

        fun cancelActiveTaskFromOverlay() {
            val service = activeInstance
            if (service != null) {
                service.cancelCurrentTaskAndResumeStackIfAny(clearAll = true)
                service.announce("Automation stopped.")
            } else {
                com.jarvis.assistant.automation.agent.AgentTaskEngine.requestCancellation()
                com.jarvis.assistant.automation.agent.AgentTaskEngine.clearPausedTaskStack()
                com.jarvis.assistant.automation.agent.SerializedActionExecutor.cancelAllPendingActions()
            }
        }

        fun getSystemEdgeLightingOverlay(): com.jarvis.assistant.ui.agent.SystemEdgeLightingOverlay? =
            activeInstance?.systemEdgeLightingOverlay
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var taskProgressOverlay: com.jarvis.assistant.ui.agent.TaskProgressOverlay? = null
    private var taskProgressOverlayJob: Job? = null
    private var systemEdgeLightingOverlay: com.jarvis.assistant.ui.agent.SystemEdgeLightingOverlay? = null
    private var edgeLightingSyncJob: Job? = null
    private var sessionStateSyncJob: Job? = null
    private var overlayPermissionWarningTaskId: String? = null
    private val preferences by lazy { (applicationContext as JarvisApp).preferences }

    // --- Active-conversation components ---
    private var audioRecorder: AudioRecorder? = null
    private var audioPlayer: AudioPlayer? = null
    private var liveWebSocket: GeminiLiveWebSocket? = null
    private var inactivityJob: Job? = null
    private val currentTurnAssistantText = StringBuilder()
    private val currentTurnUserText = StringBuilder()
    private var lastUserSpeechDetectedTime = 0L
    private var lastPlaybackEndTime = 0L
    private var hasSpeechInCurrentUtterance = false
    private var hasSignalledUtteranceEnd = false
    private var consecutiveVoicedFrames = 0
    private var totalVoicedFramesInCurrentUtterance = 0
    private var ambientNoiseFloor = 0.03f
    private var thinkingTimeoutJob: Job? = null
    private var acknowledgeToThinkingJob: Job? = null
    private var calmThinkingJob: Job? = null
    private var networkObserverJob: Job? = null
    private var userTranscriptPersistJob: Job? = null
    private var offlineQueueReplayJob: Job? = null
    private val voiceTurnPersistMutex = Mutex()
    private var isPendingBackgroundTransition = false
    private val vad = VoiceActivityDetector(
        minThreshold = 0.045f,
        startFrames = 3,
        silenceHangoverMs = 520L,
        postPlaybackDecayMs = 380L
    )
    private val calmStatusPolicy = com.jarvis.assistant.audio.CalmStatusPolicy()
    private val commandDeduplicator = com.jarvis.assistant.automation.voice.CommandDeduplicator()
    @Volatile
    private var currentUtteranceSessionId: String = "session_${System.currentTimeMillis()}"
    @Volatile
    private var lastCompletedTaskId: String? = null
    @Volatile
    private var currentAutonomousCentralTaskId: String? = null
    @Volatile
    private var cachedSystemPrompt: String? = null
    @Volatile
    private var promptPreloadDeferred: kotlinx.coroutines.CompletableDeferred<String>? = null
    @Volatile
    private var bargeInFlushInProgress = false
    @Volatile
    private var suppressAudioUntilTurnComplete = false
    @Volatile
    private var isExecutingTool = false
    @Volatile
    private var audioChunksReceivedInTurn = 0
    private val currentUtteranceAudioStream = java.io.ByteArrayOutputStream()
    @Volatile
    private var isCurrentTurnOwnerVoiceVerified = false
    @Volatile
    private var lastOwnerVerifiedTimestamp = 0L
    private val preSpeechRingBuffer = java.util.ArrayDeque<ByteArray>(12)
    private val preConnectAudioQueue = java.util.concurrent.ConcurrentLinkedQueue<ByteArray>()
    private val preConnectAudioQueueCap = 600
    @Volatile
    private var lastUiAudioEmitMs = 0L
    @Volatile
    private var activeReplayingOfflineQueueId: String? = null
    @Volatile
    private var hasExecutedVisualMarkToolInCurrentTurn = false
    @Volatile
    private var lastDictationSentText: String = ""
    @Volatile
    private var lastDictationSentAtMs: Long = 0L
    @Volatile
    private var lastCompletedTaskSummary: String? = null
    @Volatile private var lastVerifiedCompletionAt = 0L
    @Volatile
    private var lastOpenedWebUrl: String? = null
    @Volatile
    private var lastOpenedWebTime: Long = 0L

    // Autonomous Multi-Step Chaining Engine
    @Volatile
    private var isAutonomousTaskRunning = false
    @Volatile
    private var autonomousTaskGoal = ""
    @Volatile
    private var autonomousTaskStartedAtMs = 0L
    @Volatile
    private var lastRecentUserUtterance = ""
    @Volatile
    private var lastRecentUserUtteranceTimeMs = 0L
    @Volatile
    private var confirmedNewVadUtteranceSinceTaskStart = false
    private val userSpeechBargeInGeneration = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile
    private var bulkEndOfListVerified = false
    @Volatile
    private var bulkNoProgressScrollCount = 0
    private var lastBulkScreenSignature: com.jarvis.assistant.automation.agent.ScreenSignature? = null
    @Volatile
    private var autonomousStepCount = 0
    @Volatile
    private var autonomousContinuationAttempts = 0
    @Volatile
    private var autonomousWaitingForUser = false
    @Volatile
    private var autoResumeAwaitingResponse = false
    @Volatile
    private var isAutonomousContinuationTurn = false
    private val autonomousAudioLock = Any()
    private val autonomousAudioBuffer = mutableListOf<ByteArray>()
    private var autonomousAudioBufferBytes = 0
    private val autonomousSpokenFingerprints = mutableListOf<String>()
    private var autonomousSpokenUpdateCount = 0
    @Volatile
    private var lastResponseTimedOut = false
    @Volatile
    private var isGoogleFlowCreationTask = false
    @Volatile
    private var flowPromptVerified = false
    @Volatile
    private var flowGenerationVerified = false
    @Volatile
    private var lastVerifiedFlowPrompt = ""
    private var autonomousLoopJob: Job? = null
    private val MAX_AUTONOMOUS_STEPS = 45
    // Mic voice-activity tuning. Raised so room noise no longer flips LISTENING/THINKING when nobody speaks.
    private val VAD_MIN_THRESHOLD = 0.05f
    private val VAD_NOISE_MULTIPLIER = 2.0f
    private val VAD_START_FRAMES = 5
    private val VAD_MIN_UTTERANCE_FRAMES = 7
    // Loop guard: once tripped, ALL automation tools are refused until the user speaks again.
    @Volatile
    private var autonomousHardStop = false
    @Volatile
    private var consecutiveToolFailures = 0
    private val MAX_CONSECUTIVE_FAILURES = 4
    private var lastToolSignature = ""
    private var sameToolRepeatCount = 0
    @Volatile
    private var stopHandledInCurrentTurn = false
    @Volatile
    private var stopAllHandledInCurrentTurn = false
    @Volatile
    private var goToBackgroundRefusalCountInTurn = 0
    private val toolExecutionMutex = Mutex()
    private val activeExecutingToolCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val activeToolJobs = CopyOnWriteArrayList<Job>()
    private var activeToolJob: Job? = null
    @Volatile
    private var hasExecutedActionToolInCurrentTurn = false
    @Volatile
    private var currentVoiceTurnId: String? = null
    @Volatile
    private var currentTurnSource: String = com.jarvis.assistant.data.model.ChatTurn.SOURCE_VOICE
    @Volatile
    private var lastAssistantTranscriptPersistMs: Long = 0L
    @Volatile
    private var lastMilestoneSpokenAtMs: Long = 0L
    @Volatile
    private var lastMilestoneSpokenStep: Int = 0
    private val milestoneCompletedSteps = mutableListOf<String>()
    private var suppressAudioResetJob: Job? = null
    private var offlineTurnJob: Job? = null
    @Volatile
    private var pendingWakeCommandAfterStart: String? = null
    private val offlineToolCompletions = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.CompletableDeferred<JSONObject>>()
    private var duckFocusWatchdogJob: Job? = null
    @Volatile
    private var lastSpeechEndTimestampMs: Long = 0L
    @Volatile
    private var loggedLatencyForCurrentTurn: Boolean = false
    @Volatile
    private var thinkingPhaseStartMs: Long = 0L
    @Volatile
    private var firstThoughtAtMs: Long = 0L
    @Volatile
    private var thinkingTokensSeenInTurn: Int = 0
    @Volatile
    private var lastThinkingTurnSummaryLogged: Boolean = false
    @Volatile
    private var activeThinkingModelConfig: String = ""
    @Volatile
    private var vadMediaDuckFocusHeld: Boolean = false
    @Volatile
    private var earlyOwnerVerifyAttemptedForTurn: Boolean = false
    private val activeTtsQueueDepth = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile
    private var pendingTurnAudioPcmBytes: ByteArray? = null
    @Volatile
    private var pendingTurnAudioSessionId: String = ""

    private fun adaptiveSpeechEndSilenceMs(voicedFrames: Int): Long {
        // 20ms per frame: <0.9s -> 480ms, 0.9s..2.8s -> 780ms, >2.8s long turns -> 1150ms
        return when {
            voicedFrames >= 140 -> 1_150L
            voicedFrames >= 45 -> 780L
            else -> SPEECH_END_SILENCE_MS
        }
    }

    private fun saveAndLogVoiceInputWithClip(
        transcript: String,
        source: String,
        taskName: String,
        pcmBytesSnapshot: ByteArray?,
        sessionId: String
    ) {
        val cleanTranscript = transcript.trim()
        val hasAudio = pcmBytesSnapshot != null &&
            pcmBytesSnapshot.size >= com.jarvis.assistant.diagnostics.VoiceTurnAudioStore.MIN_VALID_PCM_BYTES
        if (cleanTranscript.isBlank() && !hasAudio) return
        val retentionDays = preferences.voiceDiagRetentionDays
        serviceScope.launch(Dispatchers.IO) {
            val clip = if (hasAudio) {
                com.jarvis.assistant.diagnostics.VoiceTurnAudioStore.saveTurnPcmAsWav(
                    context = applicationContext,
                    pcmBytes = pcmBytesSnapshot!!,
                    turnSessionId = sessionId,
                    retentionDays = retentionDays
                )
            } else {
                null
            }
            com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logVoiceInput(
                transcript = cleanTranscript,
                source = source,
                taskName = taskName,
                audioFilePath = clip?.audioFilePath.orEmpty(),
                audioDurationMs = clip?.durationMs ?: 0L,
                turnSessionId = sessionId
            )
        }
    }

    private fun describeStepForMilestone(toolName: String, targetDetail: String?): String {
        val cleanTarget = targetDetail.orEmpty().trim().take(28)
        return when (toolName) {
            "open_app" -> if (cleanTarget.isNotBlank()) "$cleanTarget ওপেন করছি" else "অ্যাপ ওপেন করছি"
            "open_website", "search_in_chrome" -> if (cleanTarget.isNotBlank()) "$cleanTarget খুলছি" else "ওয়েবসাইট খুলছি"
            "type_text" -> "টেক্সট লিখছি"
            "click_ui_element" -> if (cleanTarget.isNotBlank()) "'$cleanTarget' সিলেক্ট করছি" else "অপশন সিলেক্ট করছি"
            "scroll_screen" -> "স্ক্রিন স্ক্রল করছি"
            "inspect_screen" -> "স্ক্রিন চেক করছি"
            "multi_touch_gesture" -> "অ্যাকশন চালাচ্ছি"
            "press_key" -> "নেভিগেট করছি"
            else -> if (cleanTarget.isNotBlank()) cleanTarget else "কাজ এগোচ্ছি"
        }
    }

    private fun maybeSpeakMilestone(stepCount: Int, toolName: String, targetDetail: String? = null) {
        val label = describeStepForMilestone(toolName, targetDetail)
        synchronized(milestoneCompletedSteps) {
            if (milestoneCompletedSteps.lastOrNull() != label) {
                milestoneCompletedSteps.add(label)
                if (milestoneCompletedSteps.size > 6) {
                    milestoneCompletedSteps.removeAt(0)
                }
            }
        }
        if (preferences.isSilentExecutionMode) return
        val stepByStep = preferences.isStepByStepStatusEnabled
        val now = System.currentTimeMillis()
        if (!stepByStep) {
            // Stay completely quiet for first 3 steps so rapid 3-5 step bursts finish fast
            if (stepCount < 4) return
            val stepsSinceLast = stepCount - lastMilestoneSpokenStep
            val elapsedSinceLast = now - lastMilestoneSpokenAtMs
            if (stepsSinceLast < 4 && (stepsSinceLast < 3 || elapsedSinceLast < 8_500L)) return
        }

        lastMilestoneSpokenStep = stepCount
        lastMilestoneSpokenAtMs = now
        val doneSummary = synchronized(milestoneCompletedSteps) {
            milestoneCompletedSteps.takeLast(2).distinct().joinToString(" আর ")
        }.ifBlank { label }
        val nextHint = when (toolName) {
            "open_app" -> "ভেতরের অপশনে যাচ্ছি"
            "click_ui_element" -> "পরের স্ক্রিনে এগোচ্ছি"
            "scroll_screen" -> "সঠিক আইটেমটি খুঁজছি"
            "type_text" -> "পরের ধাপটা যাচাই করছি"
            else -> "পরের অংশে এগোচ্ছি"
        }
        val statusPhrase = if (stepByStep) {
            "$label, এখন $nextHint।"
        } else {
            "$doneSummary সেরে এখন $nextHint।"
        }
        com.jarvis.assistant.automation.voice.VoiceResponseManager.enqueue(
            taskId = currentAutonomousCentralTaskId ?: "milestone_$stepCount",
            sessionId = currentUtteranceSessionId,
            text = statusPhrase,
            type = com.jarvis.assistant.automation.voice.VoiceResponseType.PROGRESS,
            silentMode = false
        )
    }

    // Multi-key auto-failover + recovery state
    private val keyRotationLock = Any()
    @Volatile
    private var isRotatingApiKey = false
    @Volatile
    private var preserveTaskOnNextConnect = false
    @Volatile
    private var lastKeyRotationTimeMs = 0L
    private var keyRecoveryJob: Job? = null
    private val keyProbeHttpClient by lazy {
        com.jarvis.assistant.network.HttpClientProvider.newBuilder()
            .connectTimeout(4, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(4, java.util.concurrent.TimeUnit.SECONDS)
            .build()
    }

    // External loudspeaker media detection (e.g. YouTube video playing nearby)
    private val audioManager by lazy {
        getSystemService(Context.AUDIO_SERVICE) as AudioManager
    }
    @Volatile
    private var cachedExternalMediaPlaying = false
    @Volatile
    private var lastExternalMediaCheckAt = 0L

    private val mediaClassTutor = com.jarvis.assistant.audio.MediaClassTutorState()

    private fun maybePauseMediaForVideoQuestion(utterance: String) {
        val sharingNow = com.jarvis.assistant.vision.ScreenCaptureManager.getInstance().isSharing.value
        val externalMediaNow = isExternalMediaPlayingNow()
        if (mediaClassTutor.shouldAutoPauseForQuestion(sharingNow, externalMediaNow, utterance)) {
            val paused = com.jarvis.assistant.automation.youtube.YouTubeController.sendMediaKey(
                applicationContext,
                "pause"
            )
            if (paused) {
                mediaClassTutor.markMediaPausedForQuestion()
                Log.i("JarvisService", "ClassTutor: auto-paused external video while answering screen question")
            }
        }
    }

    private fun maybeResumeClassMediaAfterSpeech() {
        val assistantStillActive = (audioPlayer?.isPlaying() == true) ||
            (tts?.isSpeaking == true) ||
            com.jarvis.assistant.automation.voice.VoiceResponseManager.isTtsSpeaking.value ||
            activeTtsQueueDepth.get() > 0
        if (mediaClassTutor.consumePendingResumeIfFinished(assistantStillActive)) {
            if (_isSessionOn.value) {
                com.jarvis.assistant.automation.youtube.YouTubeController.sendMediaKey(
                    applicationContext,
                    "play"
                )
                Log.i("JarvisService", "ClassTutor: auto-resumed video playback after finishing explanation")
            }
        }
    }

    private fun isExternalMediaPlayingNow(): Boolean {
        val now = System.currentTimeMillis()
        if (now - lastExternalMediaCheckAt < 180L) return cachedExternalMediaPlaying
        lastExternalMediaCheckAt = now
        val assistantSpeaking = (audioPlayer?.isPlaying() == true) ||
            (tts?.isSpeaking == true) ||
            (_conversationState.value == ConversationState.SPEAKING) ||
            (lastPlaybackEndTime > 0L && (now - lastPlaybackEndTime < ECHO_DECAY_SPEAKER_MS))
        val hasActiveMediaUsage = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                audioManager.activePlaybackConfigurations.any { cfg ->
                    val usage = cfg.audioAttributes.usage
                    usage == AudioAttributes.USAGE_MEDIA || usage == AudioAttributes.USAGE_GAME
                }
            } catch (_: Exception) {
                false
            }
        } else false
        cachedExternalMediaPlaying = !assistantSpeaking && try {
            audioManager.isMusicActive || hasActiveMediaUsage
        } catch (_: Exception) {
            hasActiveMediaUsage
        }
        return cachedExternalMediaPlaying
    }

    private fun isInstagramBulkTask(): Boolean {
        val goal = autonomousTaskGoal.lowercase(Locale.ROOT)
        return com.jarvis.assistant.automation.agent.TaskGoal.fromUserUtterance(goal).isBulkAction &&
            goal.contains("instagram") &&
            (goal.contains("like") || goal.contains("liked") || goal.contains("reel"))
    }

    private fun automationToolTimeoutMs(toolName: String = ""): Long {
        val goal = autonomousTaskGoal.ifBlank { currentTurnUserText.toString() }.lowercase(Locale.ROOT)
        val bulk = com.jarvis.assistant.automation.agent.TaskGoal.fromUserUtterance(goal).isBulkAction
        return when {
            toolName == "download_and_install_apk" -> 60_000L
            bulk && goal.contains("instagram") -> 480_000L
            goal.contains("spotify") && listOf("play", "bajao", "chalao").any(goal::contains) -> 120_000L
            else -> 25_000L
        }
    }

    private fun autonomousTaskStepLimit(): Int = if (isInstagramBulkTask()) 400 else MAX_AUTONOMOUS_STEPS

    private fun resetAutomationLoopState(clearGoal: Boolean) {
        autonomousHardStop = false
        autonomousWaitingForUser = false
        autonomousContinuationAttempts = 0
        consecutiveToolFailures = 0
        sameToolRepeatCount = 0
        lastToolSignature = ""
        bulkEndOfListVerified = false
        bulkNoProgressScrollCount = 0
        lastBulkScreenSignature = null
        isGoogleFlowCreationTask = false
        flowPromptVerified = false
        flowGenerationVerified = false
        lastVerifiedFlowPrompt = ""
        lastOpenedWebUrl = ""
        lastOpenedWebTime = 0L
        lastMilestoneSpokenStep = 0
        lastMilestoneSpokenAtMs = 0L
        synchronized(milestoneCompletedSteps) { milestoneCompletedSteps.clear() }
        com.jarvis.assistant.vision.VisualTaskOrchestrator.getInstance().resetSessionTracking()
        if (clearGoal) {
            autonomousTaskGoal = ""
        }
    }

    private fun hasFollowUpWorkInGoal(goal: String): Boolean =
        com.jarvis.assistant.automation.agent.AutonomousTaskCoordinator.hasFollowUpWorkInGoal(goal)

    private fun expectedPackageForTask(goal: String): String? =
        com.jarvis.assistant.automation.agent.AutonomousTaskCoordinator.expectedPackageForTask(goal)

    private fun isExplicitContinuationUtterance(text: String): Boolean {
        val clean = text.lowercase(Locale.ROOT).replace(Regex("[^\\p{L}\\p{N} ]+"), " ")
            .replace(Regex("\\s+"), " ").trim()
        if (clean in setOf(
                "yes", "yeah", "yep", "haan", "han", "ok", "okay", "theek hai", "continue", "resume", "go on",
                "হ্যাঁ", "হুম", "ঠিক আছে", "আচ্ছা", "জি", "হুঁ", "চালিয়ে যাও", "চালিয়ে যাও"
            )
        ) {
            return true
        }
        val hasContinuation = listOf(
            "continue", "resume", "go on", "keep going", "aage badho", "aage karo",
            "আগের কাজ", "কমপ্লিট করো", "বাকিটা করো", "চালিয়ে যাও", "চালিয়ে যাও",
            "আগেরটা করো", "শেষ করো", "বাকিটা", "কমপ্লিট"
        ).any { containsPhrase(clean, it) }
        val startsNewTask = listOf("open", "search", "send", "play", "unlike", "delete", "call", "message", "type", "খোলো", "চালু করো")
            .any { containsPhrase(clean, it) }
        return hasContinuation && !startsNewTask
    }

    private fun hasDeicticHereCue(goal: String, utterance: String): Boolean {
        val combined = "$goal $utterance".lowercase(Locale.ROOT)
        return listOf(
            "এখানে", "এইখানে", "এটাতে", "এই বক্সে", "এখানে টাইপ", "এইখানে লেখো",
            "yahan", "idhar", "right here", "type here", "write here", "current screen",
            "this box", "this field", "active field"
        ).any(combined::contains)
    }

    private fun commitPendingVoiceTurnAndResetId() {
        userTranscriptPersistJob?.cancel()
        userTranscriptPersistJob = null
        val ownerAllowed = !preferences.isOwnerVoiceEnabled ||
            !preferences.hasOwnerVoiceProfile() ||
            isCurrentTurnOwnerVoiceVerified
        if (ownerAllowed) {
            val u = currentTurnUserText.toString().trim()
            val a = currentTurnAssistantText.toString().trim()
            if (u.isNotEmpty() || a.isNotEmpty()) {
                (application as? JarvisApp)?.chatRepository?.upsertVoiceTurn(
                    turnId = currentVoiceTurnId,
                    userText = u,
                    jarvisText = a,
                    source = currentTurnSource,
                    sessionId = currentUtteranceSessionId
                )
            }
        }
        currentVoiceTurnId = null
        currentTurnSource = com.jarvis.assistant.data.model.ChatTurn.SOURCE_VOICE
    }

    /**
     * Do not block an authorized task merely because the model gave a milestone update or phrased something conversationally.
     * Only true authentication blockers (OTP, Passwords, PINs) require pausing the autonomous loop for user input.
     */
    private fun assistantNeedsUserDecision(response: String): Boolean {
        val text = response.lowercase(Locale.ROOT)
        return listOf(
            "enter otp", "enter the otp", "verification code", "sms code", "one time password",
            "enter password", "enter your password", "provide your password", "account pin",
            "otp verification", "otp code", "otp bata", "otp bolun"
        ).any(text::contains)
    }

    private fun isUnfulfilledActionPromise(assistantTextLower: String): Boolean {
        val normalized = assistantTextLower.trim()
        if (normalized.isBlank() || normalized.contains('?')) return false
        val hasRefusalOrBlocker = listOf(
            "can't", "cannot", "couldn't", "unable to", "not possible", "don't have",
            "পারছি না", "সম্ভব না", "হবে না", "করতে পারব না", "অনুমতি নেই", "permission",
            "otp", "password", "pin"
        ).any(normalized::contains)
        if (hasRefusalOrBlocker) return false
        return listOf(
            "করতেছি", "করছি", "খুলছি", "খুলতেছি", "বন্ধ করছি", "চালু করছি",
            "চেক করছি", "দেখছি", "দিচ্ছি", "সার্চ করছি", "পাঠাচ্ছি", "লিখছি",
            "ক্লোজ করছি", "মিনিমাইজ করছি",
            "opening ", "closing ", "searching ", "turning on", "turning off",
            "checking ", "minimizing ", "sending ", "typing ",
            "i'll ", "i will ", "let me "
        ).any(normalized::contains)
    }

    /** Keeps automatic task narration useful and prevents duplicate spoken blockers/statuses. */
    private fun rememberAutonomousSpokenUpdate(text: String) {
        val fingerprint = autonomousSpeechFingerprint(text)
        if (fingerprint.isBlank()) return
        synchronized(autonomousSpokenFingerprints) {
            if (autonomousSpokenFingerprints.none { areSimilarAutonomousUpdates(it, fingerprint) }) {
                autonomousSpokenFingerprints += fingerprint
                if (autonomousSpokenFingerprints.size > 8) autonomousSpokenFingerprints.removeAt(0)
                autonomousSpokenUpdateCount++
            }
        }
    }

    private fun shouldSpeakAutonomousUpdate(text: String, isFinalResult: Boolean): Boolean {
        val candidate = text.ifBlank { lastCompletedTaskSummary.orEmpty() }.trim()
        if (candidate.isBlank()) return false
        val fingerprint = autonomousSpeechFingerprint(candidate)
        if (fingerprint.isBlank()) return false
        val needsDecision = assistantNeedsUserDecision(candidate)
        synchronized(autonomousSpokenFingerprints) {
            val repeated = autonomousSpokenFingerprints.any { areSimilarAutonomousUpdates(it, fingerprint) }
            if (repeated && !isFinalResult) return false
            if (autonomousSpokenUpdateCount >= 3 && !isFinalResult && !needsDecision) return false
            if (!repeated) {
                autonomousSpokenFingerprints += fingerprint
                if (autonomousSpokenFingerprints.size > 8) autonomousSpokenFingerprints.removeAt(0)
                autonomousSpokenUpdateCount++
            }
        }
        return true
    }

    private fun autonomousSpeechFingerprint(text: String): String {
        val clean = text.lowercase(Locale.ROOT).replace(Regex("[^\\p{L}\\p{N} ]+"), " ")
            .replace(Regex("\\s+"), " ").trim()
        if (clean.isBlank()) return ""
        if (clean.contains("screen") && (clean.contains("share") || clean.contains("sharing"))) return "screen share status"
        if (clean.contains("accessibility") || clean.contains("permission")) return "permission status"
        if (clean.contains("not visible") || clean.contains("can't see") || clean.contains("cannot see") || clean.contains("nothing is showing")) return "screen visibility status"
        val ignored = setOf("the", "a", "an", "i", "am", "is", "are", "it", "to", "and", "now", "just", "please", "your", "this", "that", "on", "in", "for", "with")
        return clean.split(' ').filter { it.length > 2 && it !in ignored }.distinct().sorted().joinToString(" ")
    }

    private fun areSimilarAutonomousUpdates(first: String, second: String): Boolean {
        if (first == second) return true
        val a = first.split(' ').filter(String::isNotBlank).toSet()
        val b = second.split(' ').filter(String::isNotBlank).toSet()
        if (a.isEmpty() || b.isEmpty()) return false
        val overlap = a.intersect(b).size.toFloat() / a.union(b).size.toFloat()
        return overlap >= 0.62f
    }

    private fun setConversationState(state: ConversationState) {
        if (_conversationState.value != state) {
            _conversationState.value = state
            updateNotification()
            if (state != ConversationState.ACKNOWLEDGING) {
                acknowledgeToThinkingJob?.cancel()
                acknowledgeToThinkingJob = null
            }
            if (state == ConversationState.THINKING) {
                thinkingPhaseStartMs = System.currentTimeMillis()
                calmThinkingJob?.cancel()
                calmThinkingJob = serviceScope.launch {
                    delay(3_200L)
                    if (isActive &&
                        _isSessionOn.value &&
                        _conversationState.value == ConversationState.THINKING &&
                        audioPlayer?.isPlaying() != true &&
                        !vad.isSpeechActive
                    ) {
                        com.jarvis.assistant.audio.AvatarSoundEffectManager.playCueDirectlyIfAllowed(
                            com.jarvis.assistant.audio.SemanticSoundCue.PROCESSING_PULSE
                        )
                        maybeTriggerCalmStatus(com.jarvis.assistant.audio.CalmStatusPhase.PROCESSING_ONGOING)
                    }
                }
            } else {
                calmThinkingJob?.cancel()
                calmThinkingJob = null
            }
        }
    }

    private val lastScreenSyncQueuedAtMs = java.util.concurrent.atomic.AtomicLong(0L)

    private fun pushFreshScreenShareFrameAsync(reason: String, minSentAgeMs: Long = 160L) {
        val mgr = com.jarvis.assistant.vision.ScreenCaptureManager.getInstance()
        val ws = liveWebSocket ?: return
        if (!mgr.isSharing.value || !ws.isSessionReady()) return
        val sentAge = mgr.getLastSentFrameAgeMs()
        val nowElapsed = android.os.SystemClock.elapsedRealtime()
        val prevQueued = lastScreenSyncQueuedAtMs.get()
        if (reason == "vad_speaking_refresh" && (nowElapsed - prevQueued) < minSentAgeMs) return
        if (sentAge in 0L until minSentAgeMs && (!mgr.hasUnsentNewerBitmap() || (nowElapsed - prevQueued) < 350L)) return
        if (!lastScreenSyncQueuedAtMs.compareAndSet(prevQueued, nowElapsed)) return
        serviceScope.launch(Dispatchers.Default) {
            if (!mgr.isSharing.value || !ws.isSessionReady()) return@launch
            val useGrid = isAutonomousTaskRunning
            mgr.setAutomationGridActive(useGrid)
            val snapshot = mgr.capturePreferredSnapshotJpeg(isAutomationActive = useGrid)
            if (snapshot != null && snapshot.isNotEmpty()) {
                ws.sendMediaChunk(snapshot, forceImmediate = true)
                val frameAgeMs = mgr.getLastFrameAgeMs().coerceAtLeast(0L)
                com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logThinking(
                    action = "screen_frame_pre_sync",
                    target = reason,
                    modelOrProvider = preferences.aiModel,
                    durationMs = frameAgeMs,
                    detail = "reason=$reason, grid=$useGrid, bytes=${snapshot.size}, frameAgeMs=$frameAgeMs",
                    verified = true,
                    taskName = autonomousTaskGoal
                )
            }
        }
    }

    private fun flushTurnEndWithScreenSync(
        voicedFrameCount: Int,
        utteranceSnapshot: String,
        ownerCheckDeferred: Boolean
    ) {
        if (voicedFrameCount < 11 && utteranceSnapshot.isBlank()) {
            Log.d("JarvisService", "Ignoring micro-noise turn end (voicedFrames=$voicedFrameCount, empty transcript)")
            return
        }
        val mgr = com.jarvis.assistant.vision.ScreenCaptureManager.getInstance()
        val isSharingNow = mgr.isSharing.value
        val frameAgeAtEndMs = mgr.getLastFrameAgeMs()
        val sentAgeAtEndMs = mgr.getLastSentFrameAgeMs()
        val ws = liveWebSocket
        if (isSharingNow && ws != null && ws.isSessionReady()) {
            serviceScope.launch(Dispatchers.Default) {
                val useGrid = isAutonomousTaskRunning
                mgr.setAutomationGridActive(useGrid)
                val needFreshPush = mgr.hasUnsentNewerBitmap() || sentAgeAtEndMs < 0L || sentAgeAtEndMs > 90L
                var pushedFresh = false
                if (needFreshPush) {
                    val snapshot = mgr.capturePreferredSnapshotJpeg(isAutomationActive = useGrid)
                    if (snapshot != null && snapshot.isNotEmpty()) {
                        ws.sendMediaChunk(snapshot, forceImmediate = true)
                        pushedFresh = true
                    }
                }
                val screenTurnIntent = com.jarvis.assistant.vision.ScreenInspectionPolicy
                    .classifyScreenShareUtterance(
                        utterance = utteranceSnapshot,
                        isScreenShareActive = true
                    )
                // Send audioStreamEnd STRICTLY AFTER enqueueing the fresh screen frame on the socket
                // so Gemini Live reads the exact current screen on Turn 1 instead of a stale frame.
                ws.sendAudioStreamEnd()
                val staleFlag = !pushedFresh && sentAgeAtEndMs > 450L
                com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logThinking(
                    action = if (staleFlag) "stale_screen_frame_turn_end" else "turn_speech_ended_synced",
                    target = utteranceSnapshot.take(120),
                    modelOrProvider = preferences.aiModel,
                    durationMs = frameAgeAtEndMs.coerceAtLeast(0L),
                    detail = "voicedFrames=$voicedFrameCount, screenShare=true, intent=${screenTurnIntent.name}, pushedFresh=$pushedFresh, frameAgeMs=$frameAgeAtEndMs, sentAgeMs=$sentAgeAtEndMs, staleFrame=$staleFlag, ownerCheckDeferred=$ownerCheckDeferred",
                    verified = !staleFlag,
                    taskName = autonomousTaskGoal
                )
            }
        } else {
            ws?.sendAudioStreamEnd()
            com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logProcessing(
                action = "turn_speech_ended",
                target = utteranceSnapshot.take(120),
                detail = "voicedFrames=$voicedFrameCount, screenShare=$isSharingNow, a11y=${com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService.instance != null}, ownerCheckDeferred=$ownerCheckDeferred",
                taskName = autonomousTaskGoal,
                verified = true
            )
        }
    }

    private fun recordThinkingPhaseOutcome(outcome: String, detailExtra: String = "") {
        if (lastThinkingTurnSummaryLogged || lastSpeechEndTimestampMs <= 0L) return
        lastThinkingTurnSummaryLogged = true
        val now = System.currentTimeMillis()
        val totalThinkMs = (now - lastSpeechEndTimestampMs).coerceAtLeast(0L)
        val localStateMs = if (thinkingPhaseStartMs > 0L) (now - thinkingPhaseStartMs).coerceAtLeast(0L) else 0L
        val thoughtCount = thinkingTokensSeenInTurn
        val firstThoughtDelayMs = if (firstThoughtAtMs >= lastSpeechEndTimestampMs && firstThoughtAtMs > 0L) {
            firstThoughtAtMs - lastSpeechEndTimestampMs
        } else 0L
        val mgr = com.jarvis.assistant.vision.ScreenCaptureManager.getInstance()
        val isSharingNow = mgr.isSharing.value
        val frameAgeMs = mgr.getLastFrameAgeMs(now)
        val verifiedFast = totalThinkMs < 1500L && thoughtCount == 0
        com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logThinking(
            action = outcome,
            target = currentTurnUserText.toString().trim().take(120),
            modelOrProvider = preferences.aiModel,
            durationMs = totalThinkMs,
            verified = verifiedFast,
            detail = buildString {
                append("totalTurnaroundMs=").append(totalThinkMs)
                append(", localThinkingStateMs=").append(localStateMs)
                append(", thoughtTokens=").append(thoughtCount)
                if (firstThoughtDelayMs > 0L) append(", firstThoughtAtMs=").append(firstThoughtDelayMs)
                append(", screenShare=").append(isSharingNow)
                if (isSharingNow) append(", frameAgeMs=").append(frameAgeMs)
                if (activeThinkingModelConfig.isNotBlank()) append(", config=").append(activeThinkingModelConfig)
                if (detailExtra.isNotBlank()) append(", ").append(detailExtra)
            },
            taskName = autonomousTaskGoal
        )
    }

    private fun transitionToAcknowledgingAndScheduleThinking(
        detail: String = "Got it…",
        escalateAfterMs: Long = 260L
    ) {
        setConversationState(ConversationState.ACKNOWLEDGING)
        com.jarvis.assistant.automation.session.SessionStateManager.notifyAcknowledging(detail)
        acknowledgeToThinkingJob?.cancel()
        acknowledgeToThinkingJob = serviceScope.launch {
            delay(escalateAfterMs)
            if (isActive &&
                _isSessionOn.value &&
                _conversationState.value == ConversationState.ACKNOWLEDGING &&
                audioPlayer?.isPlaying() != true &&
                !vad.isSpeechActive
            ) {
                setConversationState(ConversationState.THINKING)
            }
        }
    }

    private fun persistVoiceTurnAsync(
        userText: String,
        jarvisText: String,
        source: String,
        sessionId: String
    ) {
        val repo = (application as? JarvisApp)?.chatRepository ?: return
        serviceScope.launch(Dispatchers.IO) {
            voiceTurnPersistMutex.withLock {
                try {
                    currentVoiceTurnId = repo.upsertVoiceTurn(
                        turnId = currentVoiceTurnId,
                        userText = userText,
                        jarvisText = jarvisText,
                        source = source,
                        sessionId = sessionId
                    )
                } catch (e: Exception) {
                    Log.w("JarvisService", "Async upsertVoiceTurn failed: ${e.message}")
                }
            }
        }
    }

    private fun scheduleDebouncedUserTurnPersist(
        userText: String,
        jarvisText: String,
        source: String,
        sessionId: String
    ) {
        userTranscriptPersistJob?.cancel()
        userTranscriptPersistJob = serviceScope.launch(Dispatchers.IO) {
            delay(350L)
            persistVoiceTurnAsync(
                userText = userText,
                jarvisText = jarvisText,
                source = source,
                sessionId = sessionId
            )
        }
    }

    @Volatile private var lastPublishedAmp = -1f
    @Volatile private var lastPublishedBass = -1f
    @Volatile private var lastPublishedHigh = -1f

    private fun publishUiAudioLevel(
        freq: com.jarvis.assistant.audio.AudioFrequencyData,
        forceImmediate: Boolean = false
    ) {
        val now = android.os.SystemClock.elapsedRealtime()
        val amp = freq.amplitude.coerceIn(0f, 1f)
        val bass = freq.bass.coerceIn(0f, 1f)
        val high = freq.high.coerceIn(0f, 1f)
        val isZeroFrame = amp <= 0.01f
        val zeroDrop = isZeroFrame && lastPublishedAmp > 0.01f
        val minIntervalMs = if (com.jarvis.assistant.ui.widget.ButterflyButtonEffect.isScrollPaused()) 56L else 36L
        if (!forceImmediate && !zeroDrop) {
            if ((now - lastUiAudioEmitMs) < minIntervalMs) return
            if (isZeroFrame && lastPublishedAmp in 0f..0.01f) return
            val deltaTooSmall = kotlin.math.abs(amp - lastPublishedAmp) < 0.02f &&
                kotlin.math.abs(bass - lastPublishedBass) < 0.03f &&
                kotlin.math.abs(high - lastPublishedHigh) < 0.03f
            if (deltaTooSmall) return
        }
        lastUiAudioEmitMs = now
        lastPublishedAmp = if (isZeroFrame) 0f else amp
        lastPublishedBass = if (isZeroFrame) 0f else bass
        lastPublishedHigh = if (isZeroFrame) 0f else high
        val cleanFreq = if (isZeroFrame) com.jarvis.assistant.audio.AudioFrequencyData() else freq
        _audioLevel.value = cleanFreq.amplitude
        _audioFrequency.value = cleanFreq
        com.jarvis.assistant.automation.session.SessionStateManager.updateAudioFrequency(cleanFreq)
    }

    private fun offerPreConnectChunk(chunk: ByteArray) {
        if (chunk.isEmpty()) return
        while (preConnectAudioQueue.size >= preConnectAudioQueueCap) {
            preConnectAudioQueue.poll() ?: break
        }
        preConnectAudioQueue.offer(chunk.copyOf())
    }

    private fun replayNextOfflineQueueTurnIfNeeded() {
        if (!_isSessionOn.value || activeReplayingOfflineQueueId != null) return
        val ws = liveWebSocket ?: return
        if (!ws.isSessionReady()) return
        if (offlineQueueReplayJob?.isActive == true) return
        offlineQueueReplayJob = serviceScope.launch(Dispatchers.IO) {
            try {
                if (!_isSessionOn.value || activeReplayingOfflineQueueId != null || liveWebSocket?.isSessionReady() != true) {
                    return@launch
                }
                val item = com.jarvis.assistant.offline.OfflineVoiceQueueManager.peekNext(applicationContext)
                if (item == null) {
                    val replayed = com.jarvis.assistant.offline.OfflineBrainRouter.drainFreshPendingPrompts(120_000L)
                    if (replayed.isNotEmpty() && liveWebSocket?.isSessionReady() == true) {
                        val latest = replayed.last()
                        currentTurnUserText.clear()
                        currentTurnUserText.append(latest.promptText)
                        currentTurnAssistantText.clear()
                        _liveUserTranscript.value = latest.promptText
                        liveWebSocket?.sendClientContent(latest.promptText)
                    }
                    return@launch
                }
                val activeWs = liveWebSocket
                if (activeWs == null || !activeWs.isSessionReady()) return@launch
                activeReplayingOfflineQueueId = item.id
                currentTurnSource = com.jarvis.assistant.data.model.ChatTurn.SOURCE_VOICE
                currentTurnUserText.clear()
                if (item.transcriptText.isNotBlank()) {
                    currentTurnUserText.append(item.transcriptText)
                }
                currentTurnAssistantText.clear()
                _liveUserTranscript.value = item.transcriptText.ifBlank { "[অফলাইন ভয়েস পাঠানো হচ্ছে...]" }
                lastSpeechEndTimestampMs = System.currentTimeMillis()
                loggedLatencyForCurrentTurn = false
                withContext(Dispatchers.Main) {
                    if (_isSessionOn.value) setConversationState(ConversationState.THINKING)
                }
                val pcm = com.jarvis.assistant.offline.OfflineVoiceQueueManager.readPcmBytes(applicationContext, item)
                if (pcm != null && pcm.size >= 1600 && activeWs.isSessionReady()) {
                    var offset = 0
                    val step = com.jarvis.assistant.audio.AudioRecorder.CHUNK_SIZE_BYTES
                    while (offset < pcm.size && isActive && activeWs.isSessionReady()) {
                        val len = minOf(step, pcm.size - offset)
                        activeWs.sendAudioChunk(pcm.copyOfRange(offset, offset + len))
                        offset += len
                    }
                    activeWs.sendAudioStreamEnd()
                } else if (item.transcriptText.isNotBlank() && activeWs.isSessionReady()) {
                    activeWs.sendClientContent(item.transcriptText)
                } else {
                    com.jarvis.assistant.offline.OfflineVoiceQueueManager.removeById(applicationContext, item.id)
                    activeReplayingOfflineQueueId = null
                    replayNextOfflineQueueTurnIfNeeded()
                }
            } catch (e: Exception) {
                Log.w("JarvisService", "Failed replaying queued offline voice turn: ${e.message}")
                activeReplayingOfflineQueueId = null
            }
        }
    }

    private fun handleDictationResult(
        outcome: com.jarvis.assistant.automation.intelligence.LiveDictationController.DictationAction
    ): Boolean {
        val controller = com.jarvis.assistant.automation.intelligence.LiveDictationController
        return when (outcome) {
            is com.jarvis.assistant.automation.intelligence.LiveDictationController.DictationAction.EnterArmed -> {
                suppressAudioResetJob?.cancel()
                suppressAudioUntilTurnComplete = true
                audioPlayer?.flush()
                liveWebSocket?.sendClientInterrupt()
                hasExecutedCommandInCurrentTurn = true
                serviceScope.launch {
                    _events.emit("একবার টাইপ সেশন চালু — পরের কথাটি বলুন, সেটা ইনপুট বক্সে লিখে দেবো।")
                }
                true
            }
            is com.jarvis.assistant.automation.intelligence.LiveDictationController.DictationAction.InsertOneShot -> {
                suppressAudioResetJob?.cancel()
                suppressAudioUntilTurnComplete = true
                audioPlayer?.flush()
                liveWebSocket?.sendClientInterrupt()
                hasExecutedCommandInCurrentTurn = true
                val clean = outcome.text.trim()
                val alreadyTypedInTurn = hasExecutedActionToolInCurrentTurn && outcome.fromInlineCommand
                if (clean.isNotBlank() &&
                    !alreadyTypedInTurn &&
                    !controller.isDuplicateImmediateDictation(clean) &&
                    controller.beginInsertion(outcome.sessionId)
                ) {
                    val now = System.currentTimeMillis()
                    lastDictationSentText = clean
                    lastDictationSentAtMs = now
                    serviceScope.launch(Dispatchers.IO) {
                        controller.markVerifying(outcome.sessionId)
                        val result = com.jarvis.assistant.vision.VisualTaskOrchestrator.getInstance().handleType(
                            text = clean,
                            submit = false,
                            appendMode = true
                        )
                        val ok = result.success && result.verified == true
                        controller.finishInsertionSession(outcome.sessionId, succeeded = ok)
                        _events.emit(
                            if (ok) {
                                "'$clean' লিখে যাচাই করা হয়েছে — টাইপ সেশন শেষ।"
                            } else {
                                "টাইপ করা যাচাই হয়নি: ${result.message}"
                            }
                        )
                    }
                } else {
                    controller.finishInsertionSession(outcome.sessionId, succeeded = false)
                }
                true
            }
            is com.jarvis.assistant.automation.intelligence.LiveDictationController.DictationAction.ClearField -> {
                suppressAudioResetJob?.cancel()
                suppressAudioUntilTurnComplete = true
                audioPlayer?.flush()
                liveWebSocket?.sendClientInterrupt()
                hasExecutedCommandInCurrentTurn = true
                serviceScope.launch(Dispatchers.IO) {
                    val res = com.jarvis.assistant.vision.VisualTaskOrchestrator.getInstance().handleLiveDictationClear()
                    _events.emit(if (res.success) "বক্সের লেখা মুছে ফেলা হয়েছে।" else res.message)
                }
                true
            }
            is com.jarvis.assistant.automation.intelligence.LiveDictationController.DictationAction.SendNow -> {
                controller.cancelActiveSession()
                suppressAudioResetJob?.cancel()
                suppressAudioUntilTurnComplete = true
                audioPlayer?.flush()
                liveWebSocket?.sendClientInterrupt()
                hasExecutedCommandInCurrentTurn = true
                serviceScope.launch(Dispatchers.IO) {
                    val res = com.jarvis.assistant.vision.VisualTaskOrchestrator.getInstance().handleLiveDictationSubmit()
                    _events.emit(
                        if (res.success && res.submitted) "মেসেজ বা প্রম্পট সেন্ড করা হয়েছে।"
                        else res.message
                    )
                }
                true
            }
            is com.jarvis.assistant.automation.intelligence.LiveDictationController.DictationAction.CancelDictation -> {
                controller.cancelActiveSession()
                suppressAudioResetJob?.cancel()
                suppressAudioUntilTurnComplete = true
                audioPlayer?.flush()
                liveWebSocket?.sendClientInterrupt()
                hasExecutedCommandInCurrentTurn = true
                serviceScope.launch {
                    _events.emit("একবার টাইপ সেশন বাতিল করা হয়েছে।")
                }
                true
            }
            com.jarvis.assistant.automation.intelligence.LiveDictationController.DictationAction.NotHandled -> false
        }
    }

    private fun tryFastHighPriorityAppLaunch(utterance: String): Boolean {
        val clean = utterance.trim()
        if (clean.isEmpty() || hasExecutedCommandInCurrentTurn || clean == lastHandledCommandText) return false
        if (isAutonomousTaskRunning || hasFollowUpWorkInGoal(clean)) return false
        if (preferences.isOwnerVoiceEnabled && preferences.hasOwnerVoiceProfile() && !isCurrentTurnOwnerVoiceVerified) {
            return false
        }
        val app = application as? JarvisApp ?: return false
        val ctxSnap = app.conversationContextManager.snapshot()
        val parsed = com.jarvis.assistant.automation.command.CommandParser.parse(
            input = clean,
            isAwaitingConfirmation = app.whatsAppAssistant.hasPendingDraft() || pendingGenericCommand != null || ctxSnap.pendingNotInstalledPrompt != null,
            isAwaitingDisambiguation = app.whatsAppAssistant.isAwaitingDisambiguation() || ctxSnap.pendingDisambiguationCandidates.isNotEmpty(),
            contextManager = app.conversationContextManager
        )
        val cmd = parsed.command
        if (cmd is com.jarvis.assistant.automation.command.JarvisCommand.OpenApp && parsed.confidence >= 0.90f) {
            val dedup = commandDeduplicator.checkAndRecord(
                rawCommand = clean,
                taskId = com.jarvis.assistant.automation.state.CentralTaskStateManager.newTaskId("urgent_open"),
                explicitIntent = "OpenApp"
            )
            if (dedup.isDuplicate) return true
            hasExecutedCommandInCurrentTurn = true
            lastHandledCommandText = clean
            lastCommandExecutionTime = System.currentTimeMillis()
            transitionToAcknowledgingAndScheduleThinking("Opening ${cmd.packageName}…")
            app.highPriorityAppLaunchQueue.enqueue(query = cmd.packageName, rawUserInput = clean)
            return true
        }
        return false
    }

    private fun maybeTriggerCalmStatus(
        phase: com.jarvis.assistant.audio.CalmStatusPhase,
        assistantAlreadySpoke: Boolean = false
    ) {
        val recentUtterance = lastRecentUserUtterance.ifBlank { currentTurnUserText.toString() }
        val decision = calmStatusPolicy.evaluate(
            phase = phase,
            audioFeedbackEnabled = preferences.isAudioFeedbackEnabled,
            silentExecutionMode = preferences.isSilentExecutionMode,
            isLiveSpeakerActive = (audioPlayer?.isPlaying() == true) || (_conversationState.value == ConversationState.SPEAKING),
            isTtsSpeaking = (tts?.isSpeaking == true) || com.jarvis.assistant.automation.voice.VoiceResponseManager.isTtsSpeaking.value,
            isUserSpeaking = vad.isSpeechActive || (_conversationState.value == ConversationState.LISTENING),
            assistantAlreadySpoke = assistantAlreadySpoke,
            preferredLanguage = preferences.language,
            recentUserUtterance = recentUtterance,
            isLiveVoiceSessionConnected = liveWebSocket?.isSessionReady() == true
        )
        if (!decision.shouldSpeak || decision.phrase.isBlank()) return
        com.jarvis.assistant.automation.voice.VoiceResponseManager.enqueue(
            taskId = currentAutonomousCentralTaskId ?: "calm_${phase.name.lowercase(Locale.ROOT)}",
            sessionId = currentUtteranceSessionId,
            text = decision.phrase,
            type = com.jarvis.assistant.automation.voice.VoiceResponseType.CALM_STATUS,
            responseId = "calm_${phase.name.lowercase(Locale.ROOT)}_${System.currentTimeMillis() / 1000L}",
            silentMode = false
        )
    }

    private fun resolveLocaleForText(text: String): Locale {
        if (text.any { it in '\u0980'..'\u09FF' }) return Locale("bn", "BD")
        if (text.any { it in '\u0900'..'\u097F' }) return Locale("hi", "IN")
        return Locale.US
    }

    private fun selectCalmTtsVoice(ttsEngine: TextToSpeech, locale: Locale) {
        try {
            val voices = ttsEngine.voices ?: return
            val candidates = voices.filter { v ->
                v.locale?.language.equals(locale.language, ignoreCase = true) && !v.isNetworkConnectionRequired
            }
            val preferred = candidates.sortedByDescending { v ->
                var score = 0
                val name = v.name.lowercase(Locale.ROOT)
                if (v.quality >= android.speech.tts.Voice.QUALITY_HIGH) score += 30
                if (name.contains("female") || name.contains("sfg") || name.contains("iom") || name.contains("iob")) score += 15
                if (name.contains("local") || name.contains("network")) score += 5
                score
            }.firstOrNull()
            if (preferred != null) {
                ttsEngine.voice = preferred
            }
        } catch (_: Exception) {}
    }

    /**
     * Aborts running execution loops/tools cleanly while preserving any paused tasks on the LIFO stack.
     */
    private fun abortCurrentExecutionPreserveStack() {
        isAutonomousContinuationTurn = false
        synchronized(autonomousAudioLock) {
            autonomousAudioBuffer.clear()
            autonomousAudioBufferBytes = 0
        }
        isAutonomousTaskRunning = false
        com.jarvis.assistant.vision.ScreenCaptureManager.getInstance().setAutomationGridActive(false)
        autonomousStepCount = 0
        isGoogleFlowCreationTask = false
        flowPromptVerified = false
        flowGenerationVerified = false
        lastVerifiedFlowPrompt = ""
        autonomousLoopJob?.cancel()
        autonomousLoopJob = null
        for (job in activeToolJobs) {
            job.cancel()
        }
        activeToolJobs.clear()
        activeToolJob = null
        isExecutingTool = false
        com.jarvis.assistant.automation.agent.SerializedActionExecutor.cancelAllPendingActions()
    }

    /**
     * Pauses any currently running automation onto the LIFO task stack so JARVIS can answer a
     * user question or execute an interrupting instruction first, then resume afterward.
     */
    private fun pauseActiveAutomationForUserSpeech(reason: String): Boolean {
        val currentEngineCtx = com.jarvis.assistant.automation.agent.AgentTaskEngine.current()
        if (!isAutonomousTaskRunning && currentEngineCtx == null) return false

        autonomousLoopJob?.cancel()
        autonomousLoopJob = null
        val heldCentralTaskId = currentAutonomousCentralTaskId
        val pushed = com.jarvis.assistant.automation.agent.AgentTaskEngine.pushActiveTask(
            reason = reason,
            centralTaskId = heldCentralTaskId,
            wasGoogleFlowTask = isGoogleFlowCreationTask,
            flowPromptVerified = flowPromptVerified,
            lastVerifiedFlowPrompt = lastVerifiedFlowPrompt,
            flowGenerationVerified = flowGenerationVerified
        )
        if (heldCentralTaskId != null) {
            com.jarvis.assistant.automation.state.CentralTaskStateManager.updateState(
                taskId = heldCentralTaskId,
                newState = com.jarvis.assistant.automation.state.TaskExecutionState.LISTENING,
                progressPercent = com.jarvis.assistant.automation.state.CentralTaskStateManager.activeTask.value?.progressPercent ?: 20,
                currentStep = "Paused (LIFO) · listening to user"
            )
        }
        currentAutonomousCentralTaskId = null
        autoResumeAwaitingResponse = false
        suppressAudioResetJob?.cancel()
        suppressAudioUntilTurnComplete = false
        abortCurrentExecutionPreserveStack()
        autonomousTaskGoal = ""
        if (pushed != null) {
            com.jarvis.assistant.automation.agent.AgentTaskEngine.persistTopCheckpoint(preferences)
            Log.i("JarvisService", "LIFO Stack PUSH ($reason): Held task '${pushed.goal}' and saved checkpoint")
        }
        return pushed != null
    }

    /**
     * Pops and automatically resumes the top paused task from the LIFO task stack, if one exists
     * and does not violate Persistent Focus across third-party apps.
     */
    private fun resumeNextPausedTaskFromStack(reason: String, explicitUserResume: Boolean = false): Boolean {
        val currentFgPkg = com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService.instance
            ?.getActiveRootNode()?.packageName?.toString()
        if (!com.jarvis.assistant.automation.agent.AgentTaskEngine.canAutoResumePausedTask(
                currentForegroundPkg = currentFgPkg,
                explicitUserResume = explicitUserResume
            )
        ) {
            Log.i("JarvisService", "Persistent Focus active (fg=$currentFgPkg, explicit=$explicitUserResume, focus=${com.jarvis.assistant.automation.agent.AgentTaskEngine.getPersistentForegroundTarget()}): skipping auto-resume ($reason)")
            return false
        }
        val restored = com.jarvis.assistant.automation.agent.AgentTaskEngine.popAndResumeTask() ?: return false
        val effectiveGoal = com.jarvis.assistant.automation.agent.TaskModificationClassifier.buildResumedGoal(
            originalGoal = restored.goal,
            modifications = restored.pendingModifications
        )
        Log.i(
            "JarvisService",
            "LIFO Stack POP ($reason): Auto-resuming '$effectiveGoal' (mods=${restored.pendingModifications.size}, qa=${restored.interruptingQuestionsAndAnswers.size})"
        )
        com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logProcessing(
            action = "paused_task_resumed",
            target = restored.goal.take(100),
            detail = "reason=$reason, mods=${restored.pendingModifications.size}, qa=${restored.interruptingQuestionsAndAnswers.size}, effectiveGoal=${effectiveGoal.take(140)}",
            taskName = effectiveGoal,
            verified = true
        )
        autonomousTaskGoal = effectiveGoal
        currentAutonomousCentralTaskId = restored.centralTaskId
        isGoogleFlowCreationTask = restored.wasGoogleFlowTask
        flowPromptVerified = restored.flowPromptVerified
        lastVerifiedFlowPrompt = restored.lastVerifiedFlowPrompt
        flowGenerationVerified = restored.flowGenerationVerified
        autonomousHardStop = false
        autonomousWaitingForUser = false
        autonomousContinuationAttempts = 0
        consecutiveToolFailures = 0
        sameToolRepeatCount = 0
        lastToolSignature = ""
        bulkEndOfListVerified = false
        bulkNoProgressScrollCount = 0
        lastBulkScreenSignature = null
        suppressAudioResetJob?.cancel()
        suppressAudioUntilTurnComplete = false
        isAutonomousContinuationTurn = false
        isAutonomousTaskRunning = true
        autonomousStepCount = 0
        autonomousTaskStartedAtMs = System.currentTimeMillis()
        restored.centralTaskId?.let { tid ->
            com.jarvis.assistant.automation.state.CentralTaskStateManager.updateState(
                taskId = tid,
                newState = com.jarvis.assistant.automation.state.TaskExecutionState.EXECUTING,
                progressPercent = com.jarvis.assistant.automation.state.CentralTaskStateManager.activeTask.value?.progressPercent ?: 30,
                currentStep = "Resumed: $effectiveGoal"
            )
        }

        serviceScope.launch {
            delay(60L)
            if (!_isSessionOn.value || !isAutonomousTaskRunning) return@launch
            val screenSummary = try {
                com.jarvis.assistant.vision.VisualTaskOrchestrator.getInstance().inspectScreen(waitForContent = false, cleanForReading = false)
            } catch (_: Exception) { "" }
            val resumedInstruction = com.jarvis.assistant.automation.agent.TaskModificationClassifier.buildResumedInstruction(
                originalGoal = restored.goal,
                effectiveGoal = effectiveGoal,
                modifications = restored.pendingModifications,
                interruptingQa = restored.interruptingQuestionsAndAnswers,
                screenSummary = screenSummary
            )
            liveWebSocket?.sendClientContent(resumedInstruction)
            serviceScope.launch { _events.emit("Resuming paused task: $effectiveGoal") }
        }
        return true
    }

    /**
     * Cancels only the current active task (or clears everything if [clearAll] is true).
     * When [clearAll] is false and an earlier task is waiting on the LIFO stack, resumes it automatically.
     */
    fun cancelCurrentTaskAndResumeStackIfAny(clearAll: Boolean = false) {
        cancelAllActiveTools(clearStack = clearAll)
        autonomousTaskGoal = ""
        autonomousHardStop = false
        if (clearAll) {
            com.jarvis.assistant.automation.agent.AgentTaskEngine.clearPersistedCheckpoint(preferences)
        }
        // Do NOT auto-bounce to paused tasks from LIFO stack; user will explicitly ask if they want to resume.
    }

    /**
     * Immediately aborts all running and pending tool executions, resetting the automation loop.
     */
    fun cancelAllActiveTools(clearStack: Boolean = false) {
        Log.i("JarvisService", "cancelAllActiveTools: Aborting all active and pending tool calls (${activeToolJobs.size} jobs, clearStack=$clearStack)")
        com.jarvis.assistant.automation.agent.AgentTaskEngine.requestCancellation()
        if (clearStack) {
            com.jarvis.assistant.automation.agent.AgentTaskEngine.clearPausedTaskStack()
        }
        abortCurrentExecutionPreserveStack()
    }

    // Pending tool call queue: tool calls are queued when owner voice verification hasn't completed yet
    private data class PendingToolCall(val callId: String, val name: String, val args: JSONObject)
    private val pendingToolCalls = java.util.concurrent.ConcurrentLinkedQueue<PendingToolCall>()

    /** Real-time video and audio are concurrent input modalities in Gemini Live. */
    fun canSendVideoFrame(): Boolean {
        val ws = liveWebSocket ?: return false
        return com.jarvis.assistant.vision.ScreenCaptureManager.getInstance().isSharing.value && ws.isSessionReady()
    }

    // --- Standby / wake-word components (Silent Continuous 16kHz PCM AudioRecord + Offline Vosk) ---
    @Volatile
    private var pcmWakeEngine: PcmWakeWordEngine? = null
    @Volatile
    private var standbyAutoDownloadAttempted = false
    private var standbyRestartJob: Job? = null
    private var standbyModelObserverJob: Job? = null
    private var tts: TextToSpeech? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: android.net.wifi.WifiManager.WifiLock? = null
    private var standbyActivatedTime = 0L
    private var headsetAudioRouter: com.jarvis.assistant.audio.HeadsetAudioRouter? = null

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        createChannel()
        headsetAudioRouter = com.jarvis.assistant.audio.HeadsetAudioRouter(applicationContext)
        taskProgressOverlay = com.jarvis.assistant.ui.agent.TaskProgressOverlay(this)
        systemEdgeLightingOverlay = com.jarvis.assistant.ui.agent.SystemEdgeLightingOverlay(this)

        com.jarvis.assistant.teaching.TeachingOverlayCoordinator.onSpeakStepRequest = { text, _ ->
            com.jarvis.assistant.automation.voice.VoiceResponseManager.enqueue(
                taskId = "teaching_${System.currentTimeMillis()}",
                sessionId = currentUtteranceSessionId,
                text = text,
                type = com.jarvis.assistant.automation.voice.VoiceResponseType.PROGRESS
            )
        }
        com.jarvis.assistant.vision.camera.VisionCameraCoordinator.onSendFrameToLive = { jpegBytes, forceImmediate ->
            val ws = liveWebSocket
            if (_isSessionOn.value && ws?.isSessionReady() == true && jpegBytes.isNotEmpty()) {
                ws.sendMediaChunk(jpegBytes, forceImmediate = forceImmediate)
                true
            } else {
                false
            }
        }
        com.jarvis.assistant.vision.camera.VisionCameraCoordinator.onSendVisionContextToLive = { prompt, jpegBytes, triggerTurn ->
            val ws = liveWebSocket
            if (_isSessionOn.value && ws?.isSessionReady() == true && prompt.isNotBlank()) {
                ws.sendVisionContext(prompt, jpegBytes, triggerTurn)
            } else {
                false
            }
        }
        com.jarvis.assistant.vision.camera.VisionCameraCoordinator.onSpeakBookLine = { lineText ->
            if (lineText.isNotBlank()) {
                com.jarvis.assistant.automation.voice.VoiceResponseManager.enqueue(
                    taskId = "vision_book_${System.currentTimeMillis()}",
                    sessionId = currentUtteranceSessionId,
                    text = lineText,
                    type = com.jarvis.assistant.automation.voice.VoiceResponseType.PROGRESS
                )
            }
        }
        com.jarvis.assistant.vision.camera.VisionCameraCoordinator.onTrackingNarration = { statusText ->
            if (statusText.isNotBlank() &&
                _isSessionOn.value &&
                com.jarvis.assistant.vision.camera.VisionCameraCoordinator.isCameraOpen.value
            ) {
                com.jarvis.assistant.automation.voice.VoiceResponseManager.enqueue(
                    taskId = "vision_track_${System.currentTimeMillis()}",
                    sessionId = currentUtteranceSessionId,
                    text = statusText,
                    type = com.jarvis.assistant.automation.voice.VoiceResponseType.CALM_STATUS
                )
            }
        }
        com.jarvis.assistant.teaching.VisualScreenGroundingHelper.onSendPostRenderFrameToLive = { jpegBytes ->
            val ws = liveWebSocket
            if (_isSessionOn.value && ws?.isSessionReady() == true && jpegBytes.isNotEmpty()) {
                ws.sendMediaChunk(jpegBytes, forceImmediate = true)
                true
            } else {
                false
            }
        }

        com.jarvis.assistant.automation.voice.VoiceResponseManager.attachBackend(
            object : com.jarvis.assistant.automation.voice.VoiceResponseManager.SpeakerBackend {
                override fun isLiveAudioPreferred(): Boolean =
                    !com.jarvis.assistant.offline.OfflineBrainRouter.shouldRouteToOffline(applicationContext) &&
                        liveWebSocket?.isSessionReady() == true

                override fun speakText(event: com.jarvis.assistant.automation.voice.VoiceResponseEvent) {
                    if (event.type != com.jarvis.assistant.automation.voice.VoiceResponseType.CALM_STATUS &&
                        event.type != com.jarvis.assistant.automation.voice.VoiceResponseType.STREAM_SENTENCE
                    ) {
                        _liveAssistantResponse.value = event.text
                    }
                    val isCalmTone = event.type == com.jarvis.assistant.automation.voice.VoiceResponseType.CALM_STATUS ||
                        event.type == com.jarvis.assistant.automation.voice.VoiceResponseType.PROGRESS
                    val livePreferred = isLiveAudioPreferred()
                    if (event.text.isNotBlank() &&
                        event.type != com.jarvis.assistant.automation.voice.VoiceResponseType.CALM_STATUS &&
                        event.type != com.jarvis.assistant.automation.voice.VoiceResponseType.STREAM_SENTENCE
                    ) {
                        (application as? JarvisApp)?.chatRepository?.recordSystemOrAnnouncementTurn(
                            text = event.text,
                            source = com.jarvis.assistant.data.model.ChatTurn.SOURCE_TTS,
                            sessionId = currentUtteranceSessionId
                        )
                    }
                    // Confirmed Decision 1: Online Progress Updates (Live-Only Voice).
                    // When connected online via Gemini Live, local Neural/System TTS is strictly muted for turn narration
                    // and progress updates; all online spoken updates go through Gemini Live's native voice.
                    val ws = liveWebSocket
                    if (livePreferred) {
                        val canUseLiveVoiceDirectly = ws?.isSessionReady() == true &&
                            _conversationState.value != ConversationState.THINKING &&
                            _conversationState.value != ConversationState.ACKNOWLEDGING &&
                            audioPlayer?.isPlaying() != true &&
                            event.type != com.jarvis.assistant.automation.voice.VoiceResponseType.STREAM_SENTENCE
                        if (canUseLiveVoiceDirectly) {
                            ws?.sendClientContent(
                                "[STATUS ONLY - Say this short natural update warmly without any step numbers or calling any tools]: ${event.text}"
                            )
                        }
                        com.jarvis.assistant.automation.voice.VoiceResponseManager.markTtsFinished()
                        return
                    }

                    // 2. Offline mode: use Jarvis's own Sherpa Neural human voice whenever the matching pack is installed.
                    val player = audioPlayer
                    val hasNeural = player != null &&
                        com.jarvis.assistant.offline.audio.OfflineNeuralTtsEngine.hasVoiceForText(applicationContext, event.text)
                    if (hasNeural && player != null) {
                        serviceScope.launch(Dispatchers.IO) {
                            vad.markTtsPlayback(true, event.text)
                            com.jarvis.assistant.automation.voice.VoiceResponseManager.markTtsStarted(event.text)
                            requestAudioDuckFocus()
                            val played = com.jarvis.assistant.offline.audio.OfflineNeuralTtsEngine.speakClauseIntoAudioPlayer(
                                context = applicationContext,
                                clause = event.text,
                                audioPlayer = player,
                                notifyComplete = !livePreferred
                            )
                            if (!played) {
                                vad.markTtsPlayback(false)
                                com.jarvis.assistant.automation.voice.VoiceResponseManager.markTtsFinished()
                            }
                        }
                        return
                    }

                    // 3. Offline fallback to tuned System TTS only when neither online Live nor Neural TTS pack is active.
                    val activeTts = tts
                    if (activeTts != null) {
                        val targetLocale = resolveLocaleForText(event.text)
                        try {
                            activeTts.language = targetLocale
                            selectCalmTtsVoice(activeTts, targetLocale)
                            activeTts.setSpeechRate(if (isCalmTone) 0.92f else 1.0f)
                            activeTts.setPitch(if (isCalmTone) 0.96f else 1.0f)
                        } catch (_: Exception) {}
                        vad.markTtsPlayback(true, event.text)
                        com.jarvis.assistant.automation.voice.VoiceResponseManager.markTtsStarted(event.text)
                        requestAudioDuckFocus()
                        val params = android.os.Bundle().apply {
                            putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, event.responseId)
                            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, if (isCalmTone) 0.78f else 0.96f)
                        }
                        val queueMode = if (event.queueAdd) TextToSpeech.QUEUE_ADD else TextToSpeech.QUEUE_FLUSH
                        if (!event.queueAdd) {
                            activeTtsQueueDepth.set(0)
                        }
                        activeTtsQueueDepth.incrementAndGet()
                        val speakRes = activeTts.speak(event.text, queueMode, params, event.responseId)
                        if (speakRes == TextToSpeech.ERROR) {
                            activeTtsQueueDepth.updateAndGet { cur -> (cur - 1).coerceAtLeast(0) }
                        }
                    }
                }

                override fun emitUiMessage(message: String) {
                    serviceScope.launch { _events.emit(message) }
                }

                override fun stopAll() {
                    activeTtsQueueDepth.set(0)
                    try { tts?.stop() } catch (_: Exception) {}
                    audioPlayer?.flush()
                    abandonAudioDuckFocus()
                    vad.markTtsPlayback(false)
                    vad.resetPlaybackTracking()
                    com.jarvis.assistant.automation.voice.VoiceResponseManager.markTtsFinished()
                }
            }
        )

        // Defer TTS & prompt pre-warming so cold session startup begins recording immediately
        Handler(Looper.getMainLooper()).postDelayed({
            if (tts == null && activeInstance === this) {
                initTts()
            }
        }, 300L)
        val preloadDeferred = kotlinx.coroutines.CompletableDeferred<String>()
        promptPreloadDeferred = preloadDeferred
        serviceScope.launch(Dispatchers.IO) {
            com.jarvis.assistant.network.GeminiLiveWebSocket.preWarmConnection()
            preferences.awaitSecurePrefsReady()
            vad.setSensitivity(preferences.vadSensitivity)
            val builtPrompt = generateCurrentSystemPrompt()
            cachedSystemPrompt = builtPrompt
            preloadDeferred.complete(builtPrompt)
        }

        taskProgressOverlayJob = serviceScope.launch(Dispatchers.Main.immediate) {
            combine(
                com.jarvis.assistant.automation.agent.AgentTaskEngine.taskState,
                JarvisApp.isAppForeground,
                _isSessionOn,
                _isStandby,
                com.jarvis.assistant.automation.state.CentralTaskStateManager.activeTask
            ) { snapshot, appForeground, sessionOn, _, centralTask ->
                val centralVisible = centralTask?.shouldDisplayInOverlay() == true
                val hasRunningTask = (snapshot != null && snapshot.currentStatus !in setOf("COMPLETED", "FAILED", "CANCELLED")) || centralVisible
                val prefs = JarvisApp.instance.preferences
                val showOverlay = shouldShowFloatingTaskOverlay(
                    appForeground = appForeground,
                    sessionOn = sessionOn,
                    isTaskOverlayEnabled = prefs.isTaskOverlayEnabled,
                    taskOverlayMode = prefs.taskOverlayMode,
                    hasRunningTask = hasRunningTask
                )
                val activeSnap = if (showOverlay && snapshot != null && snapshot.currentStatus !in setOf("COMPLETED", "FAILED", "CANCELLED")) snapshot else null
                Triple(activeSnap, showOverlay, snapshot)
            }.collect { (effectiveSnapshot, showOverlay, rawSnapshot) ->
                val shown = taskProgressOverlay?.update(effectiveSnapshot, showOverlay) == true
                if (rawSnapshot != null && showOverlay && !shown && overlayPermissionWarningTaskId != rawSnapshot.taskId) {
                    overlayPermissionWarningTaskId = rawSnapshot.taskId
                    _events.emit("Task progress is shown inside JARVIS Home. Allow Display over other apps if you want the floating task panel over Instagram, Spotify, and Chrome.")
                }
            }
        }

        edgeLightingSyncJob = serviceScope.launch(Dispatchers.Main.immediate) {
            combine(
                JarvisApp.isAppForeground,
                _isSessionOn,
                _isStandby,
                com.jarvis.assistant.automation.agent.AgentTaskEngine.taskState
            ) { appForeground, sessionOn, _, taskSnapshot ->
                val hasRunningTask = taskSnapshot != null && taskSnapshot.currentStatus !in setOf("COMPLETED", "FAILED", "CANCELLED")
                // Active strictly outside the app while a live session or active task is running (hidden in background standby)
                !appForeground && (sessionOn || hasRunningTask) &&
                    preferences.isEdgeLightingEnabled
            }.collect { shouldShow ->
                if (shouldShow) {
                    systemEdgeLightingOverlay?.show()
                } else {
                    systemEdgeLightingOverlay?.hide()
                }
            }
        }

        serviceScope.launch(Dispatchers.Main.immediate) {
            _conversationState.collect { state ->
                taskProgressOverlay?.updateState(state)
                systemEdgeLightingOverlay?.updateState(state)
            }
        }
        sessionStateSyncJob = serviceScope.launch(Dispatchers.Main.immediate) {
            combine(
                _conversationState,
                _isMicMuted,
                _isSessionOn,
                _connectionStatus,
                _isStandby,
                com.jarvis.assistant.automation.state.CentralTaskStateManager.activeTask
            ) { values ->
                val state = values[0] as ConversationState
                val isMuted = values[1] as Boolean
                val sessionOn = values[2] as Boolean
                val status = values[3] as String
                val standby = values[4] as Boolean
                val task = values[5] as com.jarvis.assistant.automation.state.CentralTaskState?
                com.jarvis.assistant.automation.session.SessionStateManager.syncFromService(
                    convState = state,
                    isMuted = isMuted,
                    isSessionOn = sessionOn,
                    status = status,
                    isStandby = standby,
                    hasActiveTask = task?.state?.isActiveWork == true,
                    taskLabel = task?.command.orEmpty(),
                    hasError = status.contains("ERROR", ignoreCase = true) ||
                        task?.state == com.jarvis.assistant.automation.state.TaskExecutionState.FAILED
                )
            }.collect {}
        }
        // Audio levels and frequency spectrum are pushed directly in publishUiAudioLevel() without Dispatchers.Main.immediate churn.
        networkObserverJob?.cancel()
        networkObserverJob = serviceScope.launch(Dispatchers.Main.immediate) {
            var previousStatus: com.jarvis.assistant.automation.network.NetworkStatus? = null
            var previousGeneration: Long = com.jarvis.assistant.automation.network.NetworkRecoveryManager.networkGeneration.value
            combine(
                com.jarvis.assistant.automation.network.NetworkRecoveryManager.networkStatus,
                com.jarvis.assistant.automation.network.NetworkRecoveryManager.networkGeneration
            ) { status, gen -> status to gen }.collect { (status, gen) ->
                if (!_isSessionOn.value) {
                    previousStatus = status
                    previousGeneration = gen
                    return@collect
                }
                val routingMode = com.jarvis.assistant.offline.OfflineBrainRouter.getRoutingMode(applicationContext)
                if (routingMode == com.jarvis.assistant.offline.AiRoutingMode.FORCE_OFFLINE) {
                    previousStatus = status
                    previousGeneration = gen
                    return@collect
                }
                val generationChanged = gen != previousGeneration
                val cameFromOutage = previousStatus in setOf(
                    com.jarvis.assistant.automation.network.NetworkStatus.OFFLINE,
                    com.jarvis.assistant.automation.network.NetworkStatus.UNSTABLE,
                    com.jarvis.assistant.automation.network.NetworkStatus.RECONNECTING
                )
                val assessment = com.jarvis.assistant.automation.network.NetworkRecoveryManager.latestAssessment.value
                when (status) {
                    com.jarvis.assistant.automation.network.NetworkStatus.OFFLINE -> {
                        if (com.jarvis.assistant.automation.network.NetworkRecoveryManager.hasAnyUsableTransportNow(applicationContext)) {
                            com.jarvis.assistant.automation.network.NetworkRecoveryManager.triggerManualResumeCheck()
                            previousStatus = status
                            previousGeneration = gen
                            return@collect
                        }
                        com.jarvis.assistant.offline.OfflineBrainRouter.refreshStatus(applicationContext)
                        val ws = liveWebSocket
                        if (ws != null) {
                            ws.pauseForNetworkOutage()
                        } else {
                            _connectionStatus.value = "OFFLINE"
                            updateNotification()
                        }
                        if (previousStatus != com.jarvis.assistant.automation.network.NetworkStatus.OFFLINE) {
                            serviceScope.launch {
                                _events.emit("নেটওয়ার্ক বিচ্ছিন্ন — কথা বললে রেকর্ড হয়ে থাকবে, নেট ফিরলে সাথে সাথে সংযোগ হবে।")
                            }
                        }
                    }
                    com.jarvis.assistant.automation.network.NetworkStatus.UNSTABLE -> {
                        com.jarvis.assistant.offline.OfflineBrainRouter.refreshStatus(applicationContext)
                        if (assessment.isCaptivePortal && previousStatus != status) {
                            _connectionStatus.value = "CAPTIVE PORTAL"
                            updateNotification()
                            serviceScope.launch {
                                _events.emit("এই Wi-Fi নেটওয়ার্কে ইন্টারনেট চালাতে লগইন/সাইন-ইন প্রয়োজন।")
                            }
                        } else if (assessment.failureKind == com.jarvis.assistant.automation.network.NetworkFailureKind.MOBILE_DATA_RESTRICTED && previousStatus != status) {
                            _connectionStatus.value = "OFFLINE"
                            updateNotification()
                            serviceScope.launch {
                                _events.emit("সেটিংসে মোবাইল ডাটা ব্যবহারের অনুমতি বন্ধ করা আছে।")
                            }
                        }
                    }
                    com.jarvis.assistant.automation.network.NetworkStatus.ONLINE,
                    com.jarvis.assistant.automation.network.NetworkStatus.RESTORED -> {
                        clearRecoverableNetworkLiveError()
                        com.jarvis.assistant.automation.session.SessionStateManager.clearTransientErrorIfRecovered()
                        com.jarvis.assistant.offline.OfflineBrainRouter.refreshStatus(applicationContext)
                        val keyPool = com.jarvis.assistant.data.preferences.GeminiApiKeyManager.getPool(preferences)
                        val activeKey = keyPool.getActiveKey().trim().ifBlank { preferences.apiKey.trim() }
                        if (activeKey.isNotBlank()) {
                            val ws = liveWebSocket
                            if (ws == null) {
                                val prompt = cachedSystemPrompt?.takeIf { it.isNotBlank() }
                                    ?: withContext(Dispatchers.IO) { generateCurrentSystemPrompt() }
                                if (_isSessionOn.value) {
                                    liveWebSocket = createLiveWebSocket(activeKey, preferences, application as JarvisApp, prompt).apply {
                                        connect(serviceScope)
                                    }
                                }
                            } else if (cameFromOutage || generationChanged || !ws.isSessionReady()) {
                                ws.onNetworkConnectivityChanged(
                                    newGeneration = gen,
                                    cameFromOutage = cameFromOutage
                                )
                            } else {
                                replayNextOfflineQueueTurnIfNeeded()
                            }
                        }
                    }
                    else -> Unit
                }
                previousStatus = status
                previousGeneration = gen
            }
        }
        serviceScope.launch(Dispatchers.Main.immediate) {
            var previousAvailability: List<Any>? = null
            var previousVisualSig: List<Any>? = null
            while (isActive) {
                delay(900L)
                if (_isSessionOn.value &&
                    !PermissionHelper.hasRecordAudioPermission(this@JarvisConversationService)) {
                    Log.w("JarvisService", "Microphone permission was revoked during the live session; stopping the session")
                    stopActiveConversation()
                    serviceScope.launch { _events.emit("Jarvis paused because Microphone permission was turned off. Re-enable it in System Permissions to continue.") }
                }
                if (com.jarvis.assistant.automation.agent.AgentTaskEngine.current() != null &&
                    !PermissionHelper.isAccessibilityServiceEnabled(this@JarvisConversationService) &&
                    !com.jarvis.assistant.automation.accessibility.AccessibilityPromptCoordinator.hasPendingTask()) {
                    Log.w("JarvisService", "Accessibility was disabled during an active task; clearing task progress")
                    isAutonomousTaskRunning = false
                    com.jarvis.assistant.automation.agent.AgentTaskEngine.resetForSession()
                }
                val snapshot = com.jarvis.assistant.automation.agent.AgentTaskEngine.taskState.value
                val centralVisible = com.jarvis.assistant.automation.state.CentralTaskStateManager.hasVisibleTask()
                val legacyRunning = snapshot != null && snapshot.currentStatus !in setOf("COMPLETED", "FAILED", "CANCELLED")
                val hasRunningTask = legacyRunning || centralVisible
                val prefs = (application as JarvisApp).preferences
                val appForeground = JarvisApp.isAppForeground.value
                val showOverlay = shouldShowFloatingTaskOverlay(
                    appForeground = appForeground,
                    sessionOn = _isSessionOn.value,
                    isTaskOverlayEnabled = prefs.isTaskOverlayEnabled,
                    taskOverlayMode = prefs.taskOverlayMode,
                    hasRunningTask = hasRunningTask
                )
                val visualSig = listOf(
                    prefs.appTheme,
                    prefs.customThemeColor.orEmpty(),
                    prefs.isLivingOrbOverlayEnabled,
                    prefs.taskOverlayAvatar,
                    prefs.avatarStyle,
                    prefs.avatarScalePercent,
                    prefs.backgroundOverlayScalePercent,
                    prefs.isBackgroundOverlayPassThrough,
                    prefs.taskOverlayFreePosition,
                    prefs.avatarColorTheme,
                    prefs.isParticleAnimationEnabled,
                    prefs.isAudioWaveformEnabled,
                    prefs.isShowStatusTextEnabled,
                    prefs.taskOverlayEdge
                )
                val islandReady = VoiceSessionService.isRunning() &&
                    com.jarvis.assistant.ui.agent.FloatingVoiceController.hasActiveOverlay()
                val availability = listOf(
                    prefs.isTaskOverlayEnabled,
                    prefs.isLivingOrbOverlayEnabled,
                    PermissionHelper.hasOverlayPermission(this@JarvisConversationService),
                    prefs.taskOverlayMode,
                    visualSig,
                    appForeground,
                    _isSessionOn.value,
                    _isStandby.value,
                    hasRunningTask,
                    islandReady
                )
                if (availability != previousAvailability) {
                    previousAvailability = availability
                    if (!appForeground && (_isSessionOn.value || hasRunningTask) &&
                        !islandReady &&
                        (prefs.isDynamicIslandEnabled || prefs.isFloatingVoiceControlEnabled) &&
                        PermissionHelper.hasOverlayPermission(this@JarvisConversationService)
                    ) {
                        VoiceSessionService.start(applicationContext, forTask = hasRunningTask)
                    }
                    if (visualSig != previousVisualSig) {
                        previousVisualSig = visualSig
                        taskProgressOverlay?.reloadAvatar()
                    }
                    taskProgressOverlay?.update(if (showOverlay && legacyRunning) snapshot else null, showOverlay)
                }
            }
        }
    }

    private fun initTts() {
        try {
            tts = TextToSpeech(applicationContext) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    tts?.let { engine ->
                        engine.language = Locale.US
                        engine.setSpeechRate(0.92f)
                        engine.setPitch(0.94f)
                        selectCalmTtsVoice(engine, Locale.US)
                    }
                    tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {
                            Log.d("JarvisService", "TTS onStart: $utteranceId")
                            val lastSpoken = com.jarvis.assistant.automation.voice.VoiceResponseManager.lastSpokenText
                            vad.markTtsPlayback(true, lastSpoken)
                            com.jarvis.assistant.automation.voice.VoiceResponseManager.markTtsStarted(lastSpoken)
                            requestAudioDuckFocus()
                        }

                        override fun onDone(utteranceId: String?) {
                            Log.d("JarvisService", "TTS onDone: $utteranceId")
                            handleTtsDone(utteranceId)
                        }

                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) {
                            Log.e("JarvisService", "TTS onError: $utteranceId")
                            handleTtsDone(utteranceId)
                        }

                        override fun onError(utteranceId: String?, errorCode: Int) {
                            Log.e("JarvisService", "TTS onError: $utteranceId code: $errorCode")
                            handleTtsDone(utteranceId)
                        }
                    })
                }
            }
        } catch (e: Exception) {
            Log.e("JarvisService", "Failed to init TTS: ${e.message}")
        }
    }

    private fun handleTtsDone(utteranceId: String?) {
        val remaining = activeTtsQueueDepth.updateAndGet { cur -> (cur - 1).coerceAtLeast(0) }
        if (remaining > 0) {
            return
        }
        lastPlaybackEndTime = System.currentTimeMillis()
        vad.markTtsPlayback(false, nowMs = lastPlaybackEndTime)
        vad.resetPlaybackTracking()
        com.jarvis.assistant.automation.voice.VoiceResponseManager.markTtsFinished()
        if (audioPlayer?.isPlaying() != true) {
            abandonAudioDuckFocus()
            maybeResumeClassMediaAfterSpeech()
            if (_isSessionOn.value && _conversationState.value == ConversationState.SPEAKING) {
                setConversationState(ConversationState.IDLE)
            }
        }
    }

    private fun ensureMicrophoneForegroundService() {
        val notification = buildNotification()
        var combinedTypes = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        } else if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        } else {
            0
        }
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q &&
            com.jarvis.assistant.vision.ScreenCaptureManager.getInstance().isSharing.value) {
            combinedTypes = combinedTypes or android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        }

        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            try {
                startForeground(NOTIFICATION_ID, notification, combinedTypes)
                Log.d("JarvisService", "startForeground elevated to types=$combinedTypes")
            } catch (e: Exception) {
                Log.w("JarvisService", "startForeground with combined types failed: ${e.message}")
                try {
                    val fallbackType = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                        android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                    } else {
                        android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                    }
                    startForeground(NOTIFICATION_ID, notification, fallbackType)
                } catch (_: Exception) {
                    try {
                        startForeground(NOTIFICATION_ID, notification)
                    } catch (_: Exception) {}
                }
            }
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    fun elevateToMediaProjection(): Boolean {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            val notification = buildNotification()
            val candidates = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                intArrayOf(
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                        android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or
                        android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                        android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or
                        android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                )
            } else {
                intArrayOf(
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or
                        android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                )
            }
            for (types in candidates) {
                try {
                    startForeground(NOTIFICATION_ID, notification, types)
                    Log.i("JarvisService", "Foreground service elevated to MEDIA_PROJECTION (types=$types)")
                    return true
                } catch (sec: SecurityException) {
                    Log.w("JarvisService", "Elevation with types=$types blocked by OS (${sec.message}); trying fallback")
                } catch (e: Exception) {
                    Log.w("JarvisService", "Failed to elevate to MEDIA_PROJECTION (types=$types): ${e.message}")
                    return false
                }
            }
            return false
        }
        return true
    }

    fun demoteFromMediaProjection() {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            val notification = buildNotification()
            val types = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            } else {
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            }
            try {
                startForeground(NOTIFICATION_ID, notification, types)
                Log.i("JarvisService", "Foreground service demoted from MEDIA_PROJECTION")
            } catch (e: Exception) {
                Log.w("JarvisService", "Failed to demote from MEDIA_PROJECTION: ${e.message}")
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!com.jarvis.assistant.security.AppIdentityVerifier.isTrustedRelease(this)) {
            Log.e("JarvisService", "Blocked service start: release signing certificate did not match the configured pin")
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_ELEVATE_SCREEN_SHARE) {
            if (!elevateToMediaProjection()) {
                ensureMicrophoneForegroundService()
            }
            acquireWakeLock()
            return START_STICKY
        }
        ensureMicrophoneForegroundService()
        acquireWakeLock()

        when (intent?.action) {
            ACTION_START_CONVERSATION -> {
                val wakeTriggered = intent.getBooleanExtra(EXTRA_WAKE_TRIGGERED, false)
                val wakeSessionId = intent.getStringExtra(EXTRA_WAKE_SESSION_ID)
                val rawWakePhrase = intent.getStringExtra(EXTRA_WAKE_PHRASE)?.trim().orEmpty()
                val trailingCommand = stripWakePrefixFromCommand(rawWakePhrase)
                if (trailingCommand.isNotBlank()) {
                    pendingWakeCommandAfterStart = trailingCommand
                }
                com.jarvis.assistant.audio.JarvisSoundEffects.playWakeSound()
                beginActiveConversation(wakeTriggered = wakeTriggered, wakeSessionId = wakeSessionId)
            }
            ACTION_ENTER_STANDBY -> enterStandby(announce = false, forceCloseAllOverlays = false)
            ACTION_HANG_UP_TO_STANDBY -> {
                com.jarvis.assistant.automation.session.SessionStateManager.requestHangUp()
            }
            ACTION_TOGGLE_MIC -> {
                toggleMicMute()
                updateNotification()
            }
            ACTION_STOP_ALL -> {
                fullStop()
                return START_NOT_STICKY
            }
            else -> {
                // System restarted service or restarted after recents removal
                if (!_isSessionOn.value && !_isStandby.value) {
                    enterStandby(announce = false)
                }
            }
        }
        return START_STICKY
    }

    // ---------------------------------------------------------------------
    // Active conversation
    // ---------------------------------------------------------------------

    private suspend fun generateCurrentSystemPrompt(): String {
        val app = application as? JarvisApp ?: return ""
        return withContext(Dispatchers.IO) {
            val memoryContext = app.memoryManager.getSystemPromptContext()
            val socialMediaContext = com.jarvis.assistant.data.social.SocialMediaDataRepository.buildPromptSummary(this@JarvisConversationService)
            val favSong = app.memoryManager.resolveSongQuery("my favorite song")
            com.jarvis.assistant.util.PromptGenerator.generateSystemPrompt(
                personality = preferences.personality,
                userName = preferences.userName,
                memoryContext = memoryContext,
                favoriteSong = favSong,
                userBirthday = preferences.userBirthday,
                userLocation = preferences.userLocation,
                isTorchOn = app.phoneControlManager.isTorchOn,
                language = preferences.language,
                isSilentExecutionMode = preferences.isSilentExecutionMode,
                conversationContextSummary = app.conversationContextManager.buildPromptContextSummary(),
                socialMediaContext = socialMediaContext
            )
        }
    }

    private val sessionGeneration = java.util.concurrent.atomic.AtomicLong(0L)
    private var beginConversationJob: Job? = null

    private fun beginActiveConversation(wakeTriggered: Boolean = false, wakeSessionId: String? = null) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            Handler(Looper.getMainLooper()).post { beginActiveConversation(wakeTriggered, wakeSessionId) }
            return
        }
        if (_isSessionOn.value || beginConversationJob?.isActive == true) return
        val activeGen = sessionGeneration.incrementAndGet()
        beginConversationJob = serviceScope.launch(Dispatchers.Main.immediate) {
            val app = application as JarvisApp
            val preferences = app.preferences
            // Wait for EncryptedSharedPreferences on cold background wake-ups (Default Assistant / Boot / Standby)
            preferences.awaitSecurePrefsReady()
            if (sessionGeneration.get() != activeGen || _isSessionOn.value) return@launch

            val keyPool = com.jarvis.assistant.data.preferences.GeminiApiKeyManager.getPool(preferences)
            val apiKey = keyPool.getActiveKey().trim().ifBlank { preferences.apiKey.trim() }
            val offlineBrainStatus = com.jarvis.assistant.offline.OfflineBrainRouter.refreshStatus(applicationContext)
            if (apiKey.isBlank() && !offlineBrainStatus.hasInstalledLlm) {
                _liveError.value = JarvisLiveError(
                    title = "API কী অথবা অফলাইন মডেল প্রয়োজন",
                    message = "Gemini API Key সেট করুন অথবা Offline AI Hub থেকে Gemma / Qwen মডেল ডাউনলোড করুন।",
                    errorCode = "API_KEY_MISSING",
                    actionText = "সেটিংস / অফলাইন হাব"
                )
                serviceScope.launch { _events.emit("অনুগ্রহ করে API Key বা একটি অফলাইন AI মডেল সেট করুন।") }
                if (wakeTriggered && com.jarvis.assistant.wake.WakeWordRuntimeController.isBackgroundMonitoringEnabled(applicationContext)) {
                    enterStandby(announce = false)
                } else {
                    fullStop()
                }
                return@launch
            }

            if (!PermissionHelper.hasRecordAudioPermission(this@JarvisConversationService)) {
                _liveError.value = JarvisLiveError(
                    title = "PERMISSIONS REQUIRED",
                    message = "Jarvis requires Microphone permission to run. Please grant it in Authorizations.",
                    errorCode = "PERMISSIONS_MISSING",
                    actionText = "GRANT PERMISSIONS"
                )
                serviceScope.launch { _events.emit("Please allow Microphone permission in Settings to use Jarvis.") }
                fullStop()
                return@launch
            }

            val hadStandbyActive = _isStandby.value || (pcmWakeEngine?.isRunning() == true) ||
                com.jarvis.assistant.wake.WakeWordRuntimeController.runtimeSnapshot.value.isMicCapturingForWakeWord

            val shouldConnectCloud = apiKey.isNotBlank() &&
                offlineBrainStatus.routingMode != com.jarvis.assistant.offline.AiRoutingMode.FORCE_OFFLINE &&
                offlineBrainStatus.isNetworkAvailable
            if (shouldConnectCloud) {
                com.jarvis.assistant.network.GeminiLiveWebSocket.preWarmConnection()
            }
            com.jarvis.assistant.wake.WakeWordRuntimeController.notifyVoiceSessionStarted(wakeSessionId)
            com.jarvis.assistant.automation.agent.AgentTaskEngine.resetForSession()
            isAutonomousContinuationTurn = false
            synchronized(autonomousAudioLock) {
                autonomousAudioBuffer.clear()
                autonomousAudioBufferBytes = 0
            }
            synchronized(autonomousSpokenFingerprints) {
                autonomousSpokenFingerprints.clear()
                autonomousSpokenUpdateCount = 0
            }
            exitStandbyListening()
            if (wakeTriggered && preferences.isMicMuted) {
                preferences.isMicMuted = false
                _isMicMuted.value = false
            }

            _liveError.value = null
            _isSessionOn.value = true
            _isStandby.value = false
            VoiceSessionService.start(applicationContext)
            com.jarvis.assistant.ui.agent.ScreenHighlightOverlay.clear()
            com.jarvis.assistant.teaching.TeachingOverlayCoordinator.stopScreenHighlightsAndHideOverlay()

            lastResponseTimedOut = false
            val now = System.currentTimeMillis()
            lastUserSpeechDetectedTime = now
            lastOwnerVerifiedTimestamp = now
            isCurrentTurnOwnerVoiceVerified = !preferences.isOwnerVoiceEnabled || !preferences.hasOwnerVoiceProfile()
            pendingToolCalls.clear()
            hasSpeechInCurrentUtterance = false
            hasSignalledUtteranceEnd = false
            suppressAudioUntilTurnComplete = false
            currentTurnAssistantText.clear()
            currentTurnUserText.clear()
            _liveUserTranscript.value = ""
            _liveAssistantResponse.value = ""
            vad.setSensitivity(preferences.vadSensitivity)
            vad.setSilenceHangoverMs(SPEECH_END_SILENCE_MS)
            vad.resetUtterance()
            vad.resetPlaybackTracking()

            audioPlayer = AudioPlayer(
                onPlaybackStateChanged = { isPlaying ->
                    if (isPlaying) {
                        requestAudioDuckFocus()
                        setConversationState(ConversationState.SPEAKING)
                    } else {
                        if (tts?.isSpeaking != true) {
                            abandonAudioDuckFocus()
                            vad.markTtsPlayback(false)
                            com.jarvis.assistant.automation.voice.VoiceResponseManager.markTtsFinished()
                        }
                        if (!bargeInFlushInProgress) {
                            lastPlaybackEndTime = System.currentTimeMillis()
                        }
                        vad.resetPlaybackTracking()
                        val awaitingPendingLiveReply = thinkingTimeoutJob?.isActive == true && audioChunksReceivedInTurn == 0
                        if (!awaitingPendingLiveReply) {
                            finalizeTurn()
                            maybeResumeClassMediaAfterSpeech()
                            if (_isSessionOn.value && !hasSpeechInCurrentUtterance && _conversationState.value != ConversationState.LISTENING) {
                                setConversationState(ConversationState.IDLE)
                            }
                        }
                    }
                },
                onPlaybackAmplitude = { amp ->
                    vad.updatePlaybackAmplitude(amp)
                    if (_conversationState.value == ConversationState.SPEAKING) {
                        val shapedAmp = (Math.pow(amp.coerceIn(0f, 1f).toDouble(), 0.65).toFloat() * 1.15f).coerceIn(0f, 1f)
                        val playbackFreq = com.jarvis.assistant.audio.AudioFrequencyData(
                            amplitude = shapedAmp,
                            pitchHz = 180f,
                            bass = (shapedAmp * 0.78f).coerceIn(0f, 1f),
                            mid = (shapedAmp * 0.94f).coerceIn(0f, 1f),
                            high = (shapedAmp * 0.56f).coerceIn(0f, 1f)
                        )
                        publishUiAudioLevel(playbackFreq, forceImmediate = amp == 0f)
                    }
                }
            ).apply { start() }

            // Start microphone capture IMMEDIATELY before waiting on prompt assembly / WebSocket handshake
            // so anything spoken right after opening the app streams straight into the 12s pre-connect buffer.
            if (sessionGeneration.get() == activeGen && _isSessionOn.value && audioRecorder == null) {
                startConversationAudioRecorder(
                    preferences = preferences,
                    wakeTriggered = wakeTriggered,
                    wakeSessionId = wakeSessionId
                )
            }

            Handler(Looper.getMainLooper()).post {
                if (_isSessionOn.value) {
                    headsetAudioRouter?.start()
                }
            }

            startInactivityTimer()
            startKeyRecoveryWatcher(preferences, app)
            setConversationState(ConversationState.IDLE)
            updateNotification()

            // Warm up offline STT + LLM in background if installed for sub-second failover or offline mode
            if (offlineBrainStatus.hasInstalledLlm || offlineBrainStatus.hasInstalledStt) {
                serviceScope.launch(Dispatchers.IO) {
                    if (offlineBrainStatus.hasInstalledStt) {
                        com.jarvis.assistant.offline.audio.OfflineSttEngine.ensureLoaded(applicationContext)
                    }
                    if (offlineBrainStatus.hasInstalledLlm && offlineBrainStatus.effectiveOfflineActive) {
                        com.jarvis.assistant.offline.llm.OfflineLlmManager.warmupActiveModel(applicationContext)
                    }
                }
            }

            if (offlineBrainStatus.effectiveOfflineActive || !shouldConnectCloud) {
                _connectionStatus.value = if (offlineBrainStatus.hasInstalledLlm || !offlineBrainStatus.isNetworkAvailable) "OFFLINE" else "READY"
                updateNotification()
                pendingWakeCommandAfterStart?.takeIf { it.isNotBlank() }?.let { wakeCmd ->
                    pendingWakeCommandAfterStart = null
                    runOfflineVoiceTurn(pcmAudioBytes = null, explicitTextPrompt = wakeCmd)
                }
            }

            // Connect Gemini Live WebSocket in parallel when API key is configured and not FORCE_OFFLINE
            if (apiKey.isNotBlank() && offlineBrainStatus.routingMode != com.jarvis.assistant.offline.AiRoutingMode.FORCE_OFFLINE) {
                serviceScope.launch(Dispatchers.IO) {
                    val preloaded = cachedSystemPrompt?.takeIf { it.isNotBlank() }
                        ?: runCatching { promptPreloadDeferred?.await() }.getOrNull()?.takeIf { it.isNotBlank() }
                    val systemPrompt = preloaded ?: generateCurrentSystemPrompt().also {
                        cachedSystemPrompt = it
                    }

                    withContext(Dispatchers.Main) {
                        if (!_isSessionOn.value || sessionGeneration.get() != activeGen) return@withContext
                        val ws = createLiveWebSocket(apiKey, preferences, app, systemPrompt)
                        liveWebSocket = ws
                        if (com.jarvis.assistant.automation.network.NetworkRecoveryManager.isNetworkCurrentlyPermitted()) {
                            ws.connect(serviceScope)
                        } else {
                            ws.pauseForNetworkOutage()
                        }
                    }

                    // Refresh prompt cache asynchronously for the next session
                    val refreshed = generateCurrentSystemPrompt()
                    if (refreshed.isNotBlank()) {
                        cachedSystemPrompt = refreshed
                    }
                }
            }

            serviceScope.launch(Dispatchers.IO) {
                com.jarvis.assistant.data.social.SocialMediaDataRepository.initialize(applicationContext)
                com.jarvis.assistant.util.BuiltInChromeEngine.preWarmConnections()
            }
        }
    }

    private fun verifyKeyRemoteQuick(apiKey: String): Boolean {
        return try {
            val request = okhttp3.Request.Builder()
                .url("https://generativelanguage.googleapis.com/v1beta/models?key=$apiKey")
                .build()
            keyProbeHttpClient.newCall(request).execute().use { it.isSuccessful }
        } catch (_: Exception) {
            false
        }
    }

    private fun startKeyRecoveryWatcher(preferences: com.jarvis.assistant.data.preferences.AppPreferences, app: JarvisApp) {
        keyRecoveryJob?.cancel()
        keyRecoveryJob = serviceScope.launch(Dispatchers.IO) {
            val pool = com.jarvis.assistant.data.preferences.GeminiApiKeyManager.getPool(preferences)
            while (isActive && _isSessionOn.value) {
                delay(20_000L)
                if (!_isSessionOn.value || !pool.hasAnyCooledDownKeys()) continue
                if (pool.earliestCooldownRemainingMs() == 0L) {
                    val event = pool.checkCooldownRecovery { candidate -> verifyKeyRemoteQuick(candidate) }
                    if (event != null) {
                        com.jarvis.assistant.audio.JarvisSoundEffects.playKeySwitchSound()
                        Log.i("JarvisService", "Recovered primary/earlier Gemini key: ${event.toLabel}")
                        serviceScope.launch { _events.emit("Restored ${event.toLabel} (${event.toMaskedKey})") }
                        reconnectWithActiveKey(preferences, app)
                    }
                }
            }
        }
    }

    private fun handleKeyRotation(
        failedKey: String,
        isInvalidKey: Boolean,
        reason: String,
        preferences: com.jarvis.assistant.data.preferences.AppPreferences,
        app: JarvisApp
    ): Boolean {
        synchronized(keyRotationLock) {
            val now = System.currentTimeMillis()
            if (isRotatingApiKey && (now - lastKeyRotationTimeMs) < 1500L) {
                return true
            }
            val pool = com.jarvis.assistant.data.preferences.GeminiApiKeyManager.getPool(preferences)
            val event = pool.rotateOnError(failedKey, isInvalidKey, reason) ?: return false
            isRotatingApiKey = true
            lastKeyRotationTimeMs = now

            Log.w("JarvisService", "API key rotated (${event.reason}): ${event.fromLabel} -> ${event.toLabel} (${event.toMaskedKey})")
            com.jarvis.assistant.audio.JarvisSoundEffects.playKeySwitchSound()
            serviceScope.launch {
                _events.emit("API Auto-Switched → ${event.toLabel} (${event.toMaskedKey})")
            }
            reconnectWithActiveKey(preferences, app)
            return true
        }
    }

    private fun reconnectWithActiveKey(preferences: com.jarvis.assistant.data.preferences.AppPreferences, app: JarvisApp) {
        serviceScope.launch(Dispatchers.IO) {
            try {
                val activeKey = com.jarvis.assistant.data.preferences.GeminiApiKeyManager.getPool(preferences).getActiveKey().trim()
                if (activeKey.isBlank()) {
                    isRotatingApiKey = false
                    return@launch
                }
                val prompt = generateCurrentSystemPrompt()
                preserveTaskOnNextConnect = isAutonomousTaskRunning
                withContext(Dispatchers.Main) {
                    if (!_isSessionOn.value) {
                        isRotatingApiKey = false
                        return@withContext
                    }
                    liveWebSocket?.disconnectQuietly("Switching API key")
                    liveWebSocket = createLiveWebSocket(activeKey, preferences, app, prompt).apply {
                        connect(serviceScope)
                    }
                    isRotatingApiKey = false
                }
            } catch (e: Exception) {
                isRotatingApiKey = false
                Log.e("JarvisService", "Failed reconnecting with rotated key: ${e.message}", e)
            }
        }
    }

    private fun createLiveWebSocket(
        apiKey: String,
        preferences: com.jarvis.assistant.data.preferences.AppPreferences,
        app: JarvisApp,
        systemPrompt: String
    ): GeminiLiveWebSocket {
        return GeminiLiveWebSocket(
            apiKey = apiKey,
            model = preferences.aiModel,
            voiceName = preferences.voice,
            systemPrompt = systemPrompt,
            listener = object : GeminiLiveWebSocket.Listener {
                override fun onQuotaExceeded(failedKey: String, reason: String): Boolean {
                    return handleKeyRotation(failedKey, isInvalidKey = false, reason = reason, preferences = preferences, app = app)
                }

                override fun onInvalidApiKey(failedKey: String, reason: String): Boolean {
                    return handleKeyRotation(failedKey, isInvalidKey = true, reason = reason, preferences = preferences, app = app)
                }

                override fun onConnectionStateChanged(status: String) {
                    _connectionStatus.value = status
                    updateNotification()
                    if (status == "CONFIGURING..." || status == "LIVE") {
                        clearRecoverableNetworkLiveError()
                        com.jarvis.assistant.automation.session.SessionStateManager.clearTransientErrorIfRecovered()
                    }
                    if (status == "LIVE") {
                        _liveError.value = null
                        isRotatingApiKey = false
                        com.jarvis.assistant.automation.knowledge.KnowledgeGraphManager.upsertSource(
                            com.jarvis.assistant.automation.knowledge.KnowledgeSourceNode(
                                id = "model:gemini_live",
                                type = com.jarvis.assistant.automation.knowledge.SourceType.AI_MODEL,
                                title = preferences.aiModel.substringAfterLast('/').ifBlank { "gemini-live" },
                                subtitle = "Live Multimodal Connected",
                                status = com.jarvis.assistant.automation.knowledge.SourceStatus.INDEXED,
                                relevanceScore = 0.90f,
                                iconKey = "gemini"
                            )
                        )
                        val keepTask = preserveTaskOnNextConnect
                        preserveTaskOnNextConnect = false
                        // Pre-warm search HTTP connection pool so web searches complete in milliseconds.
                        serviceScope.launch(Dispatchers.IO) {
                            com.jarvis.assistant.util.BuiltInChromeEngine.preWarmConnections()
                        }
                        // Flush any speech chunks captured during the connection handshake
                        serviceScope.launch(Dispatchers.Default) {
                            while (!preConnectAudioQueue.isEmpty()) {
                                val chunk = preConnectAudioQueue.poll() ?: break
                                liveWebSocket?.sendAudioChunk(chunk)
                            }
                        }
                        if (!keepTask) {
                            // Reset autonomous task state on fresh connection
                            isAutonomousTaskRunning = false
                            isAutonomousContinuationTurn = false
                            synchronized(autonomousAudioLock) {
                                autonomousAudioBuffer.clear()
                                autonomousAudioBufferBytes = 0
                            }
                            autonomousStepCount = 0
                            autonomousLoopJob?.cancel()
                            autonomousLoopJob = null
                        } else if (isAutonomousTaskRunning && autonomousTaskGoal.isNotBlank()) {
                            serviceScope.launch {
                                delay(60L)
                                if (_isSessionOn.value && isAutonomousTaskRunning && liveWebSocket?.isSessionReady() == true) {
                                    val screen = try {
                                        com.jarvis.assistant.vision.VisualTaskOrchestrator.getInstance().inspectScreen(waitForContent = false)
                                    } catch (_: Exception) { "" }
                                    liveWebSocket?.sendClientContent(
                                        "Connection seamlessly resumed on backup API key. Continue autonomous task '$autonomousTaskGoal' from current screen: ${screen.take(4000)}"
                                    )
                                }
                            }
                        }
                        if (_conversationState.value != ConversationState.SPEAKING &&
                            _conversationState.value != ConversationState.ACKNOWLEDGING &&
                            _conversationState.value != ConversationState.THINKING
                        ) {
                            setConversationState(ConversationState.IDLE)
                        }
                        // Do not auto-send a synthetic "Hey Jarvis" introduction on connect;
                        // wait silently for the user's actual utterance.
                        val queuedText = pendingQueuedTextTurn
                        if (queuedText != null) {
                            pendingQueuedTextTurn = null
                            currentTurnSource = com.jarvis.assistant.data.model.ChatTurn.SOURCE_TEXT
                            currentTurnUserText.clear()
                            currentTurnUserText.append(queuedText.first)
                            currentTurnAssistantText.clear()
                            currentVoiceTurnId = queuedText.second
                            _liveUserTranscript.value = queuedText.first
                            liveWebSocket?.sendClientContent(queuedText.first)
                        } else {
                            val wakeTrailing = pendingWakeCommandAfterStart
                            if (!wakeTrailing.isNullOrBlank()) {
                                pendingWakeCommandAfterStart = null
                                currentTurnSource = com.jarvis.assistant.data.model.ChatTurn.SOURCE_VOICE
                                currentTurnUserText.clear()
                                currentTurnUserText.append(wakeTrailing)
                                currentTurnAssistantText.clear()
                                _liveUserTranscript.value = wakeTrailing
                                liveWebSocket?.sendClientContent(wakeTrailing)
                            } else {
                                replayNextOfflineQueueTurnIfNeeded()
                            }
                        }
                    }
                }

                        override fun onSetupAccepted(model: String, thinkingMode: String) {
                            activeThinkingModelConfig = thinkingMode
                            com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logThinking(
                                action = "live_setup_accepted",
                                modelOrProvider = model,
                                detail = "thinkingConfig=$thinkingMode, clientSilenceMs=$SPEECH_END_SILENCE_MS, serverSilenceMs=420",
                                verified = thinkingMode != "NONE",
                                taskName = autonomousTaskGoal
                            )
                        }

                        override fun onSetupConfigFallback(model: String, fromMode: String, toMode: String, reason: String) {
                            activeThinkingModelConfig = toMode
                            com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logThinking(
                                action = "thinking_config_fallback",
                                modelOrProvider = model,
                                detail = "from=$fromMode -> to=$toMode | reason=$reason",
                                verified = false,
                                taskName = autonomousTaskGoal
                            )
                        }

                        override fun onThinkingReceived(thoughtChunk: String, isLeak: Boolean) {
                            val now = System.currentTimeMillis()
                            thinkingTokensSeenInTurn++
                            if (firstThoughtAtMs == 0L) {
                                firstThoughtAtMs = now
                            }
                            val elapsedMs = if (lastSpeechEndTimestampMs > 0L) (now - lastSpeechEndTimestampMs).coerceAtLeast(0L) else 0L
                            com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logThinking(
                                action = if (isLeak) "model_thinking_leak" else "model_thought_token",
                                target = currentTurnUserText.toString().trim().take(120),
                                modelOrProvider = preferences.aiModel,
                                durationMs = elapsedMs,
                                detail = thoughtChunk.trim().take(520),
                                verified = false,
                                taskName = autonomousTaskGoal
                            )
                        }

                        override fun onAudioDataReceived(pcmData: ByteArray) {
                            thinkingTimeoutJob?.cancel()
                            thinkingTimeoutJob = null
                            acknowledgeToThinkingJob?.cancel()
                            acknowledgeToThinkingJob = null
                            lastResponseTimedOut = false
                            recordThinkingPhaseOutcome("thinking_to_first_audio")
                            if (lastSpeechEndTimestampMs > 0L && !loggedLatencyForCurrentTurn) {
                                loggedLatencyForCurrentTurn = true
                                val latencyMs = (System.currentTimeMillis() - lastSpeechEndTimestampMs)
                                if (latencyMs in 1L..30_000L) {
                                    com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logVoiceLatency(
                                        action = "speech_to_first_audio",
                                        durationMs = latencyMs,
                                        modelOrProvider = preferences.aiModel,
                                        detail = "First voice response frame in ${latencyMs}ms (thinkingConfig=${activeThinkingModelConfig.ifBlank { "default" }}, thoughtTokens=$thinkingTokensSeenInTurn)",
                                        taskName = autonomousTaskGoal
                                    )
                                    com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logProcessingStage(
                                        stage = "gemini_live_ttft",
                                        waitReason = "network_and_live_inference",
                                        action = "speech_to_first_audio",
                                        durationMs = latencyMs,
                                        modelOrProvider = preferences.aiModel,
                                        detail = "thoughtTokens=$thinkingTokensSeenInTurn",
                                        verified = true,
                                        taskName = autonomousTaskGoal
                                    )
                                }
                            }
                            if (suppressAudioUntilTurnComplete ||
                                com.jarvis.assistant.automation.intelligence.LiveDictationController.isArmedOrCapturing()
                            ) {
                                Log.w("JarvisService", "onAudioDataReceived: Audio suppressed (dictation/interrupt)")
                                return
                            }
                            // Silent execution applies to task narration, while leaving ordinary
                            // conversation audible. Read the preference dynamically so toggling
                            // it during a session takes effect immediately.
                            if (preferences.isSilentExecutionMode &&
                                (isAutonomousTaskRunning || hasExecutedCommandInCurrentTurn || !lastCompletedTaskSummary.isNullOrBlank())
                            ) {
                                audioPlayer?.flush()
                                return
                            }
                            if (isAutonomousContinuationTurn) {
                                synchronized(autonomousAudioLock) {
                                    if (autonomousAudioBufferBytes + pcmData.size <= 2_000_000) {
                                        autonomousAudioBuffer += pcmData.copyOf()
                                        autonomousAudioBufferBytes += pcmData.size
                                    }
                                }
                                return
                            }
                            audioChunksReceivedInTurn++
                            if (audioChunksReceivedInTurn % 25 == 1) {
                                Log.d("JarvisService", "Streaming audio chunk #$audioChunksReceivedInTurn (${pcmData.size} bytes) to AudioPlayer")
                            }
                            setConversationState(ConversationState.SPEAKING)
                            audioPlayer?.enqueueAudio(pcmData)
                        }

                        override fun onAssistantTextReceived(textChunk: String) {
                            if (textChunk.isEmpty()) return
                            thinkingTimeoutJob?.cancel()
                            thinkingTimeoutJob = null
                            acknowledgeToThinkingJob?.cancel()
                            acknowledgeToThinkingJob = null
                            lastResponseTimedOut = false
                            recordThinkingPhaseOutcome("thinking_to_first_text")
                            synchronized(currentTurnAssistantText) {
                                val chunkToAppend = if (currentTurnAssistantText.isNotEmpty() && currentTurnAssistantText.last() == ' ') {
                                    textChunk.trimStart()
                                } else {
                                    textChunk
                                }
                                if (chunkToAppend.isNotEmpty()) {
                                    if (currentTurnAssistantText.isNotEmpty()) {
                                        val lastChar = currentTurnAssistantText.last()
                                        val firstChar = chunkToAppend.first()
                                        if (!Character.isWhitespace(lastChar) && !Character.isWhitespace(firstChar)) {
                                            if (Character.isLetterOrDigit(firstChar) || firstChar == '(' || firstChar == '[') {
                                                currentTurnAssistantText.append(' ')
                                            }
                                        }
                                    }
                                    currentTurnAssistantText.append(chunkToAppend)
                                }
                            }
                            val accumulatedAssistant = currentTurnAssistantText.toString().trim()
                            _liveAssistantResponse.value = accumulatedAssistant
                            val nowPersist = System.currentTimeMillis()
                            val ownerAllowed = !preferences.isOwnerVoiceEnabled ||
                                !preferences.hasOwnerVoiceProfile() ||
                                isCurrentTurnOwnerVoiceVerified
                            if (ownerAllowed && accumulatedAssistant.isNotEmpty() && (nowPersist - lastAssistantTranscriptPersistMs) >= 260L) {
                                lastAssistantTranscriptPersistMs = nowPersist
                                persistVoiceTurnAsync(
                                    userText = currentTurnUserText.toString().trim(),
                                    jarvisText = accumulatedAssistant,
                                    source = currentTurnSource,
                                    sessionId = currentUtteranceSessionId
                                )
                            }
                            Log.d("JarvisService", "Assistant text so far: '${accumulatedAssistant.lowercase(Locale.ROOT)}'")
                        }

                        override fun onUserTextReceived(textChunk: String) {
                            val now = System.currentTimeMillis()
                            val trimmed = textChunk.trim()
                            if (trimmed.isNotEmpty()) {
                                val isAssistantSpeakingNow = (audioPlayer?.isPlaying() == true) ||
                                    (tts?.isSpeaking == true) ||
                                    com.jarvis.assistant.automation.voice.VoiceResponseManager.isTtsSpeaking.value
                                val lastAssistantRef = com.jarvis.assistant.automation.voice.VoiceResponseManager.lastSpokenText
                                    .ifBlank { currentTurnAssistantText.toString().trim() }
                                val hasHeadsetNow = headsetAudioRouter?.isHeadsetConnected() == true
                                val ownerConfigured = preferences.isOwnerVoiceEnabled && preferences.hasOwnerVoiceProfile()
                                val explicitWakeOrQuestionCue = trimmed.contains("jarvis", ignoreCase = true) ||
                                    trimmed.contains("জার্ভিস") || trimmed.contains("জারভিস") ||
                                    trimmed.contains("?") ||
                                    com.jarvis.assistant.automation.command.StandbyAndCloseCommandMatcher.isExplicitStandbyOrMinimizeCommand(trimmed)
                                val hasLocalVad = hasSpeechInCurrentUtterance ||
                                    vad.isSpeechActive ||
                                    (now - lastUserSpeechDetectedTime) < 3_000L
                                val speechSource = vad.classifyUtteranceSource(
                                    transcript = trimmed,
                                    lastAssistantUtterance = lastAssistantRef,
                                    isAssistantSpeaking = isAssistantSpeakingNow,
                                    externalMediaPlaying = isExternalMediaPlayingNow(),
                                    nowMs = now,
                                    lastPlaybackEndTimeMs = lastPlaybackEndTime,
                                    hasHeadset = hasHeadsetNow,
                                    ownerVoiceConfigured = ownerConfigured,
                                    ownerVoiceVerified = isCurrentTurnOwnerVoiceVerified,
                                    explicitWakeOrQuestionCue = explicitWakeOrQuestionCue,
                                    hasLocalVadActivity = hasLocalVad
                                )
                                if (speechSource == com.jarvis.assistant.audio.VoiceActivityDetector.SpeechSource.JARVIS_TTS) {
                                    Log.i("JarvisService", "Filtered self-hearing TTS echo transcript: '$trimmed'")
                                    return
                                }
                                if (speechSource == com.jarvis.assistant.audio.VoiceActivityDetector.SpeechSource.BACKGROUND_MEDIA) {
                                    Log.i("JarvisService", "Ignored loudspeaker media transcript: '$trimmed'")
                                    return
                                }
                                lastRecentUserUtterance = trimmed
                                lastRecentUserUtteranceTimeMs = now
                            }
                            lastUserSpeechDetectedTime = now
                            if (trimmed.isNotEmpty()) {
                                suppressAudioResetJob?.cancel()
                                suppressAudioUntilTurnComplete = false
                                val startsNewUserTurn = currentTurnUserText.isEmpty()
                                if (startsNewUserTurn) {
                                    firstThoughtAtMs = 0L
                                    thinkingTokensSeenInTurn = 0
                                    lastThinkingTurnSummaryLogged = false
                                    pushFreshScreenShareFrameAsync("user_transcript_turn_start", minSentAgeMs = 200L)
                                    maybePauseMediaForVideoQuestion(trimmed)
                                }
                                val answeringTaskBlocker = startsNewUserTurn && isAutonomousTaskRunning && autonomousWaitingForUser
                                if (answeringTaskBlocker) {
                                    autonomousWaitingForUser = false
                                    com.jarvis.assistant.automation.agent.AgentTaskEngine.resumeAfterUserInput()
                                }
                                val isCancelSpeech = isStopCommand(trimmed) || com.jarvis.assistant.automation.command.CommandParser.isStopAutomationPhrase(trimmed)
                                val isCancelAllSpeech = com.jarvis.assistant.automation.command.CommandParser.isStopAllAutomationPhrase(trimmed)
                                if (isAutonomousTaskRunning && !isExplicitContinuationUtterance(trimmed) && !answeringTaskBlocker) {
                                    if (isCancelSpeech) {
                                        Log.i("JarvisService", "Stop/cancel speech interrupting task (clearAll=$isCancelAllSpeech).")
                                        mediaClassTutor.reset()
                                        userSpeechBargeInGeneration.incrementAndGet()
                                        cancelAllActiveTools(clearStack = isCancelAllSpeech)
                                        autonomousTaskGoal = ""
                                        autonomousContinuationAttempts = 0
                                        bulkEndOfListVerified = false
                                        bulkNoProgressScrollCount = 0
                                        lastBulkScreenSignature = null
                                        autoResumeAwaitingResponse = false
                                        stopHandledInCurrentTurn = true
                                        if (isCancelAllSpeech) stopAllHandledInCurrentTurn = true
                                    } else if (
                                        com.jarvis.assistant.automation.agent.AutonomousTaskCoordinator.shouldHydrateSameTurnTranscript(
                                            isTaskRunning = true,
                                            currentGoal = autonomousTaskGoal,
                                            incomingTranscript = trimmed,
                                            taskStartedAtMs = autonomousTaskStartedAtMs,
                                            nowMs = now,
                                            confirmedNewVadUtteranceSinceStart = confirmedNewVadUtteranceSinceTaskStart
                                        )
                                    ) {
                                        val hydrated = com.jarvis.assistant.automation.agent.AutonomousTaskCoordinator.mergeStreamingGoal(
                                            autonomousTaskGoal,
                                            trimmed
                                        )
                                        if (hydrated != autonomousTaskGoal) {
                                            autonomousTaskGoal = hydrated
                                            com.jarvis.assistant.automation.agent.AgentTaskEngine.updateGoalIfPlaceholder(hydrated)
                                            currentAutonomousCentralTaskId?.let { tid ->
                                                com.jarvis.assistant.automation.state.CentralTaskStateManager.updateCommandIfPlaceholder(tid, hydrated)
                                            }
                                            Log.i("JarvisService", "Hydrated late same-turn goal without interrupting active task: '$hydrated'")
                                        }
                                    } else if (startsNewUserTurn) {
                                        Log.i("JarvisService", "New user speech/question interrupted active task -> holding task cleanly on LIFO stack.")
                                        userSpeechBargeInGeneration.incrementAndGet()
                                        isAutonomousContinuationTurn = false
                                        autoResumeAwaitingResponse = false
                                        liveWebSocket?.sendClientInterrupt()
                                        pauseActiveAutomationForUserSpeech("Interrupted by user speech: ${trimmed.take(40)}")
                                        bulkEndOfListVerified = false
                                        bulkNoProgressScrollCount = 0
                                        lastBulkScreenSignature = null
                                    }
                                } else if (startsNewUserTurn && !isAutonomousTaskRunning && !isExplicitContinuationUtterance(trimmed)) {
                                    userSpeechBargeInGeneration.incrementAndGet()
                                }
                                if (startsNewUserTurn && autonomousHardStop) {
                                    val resumeExistingTask = isExplicitContinuationUtterance(trimmed) && autonomousTaskGoal.isNotBlank() &&
                                        com.jarvis.assistant.automation.agent.AgentTaskEngine.current() != null
                                    Log.i("JarvisService", if (resumeExistingTask) "User requested continuation; preserving the original task and resuming from fresh UI." else "New user request received: clearing automation hard stop.")
                                    autonomousHardStop = false
                                    autonomousContinuationAttempts = 0
                                    consecutiveToolFailures = 0
                                    sameToolRepeatCount = 0
                                    lastToolSignature = ""
                                    if (resumeExistingTask) {
                                        isAutonomousTaskRunning = true
                                        autonomousStepCount = 0
                                        com.jarvis.assistant.automation.agent.AgentTaskEngine.resumeAfterUserInput()
                                    } else {
                                        isAutonomousTaskRunning = false
                                        autonomousStepCount = 0
                                        autonomousTaskGoal = ""
                                    }
                                }
                                if (currentTurnUserText.isNotEmpty() && !currentTurnUserText.endsWith(" ")) {
                                    currentTurnUserText.append(" ")
                                }
                                currentTurnUserText.append(trimmed)
                                val accumulatedUser = currentTurnUserText.toString().trim()
                                _liveUserTranscript.value = accumulatedUser
                                com.jarvis.assistant.automation.knowledge.KnowledgeGraphManager.activateForUserQuery(
                                    accumulatedUser
                                )
                                com.jarvis.assistant.automation.knowledge.KnowledgeGraphManager.upsertCommandNote(
                                    accumulatedUser,
                                    com.jarvis.assistant.automation.knowledge.SourceStatus.ACTIVE
                                )
                                val spokenDomain = com.jarvis.assistant.automation.knowledge.AppIconUriCache.extractDomain(accumulatedUser)
                                if (spokenDomain.isNotBlank()) {
                                    com.jarvis.assistant.automation.knowledge.AppIconUriCache.fetchWebsiteFaviconAsync(spokenDomain) { dom, uri ->
                                        com.jarvis.assistant.automation.knowledge.KnowledgeGraphManager.updateNodeIconDataUri(
                                            "web:$dom", uri, dom
                                        )
                                    }
                                }
                                val ownerOk = !preferences.isOwnerVoiceEnabled ||
                                    !preferences.hasOwnerVoiceProfile() ||
                                    isCurrentTurnOwnerVoiceVerified
                                if (ownerOk) {
                                    currentTurnSource = com.jarvis.assistant.data.model.ChatTurn.SOURCE_VOICE
                                    scheduleDebouncedUserTurnPersist(
                                        userText = accumulatedUser,
                                        jarvisText = currentTurnAssistantText.toString().trim(),
                                        source = currentTurnSource,
                                        sessionId = currentUtteranceSessionId
                                    )
                                }
                                if (_conversationState.value == ConversationState.IDLE) {
                                    setConversationState(ConversationState.LISTENING)
                                }
                            }
                            lastResponseTimedOut = false
                            updateNotification()
                            val userText = currentTurnUserText.toString().lowercase(Locale.ROOT)
                            if (isStopCommand(userText) || com.jarvis.assistant.automation.command.CommandParser.isStopAutomationPhrase(userText)) {
                                val clearAll = com.jarvis.assistant.automation.command.CommandParser.isStopAllAutomationPhrase(userText) ||
                                    listOf("stop all", "stop everything", "সব বন্ধ", "সব কাজ বন্ধ", "সব অটোমেশন বন্ধ", "সকল অটোমেশন বন্ধ")
                                        .any { userText.contains(it) }
                                if (!stopHandledInCurrentTurn || (clearAll && !stopAllHandledInCurrentTurn)) {
                                    Log.i("JarvisService", "Detected stop/cancel in user speech: '$userText' (clearAll=$clearAll)")
                                    stopHandledInCurrentTurn = true
                                    if (clearAll) stopAllHandledInCurrentTurn = true
                                    cancelCurrentTaskAndResumeStackIfAny(clearAll = clearAll)
                                }
                            }
                            val userTextSnapshot = currentTurnUserText.toString()
                            if (userTextSnapshot.isNotBlank()) {
                                serviceScope.launch(Dispatchers.IO) {
                                    try { app.memoryManager.learnPreferencesFromConversation(userTextSnapshot) } catch (_: Exception) {}
                                }
                            }
                            // Do not run standby or checkAndExecuteCommand on partial streaming chunks mid-speech;
                            // wait for complete utterance in onTurnCompleted or Gemini Live tool calls so phrases
                            // like "close YouTube from minimize" are never misread mid-sentence.
                        }

                        override fun onInterrupted() {
                            val hasHeadset = headsetAudioRouter?.isHeadsetConnected() == true
                            val userTurnInProgress = hasSpeechInCurrentUtterance || currentTurnUserText.isNotBlank()
                            val isOwnAutoResumeInterrupt = autoResumeAwaitingResponse &&
                                !userTurnInProgress
                            if (com.jarvis.assistant.audio.ProcessingShieldPolicy.shouldIgnoreAmbientServerInterruption(
                                    isOwnAutoResumeInterrupt = isOwnAutoResumeInterrupt,
                                    userTurnInProgress = userTurnInProgress,
                                    vadIsSpeechActive = vad.isSpeechActive,
                                    vadConsecutiveVoicedFrames = consecutiveVoicedFrames,
                                    conversationState = _conversationState.value,
                                    isExecutingTool = isExecutingTool,
                                    activeToolJobsCount = activeToolJobs.size
                                )
                            ) {
                                Log.i(
                                    "JarvisService",
                                    "Shielded active processing from ambient noise server interrupt (state=${_conversationState.value}, isExecutingTool=$isExecutingTool, jobs=${activeToolJobs.size})"
                                )
                                com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logProcessing(
                                    action = "ambient_interrupt_ignored",
                                    detail = "state=${_conversationState.value}, isExecutingTool=$isExecutingTool, activeJobs=${activeToolJobs.size}, hasHeadset=$hasHeadset",
                                    taskName = autonomousTaskGoal,
                                    verified = true
                                )
                                return
                            }
                            Log.w("JarvisService", "onInterrupted received from server (hasHeadset=$hasHeadset, state=${_conversationState.value}, userTurn=$userTurnInProgress)")
                            if (isOwnAutoResumeInterrupt) {
                                Log.i("JarvisService", "Preserving task state for the assistant's automatic continuation")
                                autoResumeAwaitingResponse = false
                            } else {
                                isAutonomousContinuationTurn = false
                                synchronized(autonomousAudioLock) {
                                    autonomousAudioBuffer.clear()
                                    autonomousAudioBufferBytes = 0
                                }
                                if (userTurnInProgress && isAutonomousTaskRunning) {
                                    pauseActiveAutomationForUserSpeech("User interrupted to speak")
                                } else if (userTurnInProgress) {
                                    cancelAllActiveTools(clearStack = false)
                                } else {
                                    Log.i("JarvisService", "Skipping active tool cancellation on non-speech server interrupt.")
                                }
                                com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logProcessing(
                                    action = "server_interrupt_handled",
                                    detail = "userTurnInProgress=$userTurnInProgress, state=${_conversationState.value}, hasHeadset=$hasHeadset",
                                    taskName = autonomousTaskGoal,
                                    verified = userTurnInProgress
                                )
                                if (userTurnInProgress && !isExplicitContinuationUtterance(currentTurnUserText.toString())) {
                                    autonomousTaskGoal = ""
                                    autonomousContinuationAttempts = 0
                                    autoResumeAwaitingResponse = false
                                }
                            }
                            thinkingTimeoutJob?.cancel()
                            thinkingTimeoutJob = null
                            acknowledgeToThinkingJob?.cancel()
                            acknowledgeToThinkingJob = null
                            suppressAudioResetJob?.cancel()
                            suppressAudioUntilTurnComplete = false
                            bargeInFlushInProgress = true
                            audioPlayer?.flush()
                            bargeInFlushInProgress = false
                            abandonAudioDuckFocus()
                            vad.resetPlaybackTracking()
                            val ownerAllowed = !preferences.isOwnerVoiceEnabled ||
                                !preferences.hasOwnerVoiceProfile() ||
                                isCurrentTurnOwnerVoiceVerified
                            if (ownerAllowed && !isOwnAutoResumeInterrupt) {
                                val partialUser = currentTurnUserText.toString().trim()
                                val partialAssistant = currentTurnAssistantText.toString().trim()
                                if (partialUser.isNotEmpty() || partialAssistant.isNotEmpty()) {
                                    val appRef = application as? JarvisApp
                                    persistVoiceTurnAsync(
                                        userText = partialUser,
                                        jarvisText = partialAssistant,
                                        source = currentTurnSource,
                                        sessionId = currentUtteranceSessionId
                                    )
                                    if (partialUser.isNotEmpty()) {
                                        serviceScope.launch(Dispatchers.IO) {
                                            try {
                                                appRef?.memoryManager?.addShortTermTurn(
                                                    partialUser,
                                                    partialAssistant.ifEmpty { "[Interrupted]" }
                                                )
                                            } catch (_: Exception) {}
                                        }
                                    }
                                }
                            }
                            currentTurnAssistantText.clear()
                            _liveAssistantResponse.value = ""
                            if (!userTurnInProgress) {
                                currentTurnUserText.clear()
                                currentVoiceTurnId = null
                                currentTurnSource = com.jarvis.assistant.data.model.ChatTurn.SOURCE_VOICE
                                _liveUserTranscript.value = ""
                                hasSpeechInCurrentUtterance = false
                                hasSignalledUtteranceEnd = false
                                consecutiveVoicedFrames = 0
                                totalVoicedFramesInCurrentUtterance = 0
                                vad.resetUtterance()
                                synchronized(currentUtteranceAudioStream) { currentUtteranceAudioStream.reset() }
                                isCurrentTurnOwnerVoiceVerified = !preferences.isOwnerVoiceEnabled || !preferences.hasOwnerVoiceProfile()
                            }
                            if (!isOwnAutoResumeInterrupt) {
                                com.jarvis.assistant.automation.session.SessionStateManager.notifyInterrupted(
                                    if (userTurnInProgress) "Voice interruption" else "Turn interrupted"
                                )
                            }
                            setConversationState(if (userTurnInProgress) ConversationState.LISTENING else ConversationState.IDLE)
                            updateNotification()
                        }

                        override fun onTurnCompleted() {
                            userTranscriptPersistJob?.cancel()
                            userTranscriptPersistJob = null
                            autoResumeAwaitingResponse = false
                            thinkingTimeoutJob?.cancel()
                            thinkingTimeoutJob = null
                            acknowledgeToThinkingJob?.cancel()
                            acknowledgeToThinkingJob = null
                            val completedOfflineId = activeReplayingOfflineQueueId
                            if (completedOfflineId != null) {
                                activeReplayingOfflineQueueId = null
                                serviceScope.launch(Dispatchers.IO) {
                                    com.jarvis.assistant.offline.OfflineVoiceQueueManager.removeById(
                                        applicationContext,
                                        completedOfflineId
                                    )
                                    delay(250L)
                                    replayNextOfflineQueueTurnIfNeeded()
                                }
                            }
                            val assistantTurnText = synchronized(currentTurnAssistantText) { currentTurnAssistantText.toString().trim() }
                            if (assistantTurnText.isNotBlank() &&
                                (com.jarvis.assistant.teaching.TeachingOverlayCoordinator.isOverlayVisible.value ||
                                    com.jarvis.assistant.teaching.TeachingOverlayCoordinator.surfaceMode.value !=
                                    com.jarvis.assistant.teaching.TeachingSurfaceMode.NONE)
                            ) {
                                com.jarvis.assistant.teaching.TeachingOverlayCoordinator.audioSyncEngine
                                    .startEstimatedTiming(assistantTurnText)
                            }
                            if (isAutonomousContinuationTurn) {
                                isAutonomousContinuationTurn = false
                                val bufferedAudio = synchronized(autonomousAudioLock) {
                                    autonomousAudioBuffer.toList().also {
                                        autonomousAudioBuffer.clear()
                                        autonomousAudioBufferBytes = 0
                                    }
                                }
                                val finalResult = !isAutonomousTaskRunning || !lastCompletedTaskSummary.isNullOrBlank()
                                val speakUpdate = shouldSpeakAutonomousUpdate(assistantTurnText, finalResult)
                                if (speakUpdate && bufferedAudio.isNotEmpty()) {
                                    bufferedAudio.forEach { audioPlayer?.enqueueAudio(it) }
                                    Log.i("JarvisService", "Playing a new autonomous milestone; buffered repeated narration is discarded")
                                } else {
                                    Log.i("JarvisService", "Suppressing repeated or routine speech from automatic task continuation")
                                }
                            } else if (isAutonomousTaskRunning && assistantTurnText.isNotBlank()) {
                                rememberAutonomousSpokenUpdate(assistantTurnText)
                            }
                            // Capture whether the user actually spoke in this turn BEFORE clearing speech flags.
                            val hasActualSpeechInThisTurn = hasSpeechInCurrentUtterance || currentTurnUserText.isNotEmpty()
                            audioPlayer?.notifyTurnComplete()
                            audioChunksReceivedInTurn = 0
                            suppressAudioUntilTurnComplete = false
                            hasSpeechInCurrentUtterance = false
                            hasSignalledUtteranceEnd = false
                            consecutiveVoicedFrames = 0
                            totalVoicedFramesInCurrentUtterance = 0
                            if ((_conversationState.value == ConversationState.ACKNOWLEDGING || _conversationState.value == ConversationState.THINKING) &&
                                (audioPlayer == null || !audioPlayer!!.isPlaying())
                            ) {
                                setConversationState(ConversationState.IDLE)
                            }
                            if (audioPlayer?.isPlaying() != true &&
                                tts?.isSpeaking != true &&
                                !com.jarvis.assistant.automation.voice.VoiceResponseManager.isTtsSpeaking.value
                            ) {
                                abandonAudioDuckFocus()
                                maybeResumeClassMediaAfterSpeech()
                            }
                            lastResponseTimedOut = false
                            updateNotification()

                            // Owner voice gating: if owner-only mode is active and speaker was not verified, ignore turn completely
                            val externalMedia = isExternalMediaPlayingNow()
                            val isLeaseActive = !externalMedia && (System.currentTimeMillis() - lastOwnerVerifiedTimestamp) < 45_000L

                            if (preferences.isOwnerVoiceEnabled && preferences.hasOwnerVoiceProfile() && !isCurrentTurnOwnerVoiceVerified && !isLeaseActive && hasActualSpeechInThisTurn) {
                                val nonOwnerUtterance = currentTurnUserText.toString().trim()
                                Log.w("JarvisService", "Turn completed by NON-OWNER: Suppressing response and logging ignored.")
                                val app = application as? JarvisApp
                                val loggedQuery = if (nonOwnerUtterance.isNotEmpty()) nonOwnerUtterance else "(Unrecognized voice)"
                                app?.chatRepository?.addTurn(
                                    userText = "[Non-Owner Voice]: $loggedQuery",
                                    jarvisText = "[IGNORED] Voice not recognized as owner",
                                    source = com.jarvis.assistant.data.model.ChatTurn.SOURCE_SYSTEM,
                                    sessionId = currentUtteranceSessionId
                                )
                                audioPlayer?.flush()
                                currentTurnAssistantText.clear()
                                currentTurnUserText.clear()
                                currentVoiceTurnId = null
                                currentTurnSource = com.jarvis.assistant.data.model.ChatTurn.SOURCE_VOICE
                                _liveAssistantResponse.value = ""
                                _liveUserTranscript.value = ""
                                processPendingToolCalls(verified = false)
                                return
                            }

                            val userUtterance = currentTurnUserText.toString().trim()
                            val capturedTurnPcm = pendingTurnAudioPcmBytes
                            val capturedTurnSessId = pendingTurnAudioSessionId.ifBlank { currentUtteranceSessionId }
                            pendingTurnAudioPcmBytes = null
                            if (userUtterance.isNotEmpty() || (capturedTurnPcm != null && capturedTurnPcm.size >= 1600)) {
                                if (userUtterance.isNotEmpty()) {
                                    serviceScope.launch(Dispatchers.IO) {
                                        try { app.memoryManager.learnPreferencesFromConversation(userUtterance) } catch (_: Exception) {}
                                    }
                                    app.conversationContextManager.recordTurn("user", userUtterance)
                                }
                                saveAndLogVoiceInputWithClip(
                                    transcript = userUtterance,
                                    source = "voice_turn",
                                    taskName = autonomousTaskGoal,
                                    pcmBytesSnapshot = capturedTurnPcm,
                                    sessionId = capturedTurnSessId
                                )
                            }
                            val assistantRaw = currentTurnAssistantText.toString().trim()
                            if (assistantRaw.isNotEmpty()) {
                                app.conversationContextManager.recordTurn("assistant", assistantRaw)
                                com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logVoiceResponse(
                                    text = assistantRaw,
                                    taskName = autonomousTaskGoal
                                )
                                com.jarvis.assistant.automation.voice.VoiceResponseManager.recordAssistantLiveSpeech(
                                    text = assistantRaw,
                                    sessionId = currentUtteranceSessionId,
                                    taskId = com.jarvis.assistant.automation.state.CentralTaskStateManager.activeTask.value?.taskId
                                        ?: lastCompletedTaskId ?: "live_turn"
                                )
                            } else if (hasActualSpeechInThisTurn &&
                                userUtterance.isNotEmpty() &&
                                audioChunksReceivedInTurn == 0 &&
                                !hasExecutedCommandInCurrentTurn &&
                                !isAutonomousContinuationTurn
                            ) {
                                val recoveryNotice = "আবার একটু পরিষ্কার করে বলবেন?"
                                _liveAssistantResponse.value = recoveryNotice
                                serviceScope.launch { _events.emit(recoveryNotice) }
                            }
                            val assistantText = assistantRaw.lowercase(Locale.ROOT)
                            val isConfused = assistantText.contains("not understand") ||
                                    assistantText.contains("didn't understand") ||
                                    assistantText.contains("don't understand") ||
                                    assistantText.contains("couldn't understand") ||
                                    assistantText.contains("sorry, i can't") ||
                                    assistantText.contains("i'm not sure")

                            if (vadMediaDuckFocusHeld) {
                                abandonAudioDuckFocus()
                                vadMediaDuckFocusHeld = false
                            }
                            val topPausedForModification = if (!isAutonomousTaskRunning &&
                                com.jarvis.assistant.automation.agent.AgentTaskEngine.hasPausedTasks() &&
                                userUtterance.isNotBlank() &&
                                !isStopCommand(userUtterance) &&
                                !isExplicitPauseOnlyPhrase(userUtterance)
                            ) {
                                com.jarvis.assistant.automation.agent.AgentTaskEngine.peekPausedTask()
                            } else {
                                null
                            }
                            val capturedModification = topPausedForModification != null &&
                                com.jarvis.assistant.automation.agent.TaskModificationClassifier.isModificationRequest(
                                    utterance = userUtterance,
                                    pausedGoal = topPausedForModification.goal
                                )
                            if (topPausedForModification != null) {
                                if (capturedModification) {
                                    com.jarvis.assistant.automation.agent.AgentTaskEngine.appendModificationToTopPausedTask(
                                        modification = userUtterance,
                                        answerContext = assistantRaw
                                    )
                                    com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logProcessing(
                                        action = "paused_task_modification_captured",
                                        target = topPausedForModification.goal.take(100),
                                        detail = "modification=${userUtterance.take(140)}",
                                        taskName = topPausedForModification.goal,
                                        verified = true
                                    )
                                } else {
                                    com.jarvis.assistant.automation.agent.AgentTaskEngine.recordInterruptQaOnTopPausedTask(
                                        question = userUtterance,
                                        answer = assistantRaw
                                    )
                                    com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logProcessing(
                                        action = "paused_task_qa_captured",
                                        target = topPausedForModification.goal.take(100),
                                        detail = "qa=${userUtterance.take(120)}",
                                        taskName = topPausedForModification.goal,
                                        verified = true
                                    )
                                }
                            }
                            val dictationOutcome = if (userUtterance.isNotBlank() && !hasExecutedCommandInCurrentTurn) {
                                val armedOrCapturing = com.jarvis.assistant.automation.intelligence.LiveDictationController.isArmedOrCapturing()
                                val intentClass = com.jarvis.assistant.automation.intelligence.SpeechIntentClassifier.classify(
                                    rawUtterance = userUtterance,
                                    dictationArmedOrCapturing = armedOrCapturing
                                )
                                if (intentClass.category == com.jarvis.assistant.automation.intelligence.SpeechIntentCategory.TEXT_EDIT ||
                                    intentClass.category == com.jarvis.assistant.automation.intelligence.SpeechIntentCategory.SYSTEM_COMMAND_META ||
                                    intentClass.category == com.jarvis.assistant.automation.intelligence.SpeechIntentCategory.MESSAGE_COMPOSE_OR_SEND ||
                                    intentClass.category == com.jarvis.assistant.automation.intelligence.SpeechIntentCategory.INTENT_COMPOSE_WRITE
                                ) {
                                    com.jarvis.assistant.automation.intelligence.LiveDictationController.cancelActiveSession()
                                    com.jarvis.assistant.automation.intelligence.LiveDictationController.DictationAction.NotHandled
                                } else {
                                    com.jarvis.assistant.automation.intelligence.LiveDictationController.classifyUtterance(userUtterance)
                                }
                            } else {
                                com.jarvis.assistant.automation.intelligence.LiveDictationController.DictationAction.NotHandled
                            }
                            val handledByDictation = handleDictationResult(dictationOutcome)
                            if (!handledByDictation) {
                                if (userUtterance.isNotBlank() &&
                                    com.jarvis.assistant.vision.camera.VisionCameraCoordinator.isCameraOpen.value &&
                                    !hasExecutedCommandInCurrentTurn
                                ) {
                                    com.jarvis.assistant.vision.camera.VisionCameraCoordinator
                                        .applySpokenInstruction(userUtterance)
                                } else if (userUtterance.isNotBlank() &&
                                    !hasExecutedVisualMarkToolInCurrentTurn &&
                                    !hasExecutedCommandInCurrentTurn &&
                                    com.jarvis.assistant.vision.ScreenCaptureManager.getInstance().isSharing.value &&
                                    com.jarvis.assistant.teaching.VisualMarkingIntentPolicy.isVisualMarkingOrTrackingQuery(userUtterance)
                                ) {
                                    hasExecutedCommandInCurrentTurn = true
                                    com.jarvis.assistant.teaching.VisualScreenGroundingHelper.autoMarkVisibleSceneAsync(
                                        context = applicationContext,
                                        instruction = userUtterance,
                                        enableTracking = com.jarvis.assistant.teaching.VisualMarkingIntentPolicy.wantsContinuousTracking(userUtterance)
                                    )
                                }
                                // Only run fallback if Gemini Live did NOT call a tool AND did not express confusion
                                // (and skip hijacking paused-task modification remarks so the paused task applies them on resume)
                                if (!hasExecutedCommandInCurrentTurn && !isConfused &&
                                    (!capturedModification || isStopCommand(userUtterance))
                                ) {
                                    checkAndExecuteCommand(userUtterance)
                                    checkAssistantTextForCommands(currentTurnAssistantText.toString())
                                }
                            }
                            if (!hasExecutedCommandInCurrentTurn && assistantRaw.isNotBlank() && isUnfulfilledActionPromise(assistantText)) {
                                com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logRetryOrFailover(
                                    action = "promise_without_tool_call",
                                    detail = "User='${userUtterance.take(120)}' | Assistant='${assistantRaw.take(160)}'",
                                    modelOrProvider = preferences.aiModel,
                                    taskName = autonomousTaskGoal
                                )
                            }

                            // Reset verification flag for the next conversational turn
                            if (preferences.isOwnerVoiceEnabled && preferences.hasOwnerVoiceProfile()) {
                                val leaseWindowMs = if (externalMedia) 25_000L else 45_000L
                                val leaseStillActive = (System.currentTimeMillis() - lastOwnerVerifiedTimestamp) < leaseWindowMs
                                if (!leaseStillActive) {
                                    isCurrentTurnOwnerVoiceVerified = false
                                }
                            }
                            pendingToolCalls.clear()

                            if (!lastCompletedTaskSummary.isNullOrBlank()) {
                                val summaryToSpeak = lastCompletedTaskSummary!!
                                lastCompletedTaskSummary = null
                                val isLive = liveWebSocket?.isSessionReady() == true
                                if (!isLive) {
                                    com.jarvis.assistant.automation.voice.VoiceResponseManager.enqueue(
                                        taskId = lastCompletedTaskId ?: "task_done",
                                        sessionId = currentUtteranceSessionId,
                                        text = summaryToSpeak,
                                        type = com.jarvis.assistant.automation.voice.VoiceResponseType.COMPLETION,
                                        silentMode = preferences.isSilentExecutionMode
                                    )
                                }
                            }

                            val engineStatus = com.jarvis.assistant.automation.agent.AgentTaskEngine.current()?.status
                            if (isAutonomousTaskRunning && engineStatus == com.jarvis.assistant.automation.agent.AgentTaskEngine.State.COMPLETED) {
                                Log.i("JarvisService", "Task engine already verified completion; skipping another automatic continuation")
                                isAutonomousTaskRunning = false
                                autonomousStepCount = 0
                                autonomousLoopJob?.cancel()
                                autonomousLoopJob = null
                            }

                            // Do NOT reset autonomous task state on turn completion!
                            // Autonomous tasks span across multiple turns (e.g. download -> open -> onboarding -> phone entry -> OTP -> setup complete).
                            // The autonomous task ONLY completes when:
                            // 1. Gemini explicitly calls `task_completed(summary=...)`
                            // 2. The user explicitly gives a cancel/stop command ("stop", "ruko", "cancel")
                            // 3. Safety cap of MAX_AUTONOMOUS_STEPS (25) is reached.
                            if (isAutonomousTaskRunning && autonomousStepCount >= autonomousTaskStepLimit()) {
                                Log.w("JarvisService", "Autonomous task reached its step safety cap (${autonomousTaskStepLimit()}). Terminating loop safety.")
                                autonomousHardStop = true
                                isAutonomousTaskRunning = false
                                com.jarvis.assistant.automation.agent.AgentTaskEngine.recordCompletionEvidence(
                                    com.jarvis.assistant.automation.agent.AgentTaskEngine.CompletionEvidence.SAFETY_LIMIT,
                                    "Reached the current action batch limit; the original task is preserved and can resume from a fresh screen."
                                )
                                com.jarvis.assistant.automation.agent.AgentTaskEngine.failCurrentStep(
                                    "Reached the current action batch limit. Say continue to resume this same task from a fresh screen.",
                                    blocked = true
                                )
                                com.jarvis.assistant.automation.agent.AgentTaskEngine.setState(
                                    com.jarvis.assistant.automation.agent.AgentTaskEngine.State.BLOCKED
                                )
                                autonomousStepCount = 0
                                autonomousLoopJob?.cancel()
                                autonomousLoopJob = null
                            } else if (isAutonomousTaskRunning) {
                                val response = currentTurnAssistantText.toString().trim().ifBlank {
                                    "Autonomous task '${autonomousTaskGoal.ifBlank { "current objective" }}' is still in progress."
                                }
                                val needsUserDecision = assistantNeedsUserDecision(response)
                                val continuationLimit = 25
                                if (!autonomousWaitingForUser && !needsUserDecision && autonomousContinuationAttempts < continuationLimit) {
                                    autonomousContinuationAttempts++
                                    val attempt = autonomousContinuationAttempts
                                    autonomousLoopJob?.cancel()
                                    val bargeInGenAtTurnEnd = userSpeechBargeInGeneration.get()
                                    autonomousLoopJob = serviceScope.launch {
                                        // Only pause continuation while the assistant is actually playing audio output;
                                        // if silent or already finished, advance to Step 2 immediately.
                                        val initiallyPlaying = audioPlayer?.isPlaying() == true ||
                                            tts?.isSpeaking == true ||
                                            _conversationState.value == ConversationState.SPEAKING
                                        if (initiallyPlaying) {
                                            var quietSince = 0L
                                            val waitStartedAt = System.currentTimeMillis()
                                            while (isActive && System.currentTimeMillis() - waitStartedAt < 45_000L) {
                                                if (!isAutonomousTaskRunning ||
                                                    userSpeechBargeInGeneration.get() != bargeInGenAtTurnEnd ||
                                                    liveWebSocket?.isSessionReady() != true
                                                ) {
                                                    Log.i("JarvisService", "Auto-resume cancelled because task/session changed or user interrupted")
                                                    return@launch
                                                }
                                                val playbackActive = audioPlayer?.isPlaying() == true ||
                                                    tts?.isSpeaking == true ||
                                                    _conversationState.value == ConversationState.SPEAKING
                                                if (playbackActive) {
                                                    quietSince = 0L
                                                } else if (quietSince == 0L) {
                                                    quietSince = System.currentTimeMillis()
                                                } else if (System.currentTimeMillis() - quietSince >= 180L) {
                                                    break
                                                }
                                                kotlinx.coroutines.delay(60L)
                                            }
                                        }
                                        if (!isActive || userSpeechBargeInGeneration.get() != bargeInGenAtTurnEnd) {
                                            return@launch
                                        }
                                        if (com.jarvis.assistant.automation.agent.AgentTaskEngine.current()?.status in setOf(
                                                com.jarvis.assistant.automation.agent.AgentTaskEngine.State.COMPLETED,
                                                com.jarvis.assistant.automation.agent.AgentTaskEngine.State.FAILED,
                                                com.jarvis.assistant.automation.agent.AgentTaskEngine.State.CANCELLED,
                                                com.jarvis.assistant.automation.agent.AgentTaskEngine.State.BLOCKED
                                            )) {
                                            isAutonomousTaskRunning = false
                                            return@launch
                                        }
                                        if (isAutonomousTaskRunning && !isExecutingTool && activeToolJobs.isEmpty() &&
                                            pendingToolCalls.isEmpty() &&
                                            userSpeechBargeInGeneration.get() == bargeInGenAtTurnEnd &&
                                            liveWebSocket?.isSessionReady() == true) {
                                            if (!com.jarvis.assistant.automation.agent.AgentTaskEngine.awaitIfRunnable()) return@launch
                                            val expectedPackage = expectedPackageForTask(autonomousTaskGoal)
                                            val uiWait = com.jarvis.assistant.vision.VisualTaskOrchestrator.getInstance()
                                                .waitForUiState(expectedPackage = expectedPackage, timeoutMs = 1_100L)
                                            if (!isActive || !isAutonomousTaskRunning ||
                                                userSpeechBargeInGeneration.get() != bargeInGenAtTurnEnd) return@launch
                                            val observedScreen = com.jarvis.assistant.vision.UiGroundingEngine().formatElementsSummary(uiWait.elements, uiWait.root)
                                            val engineCtx = com.jarvis.assistant.automation.agent.AgentTaskEngine.current()
                                            Log.i("JarvisService", "Auto-resuming task immediately (attempt $attempt, goal='$autonomousTaskGoal')")
                                            autoResumeAwaitingResponse = true
                                            isAutonomousContinuationTurn = true
                                            synchronized(autonomousAudioLock) {
                                                autonomousAudioBuffer.clear()
                                                autonomousAudioBufferBytes = 0
                                            }
                                            val instruction = com.jarvis.assistant.automation.agent.AutonomousTaskCoordinator.buildContinuationInstruction(
                                                goal = autonomousTaskGoal,
                                                stepCount = autonomousStepCount,
                                                verifiedActions = engineCtx?.verifiedActionCount ?: 0,
                                                lastAction = engineCtx?.lastAction,
                                                lastResult = engineCtx?.lastActionResult,
                                                uiReadiness = uiWait.reason,
                                                observedScreen = observedScreen
                                            )
                                            liveWebSocket?.sendClientContent(instruction)
                                        }
                                    }
                                } else if (autonomousWaitingForUser || needsUserDecision) {
                                    com.jarvis.assistant.automation.agent.AgentTaskEngine.failCurrentStep(
                                        "The assistant requested user clarification or confirmation.", blocked = true
                                    )
                                    com.jarvis.assistant.automation.agent.AgentTaskEngine.setState(
                                        com.jarvis.assistant.automation.agent.AgentTaskEngine.State.BLOCKED
                                    )
                                } else {
                                    Log.w("JarvisService", "Auto-resume limit reached; stopping task to avoid an unattended loop")
                                    isAutonomousTaskRunning = false
                                    com.jarvis.assistant.automation.agent.AgentTaskEngine.failCurrentStep(
                                        "Automatic continuation limit reached without verified completion.", blocked = true
                                    )
                                    serviceScope.launch { _events.emit("The task is blocked because it did not reach a verified result within the automatic recovery limit.") }
                                }
                            } else if (!hasExecutedActionToolInCurrentTurn &&
                                !isAutonomousTaskRunning &&
                                hasActualSpeechInThisTurn &&
                                com.jarvis.assistant.automation.agent.AgentTaskEngine.hasPausedTasks()
                            ) {
                                // Track B invariant: NEVER auto-bounce back onto prior paused tasks automatically.
                                // Checkpoint stays saved until the user explicitly asks to resume.
                            }
                            val ownerAllowedAtEnd = !preferences.isOwnerVoiceEnabled ||
                                !preferences.hasOwnerVoiceProfile() ||
                                isCurrentTurnOwnerVoiceVerified
                            val finalUserAtEnd = currentTurnUserText.toString().trim()
                            val finalAssistantAtEnd = assistantTurnText
                            if (ownerAllowedAtEnd && (finalUserAtEnd.isNotEmpty() || finalAssistantAtEnd.isNotEmpty())) {
                                persistVoiceTurnAsync(
                                    userText = finalUserAtEnd,
                                    jarvisText = finalAssistantAtEnd,
                                    source = currentTurnSource,
                                    sessionId = currentUtteranceSessionId
                                )
                            }
                            if (audioPlayer?.isPlaying() != true) {
                                finalizeTurn()
                            }
                        }

                        override fun onError(message: String, isFatal: Boolean, errorCode: String?) {
                            Log.e("JarvisService", "GeminiLive onError: fatal=$isFatal, code=$errorCode, msg=$message")
                            val shouldFlagErrorOrb = isFatal || errorCode in setOf(
                                "API_KEY_INVALID",
                                "API_KEY_MISSING",
                                "QUOTA_EXCEEDED",
                                "NETWORK_OFFLINE",
                                "CAPTIVE_PORTAL",
                                "MOBILE_DATA_RESTRICTED"
                            )
                            if (shouldFlagErrorOrb) {
                                com.jarvis.assistant.automation.session.SessionStateManager.notifyError(message)
                            }
                            com.jarvis.assistant.automation.knowledge.KnowledgeGraphManager.onSourceError(
                                id = "model:gemini_live",
                                errorSubtitle = message,
                                type = com.jarvis.assistant.automation.knowledge.SourceType.AI_MODEL,
                                title = preferences.aiModel.substringAfterLast('/').ifBlank { "gemini-live" }
                            )
                            updateNotification()
                            serviceScope.launch { _events.emit(message) }
                            when (errorCode) {
                                "API_KEY_INVALID" -> {
                                    _liveError.value = JarvisLiveError(
                                        title = "API KEY INVALID",
                                        message = "Google rejected your Gemini API key (400/403). Please verify and enter a valid API key in Settings.",
                                        errorCode = "API_KEY_INVALID",
                                        actionText = "OPEN SETTINGS"
                                    )
                                }
                                "API_KEY_MISSING" -> {
                                    _liveError.value = JarvisLiveError(
                                        title = "API KEY MISSING",
                                        message = "No Gemini API key found. Enter your BYOK key in Settings to activate Jarvis.",
                                        errorCode = "API_KEY_MISSING",
                                        actionText = "OPEN SETTINGS"
                                    )
                                }
                                "QUOTA_EXCEEDED" -> {
                                    _liveError.value = JarvisLiveError(
                                        title = "API QUOTA EXHAUSTED",
                                        message = "Gemini API quota or rate limit exceeded. Please check your Google AI Studio plan.",
                                        errorCode = "QUOTA_EXCEEDED",
                                        actionText = "CHECK PLAN"
                                    )
                                }
                                "NETWORK_OFFLINE" -> {
                                    _liveError.value = JarvisLiveError(
                                        title = "NO INTERNET",
                                        message = message,
                                        errorCode = "NETWORK_OFFLINE",
                                        actionText = "RETRY"
                                    )
                                }
                                "CAPTIVE_PORTAL" -> {
                                    _liveError.value = JarvisLiveError(
                                        title = "WI-FI SIGN-IN NEEDED",
                                        message = message,
                                        errorCode = "CAPTIVE_PORTAL",
                                        actionText = "RETRY"
                                    )
                                }
                                "MOBILE_DATA_RESTRICTED" -> {
                                    _liveError.value = JarvisLiveError(
                                        title = "MOBILE DATA DISABLED",
                                        message = message,
                                        errorCode = "MOBILE_DATA_RESTRICTED",
                                        actionText = "OPEN SETTINGS"
                                    )
                                }
                                "API_TIMEOUT", "API_ENDPOINT_UNREACHABLE", "SERVER_ERROR" -> {
                                    if (_liveError.value == null) {
                                        _liveError.value = JarvisLiveError(
                                            title = if (errorCode == "API_TIMEOUT") "AI RESPONSE TIMEOUT" else "AI SERVICE DELAY",
                                            message = message,
                                            errorCode = errorCode,
                                            actionText = "RECONNECT"
                                        )
                                    }
                                }
                                else -> {
                                    if (isFatal) {
                                        _liveError.value = JarvisLiveError(
                                            title = "CONNECTION FAILED",
                                            message = message,
                                            errorCode = errorCode ?: "FATAL_ERROR",
                                            actionText = "RETRY"
                                        )
                                    } else if (_liveError.value == null) {
                                        _liveError.value = JarvisLiveError(
                                            title = "RECONNECTING STREAM",
                                            message = message,
                                            errorCode = errorCode ?: "CONNECTION_ERROR",
                                            actionText = "RECONNECT"
                                        )
                                    }
                                }
                            }
                        }

                        override fun onToolCall(callId: String, name: String, args: JSONObject) {
                            thinkingTimeoutJob?.cancel()
                            thinkingTimeoutJob = null
                            lastResponseTimedOut = false
                            if (com.jarvis.assistant.automation.intelligence.LiveDictationController.isArmedOrCapturing()) {
                                val ack = JSONObject().apply {
                                    put("success", true)
                                    put("dictation_mode", true)
                                    put("message", "Bounded one-shot dictation session handles verbatim typing automatically. Stay silent.")
                                }
                                liveWebSocket?.sendToolResponse(callId, name, ack)
                                return
                            }
                            val externalMedia = isExternalMediaPlayingNow()
                            val isLeaseActive = !externalMedia && (System.currentTimeMillis() - lastOwnerVerifiedTimestamp) < 45_000L
                            val hasNoIncomingSpeech = !hasSpeechInCurrentUtterance && currentTurnUserText.isEmpty()
                            val isOwnerVerifiedOrAutonomous = isCurrentTurnOwnerVoiceVerified || isLeaseActive || hasNoIncomingSpeech || isAutonomousTaskRunning

                            if (preferences.isOwnerVoiceEnabled && preferences.hasOwnerVoiceProfile() && !isOwnerVerifiedOrAutonomous) {
                                Log.w("JarvisService", "QUEUED tool call '$name' (callId=$callId): Owner verification pending, will execute after silence detection confirms speaker.")
                                pendingToolCalls.add(PendingToolCall(callId, name, args))
                                return
                            }
                            handleToolCallExecution(callId, name, args)
                        }
                    }
                )
    }

    private fun startConversationAudioRecorder(
        preferences: com.jarvis.assistant.data.preferences.AppPreferences,
        wakeTriggered: Boolean = false,
        wakeSessionId: String? = null
    ) {
        if (wakeTriggered) {
            val attachedFanOut = com.jarvis.assistant.wake.WakeWordRuntimeController.attachConversationPcmConsumer(
                preRollMs = 300
            ) { pcmBytes, len ->
                if (!_isSessionOn.value || len <= 0) return@attachConversationPcmConsumer
                var offset = 0
                val step = com.jarvis.assistant.audio.AudioRecorder.CHUNK_SIZE_BYTES
                while (offset < len && _isSessionOn.value) {
                    val sliceLen = minOf(step, len - offset)
                    val slice = if (offset == 0 && sliceLen == pcmBytes.size) pcmBytes else pcmBytes.copyOfRange(offset, offset + sliceLen)
                    val freq = com.jarvis.assistant.audio.AudioUtils.analyzeFrequency(
                        slice,
                        slice.size,
                        com.jarvis.assistant.audio.AudioRecorder.SAMPLE_RATE
                    )
                    if (!_isMicMuted.value) {
                        handleIncomingConversationAudioFrame(preferences, slice, freq.amplitude, freq)
                    } else {
                        handleIncomingConversationAudioFrame(
                            preferences,
                            ByteArray(0),
                            0f,
                            com.jarvis.assistant.audio.AudioFrequencyData()
                        )
                    }
                    offset += sliceLen
                }
            }
            if (attachedFanOut) {
                com.jarvis.assistant.wake.WakeWordDiagnostics.markLatencyT3SessionReady(wakeSessionId)
                Log.i("JarvisService", "Warm PCM fan-out attached with zero hardware mic gap (session=$wakeSessionId)")
                return
            }
        }

        serviceScope.launch(Dispatchers.Main) {
            com.jarvis.assistant.wake.WakeWordRuntimeController.pauseWakeWordAndAwaitRelease("active_session_starting")
            if (!_isSessionOn.value || audioRecorder != null) return@launch

            val newRecorder = AudioRecorder(enableNoiseSuppressor = true) { chunk, amplitude, frequencyData ->
                handleIncomingConversationAudioFrame(preferences, chunk, amplitude, frequencyData)
            }.apply {
                setMuted(preferences.isMicMuted)
            }
            audioRecorder = newRecorder
            val retryDelays = listOf(0L, 50L, 100L, 200L, 400L)
            var started = false
            for (waitMs in retryDelays) {
                if (waitMs > 0L) delay(waitMs)
                if (!_isSessionOn.value || audioRecorder !== newRecorder) return@launch
                if (newRecorder.start(serviceScope)) {
                    started = true
                    break
                }
            }
            if (started) {
                com.jarvis.assistant.wake.WakeWordDiagnostics.markLatencyT3SessionReady(wakeSessionId)
            } else {
                Log.e("JarvisService", "AudioRecorder failed after retry backoff; microphone unavailable")
                _events.emit("Microphone busy — unable to start voice capture.")
            }
        }
    }

    private fun handleIncomingConversationAudioFrame(
        preferences: com.jarvis.assistant.data.preferences.AppPreferences,
        chunk: ByteArray,
        amplitude: Float,
        frequencyData: com.jarvis.assistant.audio.AudioFrequencyData
    ) {
        run {
            if (_isSessionOn.value) {
                val now = System.currentTimeMillis()
                val hasHeadset = headsetAudioRouter?.isHeadsetConnected() == true
                val isSpeakerActive = (audioPlayer?.isPlaying() == true) ||
                    (tts?.isSpeaking == true) ||
                    com.jarvis.assistant.automation.voice.VoiceResponseManager.isTtsSpeaking.value ||
                    (_conversationState.value == ConversationState.SPEAKING)
                val decayWindowMs = if (hasHeadset) ECHO_DECAY_HEADSET_MS else ECHO_DECAY_SPEAKER_MS
                val inEchoDecayGuard = !isSpeakerActive && (
                    (lastPlaybackEndTime > 0L && (now - lastPlaybackEndTime) < decayWindowMs) ||
                        vad.isTtsOrPlaybackEchoWindow(now, lastPlaybackEndTime, hasHeadset)
                    )
                val externalMediaPlaying = !hasHeadset && !isSpeakerActive && isExternalMediaPlayingNow()

                // Never accumulate assistant TTS / playback audio into the user pre-roll ring buffer
                if (isSpeakerActive || inEchoDecayGuard) {
                    synchronized(preSpeechRingBuffer) {
                        preSpeechRingBuffer.clear()
                    }
                } else if (chunk.isNotEmpty()) {
                    synchronized(preSpeechRingBuffer) {
                        if (preSpeechRingBuffer.size >= 10) {
                            preSpeechRingBuffer.pollFirst()
                        }
                        preSpeechRingBuffer.addLast(chunk.copyOf())
                    }
                }

                // Enable full-duplex barge-in across both headset and loudspeaker when VAD barge-in is enabled.
                // VoiceActivityDetector enforces AEC/crest-factor/spectral echo guards on loudspeaker output.
                val effectiveBargeIn = preferences.vadBargeInEnabled
                val decision = vad.processFrame(
                    amplitude = if (isSpeakerActive && !effectiveBargeIn) 0f else amplitude,
                    frequencyData = frequencyData,
                    nowMs = now,
                    isAssistantSpeaking = isSpeakerActive,
                    hasHeadset = hasHeadset,
                    externalMediaPlaying = externalMediaPlaying,
                    lastPlaybackEndTimeMs = lastPlaybackEndTime,
                    bargeInEnabled = effectiveBargeIn
                )
                ambientNoiseFloor = vad.ambientNoiseFloor
                val shapedFreq = com.jarvis.assistant.audio.AudioUtils.shapeForOrb(frequencyData, vad.ambientNoiseFloor)

                val isWeakSpeakerEcho = !hasHeadset && !externalMediaPlaying && amplitude < 0.52f
                if (decision.shouldBargeIn && !isWeakSpeakerEcho) {
                    Log.i(
                        "JarvisService",
                        "VAD barge-in interruption (hasHeadset=$hasHeadset, externalMedia=$externalMediaPlaying, amp=$amplitude, thr=${decision.activeThreshold})"
                    )
                    com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logTaskLifecycle(
                        action = "vad_barge_in_interrupt",
                        taskName = autonomousTaskGoal.ifBlank { "Live Conversation" },
                        detail = "hasHeadset=$hasHeadset, externalMedia=$externalMediaPlaying, amp=${"%.1f".format(amplitude)}, thr=${"%.1f".format(decision.activeThreshold)}"
                    )
                    userSpeechBargeInGeneration.incrementAndGet()
                    com.jarvis.assistant.automation.session.SessionStateManager.notifyInterrupted("Voice barge-in")
                    confirmedNewVadUtteranceSinceTaskStart = true
                    suppressAudioResetJob?.cancel()
                    suppressAudioUntilTurnComplete = true
                    suppressAudioResetJob = serviceScope.launch {
                        kotlinx.coroutines.delay(320L)
                        suppressAudioUntilTurnComplete = false
                    }
                    bargeInFlushInProgress = true
                    audioPlayer?.flush()
                    com.jarvis.assistant.automation.voice.VoiceResponseManager.stopAllPlayback()
                    bargeInFlushInProgress = false
                    lastPlaybackEndTime = 0L
                    liveWebSocket?.sendClientInterrupt()
                    if (isAutonomousTaskRunning || com.jarvis.assistant.automation.agent.AgentTaskEngine.current() != null) {
                        pauseActiveAutomationForUserSpeech("User barge-in speech")
                    } else {
                        cancelAllActiveTools(clearStack = false)
                    }

                    commitPendingVoiceTurnAndResetId()
                    currentTurnUserText.clear()
                    currentTurnAssistantText.clear()
                    _liveUserTranscript.value = ""
                    _liveAssistantResponse.value = ""
                    hasExecutedCommandInCurrentTurn = false
                    hasExecutedActionToolInCurrentTurn = false
                    lastUserSpeechDetectedTime = now
                    hasSpeechInCurrentUtterance = true
                    hasSignalledUtteranceEnd = false
                    earlyOwnerVerifyAttemptedForTurn = false
                    consecutiveVoicedFrames = vad.consecutiveVoicedFrames
                    totalVoicedFramesInCurrentUtterance = vad.totalVoicedFramesInUtterance
                    isCurrentTurnOwnerVoiceVerified = !preferences.isOwnerVoiceEnabled || !preferences.hasOwnerVoiceProfile()
                    setConversationState(ConversationState.LISTENING)

                    val preChunks = synchronized(preSpeechRingBuffer) { preSpeechRingBuffer.toList() }
                    synchronized(currentUtteranceAudioStream) {
                        currentUtteranceAudioStream.reset()
                        for (pre in preChunks) {
                            currentUtteranceAudioStream.write(pre)
                        }
                        if (chunk.isNotEmpty()) {
                            currentUtteranceAudioStream.write(chunk)
                        }
                    }

                    val canStreamBargeIn = !preferences.isOwnerVoiceEnabled || !preferences.hasOwnerVoiceProfile() || isCurrentTurnOwnerVoiceVerified
                    if (canStreamBargeIn) {
                        if (liveWebSocket?.isSessionReady() == true) {
                            for (pre in preChunks) {
                                liveWebSocket?.sendAudioChunk(pre)
                            }
                            if (chunk.isNotEmpty()) {
                                liveWebSocket?.sendAudioChunk(chunk)
                            }
                        } else {
                            for (pre in preChunks) {
                                offerPreConnectChunk(pre)
                            }
                            if (chunk.isNotEmpty()) {
                                offerPreConnectChunk(chunk)
                            }
                        }
                    }
                    publishUiAudioLevel(shapedFreq)
                    return
                }

                // Publish continuous shaped vocal spectrum while mic is open so Home & Background Orbs
                // wave-sync and shape-shift immediately on every syllable (and decay cleanly to 0 on silence)
                if (!isSpeakerActive && !inEchoDecayGuard && !_isMicMuted.value) {
                    publishUiAudioLevel(shapedFreq)
                }

                // Strictly mute outbound mic during assistant TTS/Audio playback + echo decay guard
                if (isSpeakerActive || inEchoDecayGuard) {
                    consecutiveVoicedFrames = 0
                    if (!hasSpeechInCurrentUtterance && liveWebSocket?.isSessionReady() == true) {
                        preConnectAudioQueue.clear()
                    }
                    return
                }

                // Stream user speech to Gemini Live. During active THINKING/ACKNOWLEDGING/tool execution OR external media playback,
                // gate outbound mic streaming strictly behind VAD speech frames so room noise cannot trigger spurious server interrupts.
                val shouldStreamChunk = com.jarvis.assistant.audio.ProcessingShieldPolicy.shouldStreamMicChunk(
                    conversationState = _conversationState.value,
                    isExecutingTool = isExecutingTool,
                    externalMediaPlaying = externalMediaPlaying,
                    decisionIsVoiced = decision.isVoiced,
                    decisionSpeechStarted = decision.speechStarted,
                    vadIsSpeechActive = vad.isSpeechActive,
                    hasSpeechInCurrentUtterance = hasSpeechInCurrentUtterance,
                    isCurrentTurnOwnerVoiceVerified = isCurrentTurnOwnerVoiceVerified,
                    ownerVoiceEnabledAndConfigured = preferences.isOwnerVoiceEnabled && preferences.hasOwnerVoiceProfile()
                )
                val wasProcessingOrMediaGated = externalMediaPlaying ||
                    isExecutingTool ||
                    _conversationState.value == ConversationState.ACKNOWLEDGING ||
                    _conversationState.value == ConversationState.THINKING
                if (shouldStreamChunk && chunk.isNotEmpty()) {
                    if (liveWebSocket?.isSessionReady() == true) {
                        if (wasProcessingOrMediaGated && decision.speechStarted) {
                            val preChunks = synchronized(preSpeechRingBuffer) { preSpeechRingBuffer.toList() }
                            for (pre in preChunks) {
                                liveWebSocket?.sendAudioChunk(pre)
                            }
                        }
                        while (!preConnectAudioQueue.isEmpty()) {
                            val queued = preConnectAudioQueue.poll() ?: break
                            liveWebSocket?.sendAudioChunk(queued)
                        }
                        liveWebSocket?.sendAudioChunk(chunk)
                    } else {
                        offerPreConnectChunk(chunk)
                    }
                }

                if (decision.isVoiced) {
                    consecutiveVoicedFrames = vad.consecutiveVoicedFrames
                    lastUserSpeechDetectedTime = now
                    publishUiAudioLevel(shapedFreq)

                    if (decision.speechStarted || (!hasSpeechInCurrentUtterance && vad.isSpeechActive)) {
                        if (!hasSpeechInCurrentUtterance) {
                            com.jarvis.assistant.automation.intelligence.LiveDictationController.onVadSpeechStarted(now)
                            // Never hold duck focus merely for listening in background; only duck while JARVIS speaks!
                            confirmedNewVadUtteranceSinceTaskStart = true
                            val ownerSpeechLikely = !preferences.isOwnerVoiceEnabled ||
                                !preferences.hasOwnerVoiceProfile() ||
                                isCurrentTurnOwnerVoiceVerified
                            if (isAutonomousTaskRunning &&
                                (now - autonomousTaskStartedAtMs > 2_600L) &&
                                vad.totalVoicedFramesInUtterance >= 22 &&
                                ownerSpeechLikely
                            ) {
                                userSpeechBargeInGeneration.incrementAndGet()
                                pauseActiveAutomationForUserSpeech("User spoke mid-automation")
                            }
                            commitPendingVoiceTurnAndResetId()
                            currentTurnUserText.clear()
                            currentTurnAssistantText.clear()
                            firstThoughtAtMs = 0L
                            thinkingTokensSeenInTurn = 0
                            lastThinkingTurnSummaryLogged = false
                            pushFreshScreenShareFrameAsync("vad_speech_started", minSentAgeMs = 150L)
                            stopHandledInCurrentTurn = false
                            stopAllHandledInCurrentTurn = false
                            goToBackgroundRefusalCountInTurn = 0
                            _liveUserTranscript.value = ""
                            _liveAssistantResponse.value = ""
                            hasExecutedCommandInCurrentTurn = false
                            hasExecutedActionToolInCurrentTurn = false
                            hasExecutedVisualMarkToolInCurrentTurn = false
                            earlyOwnerVerifyAttemptedForTurn = false
                            totalVoicedFramesInCurrentUtterance = 0
                            synchronized(currentUtteranceAudioStream) {
                                currentUtteranceAudioStream.reset()
                                synchronized(preSpeechRingBuffer) {
                                    for (preChunk in preSpeechRingBuffer) {
                                        currentUtteranceAudioStream.write(preChunk)
                                    }
                                }
                            }
                            isCurrentTurnOwnerVoiceVerified = !preferences.isOwnerVoiceEnabled || !preferences.hasOwnerVoiceProfile()
                        }
                    }

                    if (vad.isSpeechActive) {
                        hasSpeechInCurrentUtterance = true
                        hasSignalledUtteranceEnd = false
                        totalVoicedFramesInCurrentUtterance = vad.totalVoicedFramesInUtterance

                        // EARLY VOICE VERIFICATION: Verify owner quickly (~240ms) without skipping if frame increments past 12
                        if (!isCurrentTurnOwnerVoiceVerified &&
                            !earlyOwnerVerifyAttemptedForTurn &&
                            preferences.isOwnerVoiceEnabled &&
                            preferences.hasOwnerVoiceProfile() &&
                            totalVoicedFramesInCurrentUtterance >= 12
                        ) {
                            earlyOwnerVerifyAttemptedForTurn = true
                            val audioSnapshot = synchronized(currentUtteranceAudioStream) { currentUtteranceAudioStream.toByteArray() }
                            if (audioSnapshot.size >= 16000 * 2 * 0.22) {
                                val wasExternalMedia = externalMediaPlaying
                                serviceScope.launch(Dispatchers.Default) {
                                    val match = com.jarvis.assistant.audio.OwnerVoiceManager.verifySpeakerAudio(
                                        audioSnapshot, preferences, strictEnvironment = false
                                    )
                                    val verifiedFast = match.isMatch || match.distance < match.threshold * 1.35f
                                    if (verifiedFast) {
                                        lastOwnerVerifiedTimestamp = System.currentTimeMillis()
                                        isCurrentTurnOwnerVoiceVerified = true
                                        if (wasExternalMedia && liveWebSocket?.isSessionReady() == true) {
                                            var offset = 0
                                            while (offset < audioSnapshot.size) {
                                                val len = minOf(3200, audioSnapshot.size - offset)
                                                liveWebSocket?.sendAudioChunk(audioSnapshot.copyOfRange(offset, offset + len))
                                                offset += len
                                            }
                                        }
                                        Log.i("JarvisService", "EARLY voice verification PASSED (media=$wasExternalMedia, dist=${match.distance}, sim=${match.similarityPercent}%)")
                                        processPendingToolCalls(verified = true)
                                    } else if (match.hasExtractedVector) {
                                        Log.w("JarvisService", "EARLY voice verification FAILED (media=$wasExternalMedia, dist=${match.distance}, thr=${match.threshold})")
                                    }
                                }
                            }
                        }

                        synchronized(currentUtteranceAudioStream) {
                            if (currentUtteranceAudioStream.size() < MAX_UTTERANCE_AUDIO_BUFFER_BYTES && chunk.isNotEmpty()) {
                                currentUtteranceAudioStream.write(chunk)
                            }
                        }
                        vad.setSilenceHangoverMs(adaptiveSpeechEndSilenceMs(totalVoicedFramesInCurrentUtterance))
                        if (_conversationState.value != ConversationState.LISTENING) {
                            setConversationState(ConversationState.LISTENING)
                        }
                        if (com.jarvis.assistant.vision.ScreenCaptureManager.getInstance().isSharing.value) {
                            pushFreshScreenShareFrameAsync("vad_speaking_refresh", minSentAgeMs = 1600L)
                        }
                    }
                } else {
                    consecutiveVoicedFrames = vad.consecutiveVoicedFrames
                    val silentDuration = now - lastUserSpeechDetectedTime
                    val activeSilenceWindowMs = adaptiveSpeechEndSilenceMs(totalVoicedFramesInCurrentUtterance)
                    if (com.jarvis.assistant.automation.intelligence.LiveDictationController.checkTimeout(now)) {
                        serviceScope.launch {
                            _events.emit("টাইপ সেশনের সময় শেষ — সাধারণ মোডে ফিরে যাওয়া হয়েছে।")
                        }
                    }

                    if (hasSpeechInCurrentUtterance && silentDuration < activeSilenceWindowMs && chunk.isNotEmpty()) {
                        synchronized(currentUtteranceAudioStream) {
                            if (currentUtteranceAudioStream.size() < MAX_UTTERANCE_AUDIO_BUFFER_BYTES) {
                                currentUtteranceAudioStream.write(chunk)
                            }
                        }
                    }

                    if (_conversationState.value == ConversationState.LISTENING) {
                        publishUiAudioLevel(shapedFreq)

                        if (decision.speechEnded || silentDuration > activeSilenceWindowMs) {
                            val hadSubstantialSpeech = totalVoicedFramesInCurrentUtterance >= VAD_MIN_UTTERANCE_FRAMES ||
                                currentTurnUserText.trim().isNotEmpty()
                            vad.setSilenceHangoverMs(SPEECH_END_SILENCE_MS)
                            vad.resetUtterance()

                            if (!hadSubstantialSpeech) {
                                hasSpeechInCurrentUtterance = false
                                hasSignalledUtteranceEnd = false
                                earlyOwnerVerifyAttemptedForTurn = false
                                setConversationState(ConversationState.IDLE)
                            } else {
                                // Clear any transient post-barge-in audio mute before awaiting the new reply
                                suppressAudioResetJob?.cancel()
                                suppressAudioUntilTurnComplete = false
                                // Immediately transition to ACKNOWLEDGING and flush Screen Share frame + audioStreamEnd
                                lastSpeechEndTimestampMs = now
                                loggedLatencyForCurrentTurn = false
                                lastThinkingTurnSummaryLogged = false
                                firstThoughtAtMs = 0L
                                thinkingTokensSeenInTurn = 0
                                val voicedFrameCount = totalVoicedFramesInCurrentUtterance
                                transitionToAcknowledgingAndScheduleThinking("Got it…")

                                val needsOwnerCheck = preferences.isOwnerVoiceEnabled && preferences.hasOwnerVoiceProfile()
                                val leaseWindowMs = if (externalMediaPlaying) 25_000L else 45_000L
                                val isLeaseActive = (now - lastOwnerVerifiedTimestamp) < leaseWindowMs
                                val alreadyVerifiedNow = !needsOwnerCheck ||
                                    isLeaseActive ||
                                    isCurrentTurnOwnerVoiceVerified

                                if (needsOwnerCheck && !alreadyVerifiedNow) {
                                    val audioBytes = synchronized(currentUtteranceAudioStream) {
                                        currentUtteranceAudioStream.toByteArray()
                                    }
                                    val capturedExternalMedia = externalMediaPlaying
                                    val capturedUtteranceText = currentTurnUserText.toString().trim()
                                    val capturedSessionId = currentUtteranceSessionId
                                    serviceScope.launch(Dispatchers.Default) {
                                        val verifiedFinal = if (audioBytes.size >= 3200) {
                                            val match = com.jarvis.assistant.audio.OwnerVoiceManager.verifySpeakerAudio(
                                                audioBytes, preferences, strictEnvironment = false
                                            )
                                            match.isMatch ||
                                                match.distance < match.threshold * 1.35f ||
                                                (audioBytes.size < 8960 && isLeaseActive)
                                        } else {
                                            isLeaseActive
                                        }
                                        if (verifiedFinal) {
                                            lastOwnerVerifiedTimestamp = System.currentTimeMillis()
                                            isCurrentTurnOwnerVoiceVerified = true
                                            if (capturedExternalMedia && liveWebSocket?.isSessionReady() == true) {
                                                var offset = 0
                                                while (offset < audioBytes.size) {
                                                    val len = minOf(3200, audioBytes.size - offset)
                                                    liveWebSocket?.sendAudioChunk(audioBytes.copyOfRange(offset, offset + len))
                                                    offset += len
                                                }
                                            }
                                            flushTurnEndWithScreenSync(
                                                voicedFrameCount = voicedFrameCount,
                                                utteranceSnapshot = capturedUtteranceText,
                                                ownerCheckDeferred = true
                                            )
                                            processPendingToolCalls(verified = true)
                                            tryFastHighPriorityAppLaunch(capturedUtteranceText)
                                        } else {
                                            isCurrentTurnOwnerVoiceVerified = false
                                            Log.w("JarvisService", "Async speaker verification rejected: '$capturedUtteranceText'")
                                            val app = application as? JarvisApp
                                            val loggedQuery = if (capturedUtteranceText.isNotEmpty()) capturedUtteranceText else "(Unrecognized voice)"
                                            serviceScope.launch(Dispatchers.IO) {
                                                app?.chatRepository?.addTurn(
                                                    userText = "[Non-Owner Voice]: $loggedQuery",
                                                    jarvisText = "[IGNORED] Voice not recognized as owner",
                                                    source = com.jarvis.assistant.data.model.ChatTurn.SOURCE_SYSTEM,
                                                    sessionId = capturedSessionId
                                                )
                                            }
                                            audioPlayer?.flush()
                                            currentTurnAssistantText.clear()
                                            currentTurnUserText.clear()
                                            currentVoiceTurnId = null
                                            currentTurnSource = com.jarvis.assistant.data.model.ChatTurn.SOURCE_VOICE
                                            _liveUserTranscript.value = ""
                                            _liveAssistantResponse.value = ""
                                            hasSpeechInCurrentUtterance = false
                                            hasSignalledUtteranceEnd = false
                                            earlyOwnerVerifyAttemptedForTurn = false
                                            consecutiveVoicedFrames = 0
                                            totalVoicedFramesInCurrentUtterance = 0
                                            synchronized(currentUtteranceAudioStream) { currentUtteranceAudioStream.reset() }
                                            setConversationState(ConversationState.IDLE)
                                            processPendingToolCalls(verified = false)
                                        }
                                    }
                                } else {
                                    if (needsOwnerCheck && isLeaseActive) {
                                        lastOwnerVerifiedTimestamp = now
                                        isCurrentTurnOwnerVoiceVerified = true
                                        processPendingToolCalls(verified = true)
                                    }
                                    val spokenNow = currentTurnUserText.toString().trim()
                                    val capturedPcmBytes = synchronized(currentUtteranceAudioStream) {
                                        currentUtteranceAudioStream.toByteArray()
                                    }
                                    if (capturedPcmBytes.size >= 1600) {
                                        pendingTurnAudioPcmBytes = capturedPcmBytes
                                        pendingTurnAudioSessionId = currentUtteranceSessionId
                                    }
                                    val offlineRoute = com.jarvis.assistant.offline.OfflineBrainRouter.shouldRouteToOffline(applicationContext)
                                    val offlineBrainState = com.jarvis.assistant.offline.OfflineBrainRouter.brainStatus.value
                                    val shouldUseOfflineTurn = offlineRoute || (
                                        !offlineBrainState.isNetworkAvailable &&
                                            offlineBrainState.routingMode != com.jarvis.assistant.offline.AiRoutingMode.FORCE_ONLINE &&
                                            com.jarvis.assistant.offline.llm.OfflineLlmManager.isModelAvailable(applicationContext)
                                        )
                                    val hasInternetNow = offlineBrainState.isNetworkAvailable &&
                                        com.jarvis.assistant.automation.network.NetworkRecoveryManager.isNetworkCurrentlyPermitted()
                                    val isSocketReadyNow = liveWebSocket?.isSessionReady() == true
                                    val isHandshakeActive = liveWebSocket?.isConnectionOrHandshakeActive() == true && hasInternetNow
                                    val shouldQueueOfflineVoice = !shouldUseOfflineTurn &&
                                        (!hasInternetNow || (!isSocketReadyNow && !isHandshakeActive))

                                    if (shouldUseOfflineTurn) {
                                        hasSignalledUtteranceEnd = true
                                        thinkingTimeoutJob?.cancel()
                                        thinkingTimeoutJob = null
                                        runOfflineVoiceTurn(
                                            pcmAudioBytes = capturedPcmBytes,
                                            explicitTextPrompt = spokenNow.ifBlank { null }
                                        )
                                    } else if (shouldQueueOfflineVoice) {
                                        hasSignalledUtteranceEnd = true
                                        thinkingTimeoutJob?.cancel()
                                        thinkingTimeoutJob = null
                                        hasSpeechInCurrentUtterance = false
                                        consecutiveVoicedFrames = 0
                                        totalVoicedFramesInCurrentUtterance = 0
                                        synchronized(currentUtteranceAudioStream) { currentUtteranceAudioStream.reset() }
                                        setConversationState(ConversationState.IDLE)
                                        val sharingNow = com.jarvis.assistant.vision.ScreenCaptureManager.getInstance().isSharing.value
                                        serviceScope.launch(Dispatchers.IO) {
                                            val sttTranscript = if (spokenNow.isBlank() &&
                                                capturedPcmBytes.size >= 3200 &&
                                                com.jarvis.assistant.offline.audio.OfflineSttEngine.isReady(applicationContext)
                                            ) {
                                                com.jarvis.assistant.offline.audio.OfflineSttEngine.transcribePcm16(
                                                    applicationContext,
                                                    capturedPcmBytes
                                                ).trim()
                                            } else {
                                                spokenNow
                                            }
                                            if (sttTranscript.isNotBlank() && tryExecuteDirectOfflineCommand(sttTranscript)) {
                                                return@launch
                                            }
                                            com.jarvis.assistant.offline.OfflineVoiceQueueManager.enqueueRecordedTurn(
                                                context = applicationContext,
                                                pcmBytes = capturedPcmBytes,
                                                transcriptText = sttTranscript,
                                                screenShareWasActive = sharingNow
                                            )
                                            val label = sttTranscript.ifBlank { "[অফলাইন ভয়েস রেকর্ড সংরক্ষিত]" }
                                            (application as? JarvisApp)?.chatRepository?.upsertVoiceTurn(
                                                turnId = null,
                                                userText = label,
                                                jarvisText = "নেটওয়ার্ক ফিরে এলে স্বয়ংক্রিয়ভাবে উত্তর দেওয়া হবে।",
                                                source = com.jarvis.assistant.data.model.ChatTurn.SOURCE_VOICE,
                                                sessionId = currentUtteranceSessionId
                                            )
                                            _events.emit("নেটওয়ার্ক নেই — আপনার কথা রেকর্ড হয়েছে, নেট ফিরলে সাথে সাথে উত্তর দেওয়া হবে।")
                                            if (!preferences.isSilentExecutionMode) {
                                                com.jarvis.assistant.automation.voice.VoiceResponseManager.enqueue(
                                                    taskId = "offline_queue_${System.currentTimeMillis() / 1000L}",
                                                    sessionId = currentUtteranceSessionId,
                                                    text = "নেটওয়ার্ক নেই, আপনার কথা রেকর্ড করে রেখেছি। নেট ফিরলেই উত্তর দেব।",
                                                    type = com.jarvis.assistant.automation.voice.VoiceResponseType.CALM_STATUS,
                                                    silentMode = false
                                                )
                                            }
                                        }
                                    } else {
                                        if (!hasSignalledUtteranceEnd) {
                                            hasSignalledUtteranceEnd = true
                                            flushTurnEndWithScreenSync(
                                                voicedFrameCount = voicedFrameCount,
                                                utteranceSnapshot = spokenNow,
                                                ownerCheckDeferred = false
                                            )
                                        }
                                        // Instant app-launch bypass right at speech end before Gemini Live finishes thinking
                                        if (spokenNow.isNotEmpty()) {
                                            serviceScope.launch(Dispatchers.Default) {
                                                tryFastHighPriorityAppLaunch(spokenNow)
                                            }
                                        }
                                        thinkingTimeoutJob?.cancel()
                                        thinkingTimeoutJob = serviceScope.launch {
                                            delay(2_200L)
                                            if ((_conversationState.value == ConversationState.THINKING || _conversationState.value == ConversationState.ACKNOWLEDGING) &&
                                                (audioPlayer == null || !audioPlayer!!.isPlaying())
                                            ) {
                                                com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logProcessingStage(
                                                    stage = "gemini_live_ttft_wait",
                                                    waitReason = "waiting_for_first_audio_or_tool_call",
                                                    action = "delay_watchdog_2200ms",
                                                    durationMs = 2_200L,
                                                    modelOrProvider = preferences.aiModel,
                                                    detail = "Slow-network tolerant Bengali status notice at 2.2s",
                                                    verified = true,
                                                    taskName = autonomousTaskGoal
                                                )
                                                // Suppress local System TTS / Neural TTS status phrase when online Live socket is active
                                                if (!preferences.isSilentExecutionMode &&
                                                    liveWebSocket?.isSessionReady() != true &&
                                                    com.jarvis.assistant.automation.network.NetworkRecoveryManager.isNetworkCurrentlyPermitted()
                                                ) {
                                                    val delayPhrase = if (isAutonomousTaskRunning || autonomousTaskGoal.isNotBlank()) {
                                                        "কাজটি প্রসেস করছি, আর কয়েক সেকেন্ড সময় লাগবে।"
                                                    } else {
                                                        com.jarvis.assistant.audio.CalmStatusPolicy.phraseFor(
                                                            com.jarvis.assistant.audio.CalmStatusPhase.DELAY_NOTICE,
                                                            com.jarvis.assistant.audio.CalmStatusLanguage.BENGALI
                                                        )
                                                    }
                                                    com.jarvis.assistant.automation.voice.VoiceResponseManager.enqueue(
                                                        taskId = currentAutonomousCentralTaskId ?: "delay_notice_${System.currentTimeMillis() / 1000L}",
                                                        sessionId = currentUtteranceSessionId,
                                                        text = delayPhrase,
                                                        type = com.jarvis.assistant.automation.voice.VoiceResponseType.CALM_STATUS,
                                                        silentMode = false
                                                    )
                                                }
                                            }
                                            // Tolerate slow/weak networks up to 18.2s without tearing down healthy live sockets!
                                            delay(16_000L)
                                            if ((_conversationState.value == ConversationState.THINKING || _conversationState.value == ConversationState.ACKNOWLEDGING) &&
                                                (audioPlayer == null || !audioPlayer!!.isPlaying())
                                            ) {
                                                val socketReadyAtTimeout = liveWebSocket?.isSessionReady() == true
                                                val netPermittedAtTimeout = com.jarvis.assistant.automation.network.NetworkRecoveryManager.isNetworkCurrentlyPermitted()
                                                if (socketReadyAtTimeout && netPermittedAtTimeout) {
                                                    setConversationState(ConversationState.IDLE)
                                                    return@launch
                                                }
                                                Log.i("JarvisService", "Extended network wait timeout (net=$netPermittedAtTimeout, ready=$socketReadyAtTimeout); preserving recording for recovery")
                                                recordThinkingPhaseOutcome("thinking_phase_timeout", "timeout=18200ms")
                                                lastResponseTimedOut = true
                                                updateNotification()

                                                if (com.jarvis.assistant.offline.OfflineBrainRouter.getRoutingMode(applicationContext) != com.jarvis.assistant.offline.AiRoutingMode.FORCE_ONLINE &&
                                                    com.jarvis.assistant.offline.llm.OfflineLlmManager.isModelAvailable(applicationContext)
                                                ) {
                                                    runOfflineVoiceTurn(
                                                        pcmAudioBytes = capturedPcmBytes,
                                                        explicitTextPrompt = spokenNow.ifBlank { null }
                                                    )
                                                } else {
                                                    val queuedText = currentTurnUserText.toString().trim().ifBlank { spokenNow }
                                                    if (capturedPcmBytes.size >= 1600 || queuedText.isNotBlank()) {
                                                        com.jarvis.assistant.offline.OfflineVoiceQueueManager.enqueueRecordedTurn(
                                                            context = applicationContext,
                                                            pcmBytes = capturedPcmBytes,
                                                            transcriptText = queuedText,
                                                            screenShareWasActive = com.jarvis.assistant.vision.ScreenCaptureManager.getInstance().isSharing.value
                                                        )
                                                    }
                                                    setConversationState(ConversationState.IDLE)
                                                    if (_isSessionOn.value && netPermittedAtTimeout && !socketReadyAtTimeout) {
                                                        com.jarvis.assistant.automation.network.NetworkRecoveryManager.evictAllRegisteredPools()
                                                        liveWebSocket?.reconnectNow("Response timeout while network permitted")
                                                    }
                                                    val timeoutNotice = if (netPermittedAtTimeout) {
                                                        "জেমিনি সার্ভার থেকে উত্তর আসতে দেরি হচ্ছে (আপনার ইন্টারনেট চালু আছে) — কথা সংরক্ষিত আছে, ব্যাকগ্রাউন্ডে আবার সংযোগ দিচ্ছি।"
                                                    } else {
                                                        "নেটওয়ার্ক বিচ্ছিন্ন — কথা সংরক্ষিত হয়েছে, সংযোগ ফিরলে স্বয়ংক্রিয়ভাবে উত্তর দেওয়া হবে।"
                                                    }
                                                    serviceScope.launch {
                                                        _events.emit(timeoutNotice)
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    } else if (_conversationState.value == ConversationState.IDLE) {
                        publishUiAudioLevel(shapedFreq)
                    }
                }
            }
        }
    }

    private var lastHandledCommandText = ""
    private var lastHandledAssistantCommand = ""
    @Volatile
    private var hasExecutedCommandInCurrentTurn = false
    @Volatile
    private var lastCommandExecutionTime = 0L

    // Holds a command that Jarvis heard but isn't confident enough about to run blindly
    // (e.g. a YouTube title that sounded too short/garbled). Cleared once the user
    // confirms or cancels it in a follow-up turn.
    @Volatile
    private var pendingGenericCommand: com.jarvis.assistant.automation.command.JarvisCommand? = null

    /**
     * Executes a tool call from Gemini. Called both from the direct onToolCall path
     * (when owner is already verified) and from processPendingToolCalls (after verification completes).
     */
    private suspend fun <T> withOptionalToolMutex(useMutex: Boolean, block: suspend () -> T): T =
        if (useMutex) toolExecutionMutex.withLock { block() } else block()

    private fun handleToolCallExecution(callId: String, name: String, args: JSONObject) {
        val job = serviceScope.launch(Dispatchers.IO) {
            val thisJob = coroutineContext[Job]
            if (thisJob != null) activeToolJobs.add(thisJob)
            val preCandidateUtterance = currentTurnUserText.toString().trim().ifBlank {
                val ageMs = System.currentTimeMillis() - lastRecentUserUtteranceTimeMs
                if (ageMs in 0L..5_500L) lastRecentUserUtterance else ""
            }
            val isReadOnlyTool = com.jarvis.assistant.vision.ScreenInspectionPolicy.isReadOnlyInfoTool(
                toolName = name,
                isAutonomousTaskRunning = isAutonomousTaskRunning,
                utterance = preCandidateUtterance
            )
            try {
                withOptionalToolMutex(useMutex = !isReadOnlyTool) {
                    if (!isActive) return@withOptionalToolMutex
                    activeExecutingToolCount.incrementAndGet()
                    isExecutingTool = true
                    val toolStartMs = System.currentTimeMillis()
                    val timeoutMs = automationToolTimeoutMs(name)
                    try {
                        withTimeout(timeoutMs) {
                            val app = application as? JarvisApp ?: return@withTimeout

                thinkingTimeoutJob?.cancel()
                thinkingTimeoutJob = null
                lastResponseTimedOut = false
                hasExecutedCommandInCurrentTurn = true
                if (!isReadOnlyTool && name != "open_accessibility_popup") {
                    hasExecutedActionToolInCurrentTurn = true
                }
                lastCommandExecutionTime = System.currentTimeMillis()
                suppressAudioUntilTurnComplete = false
                recordThinkingPhaseOutcome("thinking_to_tool_call", "tool=$name")
                if (lastSpeechEndTimestampMs > 0L && !loggedLatencyForCurrentTurn) {
                    loggedLatencyForCurrentTurn = true
                    val toolLatencyMs = (lastCommandExecutionTime - lastSpeechEndTimestampMs)
                    if (toolLatencyMs in 1L..30_000L) {
                        com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logVoiceLatency(
                            action = "speech_to_first_tool",
                            durationMs = toolLatencyMs,
                            modelOrProvider = preferences.aiModel,
                            detail = "First tool '$name' invoked in ${toolLatencyMs}ms (thinkingConfig=${activeThinkingModelConfig.ifBlank { "default" }})",
                            taskName = autonomousTaskGoal
                        )
                    }
                }

                val candidateUtterance = preCandidateUtterance
                val isAutomationTool = name in setOf(
                    "open_app", "open_website", "search_in_chrome",
                    "send_whatsapp_message", "messenger_action",
                    "click_ui_element", "type_text", "scroll_screen", "press_key", "multi_touch_gesture",
                    "download_facebook_data"
                ) || (name == "inspect_screen" && com.jarvis.assistant.vision.ScreenInspectionPolicy.shouldStartAutomationForInspectScreen(
                    isAutonomousTaskRunning = isAutonomousTaskRunning,
                    utterance = candidateUtterance,
                    hasFollowUpWork = hasFollowUpWorkInGoal(candidateUtterance)
                ))
                if (isAutomationTool && autonomousHardStop) {
                    Log.w("JarvisService", "Automation tool '$name' refused: hard stop is active.")
                    val stopJson = JSONObject().apply {
                        put("success", false)
                        put("autonomous_status", "STOPPED")
                        put("message", "STOPPED: automation was halted (repeated failures or too many steps). Do NOT call any more tools. Tell the user honestly, in one or two short sentences, what you actually completed and where you got stuck, then wait for their next instruction.")
                    }
                    offlineToolCompletions.remove(callId)?.complete(stopJson)
                    liveWebSocket?.sendToolResponse(callId, name, stopJson)
                    return@withTimeout
                }
                if (isAutomationTool) {
                    if (preferences.isSilentExecutionMode) audioPlayer?.flush()
                    autonomousContinuationAttempts = 0
                    autonomousWaitingForUser = false
                    if (!isAutonomousTaskRunning) {
                        synchronized(autonomousSpokenFingerprints) {
                            autonomousSpokenFingerprints.clear()
                            autonomousSpokenUpdateCount = 0
                        }
                        resetAutomationLoopState(clearGoal = false)
                        isAutonomousTaskRunning = true
                        com.jarvis.assistant.vision.ScreenCaptureManager.getInstance().setAutomationGridActive(true)
                        autonomousTaskStartedAtMs = System.currentTimeMillis()
                        confirmedNewVadUtteranceSinceTaskStart = false
                        autonomousStepCount = 1
                        val isCancelOnlyGoal = com.jarvis.assistant.automation.command.StandbyAndCloseCommandMatcher
                            .isStopOrCancelAutomationUtterance(candidateUtterance)
                        autonomousTaskGoal = if (candidateUtterance.isNotEmpty() && !isCancelOnlyGoal) {
                            candidateUtterance
                        } else {
                            "Complete $name automation task"
                        }
                        if (!isCancelOnlyGoal) {
                            com.jarvis.assistant.automation.agent.AgentTaskEngine.begin(autonomousTaskGoal, "gemini-live-tools", forceNew = true)
                        }
                        val centralTask = com.jarvis.assistant.automation.state.CentralTaskStateManager.startTask(
                            command = autonomousTaskGoal,
                            intent = name.uppercase(Locale.ROOT),
                            requiresNetwork = true
                        )
                        currentAutonomousCentralTaskId = centralTask.taskId
                        com.jarvis.assistant.automation.state.CentralTaskStateManager.updateState(
                            taskId = centralTask.taskId,
                            newState = com.jarvis.assistant.automation.state.TaskExecutionState.EXECUTING,
                            progressPercent = 18,
                            currentStep = "Step 1: $name"
                        )
                        if (preferences.isDynamicIslandEnabled || preferences.isFloatingVoiceControlEnabled) {
                            VoiceSessionService.start(this@JarvisConversationService, forTask = true)
                            com.jarvis.assistant.ui.agent.FloatingVoiceController.pulseForHighlight()
                        }
                        val activeRoot = com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService.instance?.getActiveRootNode()
                        val activeElements = com.jarvis.assistant.vision.UiGroundingEngine().scanScreen(activeRoot)
                        isGoogleFlowCreationTask = com.jarvis.assistant.vision.UiGroundingEngine().isGoogleFlowSurface(activeElements) &&
                            isFlowCreationIntent(autonomousTaskGoal)
                        Log.i("JarvisService", "Started autonomous task loop with goal: '$autonomousTaskGoal'")
                        calmStatusPolicy.markProcessStarted()
                        com.jarvis.assistant.audio.AvatarSoundEffectManager.playCueDirectlyIfAllowed(
                            com.jarvis.assistant.audio.SemanticSoundCue.PROCESS_START
                        )
                        serviceScope.launch {
                            delay(650L)
                            if (isAutonomousTaskRunning && audioPlayer?.isPlaying() != true) {
                                maybeTriggerCalmStatus(com.jarvis.assistant.audio.CalmStatusPhase.PROCESS_STARTED)
                            }
                        }
                    } else {
                        if (candidateUtterance.isNotEmpty()) {
                            val hydrated = com.jarvis.assistant.automation.agent.AutonomousTaskCoordinator.mergeStreamingGoal(
                                autonomousTaskGoal,
                                candidateUtterance
                            )
                            if (hydrated != autonomousTaskGoal) {
                                autonomousTaskGoal = hydrated
                                com.jarvis.assistant.automation.agent.AgentTaskEngine.updateGoalIfPlaceholder(hydrated)
                                currentAutonomousCentralTaskId?.let { tid ->
                                    com.jarvis.assistant.automation.state.CentralTaskStateManager.updateCommandIfPlaceholder(tid, hydrated)
                                }
                            }
                        }
                        autonomousStepCount++
                        currentAutonomousCentralTaskId?.let { tid ->
                            com.jarvis.assistant.automation.state.CentralTaskStateManager.updateState(
                                taskId = tid,
                                newState = com.jarvis.assistant.automation.state.TaskExecutionState.EXECUTING,
                                progressPercent = (20 + autonomousStepCount * 6).coerceAtMost(88),
                                currentStep = "Step $autonomousStepCount: $name"
                            )
                        }
                        Log.i("JarvisService", "Autonomous task advancing to step $autonomousStepCount")
                    }
                }

                if (name in setOf("click_ui_element", "type_text", "scroll_screen", "press_key", "multi_touch_gesture")) {
                    val expectedPackage = expectedPackageForTask(autonomousTaskGoal)
                    val a11yService = com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService.instance
                    val activeRoot = a11yService?.getActiveRootNode()
                    var activePackage = activeRoot?.packageName?.toString()?.lowercase(Locale.ROOT).orEmpty()
                    val isExternalForegroundApp = activePackage.isNotBlank() &&
                        activePackage != applicationContext.packageName.lowercase(Locale.ROOT)
                    val hasActiveComposerOnScreen = activeRoot != null && com.jarvis.assistant.vision.UiGroundingEngine()
                        .scanScreen(activeRoot)
                        .any { el ->
                            val label = el.primaryLabel.lowercase(Locale.ROOT)
                            (!el.viewId.contains("url_bar", ignoreCase = true) && !el.viewId.contains("omnibox", ignoreCase = true)) && (
                                el.isEditable ||
                                    el.className.contains("EditText", ignoreCase = true) ||
                                    label.contains("ask gemini") ||
                                    label.contains("enter a prompt") ||
                                    label.contains("start typing") ||
                                    label.contains("type something") ||
                                    label.contains("what do you want to create") ||
                                    label == "message"
                                )
                        }
                    val persistentTarget = com.jarvis.assistant.automation.agent.AgentTaskEngine.getPersistentForegroundTarget()
                    val blockedByPersistentFocus = !persistentTarget.isNullOrBlank() &&
                        expectedPackage != null &&
                        activePackage.contains(persistentTarget, ignoreCase = true) &&
                        !activePackage.contains(expectedPackage, ignoreCase = true)
                    val keepCurrentScreenForTyping = name == "type_text" && isExternalForegroundApp && (
                        hasDeicticHereCue(autonomousTaskGoal, candidateUtterance) || hasActiveComposerOnScreen
                        )
                    if (!blockedByPersistentFocus && !keepCurrentScreenForTyping && expectedPackage != null && !activePackage.contains(expectedPackage)) {
                        Log.i("JarvisService", "Auto-launching expected app '$expectedPackage' before '$name' (was '$activePackage')")
                        com.jarvis.assistant.util.AppLauncher.launchPackageOrAlias(this@JarvisConversationService, expectedPackage)
                        com.jarvis.assistant.automation.agent.AgentTaskEngine.notifyForegroundAppSwitch(expectedPackage)
                        val waitAfterSwitch = com.jarvis.assistant.vision.VisualTaskOrchestrator.getInstance()
                            .waitForUiState(expectedPackage = expectedPackage, timeoutMs = 2_400L)
                        activePackage = waitAfterSwitch.root?.packageName?.toString()?.lowercase(Locale.ROOT)
                            ?: com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService.instance
                                ?.getActiveRootNode()?.packageName?.toString()?.lowercase(Locale.ROOT).orEmpty()
                        if (!activePackage.contains(expectedPackage)) {
                            Log.w("JarvisService", "Auto-launch could not bring '$expectedPackage' to foreground (still '$activePackage').")
                            val screenSummary = com.jarvis.assistant.vision.VisualTaskOrchestrator.getInstance().inspectScreen(waitForContent = true)
                            val mismatchResult = JSONObject().apply {
                                put("success", false)
                                put("verified", false)
                                put("message", "Could not switch into expected app '$expectedPackage'; current app is '$activePackage'. Verify app name or try opening it again.")
                                put("current_screen_elements", screenSummary)
                            }
                            offlineToolCompletions.remove(callId)?.complete(mismatchResult)
                            liveWebSocket?.sendToolResponse(callId, name, mismatchResult)
                            return@withTimeout
                        }
                    } else if (keepCurrentScreenForTyping) {
                        Log.i("JarvisService", "Keeping current foreground screen '$activePackage' for type_text (screen-first priority).")
                    }
                }

                Log.i("JarvisService", "Handling native toolCall: $name with args: $args")
                val kgMeta = describeToolForKnowledgeGraph(name, args)
                val kgNodeId = kgMeta.id
                val kgSourceType = kgMeta.type
                var kgTitle = kgMeta.title
                val kgSubtitle = kgMeta.subtitle
                val kgIsSearch = kgMeta.isSearch
                var kgIconKey = kgMeta.iconKey
                var kgIconUri = kgMeta.iconDataUri
                var kgDomain = kgMeta.domain
                com.jarvis.assistant.automation.knowledge.KnowledgeGraphManager.onSourceFetching(
                    id = kgNodeId,
                    type = kgSourceType,
                    title = kgTitle,
                    subtitle = kgSubtitle,
                    detail = args.toString().take(160),
                    iconKey = kgIconKey,
                    iconDataUri = kgIconUri,
                    domain = kgDomain
                )
                if (kgDomain.isNotBlank() && kgIconUri.isBlank()) {
                    com.jarvis.assistant.automation.knowledge.AppIconUriCache.fetchWebsiteFaviconAsync(kgDomain) { dom, dataUri ->
                        com.jarvis.assistant.automation.knowledge.KnowledgeGraphManager.updateNodeIconDataUri(
                            nodeId = kgNodeId,
                            iconDataUri = dataUri,
                            domain = dom
                        )
                    }
                }
                val blockSearchForVisualMark = name in setOf("builtin_chrome_search", "search_web", "web_search") &&
                    (com.jarvis.assistant.vision.ScreenCaptureManager.getInstance().isSharing.value ||
                        com.jarvis.assistant.vision.camera.VisionCameraCoordinator.isCameraOpen.value) &&
                    com.jarvis.assistant.teaching.VisualMarkingIntentPolicy.isVisualMarkingOrTrackingQuery(
                        candidateUtterance.ifBlank { args.optString("query", "") }
                    )
                if (kgIsSearch && !blockSearchForVisualMark) {
                    com.jarvis.assistant.automation.session.SessionStateManager.notifySearching(kgSubtitle)
                } else {
                    com.jarvis.assistant.automation.session.SessionStateManager.notifyProcessingTool(
                        if (blockSearchForVisualMark) "Visual Mark" else kgTitle
                    )
                }
                val result = JSONObject()

                when (name) {
                    "open_app" -> {
                        val appName = args.optString("app_name", "")
                        val appNumber = if (args.has("app_number")) args.optInt("app_number", 1) else null
                        val explicitPlayQuery = args.optString("play_store_query", "").trim()
                        if (explicitPlayQuery.isNotBlank() &&
                            (appName.contains("play", ignoreCase = true) || appName.contains("store", ignoreCase = true) || appName.isBlank())
                        ) {
                            var psMsg = ""
                            val psOk = executeSerializedTaskMutation("open-play-store:$explicitPlayQuery") {
                                psMsg = app.phoneControlManager.openPlayStoreQuery(explicitPlayQuery)
                                true
                            }
                            val orchestrator = com.jarvis.assistant.vision.VisualTaskOrchestrator.getInstance()
                            val uiWait = orchestrator.waitForUiState(expectedPackage = "com.android.vending", timeoutMs = 2_400L)
                            val summary = com.jarvis.assistant.vision.UiGroundingEngine().formatElementsSummary(uiWait.elements, uiWait.root)
                            result.put("success", psOk)
                            result.put("verified", uiWait.ready || psOk)
                            result.put("message", psMsg.ifBlank { "Opened Play Store for $explicitPlayQuery." })
                            if (summary.isNotBlank()) {
                                result.put("current_screen_elements", summary)
                            }
                            if (hasFollowUpWorkInGoal(autonomousTaskGoal)) {
                                result.put("action_required", "Play Store opened directly for '$explicitPlayQuery'. Inspect current_screen_elements to tap Install or select the matching app card.")
                            }
                        } else {
                        val routeDecision = app.appFirstExecutionRouter.route(
                            com.jarvis.assistant.automation.intelligence.ExecutionRouteRequest(
                                rawUserInput = autonomousTaskGoal.ifBlank { appName },
                                targetQuery = appName
                            )
                        )

                        when (routeDecision) {
                            is com.jarvis.assistant.automation.intelligence.ExecutionRouteDecision.RouteWebsite -> {
                                val directWebUrl = routeDecision.website.url
                                val webDomain = com.jarvis.assistant.automation.knowledge.AppIconUriCache.extractDomain(directWebUrl)
                                kgDomain = webDomain
                                kgIconKey = com.jarvis.assistant.automation.knowledge.AppIconUriCache.resolveWebsiteIconKey(directWebUrl, webDomain)
                                kgIconUri = com.jarvis.assistant.automation.knowledge.AppIconUriCache.getCachedWebsiteFaviconUri(webDomain)
                                kgTitle = routeDecision.website.title.ifBlank { webDomain.ifBlank { kgTitle } }
                                com.jarvis.assistant.automation.knowledge.KnowledgeGraphManager.onSourceActive(
                                    id = kgNodeId,
                                    type = com.jarvis.assistant.automation.knowledge.SourceType.WEB_SEARCH,
                                    title = kgTitle,
                                    subtitle = webDomain.ifBlank { directWebUrl }.take(54),
                                    iconKey = kgIconKey,
                                    iconDataUri = kgIconUri,
                                    domain = kgDomain
                                )
                                if (webDomain.isNotBlank() && kgIconUri.isBlank()) {
                                    com.jarvis.assistant.automation.knowledge.AppIconUriCache.fetchWebsiteFaviconAsync(webDomain) { dom, dataUri ->
                                        com.jarvis.assistant.automation.knowledge.KnowledgeGraphManager.updateNodeIconDataUri(
                                            nodeId = kgNodeId,
                                            iconDataUri = dataUri,
                                            domain = dom
                                        )
                                    }
                                }
                                if (directWebUrl.contains("flow.google", ignoreCase = true) || directWebUrl.contains("labs.google/flow", ignoreCase = true)) {
                                    if (isFlowCreationIntent(autonomousTaskGoal)) {
                                        isGoogleFlowCreationTask = true
                                    }
                                }
                                Log.i("JarvisService", "open_app: '$appName' resolved to verified web platform $directWebUrl")
                                val a11y = com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService.instance
                                val currentPkg = a11y?.getActiveRootNode()?.packageName?.toString() ?: ""
                                val isAlreadyInBrowser = currentPkg.contains("chrome", ignoreCase = true) || currentPkg.contains("browser", ignoreCase = true)
                                val now = System.currentTimeMillis()

                                if (isAlreadyInBrowser && lastOpenedWebUrl == directWebUrl && (now - lastOpenedWebTime < 20_000L)) {
                                    Log.i("JarvisService", "open_app: already on $directWebUrl in Chrome. Suppressing redundant re-open.")
                                    val orchestrator = com.jarvis.assistant.vision.VisualTaskOrchestrator.getInstance()
                                    val (_, summary) = waitForWebDestination(orchestrator, directWebUrl)
                                    result.put("success", true)
                                    result.put("verified", true)
                                    result.put("message", "Already on $directWebUrl in Chrome. The page is currently open on screen. DO NOT call open_app or open_website again! Locate UI elements on screen (e.g. '+ New project' or prompt box) and proceed.")
                                    if (summary.isNotBlank()) result.put("current_screen_elements", summary)
                                } else {
                                    lastOpenedWebUrl = directWebUrl
                                    lastOpenedWebTime = now
                                    app.conversationContextManager.setActiveTarget(routeDecision.website.title, websiteUrl = directWebUrl)
                                    com.jarvis.assistant.automation.agent.AgentTaskEngine.notifyForegroundAppSwitch("chrome")
                                    com.jarvis.assistant.diagnostics.AutonomousLearningManager.recordLearnedPattern(
                                        triggerPattern = appName.ifBlank { directWebUrl },
                                        intentCategory = "APP_OR_ROUTE_DISCOVERY",
                                        appOrDomain = webDomain.ifBlank { "chrome" },
                                        resolvedMethod = directWebUrl,
                                        source = "app_first_router",
                                        summarySnippet = "Opened web platform '$appName' -> $directWebUrl"
                                    )
                                    val webLaunched = executeSerializedTaskMutation("open-url:$directWebUrl") {
                                        app.phoneControlManager.openUrlsInChromeTabs(listOf(directWebUrl))
                                    }
                                    result.put("success", webLaunched)
                                    result.put("message", if (webLaunched) "Opened $directWebUrl in Chrome." else "Failed to open $directWebUrl.")
                                    val orchestrator = com.jarvis.assistant.vision.VisualTaskOrchestrator.getInstance()
                                    val (destinationReady, summary) = waitForWebDestination(orchestrator, directWebUrl)
                                    if (summary.isNotBlank()) {
                                        result.put("current_screen_elements", summary)
                                    } else {
                                        result.put("current_screen_elements", "Navigated to $directWebUrl. Use the latest available screen context; inspect_screen returns accessibility text unless Screen Share has a confirmed frame.")
                                    }
                                    if (!destinationReady) {
                                        result.put("message", "Navigation was requested, but Chrome has not yet confirmed the destination page. Wait and inspect the current screen before tapping or typing.")
                                    }
                                    result.put("verified", destinationReady)
                                }
                                if (hasFollowUpWorkInGoal(autonomousTaskGoal)) {
                                    result.put("action_required", "CRITICAL: Opening '$directWebUrl' is ONLY STEP 1 of '$autonomousTaskGoal'. Do NOT stop, go idle, or ask 'How can I help?'. Immediately call click_ui_element, type_text, scroll_screen, or multi_touch_gesture to continue the task.")
                                }
                            }
                            is com.jarvis.assistant.automation.intelligence.ExecutionRouteDecision.RouteInstalledApp -> {
                                val targetRecord = routeDecision.app
                                kgTitle = targetRecord.appName
                                kgIconUri = com.jarvis.assistant.automation.knowledge.AppIconUriCache.getAppIconDataUri(
                                    this@JarvisConversationService,
                                    targetRecord.packageName
                                )
                                com.jarvis.assistant.automation.knowledge.KnowledgeGraphManager.onSourceActive(
                                    id = kgNodeId,
                                    type = kgSourceType,
                                    title = targetRecord.appName,
                                    subtitle = "Opening ${targetRecord.appName}",
                                    iconKey = kgIconKey,
                                    iconDataUri = kgIconUri
                                )
                                val a11yBeforeLaunch = com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService.instance
                                val currentForegroundPkg = a11yBeforeLaunch?.findApplicationWindowPackage(targetRecord.packageName)
                                    ?: a11yBeforeLaunch?.getActiveRootNode()?.packageName?.toString()
                                val alreadyInForeground = com.jarvis.assistant.vision.ScreenInspectionPolicy.shouldSkipRedundantAppLaunch(
                                    requestedPackage = targetRecord.packageName,
                                    currentForegroundPackage = currentForegroundPkg,
                                    hasPlayStoreQuery = false
                                ) && !appName.contains("reopen", ignoreCase = true)

                                val launchOutcome = if (alreadyInForeground) {
                                    Log.i("JarvisService", "Screen-First: '${targetRecord.appName}' (${targetRecord.packageName}) is already in foreground; skipping redundant relaunch.")
                                    com.jarvis.assistant.automation.intelligence.HighPriorityLaunchOutcome.Launched(
                                        app = targetRecord,
                                        launchTimeMs = 0L,
                                        deduplicated = true
                                    )
                                } else {
                                    app.highPriorityAppLaunchQueue.enqueueAndAwait(
                                        query = targetRecord.appName,
                                        appNumber = appNumber,
                                        rawUserInput = autonomousTaskGoal.ifBlank { appName }
                                    )
                                }
                                if (launchOutcome is com.jarvis.assistant.automation.intelligence.HighPriorityLaunchOutcome.Launched) {
                                    com.jarvis.assistant.automation.agent.AgentTaskEngine.notifyForegroundAppSwitch(targetRecord.packageName)
                                    app.conversationContextManager.setActiveTarget(targetRecord.appName, targetRecord.packageName)
                                    Log.i("JarvisService", "open_app: launched installed app '${targetRecord.appName}' (${targetRecord.packageName}) via urgent queue in ${launchOutcome.launchTimeMs}ms (dedup=${launchOutcome.deduplicated})")
                                    // Allow brief voice transcript settle so multi-step commands right after "open WhatsApp" are never truncated into open-app-only
                                    delay(150L)
                                    val settledTranscript = currentTurnUserText.toString().trim()
                                    if (settledTranscript.isNotBlank()) {
                                        val remerged = com.jarvis.assistant.automation.agent.AutonomousTaskCoordinator.mergeStreamingGoal(
                                            autonomousTaskGoal,
                                            settledTranscript
                                        )
                                        if (remerged != autonomousTaskGoal) {
                                            autonomousTaskGoal = remerged
                                            com.jarvis.assistant.automation.agent.AgentTaskEngine.updateGoalIfPlaceholder(remerged)
                                        }
                                    }
                                    val followUpWork = hasFollowUpWorkInGoal(autonomousTaskGoal) || hasFollowUpWorkInGoal(settledTranscript)
                                    val openOnlyMessagingApp = !followUpWork &&
                                        com.jarvis.assistant.automation.agent.MessagingSafetyGuard.isOpenAppOnlyGoal(autonomousTaskGoal) &&
                                        (targetRecord.packageName.contains("orca", true) ||
                                            targetRecord.packageName.contains("whatsapp", true) ||
                                            targetRecord.packageName.contains("telegram", true))
                                    val spotifyPlaybackRequest = targetRecord.packageName.contains("spotify", ignoreCase = true) &&
                                        listOf("play", "bajao", "chalao", "gaana chala", "gana chala")
                                            .any { autonomousTaskGoal.contains(it, ignoreCase = true) }

                                    if (openOnlyMessagingApp || (!followUpWork && !spotifyPlaybackRequest)) {
                                        result.put("verified", true)
                                        result.put("success", true)
                                        result.put("message", "Opened ${targetRecord.appName} app on Home screen.")
                                        result.put("current_screen_elements", "Launched ${targetRecord.appName} via high-priority launcher.")
                                        if (openOnlyMessagingApp) {
                                            result.put("system_directive", "OPEN APP ONLY: ${targetRecord.appName} is open on its Home/Chat list. Maintain Persistent Focus here and DO NOT open any chat, type anything, or call previous apps. Confirm briefly or call task_completed.")
                                        }
                                    } else {
                                        val orchestrator = com.jarvis.assistant.vision.VisualTaskOrchestrator.getInstance()
                                        val startupWait = orchestrator.waitForUiState(
                                            expectedPackage = targetRecord.packageName,
                                            timeoutMs = 2_800L
                                        )
                                        val a11yInstance = com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService.instance
                                        var foregroundPackage = a11yInstance?.findApplicationWindowPackage(targetRecord.packageName).orEmpty()
                                            .ifBlank { startupWait.root?.packageName?.toString().orEmpty() }
                                        if (!foregroundPackage.contains(targetRecord.packageName, ignoreCase = true)) {
                                            repeat(6) {
                                                if (foregroundPackage.contains(targetRecord.packageName, ignoreCase = true)) return@repeat
                                                delay(180L)
                                                foregroundPackage = a11yInstance?.findApplicationWindowPackage(targetRecord.packageName).orEmpty()
                                                    .ifBlank { a11yInstance?.getActiveRootNode()?.packageName?.toString().orEmpty() }
                                            }
                                        }
                                        val summary = com.jarvis.assistant.vision.UiGroundingEngine().formatElementsSummary(startupWait.elements, startupWait.root)
                                        if (summary.isNotBlank()) {
                                            result.put("current_screen_elements", summary)
                                        } else {
                                            result.put("current_screen_elements", "Launched ${targetRecord.appName}. Waiting for foreground verification.")
                                        }
                                        val expectedPkg = expectedPackageForTask(autonomousTaskGoal) ?: targetRecord.packageName
                                        val startupPkg = startupWait.root?.packageName?.toString().orEmpty()
                                        val matchesTargetPkg = foregroundPackage.contains(targetRecord.packageName, ignoreCase = true) ||
                                            startupPkg.contains(targetRecord.packageName, ignoreCase = true) ||
                                            (startupWait.ready && (foregroundPackage.contains(expectedPkg, ignoreCase = true) ||
                                                startupPkg.contains(expectedPkg, ignoreCase = true)))
                                        val effectiveForegroundBlank = foregroundPackage.isBlank() && startupPkg.isBlank()
                                        val appVerified = matchesTargetPkg
                                        result.put("verified", appVerified)
                                        // Launch intent succeeded cleanly; when Android accessibility hasn't pushed the
                                        // new cold-start window yet (blank foreground), report transition success instead
                                        // of false failure so Gemini inspects rather than falling back to open_website.
                                        result.put("success", appVerified || effectiveForegroundBlank)
                                        if (!appVerified && effectiveForegroundBlank) {
                                            result.put("transitioning", true)
                                        }
                                        result.put(
                                            "message",
                                            when {
                                                appVerified -> "Opened and verified ${targetRecord.appName} app."
                                                effectiveForegroundBlank ->
                                                    "Launched ${targetRecord.appName}; waiting briefly for its window tree. Call inspect_screen() to confirm UI elements."
                                                else ->
                                                    "Launch intent sent for ${targetRecord.appName}, but foreground verification saw '$foregroundPackage'."
                                            }
                                        )

                                        if (spotifyPlaybackRequest) {
                                            val playback = orchestrator.runSpotifySmartSearch(autonomousTaskGoal)
                                            val playbackVerified = playback.verified == true
                                            result.put("success", playback.success && playbackVerified)
                                            result.put("verified", playbackVerified)
                                            result.put("message", playback.message)
                                            if (playback.currentStateSummary.isNotBlank()) {
                                                result.put("current_screen_elements", playback.currentStateSummary)
                                            }
                                        } else if (followUpWork) {
                                            result.put("action_required", "CRITICAL: Opening ${targetRecord.appName} is ONLY STEP 1 of '$autonomousTaskGoal'. Wait briefly or inspect_screen if needed, then immediately execute click_ui_element, type_text, scroll_screen, or multi_touch_gesture.")
                                        }
                                    }
                                } else {
                                    result.put("success", false)
                                    result.put("verified", false)
                                    result.put("message", "Could not launch ${targetRecord.appName}.")
                                }
                            }
                            is com.jarvis.assistant.automation.intelligence.ExecutionRouteDecision.DisambiguateApp -> {
                                app.conversationContextManager.setPendingDisambiguation(routeDecision.candidates)
                                result.put("success", false)
                                result.put("verified", false)
                                result.put("message", routeDecision.promptMessage)
                            }
                            is com.jarvis.assistant.automation.intelligence.ExecutionRouteDecision.AskMissingApp -> {
                                app.emitMissingAppPrompt(routeDecision.prompt)
                                result.put("success", false)
                                result.put("verified", false)
                                result.put("app_not_installed", true)
                                routeDecision.prompt.verifiedWebsiteUrl?.let { result.put("verified_website_url", it) }
                                routeDecision.prompt.knownPackageId?.let { result.put("play_store_package_id", it) }
                                result.put("message", routeDecision.prompt.promptMessage)
                            }
                            else -> {
                                result.put("success", false)
                                result.put("verified", false)
                                result.put("message", "Could not find or open $appName.")
                            }
                        }
                        }
                    }

                    "messenger_action" -> {
                        com.jarvis.assistant.automation.agent.AgentTaskEngine.notifyForegroundAppSwitch("com.facebook.orca")
                        app.conversationContextManager.setActiveTarget("Messenger", "com.facebook.orca")
                        val actionStr = args.optString("action", "open_chat").trim()
                        val rawTargetName = args.optString("target_name", "").trim()
                        val messageText = args.optString("message", "").trim()
                        val snippet = args.optString("target_message_snippet", "").trim().takeIf { it.isNotBlank() }
                        val rawParsedAction = com.jarvis.assistant.automation.messenger.MessengerAction.fromString(actionStr)
                        val isOpenOnlyUtterance = com.jarvis.assistant.automation.agent.MessagingSafetyGuard.isOpenAppOnlyGoal(autonomousTaskGoal) &&
                            messageText.isBlank() && rawTargetName.isBlank()
                        val parsedAction = if (isOpenOnlyUtterance ||
                            (rawParsedAction == com.jarvis.assistant.automation.messenger.MessengerAction.OPEN_CHAT && rawTargetName.isBlank() && messageText.isBlank())
                        ) {
                            com.jarvis.assistant.automation.messenger.MessengerAction.OPEN_HOME
                        } else {
                            rawParsedAction
                        }
                        val vaultData = com.jarvis.assistant.data.social.SocialMediaDataRepository.getCurrent(this@JarvisConversationService)
                        val confirmedUnverified = args.optBoolean("confirmed_unverified", false) ||
                            candidateUtterance.contains("confirm", true) ||
                            candidateUtterance.contains("হ্যাঁ", true) ||
                            candidateUtterance.contains("পাঠাও", true) && autonomousWaitingForUser

                        var resolvedTargetName = rawTargetName
                        var friendGuardBlocked = false
                        if (parsedAction != com.jarvis.assistant.automation.messenger.MessengerAction.OPEN_HOME &&
                            rawTargetName.isNotBlank() && vaultData.friends.isNotEmpty()
                        ) {
                            when (val match = com.jarvis.assistant.data.social.SocialMediaDataParser.resolveFriendMatch(vaultData.friends, rawTargetName)) {
                                is com.jarvis.assistant.data.social.FriendMatchResult.VerifiedMatch -> {
                                    resolvedTargetName = match.friend.name
                                    result.put("verified_friend", true)
                                    result.put("resolved_friend", match.friend.name)
                                    if (match.friend.messengerHandle.isNotBlank()) {
                                        result.put("resolved_handle", match.friend.messengerHandle)
                                    }
                                }
                                is com.jarvis.assistant.data.social.FriendMatchResult.Ambiguous -> {
                                    val candidateList = match.candidates.joinToString(", ") { it.name }
                                    friendGuardBlocked = true
                                    result.put("success", false)
                                    result.put("verified", false)
                                    result.put("verified_friend", false)
                                    result.put("requires_confirmation", true)
                                    result.put("message", "Multiple verified friends matched '$rawTargetName': $candidateList. Ask the user which exact friend they want.")
                                }
                                com.jarvis.assistant.data.social.FriendMatchResult.NotInVerifiedList -> {
                                    result.put("verified_friend", false)
                                    val isOutboundComm = parsedAction in setOf(
                                        com.jarvis.assistant.automation.messenger.MessengerAction.SEND_MESSAGE,
                                        com.jarvis.assistant.automation.messenger.MessengerAction.REPLY_MESSAGE,
                                        com.jarvis.assistant.automation.messenger.MessengerAction.AUDIO_CALL,
                                        com.jarvis.assistant.automation.messenger.MessengerAction.VIDEO_CALL
                                    )
                                    if (isOutboundComm && !confirmedUnverified) {
                                        friendGuardBlocked = true
                                        result.put("success", false)
                                        result.put("verified", false)
                                        result.put("requires_confirmation", true)
                                        result.put(
                                            "message",
                                            "FRIEND GUARD: '$rawTargetName' is NOT in your saved Facebook & Social Media Friends Vault (${vaultData.friends.size} verified friends). Ask the user vocally before messaging or calling an unverified contact."
                                        )
                                    }
                                }
                            }
                        }

                        val isOutboundMessage = parsedAction in setOf(
                            com.jarvis.assistant.automation.messenger.MessengerAction.SEND_MESSAGE,
                            com.jarvis.assistant.automation.messenger.MessengerAction.REPLY_MESSAGE
                        )
                        val banglaTranslationViolation = isOutboundMessage &&
                            !args.optBoolean("allow_translated_english", false) &&
                            com.jarvis.assistant.automation.agent.MessagingSafetyGuard.detectUnexpectedTranslationToEnglish(
                                taskGoal = autonomousTaskGoal.ifBlank { candidateUtterance },
                                draftText = messageText
                            )
                        if (banglaTranslationViolation) {
                            result.put("success", false)
                            result.put("verified", false)
                            result.put("requires_confirmation", true)
                            result.put(
                                "message",
                                "BANGLA LOCK: User spoke in Bengali without asking to translate, but the draft is English ('$messageText'). Keep the user's exact Bengali wording instead of translating, or ask before sending."
                            )
                        } else if (!friendGuardBlocked) {
                            audioPlayer?.flush()
                            val outcome = com.jarvis.assistant.automation.messenger.MessengerSmartDirector.execute(
                                action = parsedAction,
                                targetName = resolvedTargetName,
                                message = messageText,
                                targetMessageSnippet = snippet,
                                taskGoal = autonomousTaskGoal
                            )
                            result.put("success", outcome.success)
                            result.put("verified", outcome.verified)
                            result.put("message", outcome.message)
                            outcome.activeRecipient?.let { result.put("active_recipient", it) }
                            if (outcome.screenSummary.isNotBlank()) {
                                result.put("current_screen_elements", outcome.screenSummary)
                            }
                        }
                    }

                    "focus_target",
                    "highlight_ranges",
                    "show_quiz",
                    "camera_control",
                    "vision_mark",
                    "highlight_screen_region" -> {
                        hasExecutedVisualMarkToolInCurrentTurn = true
                        val tlStartMs = System.currentTimeMillis()
                        val dispatched = withContext(Dispatchers.Main) {
                            com.jarvis.assistant.teaching.TeachingToolHandler.execute(
                                context = this@JarvisConversationService,
                                toolName = name,
                                args = args
                            )
                        }
                        if (com.jarvis.assistant.vision.ScreenCaptureManager.getInstance().isSharing.value &&
                            com.jarvis.assistant.teaching.VisualMarkingIntentPolicy.wantsContinuousTracking(candidateUtterance)
                        ) {
                            com.jarvis.assistant.teaching.VisualScreenGroundingHelper.enableContinuousTracking(
                                context = applicationContext,
                                instruction = candidateUtterance
                            )
                        }
                        val keys = dispatched.keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                            result.put(k, dispatched.opt(k))
                        }
                        com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logProcessing(
                            action = "teaching_vision_tool_$name",
                            target = args.optString("query_text", args.optString("caption", args.optString("action", name))),
                            durationMs = System.currentTimeMillis() - tlStartMs,
                            detail = dispatched.optString("message", name),
                            taskName = autonomousTaskGoal,
                            verified = dispatched.optBoolean("verified", true)
                        )
                    }

                    "download_facebook_data" -> {
                        val stage = args.optString("stage", "start").trim().lowercase(Locale.ROOT)
                        val confirmedChromeSwitch = args.optBoolean("confirmed_chrome_switch", false) || stage == "confirm_chrome_switch"
                        val vault = com.jarvis.assistant.data.social.SocialMediaDataRepository.getCurrent(this@JarvisConversationService)
                        val a11yService = com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService.instance
                        if (a11yService == null) {
                            com.jarvis.assistant.automation.accessibility.AccessibilityPromptCoordinator.requestEnableAccessibility(
                                context = this@JarvisConversationService,
                                taskDescription = "Facebook ডাটা ডাউনলোড অটোমেশন"
                            )
                            result.put("success", false)
                            result.put("verified", false)
                            result.put("requires_confirmation", true)
                            result.put("message", "Accessibility permission is needed to navigate Facebook Accounts Center and Download your information. Prompted user to enable Accessibility.")
                        } else {
                            var activeRoot = a11yService.getActiveRootNode()
                            var activePkg = activeRoot?.packageName?.toString().orEmpty()
                            if (stage == "start" && !activePkg.contains("facebook.katana", true) &&
                                !activePkg.contains("facebook.lite", true) && !activePkg.contains("chrome", true)
                            ) {
                                val deepLink = com.jarvis.assistant.automation.intelligence.DeepLinkResolver
                                    .launchFirstMatchingDeepLink(
                                        this@JarvisConversationService,
                                        com.jarvis.assistant.automation.intelligence.DeepLinkResolver.buildFacebookDataDownloadLinks()
                                    )
                                if (deepLink != null) {
                                    delay(1_300L)
                                    activeRoot = a11yService.getActiveRootNode()
                                    activePkg = activeRoot?.packageName?.toString().orEmpty()
                                } else {
                                    val fbPkg = if (com.jarvis.assistant.util.AppLauncher.resolvePackageForApp(this@JarvisConversationService, "Facebook") != null) {
                                        "com.facebook.katana"
                                    } else {
                                        "com.facebook.lite"
                                    }
                                    com.jarvis.assistant.util.AppLauncher.launchPackageOrAlias(this@JarvisConversationService, fbPkg)
                                    val waitFb = com.jarvis.assistant.vision.VisualTaskOrchestrator.getInstance()
                                        .waitForUiState(expectedPackage = "facebook", timeoutMs = 2_400L)
                                    activeRoot = waitFb.root ?: a11yService.getActiveRootNode()
                                    activePkg = activeRoot?.packageName?.toString().orEmpty()
                                }
                            }
                            val scannedElements = com.jarvis.assistant.vision.UiGroundingEngine().scanScreen(activeRoot)
                            val screenTextBlock = scannedElements.joinToString("\n") { it.primaryLabel }
                            val mismatch = if (activePkg.contains("chrome", true) || activePkg.contains("browser", true)) {
                                com.jarvis.assistant.data.social.SocialMediaDataParser.detectAccountMismatch(
                                    savedOwnerName = vault.accountOwnerName,
                                    savedOwnerIdentifier = vault.accountEmailOrPhone,
                                    visibleScreenText = screenTextBlock
                                )
                            } else {
                                com.jarvis.assistant.data.social.AccountMismatchResult(isMismatch = false)
                            }
                            val screenSummary = com.jarvis.assistant.vision.VisualTaskOrchestrator.getInstance()
                                .inspectScreen(waitForContent = false)
                            if (mismatch.isMismatch && !confirmedChromeSwitch) {
                                com.jarvis.assistant.data.social.SocialMediaDataRepository.updateAutoDownloadStatus(
                                    this@JarvisConversationService,
                                    "Paused: Chrome logged into ${mismatch.detectedChromeAccount} instead of ${mismatch.expectedAccount}"
                                )
                                com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logProcessing(
                                    action = "facebook_chrome_account_mismatch",
                                    target = mismatch.detectedChromeAccount,
                                    detail = "expected=${mismatch.expectedAccount}",
                                    taskName = autonomousTaskGoal,
                                    verified = false
                                )
                                result.put("success", false)
                                result.put("verified", false)
                                result.put("chrome_account_mismatch", true)
                                result.put("requires_confirmation", true)
                                result.put("detected_chrome_account", mismatch.detectedChromeAccount)
                                result.put("expected_account", mismatch.expectedAccount)
                                result.put("current_screen_elements", screenSummary)
                                result.put(
                                    "message",
                                    "CHROME ACCOUNT MISMATCH DETECTED: Chrome has '${mismatch.detectedChromeAccount}' logged in, NOT saved main account '${mismatch.expectedAccount}'. PAUSE now and ask the user vocally if they want to log out of '${mismatch.detectedChromeAccount}' in Chrome and sign into '${mismatch.expectedAccount}'."
                                )
                            } else {
                                val ownerHint = vault.accountOwnerName.ifBlank { vault.accountEmailOrPhone }.ifBlank { "not set in Vault" }
                                val pathHint = com.jarvis.assistant.util.BuiltInChromeEngine.matchInstantAppWorkflowRecipe(
                                    packageName = activePkg.ifBlank { "com.facebook.katana" },
                                    goal = "facebook download your information",
                                    failedTarget = ""
                                ).orEmpty()
                                com.jarvis.assistant.data.social.SocialMediaDataRepository.updateAutoDownloadStatus(
                                    this@JarvisConversationService,
                                    if (confirmedChromeSwitch) "Switching Chrome Facebook account -> ${ownerHint}" else "Active in $activePkg"
                                )
                                result.put("success", true)
                                result.put("verified", true)
                                result.put("active_package", activePkg)
                                result.put("saved_owner_account", ownerHint)
                                result.put("navigation_recipe", pathHint)
                                result.put("current_screen_elements", screenSummary)
                                result.put(
                                    "message",
                                    if (confirmedChromeSwitch) {
                                        "User confirmed switching Chrome account to '$ownerHint'. Tap top-right Menu -> scroll down -> Log out -> Log into another account (${vault.accountEmailOrPhone.ifBlank { ownerHint }}), then resume download."
                                    } else {
                                        "Facebook Data Download ready ($activePkg, main owner: $ownerHint). $pathHint Inspect current_screen_elements and take the next tap."
                                    }
                                )
                            }
                        }
                    }

                    "open_website" -> {
                        val targetUrls = mutableListOf<String>()
                        val jsonUrls = args.optJSONArray("urls")
                        if (jsonUrls != null) {
                            for (i in 0 until jsonUrls.length()) {
                                val u = jsonUrls.getString(i).trim()
                                if (u.isNotEmpty()) targetUrls.add(u)
                            }
                        }
                        val query = args.optString("query", "").trim()
                        if (query.isNotEmpty()) {
                            val extracted = app.phoneControlManager.extractUrlsFromText(query)
                            for (u in extracted) {
                                if (!targetUrls.contains(u)) targetUrls.add(u)
                            }
                            if (targetUrls.isEmpty()) {
                                val single = app.phoneControlManager.parseTargetUrl(query)
                                if (single != null) targetUrls.add(single)
                            }
                        }
                        if (targetUrls.isEmpty() && query.isNotBlank()) {
                            targetUrls.add("https://www.google.com/search?q=${Uri.encode(query)}")
                        }
                        val primaryUrl = targetUrls.firstOrNull() ?: ""
                        if (targetUrls.any { it.contains("flow.google", ignoreCase = true) } && isFlowCreationIntent(autonomousTaskGoal)) {
                            isGoogleFlowCreationTask = true
                        }
                        val a11y = com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService.instance
                        val currentPkg = a11y?.getActiveRootNode()?.packageName?.toString() ?: ""
                        val isAlreadyInBrowser = currentPkg.contains("chrome", ignoreCase = true) || currentPkg.contains("browser", ignoreCase = true)
                        val now = System.currentTimeMillis()

                        // ANTI-RELOAD LOOP GUARD: If Chrome is ALREADY in foreground and website was launched within 20 seconds,
                        // do NOT re-fire Intent to reload Chrome! Give Chrome time to render and inspect the screen!
                        if (isAlreadyInBrowser && primaryUrl.isNotBlank() && lastOpenedWebUrl == primaryUrl && (now - lastOpenedWebTime < 20_000L)) {
                            Log.i("JarvisService", "open_website: already on $primaryUrl in Chrome. Suppressing redundant reload.")
                            val orchestrator = com.jarvis.assistant.vision.VisualTaskOrchestrator.getInstance()
                            val (destinationReady, summary) = waitForWebDestination(orchestrator, primaryUrl)
                            result.put("success", destinationReady)
                            result.put("verified", destinationReady)
                            result.put(
                                "message",
                                if (destinationReady) {
                                    "Already on $primaryUrl in Chrome and destination is verified open. Inspect the screen before acting."
                                } else {
                                    "Chrome is open for $primaryUrl, awaiting destination page verification."
                                }
                            )
                            if (summary.isNotBlank()) result.put("current_screen_elements", summary)
                        } else {
                            if (primaryUrl.isNotBlank()) {
                                lastOpenedWebUrl = primaryUrl
                                lastOpenedWebTime = now
                                app.conversationContextManager.setActiveTarget(primaryUrl, websiteUrl = primaryUrl)
                            }
                            com.jarvis.assistant.automation.agent.AgentTaskEngine.notifyForegroundAppSwitch("chrome")
                            val ok = executeSerializedTaskMutation("open-urls") {
                                app.phoneControlManager.openUrlsInChromeTabs(targetUrls)
                            }
                            if (ok) {
                                if (primaryUrl.isNotBlank()) {
                                    com.jarvis.assistant.diagnostics.AutonomousLearningManager.recordLearnedPattern(
                                        triggerPattern = query.ifBlank { primaryUrl },
                                        intentCategory = "APP_OR_ROUTE_DISCOVERY",
                                        appOrDomain = Uri.parse(primaryUrl).host ?: "chrome",
                                        resolvedMethod = primaryUrl,
                                        source = "open_website_tool",
                                        summarySnippet = "Opened website $primaryUrl"
                                    )
                                }
                                val orchestrator = com.jarvis.assistant.vision.VisualTaskOrchestrator.getInstance()
                                val (destinationReady, summary) = waitForWebDestination(orchestrator, primaryUrl)
                                result.put("success", destinationReady)
                                result.put("verified", destinationReady)
                                if (summary.isNotBlank()) {
                                    result.put("current_screen_elements", summary)
                                }
                                result.put(
                                    "message",
                                    if (destinationReady) {
                                        if (targetUrls.size > 1) "Opened and verified ${targetUrls.size} websites in Chrome." else "Opened and verified ${targetUrls.firstOrNull() ?: "website"} in Chrome."
                                    } else {
                                        "Navigation was requested, but Chrome has not confirmed the destination page yet. Wait and inspect before acting."
                                    }
                                )
                            } else {
                                result.put("success", false)
                                result.put("verified", false)
                                result.put("message", "Could not open the requested websites.")
                            }
                        }
                        if (hasFollowUpWorkInGoal(autonomousTaskGoal)) {
                            result.put("action_required", "CRITICAL: Website opening is ONLY STEP 1 of '$autonomousTaskGoal'. Do NOT stop, go idle, or ask 'How can I help?'. Immediately call click_ui_element, type_text, scroll_screen, or multi_touch_gesture on current_screen_elements to finish the goal.")
                        }
                    }

                    "search_in_chrome" -> {
                        val query = args.optString("query", "").trim()
                        val extracted = app.phoneControlManager.extractUrlsFromText(query)
                        if (extracted.isNotEmpty()) {
                            val ok = executeSerializedTaskMutation("open-search-results") {
                                app.phoneControlManager.openUrlsInChromeTabs(extracted)
                            }
                            result.put("success", ok)
                            result.put("message", if (extracted.size > 1) "Opened ${extracted.size} websites in separate Chrome tabs: ${extracted.joinToString(", ")}." else "Opened ${extracted.first()} in Chrome.")
                            delay(200)
                            val orchestrator = com.jarvis.assistant.vision.VisualTaskOrchestrator.getInstance()
                            val summary = orchestrator.inspectScreen(waitForContent = true)
                            if (summary.isNotBlank()) {
                                result.put("current_screen_elements", summary)
                            }
                            if (hasFollowUpWorkInGoal(autonomousTaskGoal)) {
                                result.put("action_required", "CRITICAL: Page opened is only the first step of '$autonomousTaskGoal'. Do NOT stop or ask 'How can I help?'. Immediately proceed with click_ui_element / type_text / scroll_screen.")
                            }
                        } else {
                            val targetUrl = app.phoneControlManager.parseTargetUrl(query)
                            val searchUrl = targetUrl ?: "https://www.google.com/search?q=${Uri.encode(query)}"
                            val ok = executeSerializedTaskMutation("open-search-url") {
                                app.phoneControlManager.openUrlsInChromeTabs(listOf(searchUrl))
                            }
                            result.put("success", ok)
                            result.put("message", if (targetUrl != null) "Opened $targetUrl in Chrome." else "Searched \"$query\" in Chrome.")
                            delay(200)
                            val orchestrator = com.jarvis.assistant.vision.VisualTaskOrchestrator.getInstance()
                            val summary = orchestrator.inspectScreen(waitForContent = true)
                            if (summary.isNotBlank()) {
                                result.put("current_screen_elements", summary)
                            }
                            if (targetUrl == null) {
                                result.put("action_required", "CRITICAL NEXT STEP: You are on the Google Search results page for \"$query\". Look at the search result links in current_screen_elements and call click_ui_element with the link name or element_id to open the desired result.")
                            } else if (hasFollowUpWorkInGoal(autonomousTaskGoal)) {
                                result.put("action_required", "CRITICAL: Opened $targetUrl as step 1 of '$autonomousTaskGoal'. Continue immediately on current_screen_elements; do not go idle.")
                            }
                        }
                    }

                    "search_and_play_youtube" -> {
                        val query = args.optString("query", "").trim()
                        audioPlayer?.flush()
                        val apiKey = app.youTubePreferences.youtubeApiKey
                        val effectiveQuery = if (query.isBlank() || query.equals("video", ignoreCase = true) || query.equals("song", ignoreCase = true) || query.equals("a song", ignoreCase = true) || query.equals("songs", ignoreCase = true)) {
                            "my favorite song"
                        } else {
                            query
                        }
                        val resolvedSong = app.memoryManager.resolveSongQuery(effectiveQuery)
                        app.memoryManager.trackSongPlay(resolvedSong)
                        val playResult = com.jarvis.assistant.automation.youtube.YouTubeController.searchAndPlay(this@JarvisConversationService, resolvedSong, apiKey)
                        result.put("success", playResult.success)
                        result.put("message", playResult.message ?: if (playResult.success) "Playing $resolvedSong on YouTube." else "Could not play on YouTube.")
                    }

                    "search_youtube" -> {
                        val query = args.optString("query", "").trim()
                        val lower = query.lowercase()
                        val isPlayIntent = lower.startsWith("play ") ||
                                lower == "play" || lower == "video" || lower == "play video" ||
                                lower == "a video" || lower == "song" || lower == "play song" ||
                                lower == "a song" || lower == "music" ||
                                lower.contains(" chalao") || lower.contains(" bajao")
                        if (isPlayIntent) {
                            Log.i("JarvisService", "STRICT RULE INTERCEPTION: search_youtube called with play intent ('$query') -> rerouting to search_and_play_youtube!")
                            audioPlayer?.flush()
                            val apiKey = app.youTubePreferences.youtubeApiKey
                            val effectiveQuery = if (query.isBlank() || query.equals("video", ignoreCase = true) || query.equals("play video", ignoreCase = true) || query.equals("song", ignoreCase = true) || query.equals("play song", ignoreCase = true) || query.equals("a song", ignoreCase = true) || query.equals("songs", ignoreCase = true)) {
                                "my favorite song"
                            } else {
                                query.replace(Regex("(?i)^play\\s+"), "")
                            }
                            val resolvedSong = app.memoryManager.resolveSongQuery(effectiveQuery)
                            app.memoryManager.trackSongPlay(resolvedSong)
                            val playResult = com.jarvis.assistant.automation.youtube.YouTubeController.searchAndPlay(this@JarvisConversationService, resolvedSong, apiKey)
                            result.put("success", playResult.success)
                            result.put("message", playResult.message ?: if (playResult.success) "Playing $resolvedSong on YouTube." else "Could not play on YouTube.")
                        } else {
                            val searchResult = com.jarvis.assistant.automation.youtube.YouTubeController.searchYouTube(this@JarvisConversationService, query)
                            result.put("success", searchResult.success)
                            result.put("message", searchResult.message ?: "Opened YouTube search results.")
                        }
                    }

                    "youtube_accessibility_action" -> {
                        val action = args.optString("action", "").trim()
                        val a11y = com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService.instance
                        if (a11y != null) {
                            val actionOk = when (action) {
                                "skip_ad" -> a11y.skipAd()
                                "like" -> a11y.likeVideo()
                                "subscribe" -> a11y.subscribeChannel()
                                "open_channel" -> a11y.openChannel()
                                "fullscreen" -> a11y.toggleFullscreen()
                                "click_first" -> a11y.clickFirstVideoResult()
                                else -> false
                            }
                            result.put("success", actionOk)
                            result.put("message", if (actionOk) "Action '$action' executed." else "Could not perform action '$action'.")
                        } else {
                            com.jarvis.assistant.automation.accessibility.AccessibilityPromptCoordinator.requestEnableAccessibility(
                                context = this@JarvisConversationService,
                                taskDescription = "YouTube অ্যাকশন ($action)"
                            )
                            result.put("success", false)
                            result.put("message", "Accessibility service is not enabled. Prompted the user with guided Settings dialog — wait until they enable it.")
                        }
                    }

                    "media_playback_control" -> {
                        val action = args.optString("action", "").trim()
                        mediaClassTutor.reset()
                        val ok = com.jarvis.assistant.automation.youtube.YouTubeController.sendMediaKey(this@JarvisConversationService, action)
                        result.put("success", ok)
                        result.put("message", "Media action '$action' performed.")
                    }

                    "send_whatsapp_message" -> {
                        val recipient = args.optString("recipient_name", "").trim()
                        val message = args.optString("message", "").trim()
                        val appNumber = if (args.has("app_number")) args.optInt("app_number", 1) else null
                        val confirmed = args.optBoolean("confirmed", true)
                        val banglaTranslationViolation = !args.optBoolean("allow_translated_english", false) &&
                            com.jarvis.assistant.automation.agent.MessagingSafetyGuard.detectUnexpectedTranslationToEnglish(
                                taskGoal = autonomousTaskGoal.ifBlank { candidateUtterance },
                                draftText = message
                            )
                        if (banglaTranslationViolation) {
                            result.put("success", false)
                            result.put("sent", false)
                            result.put("requires_confirmation", true)
                            result.put(
                                "message",
                                "BANGLA LOCK: User dictated in Bengali without requesting translation, but draft '$message' is in English. Ask the user or resend exact Bengali wording."
                            )
                        } else {
                        audioPlayer?.flush()
                        val waResult = com.jarvis.assistant.util.WhatsAppMessenger.sendMessage(this@JarvisConversationService, recipient, message, appNumber, confirmed)
                        when (waResult) {
                            is com.jarvis.assistant.util.WhatsAppMessenger.SendResult.Success -> {
                                result.put("success", true) // WhatsApp opened and the send action was queued.
                                result.put("sent", false) // The asynchronous accessibility tap is not delivery proof.
                                result.put("message", "Opened WhatsApp for ${waResult.contactName} and queued the send action. Sending is not yet verified. Inspect the current chat; only report it sent if the outgoing message is visible, not while it remains a draft.")
                            }
                            is com.jarvis.assistant.util.WhatsAppMessenger.SendResult.RequiresConfirmation -> {
                                result.put("success", false)
                                result.put("requires_confirmation", true)
                                result.put("message", "Please confirm sending the WhatsApp message to ${waResult.contactName}.")
                            }
                            is com.jarvis.assistant.util.WhatsAppMessenger.SendResult.MultipleAppsFound -> {
                                result.put("success", false)
                                result.put("message", "Multiple WhatsApp apps found. Please specify WhatsApp 1 or 2.")
                            }
                            is com.jarvis.assistant.util.WhatsAppMessenger.SendResult.ContactNotFound -> {
                                result.put("success", false)
                                result.put("message", "Could not find contact ${waResult.name}.")
                            }
                            is com.jarvis.assistant.util.WhatsAppMessenger.SendResult.MultipleContactsFound -> {
                                result.put("success", false)
                                result.put("message", "Multiple contacts found for ${waResult.name}.")
                            }
                            is com.jarvis.assistant.util.WhatsAppMessenger.SendResult.MissingPermission -> {
                                result.put("success", false)
                                result.put("message", "Contacts permission not granted.")
                            }
                            is com.jarvis.assistant.util.WhatsAppMessenger.SendResult.Error -> {
                                result.put("success", false)
                                result.put("message", waResult.reason)
                            }
                        }
                        }
                    }

                    "whatsapp_call" -> {
                        val recipient = args.optString("recipient_name", "").trim()
                        val callType = args.optString("call_type", "voice").trim()
                        val appNumber = if (args.has("app_number")) args.optInt("app_number", 1) else null
                        val confirmed = args.optBoolean("confirmed", true)
                        audioPlayer?.flush()
                        val callResult = com.jarvis.assistant.util.WhatsAppMessenger.placeCall(this@JarvisConversationService, recipient, callType, appNumber, confirmed)
                        val (ok, msg) = when (callResult) {
                            is com.jarvis.assistant.util.WhatsAppMessenger.CallResult.Success -> Pair(true, "Calling ${callResult.contactName} on WhatsApp.")
                            is com.jarvis.assistant.util.WhatsAppMessenger.CallResult.RequiresConfirmation -> Pair(true, "Please confirm WhatsApp call to ${callResult.contactName}.")
                            is com.jarvis.assistant.util.WhatsAppMessenger.CallResult.MultipleAppsFound -> Pair(false, "Multiple WhatsApp apps found. Please specify WhatsApp 1 or 2.")
                            is com.jarvis.assistant.util.WhatsAppMessenger.CallResult.ContactNotFound -> Pair(false, "Could not find contact ${callResult.name}.")
                            is com.jarvis.assistant.util.WhatsAppMessenger.CallResult.MultipleContactsFound -> Pair(false, "Multiple contacts found for ${callResult.name}.")
                            is com.jarvis.assistant.util.WhatsAppMessenger.CallResult.MissingPermission -> Pair(false, "Contacts permission not granted.")
                            is com.jarvis.assistant.util.WhatsAppMessenger.CallResult.Error -> Pair(false, callResult.reason)
                        }
                        result.put("success", ok)
                        result.put("message", msg)
                    }

                    "call_contact" -> {
                        val contact = args.optString("contact_name", "").trim()
                        audioPlayer?.flush()
                        val callResult = com.jarvis.assistant.util.ContactCaller.callContact(this@JarvisConversationService, contact)
                        val (ok, msg) = when (callResult) {
                            is com.jarvis.assistant.util.ContactCaller.CallResult.Success -> Pair(true, "Calling ${callResult.contact.name}.")
                            is com.jarvis.assistant.util.ContactCaller.CallResult.NoMatch -> Pair(false, "Could not find contact $contact.")
                            is com.jarvis.assistant.util.ContactCaller.CallResult.MultipleMatches -> Pair(false, "Multiple contacts found for $contact.")
                            is com.jarvis.assistant.util.ContactCaller.CallResult.MissingContactsPermission -> Pair(false, "Contacts permission is not granted, so JARVIS cannot look up that saved contact.")
                            is com.jarvis.assistant.util.ContactCaller.CallResult.MissingCallPermission -> Pair(false, "Phone call permission is not granted.")
                            is com.jarvis.assistant.util.ContactCaller.CallResult.CallFailed -> Pair(false, "Could not place phone call.")
                        }
                        result.put("success", ok)
                        result.put("message", msg)
                    }

                    "set_volume" -> {
                        val action = args.optString("action", "").trim()
                        val pct = if (args.has("percentage")) args.optInt("percentage", 50) else null
                        val msg = when {
                            action == "set" && pct != null -> app.phoneControlManager.setVolumePercent(pct)
                            action == "increase" -> app.phoneControlManager.adjustVolume(true)
                            action == "decrease" -> app.phoneControlManager.adjustVolume(false)
                            else -> "Volume unchanged."
                        }
                        result.put("success", true)
                        result.put("message", msg)
                    }

                    "set_brightness" -> {
                        val action = args.optString("action", "").trim()
                        val pct = if (args.has("percentage")) args.optInt("percentage", 50) else null
                        val msg = when {
                            action == "set" && pct != null -> app.phoneControlManager.setBrightnessPercent(pct)
                            action == "increase" -> app.phoneControlManager.adjustBrightness(true)
                            action == "decrease" -> app.phoneControlManager.adjustBrightness(false)
                            else -> "Brightness unchanged."
                        }
                        result.put("success", true)
                        result.put("message", msg)
                    }

                    "builtin_chrome_search", "search_web", "web_search" -> {
                        val query = args.optString("query", "").trim()
                        val screenSharingNow = com.jarvis.assistant.vision.ScreenCaptureManager.getInstance().isSharing.value
                        val cameraOpenNow = com.jarvis.assistant.vision.camera.VisionCameraCoordinator.isCameraOpen.value
                        val markInstruction = candidateUtterance.ifBlank { query }
                        if ((screenSharingNow || cameraOpenNow) &&
                            com.jarvis.assistant.teaching.VisualMarkingIntentPolicy.isVisualMarkingOrTrackingQuery(markInstruction)
                        ) {
                            hasExecutedVisualMarkToolInCurrentTurn = true
                            if (cameraOpenNow) {
                                com.jarvis.assistant.vision.camera.VisionCameraCoordinator
                                    .applySpokenInstruction(markInstruction)
                            }
                            if (screenSharingNow) {
                                com.jarvis.assistant.teaching.VisualScreenGroundingHelper.autoMarkVisibleSceneAsync(
                                    context = applicationContext,
                                    instruction = markInstruction,
                                    enableTracking = com.jarvis.assistant.teaching.VisualMarkingIntentPolicy.wantsContinuousTracking(markInstruction)
                                )
                            }
                            result.put("success", true)
                            result.put("blocked_web_search", true)
                            result.put("visual_marked", true)
                            result.put(
                                "result",
                                "Visual marking handled directly on active Screen Share/Vision Camera without web search."
                            )
                        } else {
                            val searchOutcome = com.jarvis.assistant.util.BuiltInChromeEngine.searchFast(query)
                            val unnecessaryCandidate = com.jarvis.assistant.util.BuiltInChromeEngine.isLikelyUnnecessaryForSearch(
                                query = query,
                                screenShareActive = screenSharingNow
                            )
                            com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logProcessing(
                                action = "web_search_trace",
                                target = query.take(120),
                                modelOrProvider = searchOutcome.source,
                                durationMs = searchOutcome.durationMs,
                                detail = "cacheHit=${searchOutcome.cacheHit}, unnecessaryCandidate=$unnecessaryCandidate, len=${searchOutcome.text.length}, screenShare=$screenSharingNow",
                                taskName = autonomousTaskGoal,
                                verified = searchOutcome.success
                            )
                            result.put("success", searchOutcome.success)
                            result.put("source", searchOutcome.source)
                            result.put("cache_hit", searchOutcome.cacheHit)
                            result.put("duration_ms", searchOutcome.durationMs)
                            result.put("result", searchOutcome.text)
                        }
                    }

                    "go_to_background" -> {
                        val freshRecentUtterance = if ((System.currentTimeMillis() - lastRecentUserUtteranceTimeMs) <= 12_000L) {
                            lastRecentUserUtterance
                        } else ""
                        val standbyQuery = currentTurnUserText.toString().ifBlank { freshRecentUtterance }
                        val userAskedForStandby = isExplicitStandbyCommand(standbyQuery)
                        if (!userAskedForStandby) {
                            goToBackgroundRefusalCountInTurn++
                            result.put("success", false)
                            if (goToBackgroundRefusalCountInTurn >= 2) {
                                resetAutomationLoopState(clearGoal = true)
                                result.put("stop_calling_tool", true)
                                result.put("message", "REFUSED REPEATEDLY: Stop calling go_to_background now. The user did not ask to standby. Stay silent and wait for the next spoken instruction.")
                            } else {
                                result.put("message", "REFUSED: The user's current request did not explicitly ask Jarvis to go to standby. DO NOT retry go_to_background in this turn — respond briefly or wait quietly for the user.")
                            }
                        } else {
                            com.jarvis.assistant.automation.agent.AgentTaskEngine.clearPersistentForegroundTarget()
                            app.conversationContextManager.clearPersistentFocus()
                            if (isAutonomousTaskRunning || com.jarvis.assistant.automation.agent.AgentTaskEngine.current() != null) {
                                cancelAllActiveTools(clearStack = true)
                                resetAutomationLoopState(clearGoal = true)
                            }
                            minimizeToHomeScreen()
                            enterStandby(announce = false, forceCloseAllOverlays = true)
                            result.put("success", true)
                            result.put("message", "Sent JARVIS to background standby mode and dismissed overlays.")
                        }
                    }

                    "close_app" -> {
                        val rawAppName = args.optString("app_name", "").trim()
                        val isAll = rawAppName.equals("all", ignoreCase = true) ||
                            rawAppName == "__ALL__" ||
                            rawAppName.contains("সব", ignoreCase = true)
                        val normalizedTarget = if (isAll) "__ALL__" else rawAppName
                        val service = com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService.instance
                        if (normalizedTarget.isBlank()) {
                            result.put("success", false)
                            result.put("message", "No app_name was provided to close from Recents.")
                        } else if (service == null) {
                            com.jarvis.assistant.automation.accessibility.AccessibilityPromptCoordinator.requestEnableAccessibility(
                                context = this@JarvisConversationService,
                                taskDescription = "মিনিমাইজ থেকে অ্যাপ বন্ধ করা",
                                openSettingsDirectly = true
                            )
                            result.put("success", false)
                            result.put("message", "Accessibility service is disabled. Enable JARVIS Accessibility Service to close apps from Recents.")
                        } else {
                            val resolved = if (isAll) null else com.jarvis.assistant.util.AppLauncher.resolvePackageForApp(
                                this@JarvisConversationService,
                                normalizedTarget
                            )
                            val outcome = service.closeAppFromRecents(
                                targetQuery = normalizedTarget,
                                resolvedPackage = resolved?.packageName,
                                resolvedLabel = resolved?.label
                            )
                            result.put("success", outcome.success)
                            result.put("verified", outcome.verifiedRemoved)
                            result.put("message", outcome.message)
                        }
                    }

                    "set_flashlight" -> {
                        val enabled = args.optBoolean("enabled", true)
                        val msg = app.phoneControlManager.setFlashlight(enabled)
                        result.put("success", true)
                        result.put("message", msg)
                    }

                    "create_motion_video" -> {
                        val rawTopic = args.optString("topic", "").trim()
                        val topic = app.conversationContextManager.resolveAnaphoricTopic(rawTopic)
                            ?: rawTopic.ifBlank { "AI Technology" }
                        val script = if (args.has("script")) args.optString("script") else null
                        val duration = args.optInt("duration_seconds", 90)
                        val lang = args.optString("language", "bn")
                        app.conversationContextManager.setEntityBindings(topic = topic)
                        com.jarvis.assistant.ui.video.VideoCreationStudioActivity.start(
                            context = this@JarvisConversationService,
                            topic = topic,
                            script = script,
                            durationSec = duration,
                            language = lang,
                            autoRun = true
                        )
                        result.put("success", true)
                        result.put("message", "Started autonomous motion video creation for '$topic' using Jarvis OpenRouter Motion Production Engine.")
                    }

                    "fix_video_error" -> {
                        val errorRepo = com.jarvis.assistant.automation.video.motion.VideoErrorRepository.getInstance(this@JarvisConversationService)
                        val latest = errorRepo.getLatestUnresolvedError()
                        if (latest == null) {
                            com.jarvis.assistant.ui.video.VideoCreationStudioActivity.start(
                                context = this@JarvisConversationService,
                                autoRun = false
                            )
                            result.put("success", true)
                            result.put("message", "No unresolved video error logs were found. Resilient model failover and local fallback are active in Motion Studio.")
                        } else {
                            val repair = com.jarvis.assistant.automation.video.motion.VideoAutoRepairManager.repairAndBuildRequest(
                                context = this@JarvisConversationService,
                                errorRecord = latest
                            )
                            com.jarvis.assistant.ui.video.VideoCreationStudioActivity.start(
                                context = this@JarvisConversationService,
                                topic = repair.repairedRequest.topic,
                                script = repair.repairedRequest.rawScriptOrNotes,
                                durationSec = repair.repairedRequest.targetDurationSeconds,
                                language = repair.repairedRequest.language,
                                autoRun = true
                            )
                            result.put("success", true)
                            result.put("message", "Diagnosed and fixed saved error (${latest.stageName} ${latest.progressPercent}%): ${repair.summaryBn}. Retrying video creation now.")
                        }
                    }

                    "download_and_install_apk" -> {
                        val appName = args.optString("app_name", "").trim()
                        if (appName.isBlank()) {
                            result.put("success", false)
                            result.put("message", "No app name or APK URL was provided.")
                        } else {
                            val apkMgr = com.jarvis.assistant.automation.apk.AutonomousApkManager(this@JarvisConversationService)
                            val dlResult = apkMgr.resolveAndDownloadApk(appName) { status ->
                                com.jarvis.assistant.automation.knowledge.KnowledgeGraphManager.upsertCommandNote(
                                    commandText = appName,
                                    status = com.jarvis.assistant.automation.knowledge.SourceStatus.FETCHING,
                                    summarySubtitle = status
                                )
                            }
                            com.jarvis.assistant.automation.knowledge.KnowledgeGraphManager.upsertCommandNote(
                                commandText = appName,
                                status = if (dlResult.success) {
                                    com.jarvis.assistant.automation.knowledge.SourceStatus.DONE
                                } else {
                                    com.jarvis.assistant.automation.knowledge.SourceStatus.ERROR
                                },
                                summarySubtitle = dlResult.message
                            )
                            result.put("success", dlResult.success)
                            result.put("message", dlResult.message)
                            dlResult.filePath?.let { result.put("file_path", it) }
                            dlResult.downloadedFrom?.let { result.put("downloaded_from", it) }
                        }
                    }

                    "create_website_and_marketing" -> {
                        val topic = args.optString("topic", "Nova AI Agency")
                        val category = args.optString("category", "agency")
                        com.jarvis.assistant.ui.web.AutonomousWebsiteStudioActivity.start(
                            context = this@JarvisConversationService,
                            topic = topic,
                            category = category,
                            autoGenerate = true
                        )
                        result.put("success", true)
                        result.put("message", "Generated modern responsive website and full digital marketing campaign for '$topic'. Studio is opened.")
                    }

                    "set_autonomous_mode" -> {
                        val enabled = args.optBoolean("enabled", true)
                        app.preferences.uninterruptedAutonomousMode = enabled
                        result.put("success", true)
                        result.put("message", if (enabled) "Uninterrupted autonomous mode enabled. Jarvis will execute end-to-end without asking repetitive questions." else "Autonomous mode set to standard.")
                    }

                    "click_ui_element" -> {
                        val targetName = args.optString("target_name", "")
                        val elementId = if (args.has("element_id")) args.optInt("element_id") else null
                        val isToggle = args.optBoolean("is_toggle", false)
                        val desc = args.optString("description", "")
                        val x = if (args.has("x")) args.optInt("x") else null
                        val y = if (args.has("y")) args.optInt("y") else null
                        val orchestrator = com.jarvis.assistant.vision.VisualTaskOrchestrator.getInstance()
                        val activeRootForBatch = com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService.instance?.getActiveRootNode()
                        val hasExplicitInstagramUnlike = activeRootForBatch?.packageName?.toString()?.contains("instagram", true) == true &&
                            com.jarvis.assistant.vision.UiGroundingEngine().scanScreen(activeRootForBatch).any {
                                it.isClickable && it.primaryLabel.trim().startsWith("Unlike", true)
                            }
                        val actionRes = if (isInstagramBulkTask() && hasExplicitInstagramUnlike) {
                            orchestrator.runInstagramBulkUnlike(autonomousTaskGoal)
                        } else orchestrator.handleClick(
                                targetName, elementId, desc, isToggle, x, y,
                                allowChromeMenuForSettings = autonomousTaskGoal.contains("chrome", ignoreCase = true) &&
                                    autonomousTaskGoal.contains("settings", ignoreCase = true),
                                forbidAddingInstagramLike = isInstagramBulkTask(),
                                taskGoal = autonomousTaskGoal
                            )
                        result.put("success", actionRes.success)
                        result.put("message", actionRes.message)
                        actionRes.verified?.let { result.put("verified", it) }
                        if (actionRes.currentStateSummary.isNotBlank()) {
                            result.put("current_screen_elements", actionRes.currentStateSummary)
                        }
                        val instagramBatchEnd = isInstagramBulkTask() && actionRes.verified == true && actionRes.message.contains("stable end", true)
                        if (instagramBatchEnd) {
                            bulkEndOfListVerified = true
                            com.jarvis.assistant.automation.agent.AgentTaskEngine.current()?.let { task ->
                                bulkEndOfListVerified = task.completionEvidence == com.jarvis.assistant.automation.agent.AgentTaskEngine.CompletionEvidence.END_REACHED &&
                                    task.processedItemSignatures.isNotEmpty()
                            }
                        }
                        if (!instagramBatchEnd && isAutonomousTaskRunning && com.jarvis.assistant.automation.agent.TaskGoal.fromUserUtterance(autonomousTaskGoal).isBulkAction && actionRes.success) {
                            // Any successful item mutation invalidates a previous end-of-list observation.
                            bulkEndOfListVerified = false
                            bulkNoProgressScrollCount = 0
                            lastBulkScreenSignature = null
                        }
                        val clickTarget = targetName.lowercase(Locale.ROOT)
                        val isGenerateAction = clickTarget.contains("generate") || clickTarget.contains("start generation") ||
                            clickTarget.contains("submit") || clickTarget.contains("create arrow")
                        if (isGoogleFlowCreationTask && flowPromptVerified && isGenerateAction && actionRes.success) {
                            val summaryText = actionRes.currentStateSummary.lowercase(Locale.ROOT)
                            val promptMarker = lastVerifiedFlowPrompt.trim().lowercase(Locale.ROOT).take(20)
                            val promptVisibleInProject = promptMarker.length >= 8 && summaryText.contains(promptMarker)
                            val generatedProjectVisible = listOf("created oct", "generating", "generation in progress", "video generated")
                                .any(summaryText::contains)
                            flowGenerationVerified = promptVisibleInProject && generatedProjectVisible
                            Log.i("JarvisService", "Flow submit verification: prompt=$flowPromptVerified, generation=$flowGenerationVerified, tapVerified=${actionRes.verified}")
                        }
                        if (actionRes.requiresUserConfirmation) {
                            result.put("requires_confirmation", true)
                            autonomousWaitingForUser = true
                            com.jarvis.assistant.automation.agent.AgentTaskEngine.setState(
                                com.jarvis.assistant.automation.agent.AgentTaskEngine.State.BLOCKED
                            )
                        }
                    }

                    "type_text" -> {
                        val text = args.optString("text", "")
                        val targetInput = args.optString("target_input_name", "")
                        val submit = args.optBoolean("submit", false)
                        val appendMode = args.optBoolean("append_mode", false)
                        val replaceTarget = args.optString("replace_target", "").trim().ifBlank { null }
                        val x = if (args.has("x")) args.optInt("x") else null
                        val y = if (args.has("y")) args.optInt("y") else null
                        val orchestrator = com.jarvis.assistant.vision.VisualTaskOrchestrator.getInstance()
                        val actionRes = orchestrator.handleType(
                            text = text,
                            targetInputName = targetInput.takeIf { it.isNotBlank() },
                            submit = submit,
                            x = x,
                            y = y,
                            appendMode = appendMode,
                            replaceTarget = replaceTarget,
                            taskGoal = autonomousTaskGoal
                        )
                        result.put("success", actionRes.success)
                        result.put("message", actionRes.message)
                        actionRes.verified?.let { result.put("verified", it) }
                        if (actionRes.submitted) {
                            result.put("submitted", true)
                            val fgPkgNow = com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService.instance
                                ?.getActiveRootNode()?.packageName?.toString().orEmpty()
                            if (fgPkgNow.contains("whatsapp", true) || fgPkgNow.contains("orca", true) || fgPkgNow.contains("messenger", true)) {
                                com.jarvis.assistant.automation.messaging.RecentSentMessageLedger.recordSent(
                                    platformPackage = fgPkgNow,
                                    recipientName = app.conversationContextManager.snapshot().lastContactName.orEmpty(),
                                    messageSnippet = text
                                )
                            }
                        }
                        if (targetInput.isNotBlank()) {
                            app.conversationContextManager.setDeicticAnchor(targetInput)
                        }
                        if (actionRes.currentStateSummary.isNotBlank()) {
                            result.put("current_screen_elements", actionRes.currentStateSummary)
                        }
                        val isPromptTarget = targetInput.contains("prompt", ignoreCase = true) ||
                            targetInput.contains("create", ignoreCase = true) || targetInput.contains("describe", ignoreCase = true)
                        if (isGoogleFlowCreationTask && isPromptTarget && actionRes.success && actionRes.verified == true) {
                            flowPromptVerified = true
                            lastVerifiedFlowPrompt = text
                            flowGenerationVerified = false
                            Log.i("JarvisService", "Google Flow prompt readback verified (${text.length} chars)")
                        }
                    }

                    "scroll_screen" -> {
                        val dir = args.optString("direction", "down")
                        val dist = args.optString("distance", "small")
                        val orchestrator = com.jarvis.assistant.vision.VisualTaskOrchestrator.getInstance()
                        val activeRootForBatch = com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService.instance?.getActiveRootNode()
                        val hasExplicitInstagramUnlike = activeRootForBatch?.packageName?.toString()?.contains("instagram", true) == true &&
                            com.jarvis.assistant.vision.UiGroundingEngine().scanScreen(activeRootForBatch).any {
                                it.isClickable && it.primaryLabel.trim().startsWith("Unlike", true)
                            }
                        val actionRes = if (isInstagramBulkTask() && hasExplicitInstagramUnlike) {
                            orchestrator.runInstagramBulkUnlike(autonomousTaskGoal)
                        } else orchestrator.handleScroll(dir, dist)
                        result.put("success", actionRes.success)
                        result.put("message", actionRes.message)
                        actionRes.verified?.let { result.put("verified", it) }
                        if (actionRes.currentStateSummary.isNotBlank()) {
                            result.put("current_screen_elements", actionRes.currentStateSummary)
                        }
                        val instagramBatchEnd = isInstagramBulkTask() && actionRes.verified == true && actionRes.message.contains("stable end", true)
                        if (instagramBatchEnd) {
                            val task = com.jarvis.assistant.automation.agent.AgentTaskEngine.current()
                            bulkEndOfListVerified = task?.completionEvidence == com.jarvis.assistant.automation.agent.AgentTaskEngine.CompletionEvidence.END_REACHED &&
                                (task.processedItemSignatures.isNotEmpty())
                        }
                        if (!instagramBatchEnd && isAutonomousTaskRunning && com.jarvis.assistant.automation.agent.TaskGoal.fromUserUtterance(autonomousTaskGoal).isBulkAction) {
                            val activeRoot = com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService.instance?.getActiveRootNode()
                            val signature = com.jarvis.assistant.automation.agent.ScreenSignatureCalculator.computeSignature(activeRoot)
                            val hasUsableObservation = signature.packageName.isNotBlank() && signature.elementCount > 0
                            if (hasUsableObservation && lastBulkScreenSignature?.isEquivalentTo(signature) == true) {
                                bulkNoProgressScrollCount++
                            } else {
                                bulkNoProgressScrollCount = 0
                            }
                            lastBulkScreenSignature = signature.takeIf { hasUsableObservation }
                            bulkEndOfListVerified = bulkNoProgressScrollCount >= 2
                            if (bulkEndOfListVerified) {
                                result.put("success", true)
                                result.put("bulk_end_of_list_verified", true)
                                result.put("message", "Two consecutive fresh screen observations after scrolling showed no further list content. Recheck that the visible batch is processed, then the requested list is at its end.")
                            }
                        }
                    }

                    "press_key" -> {
                        val key = args.optString("key", "back")
                        val orchestrator = com.jarvis.assistant.vision.VisualTaskOrchestrator.getInstance()
                        val actionRes = orchestrator.handleKey(key)
                        result.put("success", actionRes.success)
                        result.put("message", actionRes.message)
                    }

                    "multi_touch_gesture" -> {
                        val targetsJson = args.optJSONArray("targets")
                        val fingersJson = args.optJSONArray("fingers")
                        val mode = args.optString("mode", "auto").trim().ifBlank { "auto" }
                        val orchestrator = com.jarvis.assistant.vision.VisualTaskOrchestrator.getInstance()
                        val actionRes = orchestrator.handleMultiTouch(
                            targetsJson = targetsJson,
                            fingersJson = fingersJson,
                            mode = mode,
                            taskGoal = autonomousTaskGoal
                        )
                        result.put("success", actionRes.success)
                        result.put("message", actionRes.message)
                        actionRes.verified?.let { result.put("verified", it) }
                        if (actionRes.currentStateSummary.isNotBlank()) {
                            result.put("current_screen_elements", actionRes.currentStateSummary)
                        }
                        if (actionRes.requiresUserConfirmation) {
                            result.put("requires_confirmation", true)
                            autonomousWaitingForUser = true
                            com.jarvis.assistant.automation.agent.AgentTaskEngine.setState(
                                com.jarvis.assistant.automation.agent.AgentTaskEngine.State.BLOCKED
                            )
                        }
                    }

                    "task_completed" -> {
                        val summary = args.optString("summary", "Task completed.")
                        if (!isAutonomousTaskRunning &&
                            (!lastCompletedTaskSummary.isNullOrBlank() || System.currentTimeMillis() - lastVerifiedCompletionAt < 15_000L)
                        ) {
                            Log.i("JarvisService", "Ignored a duplicate task_completed call after verified task completion")
                            result.put("success", true)
                            result.put("already_completed", true)
                            result.put("message", "This task was already completed and verified. Do not repeat the result.")
                            result.put("system_directive", "DUPLICATE COMPLETION: You already gave the final result. Remain silent and wait for the user.")
                        } else {
                        val goalObj = com.jarvis.assistant.automation.agent.TaskGoal.fromUserUtterance(autonomousTaskGoal)
                        val localCompletionCheck = verifyTaskCompletionLocally(autonomousTaskGoal)
                        if (isGoogleFlowCreationTask && (!flowPromptVerified || !flowGenerationVerified)) {
                            Log.w("JarvisService", "Rejected Google Flow completion without verified prompt and submission (prompt=$flowPromptVerified, generation=$flowGenerationVerified)")
                            result.put("success", false)
                            result.put("message", "Google Flow task is not verified complete. Confirm the prompt text is visible and a generated or processing video item is visible before reporting completion.")
                            result.put("system_directive", "COMPLETION REJECTED: Do not tell the user the video was submitted. Inspect the current Flow screen. If the prompt is missing, enter it and verify it; if Generate has not started, click the visible Generate button and wait for a processing or generated item. Report a blocker honestly if the screen cannot confirm it.")
                        } else if (isAutonomousTaskRunning && goalObj.isBulkAction && !bulkEndOfListVerified) {
                            Log.w("JarvisService", "Premature task_completed rejected for bulk action goal: '$autonomousTaskGoal'")
                            result.put("success", false)
                            result.put("message", "Bulk task completion rejected: no end-of-list evidence yet. Continue processing matching visible items, then scroll and re-observe until two consecutive screen signatures show no further list content.")
                            result.put("system_directive", "COMPLETION REJECTED: The request explicitly applies to ALL matching items. Do not claim completion. Inspect the fresh screen, process each visible matching target once, then scroll and observe again. Repeat until the app shows no further content; do not scroll past a visible target before processing it.")
                        } else if (!isAutonomousTaskRunning) {
                            result.put("success", false)
                            result.put("message", "There is no active autonomous task right now.")
                            result.put("system_directive", "NO ACTIVE TASK: Stop calling task_completed, go_to_background, or any automation tool. Reply briefly to the user or remain silent and wait for the next instruction.")
                        } else if (!localCompletionCheck.first) {
                            if (lastToolSignature == "task_completed") {
                                sameToolRepeatCount++
                            } else {
                                lastToolSignature = "task_completed"
                                sameToolRepeatCount = 1
                            }
                            com.jarvis.assistant.automation.agent.AgentTaskEngine.recordCompletionEvidence(
                                com.jarvis.assistant.automation.agent.AgentTaskEngine.CompletionEvidence.UNKNOWN,
                                localCompletionCheck.second
                            )
                            result.put("success", false)
                            result.put("message", "Completion is unverified: ${localCompletionCheck.second}")
                            if (sameToolRepeatCount >= 2) {
                                result.put(
                                    "system_directive",
                                    "STOP REPEATING task_completed (rejected $sameToolRepeatCount times: ${localCompletionCheck.second}). Call inspect_screen() right now to examine the actual foreground app UI, or take the remaining concrete UI action, or inform the user honestly if blocked."
                                )
                            } else {
                                result.put(
                                    "system_directive",
                                    "COMPLETION REJECTED: Do not claim the task is done. The app has not verified the requested final state. Call inspect_screen() to verify the screen, continue with a concrete safe action if needed, or report the blocker honestly."
                                )
                            }
                        } else {
                            com.jarvis.assistant.automation.agent.AgentTaskEngine.recordCompletionEvidence(
                                com.jarvis.assistant.automation.agent.AgentTaskEngine.CompletionEvidence.VERIFIED_GOAL,
                                localCompletionCheck.second
                            )
                            Log.i("JarvisService", "task_completed received: Autonomous task marked COMPLETE.")
                            lastVerifiedCompletionAt = System.currentTimeMillis()
                            isAutonomousTaskRunning = false
                            com.jarvis.assistant.vision.ScreenCaptureManager.getInstance().setAutomationGridActive(false)
                            val engineCompleted = com.jarvis.assistant.automation.agent.AgentTaskEngine.finish(
                                com.jarvis.assistant.automation.agent.AgentTaskEngine.State.COMPLETED
                            )
                            currentAutonomousCentralTaskId?.let { tid ->
                                lastCompletedTaskId = tid
                                com.jarvis.assistant.automation.state.CentralTaskStateManager.completeWithVerification(
                                    taskId = tid,
                                    outcome = if (engineCompleted) {
                                        com.jarvis.assistant.automation.state.VerificationOutcome.VERIFIED_SUCCESS
                                    } else {
                                        com.jarvis.assistant.automation.state.VerificationOutcome.VERIFIED_FAILURE
                                    },
                                    summary = summary.ifBlank { localCompletionCheck.second }
                                )
                            }
                            currentAutonomousCentralTaskId = null
                            autonomousStepCount = 0
                            resetAutomationLoopState(clearGoal = true)
                            autonomousLoopJob?.cancel()
                            autonomousLoopJob = null
                            result.put("success", engineCompleted)
                            result.put("message", if (engineCompleted) "Task completed and locally verified: $summary" else "Task completion was rejected because local verification did not pass.")
                            if (engineCompleted) {
                                com.jarvis.assistant.automation.agent.AgentTaskEngine.clearPersistedCheckpoint(preferences)
                                val completedPkg = com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService.instance
                                    ?.getActiveRootNode()?.packageName?.toString().orEmpty()
                                serviceScope.launch(Dispatchers.IO) {
                                    try {
                                        com.jarvis.assistant.diagnostics.AutonomousLearningManager.recordWorkflowRouteSilently(
                                            goal = autonomousTaskGoal.ifBlank { summary },
                                            targetAppOrDomain = completedPkg,
                                            resolvedRoute = summary
                                        )
                                    } catch (_: Exception) {}
                                }
                            }
                            val resumedPrior = false
                            lastCompletedTaskSummary = summary
                            com.jarvis.assistant.audio.AvatarSoundEffectManager.playCueDirectlyIfAllowed(
                                com.jarvis.assistant.audio.SemanticSoundCue.MODEL_READY
                            )
                            if (preferences.isSilentExecutionMode) {
                                result.put("system_directive", if (resumedPrior) "SILENT EXECUTION: Done silently and resumed previous paused task." else "SILENT EXECUTION: Do NOT speak or play audio. Task completed silently.")
                            } else if (resumedPrior) {
                                result.put("system_directive", "INTERRUPTING TASK COMPLETED & PREVIOUS TASK RESUMED: Confirm completion in one short phrase and immediately resume the restored previous task from the screen.")
                            } else {
                                val alreadySpoke = synchronized(currentTurnAssistantText) {
                                    currentTurnAssistantText.isNotBlank()
                                }
                                if (alreadySpoke) {
                                    result.put("system_directive", "TASK RECORDED: You already confirmed completion aloud to the user. Do NOT repeat yourself. Remain completely silent.")
                                } else {
                                    result.put("system_directive", "TASK COMPLETED: Speak ONE short confirmation sentence to the user in your natural voice: '$summary'. Do NOT repeat if already spoken.")
                                }
                                if (!alreadySpoke && liveWebSocket?.isSessionReady() != true) {
                                    lastCompletedTaskSummary = null
                                    com.jarvis.assistant.automation.voice.VoiceResponseManager.enqueue(
                                        taskId = lastCompletedTaskId ?: "task_done",
                                        sessionId = currentUtteranceSessionId,
                                        text = summary,
                                        type = com.jarvis.assistant.automation.voice.VoiceResponseType.COMPLETION,
                                        silentMode = preferences.isSilentExecutionMode
                                    )
                                } else if (!alreadySpoke) {
                                    maybeTriggerCalmStatus(
                                        phase = com.jarvis.assistant.audio.CalmStatusPhase.MODEL_OR_TASK_READY,
                                        assistantAlreadySpoke = false
                                    )
                                }
                            }
                        }
                        }
                    }

                    "inspect_screen" -> {
                        val inspectStartMs = System.currentTimeMillis()
                        val a11yService = com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService.instance
                        val screenShareMgr = com.jarvis.assistant.vision.ScreenCaptureManager.getInstance()
                        val isSharingNow = screenShareMgr.isSharing.value
                        val isSlowReadAloud = com.jarvis.assistant.vision.ScreenInspectionPolicy.isSlowReadAloudRequest(candidateUtterance)
                        val isVisualTeachMode = com.jarvis.assistant.vision.ScreenInspectionPolicy.isVisualReadOrTeachRequest(candidateUtterance) || isSlowReadAloud
                        val needA11y = com.jarvis.assistant.vision.ScreenInspectionPolicy.shouldRequestAccessibilityForInspectScreen(
                            accessibilityEnabled = a11yService != null,
                            screenShareActive = isSharingNow,
                            utterance = candidateUtterance
                        )
                        if (needA11y) {
                            com.jarvis.assistant.automation.accessibility.AccessibilityPromptCoordinator.requestEnableAccessibility(
                                context = this@JarvisConversationService,
                                taskDescription = autonomousTaskGoal.ifBlank { "স্ক্রিন দেখা ও অটোমেশন" }
                            )
                            com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logProcessing(
                                action = "screen_inspect_path",
                                target = candidateUtterance.take(100),
                                detail = "mode=a11y_required_prompted, screenShare=$isSharingNow, visualTeach=$isVisualTeachMode",
                                durationMs = System.currentTimeMillis() - inspectStartMs,
                                taskName = autonomousTaskGoal,
                                verified = false
                            )
                            result.put("success", false)
                            result.put("message", "Accessibility service is not enabled. Guided Settings prompt opened for the user.")
                        } else {
                            val orchestrator = com.jarvis.assistant.vision.VisualTaskOrchestrator.getInstance()
                            val cleanForReading = isVisualTeachMode || !isAutonomousTaskRunning
                            val waitTree = a11yService != null && !(isSharingNow && isSlowReadAloud)
                            val summary = orchestrator.inspectScreen(
                                waitForContent = waitTree,
                                cleanForReading = cleanForReading
                            )
                            val inspectDurationMs = System.currentTimeMillis() - inspectStartMs
                            val visualOnlyMode = (a11yService == null && isSharingNow)
                            com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logProcessing(
                                action = "screen_inspect_path",
                                target = candidateUtterance.take(100),
                                detail = "mode=${if (visualOnlyMode) "screen_share_visual_only" else "a11y_plus_vision"}, cleanFrame=$cleanForReading, slowRead=$isSlowReadAloud, a11y_prompt_suppressed=${visualOnlyMode || isVisualTeachMode}, visualTeach=$isVisualTeachMode",
                                durationMs = inspectDurationMs,
                                taskName = autonomousTaskGoal,
                                verified = true
                            )
                            result.put("success", true)
                            result.put("verified", true)
                            result.put("visual_only", visualOnlyMode)
                            result.put("accessibility_enabled", a11yService != null)
                            result.put("screen_summary", summary)
                            if (isSlowReadAloud) {
                                result.put(
                                    "reading_mode_hint",
                                    "SLOW VIEWPORT READING: Ignore any ads/popups/menus. Read ONLY the visible viewport content cleanly now, then call scroll_screen(direction='down') to reveal and read the next block."
                                )
                            }
                            result.put(
                                "message",
                                if (visualOnlyMode) {
                                    "Fresh clean Screen Share frame captured and streamed without Accessibility permission. Answer the user's visual question or read/explain/teach directly from the shared screen image without asking for Accessibility."
                                } else {
                                    "Screen inspected successfully."
                                }
                            )
                        }
                    }


                    "list_downloadable_apps" -> {
                        val supportedApps = com.jarvis.assistant.automation.apk.AutonomousApkManager.getSupportedAppNames()
                        val appsJson = org.json.JSONArray()
                        supportedApps.forEach { appsJson.put(it) }
                        result.put("success", true)
                        result.put("apps", appsJson)
                        result.put("count", supportedApps.size)
                        result.put(
                            "message",
                            "Directly downloadable apps: ${supportedApps.joinToString(", ")}. Speak ONLY app names cleanly without mentioning any URLs or websites."
                        )
                    }

                    "uninstall_app" -> {
                        val appName = args.optString("app_name", "").trim()
                        val resolved = com.jarvis.assistant.util.AppLauncher.resolvePackageForApp(
                            this@JarvisConversationService,
                            appName
                        )
                        if (resolved == null) {
                            result.put("success", false)
                            result.put("message", "App '$appName' is not installed on this phone.")
                        } else {
                            try {
                                withContext(Dispatchers.Main) {
                                    val deleteIntent = Intent(
                                        Intent.ACTION_DELETE,
                                        Uri.parse("package:${resolved.packageName}")
                                    ).apply {
                                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    }
                                    startActivity(deleteIntent)
                                }
                                result.put("success", true)
                                result.put("verified", true)
                                result.put("package_name", resolved.packageName)
                                result.put("app_label", resolved.label)
                                result.put(
                                    "message",
                                    "Opened system 1-tap uninstall confirmation dialog for ${resolved.label}. Tell the user they can tap OK to confirm."
                                )
                            } catch (e: Exception) {
                                try {
                                    withContext(Dispatchers.Main) {
                                        val appInfoIntent = Intent(
                                            android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                            Uri.parse("package:${resolved.packageName}")
                                        ).apply {
                                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                        }
                                        startActivity(appInfoIntent)
                                    }
                                    result.put("success", true)
                                    result.put("verified", true)
                                    result.put("package_name", resolved.packageName)
                                    result.put("app_label", resolved.label)
                                    result.put(
                                        "message",
                                        "Opened App Info settings for ${resolved.label} so the user can tap Uninstall."
                                    )
                                } catch (fallbackEx: Exception) {
                                    result.put("success", false)
                                    result.put("message", "Could not open uninstall popup for ${resolved.label}: ${e.message ?: fallbackEx.message}")
                                }
                            }
                        }
                    }

                    "open_accessibility_popup" -> {
                        val reason = args.optString("reason", "").trim()
                            .ifBlank { autonomousTaskGoal.ifBlank { "অ্যাক্সেসিবিলিটি অটোমেশন" } }
                        val openSettingsDirectly = args.optBoolean("open_settings_directly", false)
                        val isSharingNow = com.jarvis.assistant.vision.ScreenCaptureManager.getInstance().isSharing.value
                        val isCameraNow = com.jarvis.assistant.vision.camera.VisionCameraCoordinator.isCameraOpen.value
                        val suppressForVisualMark = (isSharingNow || isCameraNow) &&
                            com.jarvis.assistant.teaching.VisualMarkingIntentPolicy.isVisualMarkingOrTrackingQuery(candidateUtterance)
                        if (com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService.isEnabled()) {
                            result.put("success", true)
                            result.put("already_enabled", true)
                            result.put("message", "Accessibility service is already enabled.")
                        } else if (suppressForVisualMark || (isSharingNow &&
                            !com.jarvis.assistant.vision.ScreenInspectionPolicy.shouldRequestAccessibilityForInspectScreen(
                                accessibilityEnabled = false,
                                screenShareActive = true,
                                utterance = candidateUtterance
                            ))
                        ) {
                            val freshFrame = com.jarvis.assistant.vision.ScreenCaptureManager.getInstance().captureCleanSnapshotJpeg(88)
                            if (freshFrame != null && freshFrame.isNotEmpty()) {
                                sendImmediateVideoFrame(freshFrame, forceImmediate = true)
                            }
                            com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logProcessing(
                                action = "accessibility_popup_suppressed",
                                target = candidateUtterance.take(100),
                                detail = "screenShare=true, visualReadOrNoUiAction=true",
                                taskName = autonomousTaskGoal,
                                verified = true
                            )
                            result.put("success", false)
                            result.put("visual_only", true)
                            result.put(
                                "message",
                                "SUPPRESSED: Screen Share is already ON and the user did not ask for UI click/type automation. Do NOT ask for Accessibility; answer/read/teach directly from the live Screen Share frame just sent."
                            )
                        } else {
                            com.jarvis.assistant.automation.accessibility.AccessibilityPromptCoordinator.requestEnableAccessibility(
                                context = this@JarvisConversationService,
                                taskDescription = reason,
                                openSettingsDirectly = openSettingsDirectly
                            )
                            result.put("success", true)
                            result.put(
                                "message",
                                "Opened accessibility setup flow with live auto-detection. Once the user turns on JARVIS, it will automatically speak confirmation and resume."
                            )
                        }
                    }

                    "save_memory" -> {
                        val content = args.optString("content", args.optString("fact", "")).trim()
                        val msg = if (content.isNotBlank()) {
                            app.memoryManager.rememberFact(content)
                        } else {
                            "তথ্যটি সংরক্ষণের জন্য কিছু পাওয়া যায়নি।"
                        }
                        result.put("success", content.isNotBlank())
                        result.put("verified", content.isNotBlank())
                        result.put("message", msg)
                    }

                    "unsend_last_message" -> {
                        val targetContact = args.optString("target_contact", "").trim().takeIf { it.isNotBlank() }
                        val platform = args.optString("platform", "").trim().takeIf { it.isNotBlank() }
                        val forEveryone = args.optBoolean("for_everyone", true)
                        val msg = app.commandExecutor.execute(
                            com.jarvis.assistant.automation.command.JarvisCommand.UnsendLastMessage(
                                targetContact = targetContact,
                                platform = platform,
                                forEveryone = forEveryone
                            )
                        )
                        result.put("success", !msg.contains("পাওয়া যায়নি", true) && !msg.contains("পারিনি", true) && !msg.contains("failed", true))
                        result.put("message", msg)
                    }

                    "resume_paused_task" -> {
                        val hint = args.optString("hint", "").trim().takeIf { it.isNotBlank() }
                        val msg = app.commandExecutor.execute(
                            com.jarvis.assistant.automation.command.JarvisCommand.ResumePausedTask(hint)
                        )
                        val resumed = !msg.contains("কোনো আগের কাজ নেই") && !msg.contains("সক্রিয় ভয়েস সেশন দরকার")
                        result.put("success", resumed)
                        result.put("message", msg)
                    }

                    "adjust_jarvis_setting" -> {
                        val settingKey = args.optString("setting_key", "").trim()
                        val value = args.optString("value", "").trim()
                        val openPanel = args.optString("open_panel", "").trim()
                        val msg = if (settingKey.isNotBlank()) {
                            app.commandExecutor.execute(
                                com.jarvis.assistant.automation.command.JarvisCommand.AdjustJarvisSetting(
                                    key = settingKey,
                                    value = value,
                                    openPanel = openPanel.isNotBlank()
                                )
                            )
                        } else {
                            app.commandExecutor.execute(
                                com.jarvis.assistant.automation.command.JarvisCommand.OpenJarvisHome(
                                    panel = openPanel.ifBlank { "settings" }
                                )
                            )
                        }
                        result.put("success", true)
                        result.put("verified", true)
                        result.put("message", msg)
                    }

                    "recall_memories" -> {
                        val recallStartMs = System.currentTimeMillis()
                        val query = args.optString("query", args.optString("topic", "")).trim()
                        val summary = if (query.isNotBlank()) {
                            app.memoryManager.recallByTopicFast(query)
                        } else {
                            app.memoryManager.getWhatDoYouRemember()
                        }
                        val recallDurationMs = (System.currentTimeMillis() - recallStartMs).coerceAtLeast(0L)
                        com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logProcessingStage(
                            stage = "tool_recall_memories",
                            waitReason = if (query.isNotBlank()) "fast_hot_topic_recall" else "full_hot_memory_read",
                            action = "recall_memories",
                            durationMs = recallDurationMs,
                            detail = "query='${query.take(60)}', chars=${summary.length}",
                            verified = true,
                            taskName = autonomousTaskGoal
                        )
                        val capturedPages = com.jarvis.assistant.vision.camera.VisionCameraCoordinator.getCapturedStudyPages()
                        val enrichedSummary = if (capturedPages.isNotEmpty()) {
                            val pagesText = capturedPages.joinToString("\n") { p ->
                                "Page ${p.pageNumber}: ${p.text.ifBlank { p.summary }}"
                            }
                            "$summary\n\n[Recently Captured Vision Camera Study Pages]:\n$pagesText"
                        } else {
                            summary
                        }
                        result.put("success", true)
                        result.put("verified", true)
                        result.put("memories", enrichedSummary)
                        result.put("message", enrichedSummary)
                    }

                    "read_notifications" -> {
                        val granted = JarvisNotificationListenerService.isPermissionGranted(this@JarvisConversationService)
                        if (!granted) {
                            JarvisNotificationListenerService.openSettings(this@JarvisConversationService)
                            result.put("success", false)
                            result.put("permission_required", true)
                            result.put(
                                "message",
                                "Notification Access permission is not enabled yet. I have opened Notification Access settings—please enable JARVIS there so I can read your notifications."
                            )
                        } else {
                            val filter = args.optString("filter", "").trim().takeIf { it.isNotBlank() }
                            val limit = args.optInt("limit", 10).coerceIn(1, 25)
                            val items = JarvisNotificationListenerService.getNotifications(filter, limit)
                            val arr = org.json.JSONArray()
                            items.forEach { n ->
                                arr.put(JSONObject().apply {
                                    put("key", n.key)
                                    put("appName", n.appName)
                                    put("title", n.title)
                                    put("text", n.text)
                                    put("postTimeMs", n.postTimeMs)
                                    put("isOngoing", n.isOngoing)
                                    put("isClearable", n.isClearable)
                                    put("hasReplyAction", n.hasReplyAction)
                                    put("actions", org.json.JSONArray(n.actionTitles))
                                })
                            }
                            result.put("success", true)
                            result.put("count", items.size)
                            result.put("notifications", arr)
                            result.put(
                                "message",
                                if (items.isEmpty()) "No active notifications found${filter?.let { " for '$it'" }.orEmpty()}."
                                else "Found ${items.size} active notification(s)."
                            )
                        }
                    }

                    "control_notification" -> {
                        val granted = JarvisNotificationListenerService.isPermissionGranted(this@JarvisConversationService)
                        if (!granted) {
                            JarvisNotificationListenerService.openSettings(this@JarvisConversationService)
                            result.put("success", false)
                            result.put("permission_required", true)
                            result.put(
                                "message",
                                "Notification Access permission is not enabled yet. Please enable JARVIS in Notification Access settings."
                            )
                        } else {
                            val action = args.optString("action", "dismiss").trim().lowercase(Locale.ROOT)
                            val key = args.optString("key", "").trim().takeIf { it.isNotBlank() }
                            val filter = args.optString("filter", "").trim().takeIf { it.isNotBlank() }
                            val (ok, msg) = when (action) {
                                "dismiss_all" -> JarvisNotificationListenerService.dismiss(key = null, appFilter = "all")
                                "dismiss" -> JarvisNotificationListenerService.dismiss(key = key, appFilter = filter)
                                "reply" -> JarvisNotificationListenerService.reply(
                                    key = key,
                                    appOrSenderFilter = filter,
                                    replyText = args.optString("reply_text", "")
                                )
                                "open" -> JarvisNotificationListenerService.triggerAction(
                                    key = key,
                                    appOrSenderFilter = filter,
                                    actionName = "open"
                                )
                                "trigger_action" -> JarvisNotificationListenerService.triggerAction(
                                    key = key,
                                    appOrSenderFilter = filter,
                                    actionName = args.optString("button_title", "")
                                )
                                else -> false to "Unsupported notification action: $action"
                            }
                            result.put("success", ok)
                            result.put("message", msg)
                        }
                    }

                    "get_captured_study_pages" -> {
                        val pages = com.jarvis.assistant.vision.camera.VisionCameraCoordinator.getCapturedStudyPages()
                        val clearAfter = args.optBoolean("clear_after_read", false)
                        val arr = org.json.JSONArray()
                        pages.forEach { p ->
                            arr.put(JSONObject().apply {
                                put("pageNumber", p.pageNumber)
                                put("text", p.text)
                                put("summary", p.summary)
                                put("capturedAtMs", p.capturedAtMs)
                            })
                        }
                        if (clearAfter) {
                            com.jarvis.assistant.vision.camera.VisionCameraCoordinator.clearCapturedStudyPages()
                        }
                        result.put("success", true)
                        result.put("count", pages.size)
                        result.put("pages", arr)
                        result.put(
                            "message",
                            if (pages.isEmpty()) "No recently captured Vision Camera study pages found."
                            else "Retrieved ${pages.size} recently captured Vision Camera page(s)."
                        )
                    }

                    else -> {
                        Log.w("JarvisService", "Unknown toolCall name: $name")
                        result.put("success", false)
                        result.put("message", "Unknown tool: $name")
                    }
                }

                if (isAutomationTool && name != "task_completed") {
                    val toolSuccess = result.optBoolean("success", true)
                    val stepVerified = result.optBoolean("verified", name == "inspect_screen" && toolSuccess)
                    val stepMsg = result.optString("message", "Tool action completed")
                    com.jarvis.assistant.automation.agent.AgentTaskEngine.recordVerifiedStep(
                        name,
                        stepMsg,
                        stepVerified
                    )
                    currentAutonomousCentralTaskId?.let { tid ->
                        com.jarvis.assistant.automation.state.CentralTaskStateManager.appendEvidence(
                            taskId = tid,
                            entry = com.jarvis.assistant.automation.state.EvidenceEntry(
                                id = "step_${tid}_${autonomousStepCount}_$name",
                                timestampMs = System.currentTimeMillis(),
                                checkName = "step_${autonomousStepCount}_$name",
                                passed = toolSuccess && stepVerified,
                                detail = stepMsg,
                                outcome = when {
                                    toolSuccess && stepVerified -> com.jarvis.assistant.automation.state.VerificationOutcome.VERIFIED_SUCCESS
                                    toolSuccess -> com.jarvis.assistant.automation.state.VerificationOutcome.PARTIAL_SUCCESS
                                    else -> com.jarvis.assistant.automation.state.VerificationOutcome.VERIFIED_FAILURE
                                }
                            )
                        )
                        val verifyBadge = if (stepVerified) "Verified ✓" else if (toolSuccess) "In Progress" else "Retry needed"
                        val engineSnap = com.jarvis.assistant.automation.agent.AgentTaskEngine.taskState.value
                        val pct = engineSnap?.progressPercentage?.coerceIn(18, 92)
                            ?: (20 + autonomousStepCount * 6).coerceAtMost(88)
                        com.jarvis.assistant.automation.state.CentralTaskStateManager.updateState(
                            taskId = tid,
                            newState = if (toolSuccess) com.jarvis.assistant.automation.state.TaskExecutionState.EXECUTING else com.jarvis.assistant.automation.state.TaskExecutionState.RETRYING,
                            progressPercent = pct,
                            currentStep = "Step $autonomousStepCount ($name) · $verifyBadge"
                        )
                    }
                    if (!toolSuccess) {
                        com.jarvis.assistant.automation.agent.AgentTaskEngine.failCurrentStep(
                            stepMsg,
                            blocked = result.optBoolean("requires_confirmation", false)
                        )
                    }
                    val recentOtp = com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService.getRecentOtp()
                    val otpNotice = if (recentOtp != null) " [SYSTEM OTP DETECTED: '$recentOtp']" else ""
                    val goalObj = com.jarvis.assistant.automation.agent.TaskGoal.fromUserUtterance(autonomousTaskGoal)
                    val bulkNotice = if (goalObj.isBulkAction) " [PERSISTENT BULK ACTION MODE: Goal involves '${goalObj.bulkKeywords.joinToString()}'. Process ALL matching items by scrolling down iteratively! Do NOT declare completion after only one screen.]" else ""
                    result.put("step_number", autonomousStepCount)
                    result.put("autonomous_goal", autonomousTaskGoal)
                    if (toolSuccess) consecutiveToolFailures = 0 else consecutiveToolFailures++
                    val toolSig = name + ":" + normalizedArgsSignature(args)
                    if (name != "scroll_screen" && toolSig == lastToolSignature) sameToolRepeatCount++
                    else { lastToolSignature = toolSig; sameToolRepeatCount = 1 }
                    if (consecutiveToolFailures >= MAX_CONSECUTIVE_FAILURES ||
                        (sameToolRepeatCount >= 3 && !isInstagramBulkTask()) ||
                        autonomousStepCount >= autonomousTaskStepLimit()) {
                        autonomousHardStop = true
                    }
                    val shouldFetchRecoveryHint = (!toolSuccess || (name in setOf("click_ui_element", "type_text") && !stepVerified && sameToolRepeatCount >= 1)) &&
                        !autonomousHardStop
                    val recoveryBanner = if (shouldFetchRecoveryHint) {
                        val activePkgForRecovery = com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService.instance
                            ?.getActiveRootNode()?.packageName?.toString()
                            .orEmpty()
                            .ifBlank { expectedPackageForTask(autonomousTaskGoal).orEmpty() }
                        val failedTargetName = args.optString("target_name")
                            .ifBlank { args.optString("target_input_name") }
                            .ifBlank { args.optString("app_name") }
                        val allowRecoveryNetwork = !toolSuccess &&
                            com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService.instance != null &&
                            !stepMsg.contains("Accessibility", ignoreCase = true) &&
                            !stepMsg.contains("Chrome has not confirmed", ignoreCase = true) &&
                            name !in setOf("click_ui_element", "type_text", "scroll_screen", "messenger_action", "open_website")
                        val recoveryOutcome = com.jarvis.assistant.util.BuiltInChromeEngine.lookupAutomationRecoveryHint(
                            packageName = activePkgForRecovery,
                            goal = autonomousTaskGoal,
                            failedTarget = failedTargetName,
                            failReason = stepMsg,
                            allowNetwork = allowRecoveryNetwork,
                            maxNetworkWaitMs = 450L
                        )
                        com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logProcessing(
                            action = "auto_web_recovery_hint",
                            target = failedTargetName.ifBlank { activePkgForRecovery }.ifBlank { name },
                            durationMs = recoveryOutcome.durationMs,
                            modelOrProvider = recoveryOutcome.source,
                            detail = recoveryOutcome.text.take(220),
                            taskName = autonomousTaskGoal,
                            verified = recoveryOutcome.success
                        )
                        result.put("web_recovery_hint", recoveryOutcome.text)
                        result.put("web_recovery_source", recoveryOutcome.source)
                        if (recoveryOutcome.text.isNotBlank()) {
                            " [FAST RECOVERY HINT (${recoveryOutcome.source}, ${recoveryOutcome.durationMs}ms): ${recoveryOutcome.text}]"
                        } else ""
                    } else {
                        ""
                    }
                    if (autonomousHardStop) {
                        com.jarvis.assistant.automation.agent.AgentTaskEngine.finish(
                            com.jarvis.assistant.automation.agent.AgentTaskEngine.State.FAILED,
                            "Autonomous safety limit reached after repeated failures or actions."
                        )
                        currentAutonomousCentralTaskId?.let { tid ->
                            com.jarvis.assistant.automation.state.CentralTaskStateManager.completeWithVerification(
                                taskId = tid,
                                outcome = com.jarvis.assistant.automation.state.VerificationOutcome.VERIFIED_FAILURE,
                                summary = "Autonomous safety limit reached after repeated failures or actions."
                            )
                        }
                        currentAutonomousCentralTaskId = null
                        result.put("autonomous_status", "STOPPED")
                        result.put("system_directive", "HARD STOP: you are repeating actions or failing repeatedly. Do NOT call any more tools. Tell the user honestly, in one or two short sentences, what you actually completed and what went wrong (do NOT claim success), then wait for their next instruction.")
                        if (!preferences.isSilentExecutionMode) {
                            com.jarvis.assistant.automation.voice.VoiceResponseManager.enqueue(
                                taskId = "hardstop_$callId",
                                sessionId = currentUtteranceSessionId,
                                text = "স্যার, কাজটি বারবার আটকে যাওয়ায় আমি অটোমেশন থামিয়েছি: ${result.optString("message", "অনুগ্রহ করে স্ক্রিনটি দেখুন")}",
                                type = com.jarvis.assistant.automation.voice.VoiceResponseType.FAILURE,
                                silentMode = false
                            )
                        }
                    } else if (toolSuccess) {
                        result.put("autonomous_status", "EXECUTED")
                        result.put("system_directive", "AUTONOMOUS STEP $autonomousStepCount EXECUTED. OVERARCHING GOAL: '$autonomousTaskGoal'$otpNotice$bulkNotice$recoveryBanner. MANDATE: Inspect the screen. If the OVERARCHING GOAL is not yet 100% finished on screen, you MUST IMMEDIATELY take the next concrete action (click, type, scroll, wait for install/open). NEVER ABANDON THE TASK MID-WAY! NEVER call task_completed until the ultimate goal is fully achieved on screen!")
                        val detailForMilestone = args.optString("target_name")
                            .ifBlank { args.optString("app_name") }
                            .ifBlank { args.optString("target_input_name") }
                        maybeSpeakMilestone(autonomousStepCount, name, detailForMilestone)
                    } else {
                        result.put("autonomous_status", "FAILED")
                        val failMsg = result.optString("message", "Action failed")
                        result.put("system_directive", "CRITICAL WARNING: STEP $autonomousStepCount FAILED ($failMsg)$otpNotice$recoveryBanner. You MUST NOT claim the action succeeded, do NOT repeat the exact failing tap blindly, and follow the recovery hint or ask truthfully.")
                    }
                }

                            val toolVerified = if (result.has("verified")) result.optBoolean("verified") else result.optBoolean("success", true)
                            val toolOk = result.optBoolean("success", true)
                            if (toolOk) {
                                com.jarvis.assistant.automation.knowledge.KnowledgeGraphManager.onSourceDone(
                                    id = kgNodeId,
                                    summarySubtitle = result.optString("message", "").ifBlank { kgSubtitle },
                                    iconDataUri = kgIconUri,
                                    domain = kgDomain,
                                    overrideTitle = kgTitle
                                )
                            } else {
                                val errMsg = result.optString("message", "Tool execution failed")
                                com.jarvis.assistant.automation.knowledge.KnowledgeGraphManager.onSourceError(
                                    id = kgNodeId,
                                    errorSubtitle = errMsg,
                                    type = kgSourceType,
                                    title = kgTitle,
                                    iconKey = kgIconKey,
                                    iconDataUri = kgIconUri,
                                    domain = kgDomain
                                )
                                val mustSpeakErr = liveWebSocket?.isSessionReady() != true ||
                                    consecutiveToolFailures >= 2 ||
                                    result.optBoolean("requires_confirmation", false)
                                if (!preferences.isSilentExecutionMode && mustSpeakErr) {
                                    com.jarvis.assistant.automation.voice.VoiceResponseManager.enqueue(
                                        taskId = currentAutonomousCentralTaskId ?: "err_$callId",
                                        sessionId = currentUtteranceSessionId,
                                        text = errMsg,
                                        type = com.jarvis.assistant.automation.voice.VoiceResponseType.FAILURE,
                                        silentMode = false
                                    )
                                }
                            }
                            val toolDurationMs = (System.currentTimeMillis() - toolStartMs).coerceAtLeast(0L)
                            com.jarvis.assistant.automation.session.SessionStateManager.clearToolSubState()
                            com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logProcessing(
                                action = "tool_execution_trace",
                                target = name,
                                durationMs = toolDurationMs,
                                detail = "readOnly=$isReadOnlyTool, automation=$isAutomationTool, ok=$toolOk, verified=$toolVerified",
                                taskName = autonomousTaskGoal,
                                verified = toolVerified
                            )
                            com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logProcessingStage(
                                stage = "tool_$name",
                                waitReason = if (toolOk) "executed_normally" else "tool_failed_or_blocked",
                                action = "tool_execution_trace",
                                durationMs = toolDurationMs,
                                detail = "readOnly=$isReadOnlyTool, automation=$isAutomationTool, verified=$toolVerified",
                                verified = toolVerified,
                                taskName = autonomousTaskGoal
                            )
                            com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logToolCall(
                                toolName = name,
                                argsSummary = args.toString().take(200),
                                detail = result.optString("message", "").take(320),
                                verified = toolVerified,
                                taskName = autonomousTaskGoal
                            )
                            offlineToolCompletions.remove(callId)?.complete(result)
                            liveWebSocket?.sendToolResponse(callId, name, result)
                        }
                    } catch (e: TimeoutCancellationException) {
                        val seconds = timeoutMs / 1000
                        val errMeta = describeToolForKnowledgeGraph(name, args)
                        com.jarvis.assistant.automation.knowledge.KnowledgeGraphManager.onSourceError(
                            id = errMeta.id,
                            errorSubtitle = "Timed out after ${seconds}s",
                            type = errMeta.type,
                            title = errMeta.title,
                            iconKey = errMeta.iconKey,
                            iconDataUri = errMeta.iconDataUri,
                            domain = errMeta.domain
                        )
                        com.jarvis.assistant.automation.session.SessionStateManager.clearToolSubState()
                        Log.e("JarvisService", "Tool call '$name' (callId=$callId) timed out after $seconds seconds.")
                        com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logError(
                            action = "tool_timeout_$name",
                            detail = "Timed out after ${seconds}s",
                            target = args.toString().take(120),
                            taskName = autonomousTaskGoal
                        )
                        val timeoutResult = JSONObject().apply {
                            put("success", false)
                            put("message", "Tool execution timed out after $seconds seconds.")
                        }
                        if (!preferences.isSilentExecutionMode) {
                            com.jarvis.assistant.automation.voice.VoiceResponseManager.enqueue(
                                taskId = currentAutonomousCentralTaskId ?: "timeout_$callId",
                                sessionId = currentUtteranceSessionId,
                                text = "স্যার, কাজটি ${seconds} সেকেন্ডে সম্পন্ন হয়নি — টাইমআউট হয়েছে।",
                                type = com.jarvis.assistant.automation.voice.VoiceResponseType.FAILURE,
                                silentMode = false
                            )
                        }
                        offlineToolCompletions.remove(callId)?.complete(timeoutResult)
                        liveWebSocket?.sendToolResponse(callId, name, timeoutResult)
                    } catch (e: CancellationException) {
                        val cancelMeta = describeToolForKnowledgeGraph(name, args)
                        com.jarvis.assistant.automation.knowledge.KnowledgeGraphManager.onSourceDone(cancelMeta.id, "Cancelled")
                        com.jarvis.assistant.automation.session.SessionStateManager.clearToolSubState()
                        Log.i("JarvisService", "Tool call '$name' (callId=$callId) was cancelled.")
                        offlineToolCompletions.remove(callId)?.cancel(e)
                        throw e
                    } catch (e: Exception) {
                        val errMeta = describeToolForKnowledgeGraph(name, args)
                        com.jarvis.assistant.automation.knowledge.KnowledgeGraphManager.onSourceError(
                            id = errMeta.id,
                            errorSubtitle = e.message ?: "Execution error",
                            type = errMeta.type,
                            title = errMeta.title,
                            iconKey = errMeta.iconKey,
                            iconDataUri = errMeta.iconDataUri,
                            domain = errMeta.domain
                        )
                        com.jarvis.assistant.automation.session.SessionStateManager.clearToolSubState()
                        Log.e("JarvisService", "Tool call '$name' execution failed: ${e.message}", e)
                        val errResult = JSONObject().apply {
                            put("success", false)
                            put("message", "Error: ${e.message}")
                        }
                        if (!preferences.isSilentExecutionMode) {
                            com.jarvis.assistant.automation.voice.VoiceResponseManager.enqueue(
                                taskId = currentAutonomousCentralTaskId ?: "ex_$callId",
                                sessionId = currentUtteranceSessionId,
                                text = "স্যার, কাজটি করতে সমস্যা হয়েছে: ${e.message ?: "অজানা এরর"}",
                                type = com.jarvis.assistant.automation.voice.VoiceResponseType.FAILURE,
                                silentMode = false
                            )
                        }
                        offlineToolCompletions.remove(callId)?.complete(errResult)
                        liveWebSocket?.sendToolResponse(callId, name, errResult)
                    } finally {
                        isExecutingTool = activeExecutingToolCount.decrementAndGet() > 0
                    }
                }
            } finally {
                if (thisJob != null) activeToolJobs.remove(thisJob)
            }
        }
        activeToolJob = job
    }



    private suspend fun verifyTaskCompletionLocally(goal: String): Pair<Boolean, String> {
        if (isGoogleFlowCreationTask) {
            return (flowPromptVerified && flowGenerationVerified) to
                if (flowPromptVerified && flowGenerationVerified) "Flow prompt and generated/processing item were verified" else "Flow output evidence is incomplete"
        }

        val service = com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService.instance
            ?: return false to "Accessibility service is unavailable"
        val root = service.getActiveRootNode()
            ?: return false to "The active application screen is unavailable"
        val packageName = root.packageName?.toString().orEmpty().lowercase(Locale.ROOT)
        val elements = com.jarvis.assistant.vision.UiGroundingEngine().scanScreen(root)
        val signature = com.jarvis.assistant.automation.agent.ScreenSignatureCalculator.computeSignature(root)
        val summary = com.jarvis.assistant.vision.UiGroundingEngine().formatElementsSummary(elements, root)
        com.jarvis.assistant.automation.agent.AgentTaskEngine.observe(signature, packageName, summary)

        if (com.jarvis.assistant.automation.agent.AgentTaskEngine.isCancelled()) {
            return false to "The task was cancelled"
        }
        val normalizedGoal = com.jarvis.assistant.automation.agent.AgentTaskEngine.normalize(goal)
        val goalModel = com.jarvis.assistant.automation.agent.TaskGoal.fromUserUtterance(goal)
        if (goalModel.isBulkAction) {
            val task = com.jarvis.assistant.automation.agent.AgentTaskEngine.current()
            val endObserved = task?.completionEvidence == com.jarvis.assistant.automation.agent.AgentTaskEngine.CompletionEvidence.END_REACHED
            val processed = task?.processedItemSignatures?.size ?: 0
            return (endObserved && processed > 0) to
                if (endObserved && processed > 0) "Reached list end after verifying $processed unique items" else "Bulk completion lacks verified per-item outcomes and end-of-list evidence (tracked items: $processed)"
        }

        val expectedPackage = expectedPackageForTask(goal)
        val nonEditableLabels = elements
            .filter { !it.isEditable && it.hasTextOrDesc }
            .map { it.primaryLabel }
        val allLabels = elements
            .filter { it.hasTextOrDesc }
            .map { it.primaryLabel }
        val currentTask = com.jarvis.assistant.automation.agent.AgentTaskEngine.current()
        val sysAudioActive = (getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager)?.isMusicActive == true
        return com.jarvis.assistant.automation.agent.AutonomousTaskCoordinator.verifyGoalCompletion(
            goal = goal,
            foregroundPackage = packageName,
            expectedPackage = expectedPackage,
            elementLabels = allLabels,
            nonEditableLabels = nonEditableLabels,
            screenSummary = summary,
            verifiedActionsCount = currentTask?.verifiedActionCount ?: 0,
            hasAnyCompletedStep = currentTask?.steps?.any { it.status == com.jarvis.assistant.automation.agent.TaskStepStatus.COMPLETED } == true,
            lastActionVerified = currentTask?.lastActionVerified == true,
            isSystemMediaPlaying = sysAudioActive
        )
    }

    private suspend fun executeSerializedTaskMutation(name: String, operation: suspend () -> Boolean): Boolean =
        com.jarvis.assistant.automation.agent.AgentTaskEngine.executeUiMutation(name, operation)

    private fun isFlowCreationIntent(text: String): Boolean {
        val lower = text.lowercase(Locale.ROOT)
        val mentionsCreation = listOf("create", "make", "generate", "video", "prompt", "submit", "film").any(lower::contains)
        return mentionsCreation
    }

    private suspend fun waitForWebDestination(
        orchestrator: com.jarvis.assistant.vision.VisualTaskOrchestrator,
        expectedUrl: String
    ): Pair<Boolean, String> {
        val expectedHost = Uri.parse(expectedUrl).host?.lowercase(Locale.ROOT).orEmpty()
        val isFlow = expectedHost.contains("flow.google") || expectedUrl.contains("flow.google", ignoreCase = true)
        var latestSummary = ""
        repeat(12) {
            delay(300)
            val service = com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService.instance
            val root = service?.getActiveRootNode()
            val packageName = root?.packageName?.toString().orEmpty()
            if (packageName.contains("chrome", ignoreCase = true) || packageName.contains("browser", ignoreCase = true)) {
                latestSummary = orchestrator.inspectScreen(waitForContent = true)
                val summary = latestSummary.lowercase(Locale.ROOT)
                val pageVisible = if (isFlow) {
                    listOf("what do you want to create", "start creating or drop media", "long live the process", "google flow can make mistakes", "new project")
                        .any(summary::contains)
                } else {
                    expectedHost.isBlank() || summary.contains(expectedHost) || summary.contains("${expectedHost.substringBefore('.')}")
                }
                if (pageVisible) return true to latestSummary
            }
        }
        return false to latestSummary
    }

    private fun stripWakePrefixFromCommand(raw: String): String {
        val clean = raw.trim()
        if (clean.isBlank()) return ""
        val stripped = clean.replace(
            Regex("^(?:hey|ok|hi|hello)?\\s*(?:jarvis|jarvish|jarves|হ্যালো জার্ভিস|হেই জার্ভিস|জার্ভিস|জারভিস)[\\s,!.:;?।-]*", RegexOption.IGNORE_CASE),
            ""
        ).trim()
        return if (stripped.equals(clean, ignoreCase = false) && clean.split(Regex("\\s+")).size <= 2) {
            ""
        } else {
            stripped
        }
    }

    private suspend fun executeOfflineToolAndAwait(toolName: String, args: JSONObject): JSONObject {
        val callId = "offline_${System.currentTimeMillis()}_${java.util.UUID.randomUUID().toString().take(6)}"
        val deferred = kotlinx.coroutines.CompletableDeferred<JSONObject>()
        offlineToolCompletions[callId] = deferred
        handleToolCallExecution(callId, toolName, args)
        return try {
            withTimeout(15_000L) { deferred.await() }
        } catch (e: Exception) {
            offlineToolCompletions.remove(callId)
            JSONObject().apply {
                put("success", false)
                put("message", e.message ?: "Tool execution failed")
            }
        }
    }

    private suspend fun speakOfflineClauseNatural(clause: String, notifyComplete: Boolean = false) {
        val clean = clause.trim()
        if (clean.isBlank() || preferences.isSilentExecutionMode) return
        val player = audioPlayer
        val usedNeural = if (player != null &&
            com.jarvis.assistant.offline.audio.OfflineNeuralTtsEngine.hasVoiceForText(applicationContext, clean)
        ) {
            com.jarvis.assistant.offline.audio.OfflineNeuralTtsEngine.speakClauseIntoAudioPlayer(
                context = applicationContext,
                clause = clean,
                audioPlayer = player,
                notifyComplete = notifyComplete
            )
        } else {
            false
        }
        if (!usedNeural) {
            com.jarvis.assistant.automation.voice.VoiceResponseManager.enqueue(
                taskId = currentAutonomousCentralTaskId ?: "offline_tts_${System.currentTimeMillis()}",
                sessionId = currentUtteranceSessionId,
                text = clean,
                type = com.jarvis.assistant.automation.voice.VoiceResponseType.PROGRESS,
                silentMode = false
            )
        }
    }

    private suspend fun tryExecuteDirectOfflineCommand(spokenText: String): Boolean {
        val clean = spokenText.trim()
        if (clean.isEmpty()) return false
        val app = application as? JarvisApp ?: return false
        val ctxSnap = app.conversationContextManager.snapshot()
        val parsed = com.jarvis.assistant.automation.command.CommandParser.parse(
            input = clean,
            isAwaitingConfirmation = app.whatsAppAssistant.hasPendingDraft() ||
                pendingGenericCommand != null ||
                ctxSnap.pendingNotInstalledPrompt != null,
            isAwaitingDisambiguation = app.whatsAppAssistant.isAwaitingDisambiguation() ||
                ctxSnap.pendingDisambiguationCandidates.isNotEmpty(),
            contextManager = app.conversationContextManager
        )
        val cmd = parsed.command ?: return false
        if (parsed.confidence < 0.90f) return false

        val reply: String? = when (cmd) {
            is com.jarvis.assistant.automation.command.JarvisCommand.OpenApp -> {
                when (val outcome = app.highPriorityAppLaunchQueue.enqueueAndAwait(cmd.packageName, rawUserInput = clean)) {
                    is com.jarvis.assistant.automation.intelligence.HighPriorityLaunchOutcome.Launched -> {
                        com.jarvis.assistant.automation.agent.AgentTaskEngine.notifyForegroundAppSwitch(outcome.app.packageName)
                        "Opening ${outcome.app.appName}."
                    }
                    is com.jarvis.assistant.automation.intelligence.HighPriorityLaunchOutcome.DisabledApp -> outcome.promptMessage
                    is com.jarvis.assistant.automation.intelligence.HighPriorityLaunchOutcome.DisambiguationRequired -> outcome.promptMessage
                    is com.jarvis.assistant.automation.intelligence.HighPriorityLaunchOutcome.NotInstalled -> outcome.prompt.promptMessage
                    is com.jarvis.assistant.automation.intelligence.HighPriorityLaunchOutcome.RouteWebsite -> "Opening ${outcome.website.url}."
                    is com.jarvis.assistant.automation.intelligence.HighPriorityLaunchOutcome.Failed -> outcome.reason
                }
            }
            is com.jarvis.assistant.automation.command.JarvisCommand.Flash,
            is com.jarvis.assistant.automation.command.JarvisCommand.Brightness,
            is com.jarvis.assistant.automation.command.JarvisCommand.Volume,
            is com.jarvis.assistant.automation.command.JarvisCommand.OpenSystemSetting,
            is com.jarvis.assistant.automation.command.JarvisCommand.OpenCloneApp,
            is com.jarvis.assistant.automation.command.JarvisCommand.DisambiguationChoice -> {
                app.commandExecutor.execute(cmd)
            }
            else -> null
        }

        if (reply.isNullOrBlank()) return false
        synchronized(currentTurnAssistantText) {
            currentTurnAssistantText.clear()
            currentTurnAssistantText.append(reply)
        }
        _liveAssistantResponse.value = reply
        speakOfflineClauseNatural(reply, notifyComplete = true)
        finalizeTurn()
        return true
    }

    private fun runOfflineVoiceTurn(
        pcmAudioBytes: ByteArray?,
        explicitTextPrompt: String? = null
    ) {
        val bargeInSnap = userSpeechBargeInGeneration.get()
        offlineTurnJob?.cancel()
        offlineTurnJob = serviceScope.launch(Dispatchers.IO) {
            try {
                val app = application as? JarvisApp ?: return@launch
                if (!_isSessionOn.value) return@launch

                com.jarvis.assistant.offline.OfflineBrainRouter.refreshStatus(applicationContext)
                setConversationState(ConversationState.THINKING)

                // 1. Resolve prompt text via zero-beep Whisper PCM STT or direct text
                val spokenText = explicitTextPrompt?.trim().takeIf { !it.isNullOrBlank() }
                    ?: if (pcmAudioBytes != null && pcmAudioBytes.size >= 3200) {
                        if (com.jarvis.assistant.offline.audio.OfflineSttEngine.isReady(applicationContext)) {
                            com.jarvis.assistant.offline.audio.OfflineSttEngine.transcribePcm16(
                                context = applicationContext,
                                pcm16Bytes = pcmAudioBytes,
                                sampleRate = com.jarvis.assistant.audio.AudioRecorder.SAMPLE_RATE
                            )
                        } else {
                            ""
                        }
                    } else {
                        ""
                    }

                if (userSpeechBargeInGeneration.get() != bargeInSnap || !_isSessionOn.value) return@launch

                if (spokenText.isBlank()) {
                    saveAndLogVoiceInputWithClip(
                        transcript = "",
                        source = "offline_stt_unclear",
                        taskName = autonomousTaskGoal,
                        pcmBytesSnapshot = pcmAudioBytes,
                        sessionId = currentUtteranceSessionId
                    )
                    val hint = if (!com.jarvis.assistant.offline.audio.OfflineSttEngine.isReady(applicationContext)) {
                        "অফলাইনে বিনা বিপে বাংলা ও ইংরেজি বুঝতে Offline AI Hub থেকে Whisper ভয়েস প্যাক ডাউনলোড করুন।"
                    } else {
                        "আবার একটু পরিষ্কার করে বলবেন?"
                    }
                    _liveAssistantResponse.value = hint
                    speakOfflineClauseNatural(hint, notifyComplete = true)
                    setConversationState(ConversationState.IDLE)
                    return@launch
                }

                // 2. Instant caption & knowledge graph update (0ms latency)
                synchronized(currentTurnUserText) {
                    currentTurnUserText.clear()
                    currentTurnUserText.append(spokenText)
                }
                _liveUserTranscript.value = spokenText
                saveAndLogVoiceInputWithClip(
                    transcript = spokenText,
                    source = "offline_voice_turn",
                    taskName = autonomousTaskGoal,
                    pcmBytesSnapshot = pcmAudioBytes,
                    sessionId = currentUtteranceSessionId
                )
                com.jarvis.assistant.automation.knowledge.KnowledgeGraphManager.activateForUserQuery(spokenText, force = true)
                com.jarvis.assistant.automation.knowledge.KnowledgeGraphManager.upsertCommandNote(
                    commandText = spokenText,
                    status = com.jarvis.assistant.automation.knowledge.SourceStatus.ACTIVE
                )

                // 3. Zero-latency local fast command check + Video Class Tutor pause if answering on-screen question
                maybePauseMediaForVideoQuestion(spokenText)
                if (com.jarvis.assistant.vision.camera.VisionCameraCoordinator.isCameraOpen.value) {
                    com.jarvis.assistant.vision.camera.VisionCameraCoordinator.applySpokenInstruction(spokenText)
                }
                val teachingHandled = com.jarvis.assistant.teaching.TeachingVoiceCommandRouter
                    .tryHandleLocalCommand(this@JarvisConversationService, spokenText)
                if (teachingHandled != null) {
                    synchronized(currentTurnAssistantText) {
                        currentTurnAssistantText.clear()
                        currentTurnAssistantText.append(teachingHandled)
                    }
                    _liveAssistantResponse.value = teachingHandled
                    speakOfflineClauseNatural(teachingHandled, notifyComplete = true)
                    finalizeTurn()
                    setConversationState(ConversationState.IDLE)
                    return@launch
                }

                // Zero-LLM local command fast-path (OpenApp via MYRA registry + offline device controls)
                if (tryExecuteDirectOfflineCommand(spokenText)) {
                    setConversationState(ConversationState.IDLE)
                    return@launch
                }

                // Check LLM model availability
                val activeAsset = com.jarvis.assistant.offline.llm.OfflineLlmManager.getActiveAsset(applicationContext)
                if (activeAsset == null) {
                    val noModelMsg = "কোনো অফলাইন Gemma বা Qwen মডেল ইনস্টল করা নেই। Offline AI Hub থেকে আপনার ফোনের র‍্যাম অনুযায়ী একটি মডেল নামিয়ে নিন।"
                    synchronized(currentTurnAssistantText) {
                        currentTurnAssistantText.clear()
                        currentTurnAssistantText.append(noModelMsg)
                    }
                    _liveAssistantResponse.value = noModelMsg
                    speakOfflineClauseNatural(noModelMsg, notifyComplete = true)
                    finalizeTurn()
                    setConversationState(ConversationState.IDLE)
                    return@launch
                }

                // 4. Visual context when Screen Share is active
                val screenSnapshot = com.jarvis.assistant.offline.llm.OfflineScreenVisionHelper.captureFastContext(
                    maxImageEdgePx = 576,
                    includeUiTree = true
                )
                val visionImageBytes = if (activeAsset.supportsVision) screenSnapshot.jpegBytes else null

                val isStudyMode = com.jarvis.assistant.teaching.StudyModePolicy.isStudyOrMcqQuery(
                    userPrompt = spokenText,
                    screenText = screenSnapshot.uiSummaryText,
                    surfaceMode = com.jarvis.assistant.teaching.TeachingOverlayCoordinator.surfaceMode.value
                )
                val sendStudyOpener = isStudyMode && !preferences.isSilentExecutionMode

                val systemPrompt = com.jarvis.assistant.offline.llm.OfflineToolBridge.buildOfflineSystemPrompt(
                    userName = preferences.userName,
                    personality = preferences.personality,
                    screenContext = screenSnapshot,
                    isStudyMode = isStudyMode,
                    alreadySpokeOpener = sendStudyOpener
                )

                var roundPrompt = spokenText
                var roundImage = visionImageBytes
                val fullAssistantVisible = StringBuilder()

                // Non-blocking Producer-Consumer TTS sentence queue:
                // LLM generates next sentences while earlier sentences speak concurrently.
                val ttsQueue = kotlinx.coroutines.channels.Channel<Pair<String, Int>>(
                    kotlinx.coroutines.channels.Channel.UNLIMITED
                )
                val sentenceSeq = java.util.concurrent.atomic.AtomicInteger(0)
                val ttsConsumerJob = launch(Dispatchers.IO) {
                    for ((sentence, seq) in ttsQueue) {
                        if (userSpeechBargeInGeneration.get() != bargeInSnap || !_isSessionOn.value) break
                        if (sentence.isBlank() || preferences.isSilentExecutionMode) continue
                        val player = audioPlayer
                        val usedNeural = if (player != null &&
                            com.jarvis.assistant.offline.audio.OfflineNeuralTtsEngine.hasVoiceForText(applicationContext, sentence)
                        ) {
                            vad.markTtsPlayback(true, sentence)
                            com.jarvis.assistant.automation.voice.VoiceResponseManager.markTtsStarted(sentence)
                            requestAudioDuckFocus()
                            com.jarvis.assistant.offline.audio.OfflineNeuralTtsEngine.speakClauseIntoAudioPlayer(
                                context = applicationContext,
                                clause = sentence,
                                audioPlayer = player,
                                notifyComplete = false
                            )
                        } else {
                            false
                        }
                        if (!usedNeural) {
                            com.jarvis.assistant.automation.voice.VoiceResponseManager.enqueueStreamedSentence(
                                taskId = currentAutonomousCentralTaskId ?: "offline_stream_$bargeInSnap",
                                sessionId = currentUtteranceSessionId,
                                sentence = sentence,
                                sequenceIndex = seq,
                                silentMode = false
                            )
                        }
                    }
                }

                try {
                    if (sendStudyOpener) {
                        ttsQueue.trySend("দেখছি।" to sentenceSeq.incrementAndGet())
                    }

                    // 5. Up to 4 multi-step tool-calling rounds + concurrent clause/sentence streaming
                    for (round in 0 until 4) {
                        if (userSpeechBargeInGeneration.get() != bargeInSnap || !_isSessionOn.value) return@launch
                        val roundRaw = StringBuilder()
                        val roundStartMs = System.currentTimeMillis()
                        var loggedOfflineTtft = false
                        val offlineDelayWatchdog = launch {
                            delay(1_800L)
                            if (!loggedOfflineTtft && userSpeechBargeInGeneration.get() == bargeInSnap && _isSessionOn.value) {
                                com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logProcessingStage(
                                    stage = "offline_llm_prefill",
                                    waitReason = "local_model_warmup_or_prefill",
                                    action = "offline_delay_watchdog_1800ms",
                                    durationMs = 1_800L,
                                    modelOrProvider = activeAsset.title,
                                    detail = "Offline model took >1.8s for first token; speaking notice",
                                    verified = true,
                                    taskName = spokenText.take(80)
                                )
                                if (!preferences.isSilentExecutionMode && audioPlayer?.isPlaying() != true) {
                                    com.jarvis.assistant.automation.voice.VoiceResponseManager.enqueue(
                                        taskId = "offline_delay_${bargeInSnap}_$round",
                                        sessionId = currentUtteranceSessionId,
                                        text = "অফলাইন মডেল উত্তর তৈরি করছে, আর কয়েক সেকেন্ড লাগবে।",
                                        type = com.jarvis.assistant.automation.voice.VoiceResponseType.CALM_STATUS,
                                        silentMode = false
                                    )
                                }
                            }
                        }

                        val tokenStream = com.jarvis.assistant.offline.llm.OfflineLlmManager.streamResponse(
                            context = applicationContext,
                            userPrompt = roundPrompt,
                            systemInstruction = systemPrompt,
                            imageJpegBytes = roundImage
                        ).onEach { token ->
                            if (userSpeechBargeInGeneration.get() != bargeInSnap || !_isSessionOn.value) {
                                throw kotlinx.coroutines.CancellationException("Barge-in")
                            }
                            if (!loggedOfflineTtft) {
                                loggedOfflineTtft = true
                                offlineDelayWatchdog.cancel()
                                com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logProcessingStage(
                                    stage = "offline_llm_ttft",
                                    waitReason = "local_gguf_prefill_and_first_token",
                                    action = "offline_first_token",
                                    durationMs = (System.currentTimeMillis() - roundStartMs).coerceAtLeast(1L),
                                    modelOrProvider = activeAsset.title,
                                    detail = "round=$round",
                                    verified = true,
                                    taskName = spokenText.take(80)
                                )
                            }
                            roundRaw.append(token)
                            val visibleNow = (fullAssistantVisible.toString() + " " +
                                com.jarvis.assistant.offline.audio.StreamingClauseChunker.sanitizeForSpeech(roundRaw.toString())).trim()
                            if (visibleNow.isNotEmpty()) {
                                _liveAssistantResponse.value = visibleNow
                            }
                        }
                        val chunkStream = if (isStudyMode) {
                            tokenStream.streamSentencesForTts()
                        } else {
                            tokenStream.streamClausesForTts()
                        }
                        try {
                            chunkStream.collect { sentence ->
                                if (userSpeechBargeInGeneration.get() != bargeInSnap || !_isSessionOn.value) {
                                    throw kotlinx.coroutines.CancellationException("Barge-in")
                                }
                                val cleanTrim = sentence.trim()
                                if (cleanTrim.isNotBlank() && !preferences.isSilentExecutionMode) {
                                    val normalizedNoPunct = cleanTrim.trimEnd('।', '.', '!', '?', ' ')
                                    if (sendStudyOpener && round == 0 && sentenceSeq.get() == 1 && normalizedNoPunct == "দেখছি") {
                                        // Opener was already dispatched to TTS queue for 0ms latency
                                    } else {
                                        ttsQueue.trySend(cleanTrim to sentenceSeq.incrementAndGet())
                                    }
                                }
                            }
                        } finally {
                            offlineDelayWatchdog.cancel()
                        }

                        val cleanVisibleRound = com.jarvis.assistant.offline.llm.OfflineToolBridge.stripToolTags(roundRaw.toString())
                        if (cleanVisibleRound.isNotBlank()) {
                            if (fullAssistantVisible.isNotEmpty()) fullAssistantVisible.append(' ')
                            fullAssistantVisible.append(cleanVisibleRound)
                            _liveAssistantResponse.value = fullAssistantVisible.toString()
                        }

                        val toolCalls = com.jarvis.assistant.offline.llm.OfflineToolBridge.extractToolCalls(roundRaw.toString())
                        if (toolCalls.isEmpty()) break

                        val toolFeedback = StringBuilder()
                        for (tc in toolCalls) {
                            val toolResult = executeOfflineToolAndAwait(tc.name, tc.args)
                            toolFeedback.append("Tool '${tc.name}' result: $toolResult\n")
                        }
                        roundImage = null
                        roundPrompt = "Original user request: $spokenText\nTool execution results:\n$toolFeedback\nRespond naturally to confirm completion or call next needed tool."
                    }

                    ttsQueue.close()
                    ttsConsumerJob.join()
                } finally {
                    ttsQueue.close()
                    if (ttsConsumerJob.isActive) {
                        ttsConsumerJob.cancel()
                    }
                }

                val finalReply = fullAssistantVisible.toString().trim()
                if (finalReply.isNotBlank()) {
                    synchronized(currentTurnAssistantText) {
                        currentTurnAssistantText.clear()
                        currentTurnAssistantText.append(finalReply)
                    }
                }
                audioPlayer?.notifyTurnComplete()
                finalizeTurn()
                if (_isSessionOn.value &&
                    audioPlayer?.isPlaying() != true &&
                    !com.jarvis.assistant.automation.voice.VoiceResponseManager.isTtsSpeaking.value &&
                    activeTtsQueueDepth.get() <= 0
                ) {
                    maybeResumeClassMediaAfterSpeech()
                    setConversationState(ConversationState.IDLE)
                }
            } catch (_: kotlinx.coroutines.CancellationException) {
                Log.i("JarvisService", "Offline voice turn cancelled")
            } catch (e: Exception) {
                Log.e("JarvisService", "Offline voice turn failed: ${e.message}", e)
                val errMsg = "অফলাইন মডেলে উত্তর তৈরিতে সমস্যা হয়েছে: ${e.message ?: "ত্রুটি"}"
                _liveAssistantResponse.value = errMsg
                speakOfflineClauseNatural(errMsg, notifyComplete = true)
                setConversationState(ConversationState.IDLE)
            }
        }
    }

    private fun isStopCommand(text: String): Boolean {
        val clean = text.lowercase(Locale.ROOT).trim()
        if (com.jarvis.assistant.automation.command.CommandParser.isStopAutomationPhrase(clean)) {
            return true
        }
        val patterns = listOf(
            "stop", "ruk jao", "ruko", "cancel", "abort", "pause",
            "bas karo", "thahar", "hold on", "ruk ja", "band karo",
            "বাদ দাও", "বন্ধ করো", "থামাও", "অটোমেশন বন্ধ", "কাজ বন্ধ"
        )
        val matched = patterns.firstOrNull { containsPhrase(clean, it) || (it.any { ch -> ch.code > 127 } && clean.contains(it)) }
            ?: return false
        if (matched.any { it.code > 127 }) {
            return true
        }
        val matchIndex = Regex("\\b${Regex.escape(matched)}\\b").find(clean)?.range?.first ?: return false
        val precedingWords = clean.take(matchIndex).trim().split(Regex("\\s+")).takeLast(3)
        if (precedingWords.any { it in setOf("not", "dont", "don't", "never", "without", "mat", "nahi") }) {
            return false
        }
        return true
    }

    private fun isExplicitPauseOnlyPhrase(text: String): Boolean {
        val clean = text.lowercase(Locale.ROOT).trim()
        if (clean.isEmpty()) return false
        val pausePhrases = listOf(
            "wait", "hold on", "pause", "pause automation", "pause task",
            "ruko", "thamo", "ek minute", "দাঁড়াও", "থামো", "অপেক্ষা করো"
        )
        return pausePhrases.any { containsPhrase(clean, it) || (it.any { ch -> ch.code > 127 } && clean.contains(it)) }
    }

    /**
     * Processes all queued tool calls after speaker verification completes.
     * If [verified] is true, each queued tool call is executed via handleToolCallExecution.
     * If [verified] is false, each queued tool call gets an "access denied" error response.
     */
    private fun processPendingToolCalls(verified: Boolean) {
        var pending = pendingToolCalls.poll()
        while (pending != null) {
            val tc = pending
            if (verified) {
                Log.i("JarvisService", "EXECUTING queued tool call '${tc.name}' (callId=${tc.callId}): Owner verified.")
                handleToolCallExecution(tc.callId, tc.name, tc.args)
            } else {
                Log.w("JarvisService", "REJECTED queued tool call '${tc.name}' (callId=${tc.callId}): Speaker is NOT verified owner.")
                liveWebSocket?.sendToolResponse(tc.callId, tc.name, JSONObject().put("error", "Access denied: Voice does not match owner."))
            }
            pending = pendingToolCalls.poll()
        }
    }

    private fun checkAndExecuteCommand(userSpeech: String) {
        val cleanSpeech = userSpeech.trim()
        if (cleanSpeech.isBlank()) return

        val lowerSpeech = cleanSpeech.lowercase(Locale.ROOT)
        val isExplicitResumeRequest = listOf(
            "resume previous task", "continue previous task", "resume paused task",
            "আগের কাজটা চালু করো", "আগের কাজ শুরু করো", "থামানো কাজটা চালাও", "আগের কাজটা করো"
        ).any { lowerSpeech.contains(it) }
        if (isExplicitResumeRequest &&
            com.jarvis.assistant.automation.agent.AgentTaskEngine.hasPausedTasks() &&
            com.jarvis.assistant.automation.agent.AgentTaskEngine.canAutoResumePausedTask(explicitUserResume = true)
        ) {
            lastHandledCommandText = cleanSpeech
            resumeNextPausedTaskFromStack("Explicit user resume command", explicitUserResume = true)
            announce("ঠিক আছে, আগের থামানো কাজটি আবার শুরু করছি।")
            return
        }

        if (com.jarvis.assistant.automation.command.CommandParser.isStopAutomationPhrase(cleanSpeech) ||
            isStopCommand(cleanSpeech) ||
            lowerSpeech.matches(Regex(".*\\b(stop|cancel task|cancel automation|bas karo|ruk jao)\\b.*"))
        ) {
            val wasTeaching = com.jarvis.assistant.teaching.TeachingOverlayCoordinator.quizEngine.state.value !is
                com.jarvis.assistant.teaching.QuizState.Idle ||
                com.jarvis.assistant.teaching.TeachingOverlayCoordinator.audioSyncEngine.syncState.value.isPlaying
            if (wasTeaching) {
                com.jarvis.assistant.teaching.TeachingOverlayCoordinator.stopAllWork()
            }
            val clearAll = listOf("stop all", "stop everything", "সব বন্ধ", "সব কাজ বন্ধ").any { lowerSpeech.contains(it) }
            cancelCurrentTaskAndResumeStackIfAny(clearAll = clearAll)
            lastHandledCommandText = cleanSpeech
            announce(
                when {
                    wasTeaching -> "টিচিং ও কুইজ বন্ধ করা হয়েছে।"
                    else -> "কাজটি থামিয়েছি। প্রয়োজনে বলুন, আগের কাজ আবার শুরু করব।"
                }
            )
            return
        }
        if (hasExecutedCommandInCurrentTurn || cleanSpeech == lastHandledCommandText) return

        if (preferences.isOwnerVoiceEnabled && preferences.hasOwnerVoiceProfile() && !isCurrentTurnOwnerVoiceVerified) {
            Log.w("JarvisService", "BLOCKED local command execution: Speaker is not verified owner! ('$cleanSpeech')")
            return
        }

        Log.d("JarvisService", "checkAndExecuteCommand: '$cleanSpeech'")

        val enableStepVoice = listOf(
            "প্রতিটি ধাপ বলে কাজ", "প্রত্যেকটা স্টেপের স্ট্যাটাস", "প্রত্যেকটা ধাপের স্ট্যাটাস",
            "প্রতিটি স্টেপের স্ট্যাটাস", "step by step status", "narrate every step"
        ).any { lowerSpeech.contains(it) }
        val disableStepVoice = listOf(
            "স্টেপ স্ট্যাটাস বন্ধ", "ধাপের স্ট্যাটাস বন্ধ", "stop step status", "disable step narration"
        ).any { lowerSpeech.contains(it) }
        if (enableStepVoice && !disableStepVoice) {
            preferences.isStepByStepStatusEnabled = true
            lastHandledCommandText = cleanSpeech
            hasExecutedCommandInCurrentTurn = true
            announce("ঠিক আছে স্যার, এখন থেকে আমার নিজস্ব ভয়েসে প্রতিটি ধাপের স্ট্যাটাস দিয়ে কাজ করবো।")
            return
        }
        if (disableStepVoice) {
            preferences.isStepByStepStatusEnabled = false
            lastHandledCommandText = cleanSpeech
            hasExecutedCommandInCurrentTurn = true
            announce("ঠিক আছে স্যার, প্রতিটি ধাপের স্ট্যাটাস বলা বন্ধ করেছি।")
            return
        }

        val teachingHandledBn = com.jarvis.assistant.teaching.TeachingVoiceCommandRouter
            .tryHandleLocalCommand(this, cleanSpeech)
        if (teachingHandledBn != null) {
            lastHandledCommandText = cleanSpeech
            Log.i("JarvisService", "USER TEXT → 0-latency teaching/vision command: $teachingHandledBn")
            announce(teachingHandledBn)
            return
        }

        val app = application as? JarvisApp ?: return
        val ctxSnap = app.conversationContextManager.snapshot()
        val isAwaitingConfirm = app.whatsAppAssistant.hasPendingDraft() ||
            pendingGenericCommand != null ||
            ctxSnap.pendingNotInstalledPrompt != null
        val isAwaitingDisambig = app.whatsAppAssistant.isAwaitingDisambiguation() ||
            ctxSnap.pendingDisambiguationCandidates.isNotEmpty()

        val parsed = com.jarvis.assistant.automation.command.CommandParser.parse(
            input = cleanSpeech,
            isAwaitingConfirmation = isAwaitingConfirm,
            isAwaitingDisambiguation = isAwaitingDisambig,
            contextManager = app.conversationContextManager
        )

        val cmd = parsed.command

        // A generic pending confirmation (e.g. an unclear "play X" request) takes
        // priority over a WhatsApp draft confirmation if somehow both are pending.
        if (cmd is com.jarvis.assistant.automation.command.JarvisCommand.ConfirmAction && pendingGenericCommand != null) {
            lastHandledCommandText = cleanSpeech
            val genericCmd = pendingGenericCommand
            pendingGenericCommand = null
            if (cmd.confirmed && genericCmd != null) {
                Log.i("JarvisService", "User confirmed pending command: $genericCmd")
                executeDetectedCommand(genericCmd, cleanSpeech)
            } else {
                Log.i("JarvisService", "User cancelled pending command: $genericCmd")
                announce("Okay, I won't do that.")
            }
            return
        }

        if (cmd != null && parsed.confidence >= 0.90f) {
            // Do NOT hijack a multi-step command (e.g. "Settings khole Dark mode on koro") into a
            // standalone 1-step OpenApp/OpenWebUrls fallback that marks the task 100% done after Step 1!
            val isLaunchOnlyCmd = cmd is com.jarvis.assistant.automation.command.JarvisCommand.OpenApp ||
                cmd is com.jarvis.assistant.automation.command.JarvisCommand.OpenCloneApp ||
                cmd is com.jarvis.assistant.automation.command.JarvisCommand.OpenWebUrls ||
                cmd is com.jarvis.assistant.automation.command.JarvisCommand.SearchWeb
            if (isLaunchOnlyCmd && hasFollowUpWorkInGoal(cleanSpeech) && liveWebSocket?.isSessionReady() == true) {
                Log.i("JarvisService", "Deferring multi-step command '$cleanSpeech' ($cmd) to autonomous loop instead of single-step local hijack")
                return
            }
            // If the requested video/song is too vague or could easily be a mis-hearing
            // (e.g. Jarvis only caught one short/filler word), confirm with the user
            // instead of guessing and playing the wrong thing.
            if (cmd is com.jarvis.assistant.automation.command.JarvisCommand.PlayYouTube &&
                com.jarvis.assistant.automation.command.CommandParser.isAmbiguousPlayQuery(cmd.query)
            ) {
                lastHandledCommandText = cleanSpeech
                pendingGenericCommand = cmd
                Log.i("JarvisService", "Ambiguous YouTube query '${cmd.query}', asking for confirmation before playing")
                announce("Did you want me to play \"${cmd.query}\" on YouTube? Say yes to confirm, or tell me the name again.")
                return
            }

            lastHandledCommandText = cleanSpeech
            Log.i("JarvisService", "USER TEXT → Detected command [${parsed.matchedPattern}] confidence=${parsed.confidence}: $cmd")
            executeDetectedCommand(cmd, cleanSpeech)
        } else {
            Log.d("JarvisService", "No command match from user text (confidence=${parsed.confidence})")
        }
    }

    /**
     * Speaks a short message locally via TTS and also surfaces it in the chat/event UI,
     * used for quick confirmations/cancellations that don't need a full Gemini round-trip.
     */
    private fun announce(message: String) {
        val activeTaskId = com.jarvis.assistant.automation.state.CentralTaskStateManager.activeTask.value?.taskId
            ?: "announce_${System.currentTimeMillis()}"
        com.jarvis.assistant.automation.voice.VoiceResponseManager.enqueue(
            taskId = activeTaskId,
            sessionId = currentUtteranceSessionId,
            text = message,
            type = com.jarvis.assistant.automation.voice.VoiceResponseType.PROGRESS,
            silentMode = preferences.isSilentExecutionMode
        )
    }

    /**
     * Dual-Path Execution Engine:
     * When user speech parsing doesn't trigger a command due to background noise or slight transcription variances,
     * Gemini Live's natural language comprehension reliably recognizes the user's intent and speaks the standardized
     * action phrase (e.g., "Opening vercel.com in browser", "Searching for techno gamers on google", "Playing Tadipaar on YouTube",
     * "Sending WhatsApp message to Rahul: hello", "Calling Mom").
     *
     * This handler parses those standardized phrases and executes them immediately.
     * Guarded by [hasExecutedCommandInCurrentTurn] to prevent duplicate execution in the same turn.
     */
    private fun checkAssistantTextForCommands(assistantText: String) {
        if (hasExecutedCommandInCurrentTurn || (System.currentTimeMillis() - lastCommandExecutionTime < 3500L)) return
        val rawClean = assistantText.trim()
        val clean = rawClean.lowercase(java.util.Locale.ROOT).trimEnd('.', '!', '?', ',', ' ')
        if (clean.isBlank() || clean == lastHandledAssistantCommand) return

        var command: com.jarvis.assistant.automation.command.JarvisCommand? = null
        var matchSource = ""

        // --- 1. Flashlight ---
        val app = application as? JarvisApp
        val isHardwareTorchOn = app?.phoneControlManager?.isTorchOn ?: false
        if ((clean.contains("turning on") || clean.contains("turned on") || clean.contains("torch on") || clean.contains("flash on") || ((clean.contains("already on") || clean.contains("already turned on")) && !isHardwareTorchOn)) && (clean.contains("flash") || clean.contains("torch") || clean.contains("it"))) {
            command = com.jarvis.assistant.automation.command.JarvisCommand.Flash(true)
            matchSource = "ASSISTANT_FLASH_ON"
        } else if ((clean.contains("turning off") || clean.contains("turned off") || clean.contains("torch off") || clean.contains("flash off") || ((clean.contains("already off") || clean.contains("already turned off")) && isHardwareTorchOn)) && (clean.contains("flash") || clean.contains("torch") || clean.contains("it"))) {
            command = com.jarvis.assistant.automation.command.JarvisCommand.Flash(false)
            matchSource = "ASSISTANT_FLASH_OFF"
        }

        // --- 2. Brightness ---
        else if (clean.startsWith("setting brightness") || clean.startsWith("adjusting brightness") || clean.startsWith("increasing brightness") || clean.startsWith("decreasing brightness")) {
            val numMatch = Regex("(\\d{1,3})\\s*(?:%|percent)?\\b").find(clean)
            if (numMatch != null) {
                val level = numMatch.groupValues[1].toIntOrNull() ?: 50
                command = com.jarvis.assistant.automation.command.JarvisCommand.Brightness(level)
                matchSource = "ASSISTANT_BRIGHTNESS_SET"
            } else if (clean.contains("increas")) {
                command = com.jarvis.assistant.automation.command.JarvisCommand.Brightness(0, isRelative = true, delta = 20)
                matchSource = "ASSISTANT_BRIGHTNESS_UP"
            } else if (clean.contains("decreas")) {
                command = com.jarvis.assistant.automation.command.JarvisCommand.Brightness(0, isRelative = true, delta = -20)
                matchSource = "ASSISTANT_BRIGHTNESS_DOWN"
            }
        }

        // --- 3. Volume ---
        else if (clean.startsWith("setting volume") || clean.startsWith("adjusting volume") || clean.startsWith("increasing volume") || clean.startsWith("decreasing volume") || clean.startsWith("muting")) {
            val numMatch = Regex("(\\d{1,3})\\s*(?:%|percent)?\\b").find(clean)
            if (numMatch != null) {
                val level = numMatch.groupValues[1].toIntOrNull() ?: 50
                command = com.jarvis.assistant.automation.command.JarvisCommand.Volume(level)
                matchSource = "ASSISTANT_VOLUME_SET"
            } else if (clean.contains("increas")) {
                command = com.jarvis.assistant.automation.command.JarvisCommand.Volume(0, isRelative = true, delta = 1)
                matchSource = "ASSISTANT_VOLUME_UP"
            } else if (clean.contains("decreas")) {
                command = com.jarvis.assistant.automation.command.JarvisCommand.Volume(0, isRelative = true, delta = -1)
                matchSource = "ASSISTANT_VOLUME_DOWN"
            } else if (clean.contains("mut")) {
                command = com.jarvis.assistant.automation.command.JarvisCommand.Volume(0)
                matchSource = "ASSISTANT_VOLUME_MUTE"
            }
        }

        // --- 4. Web Search: "Searching for [topic] on Google", "Searching google for [topic]" ---
        else if (clean.startsWith("searching for ") || clean.startsWith("searching google for ")) {
            val searchMatch = Regex("^(?:searching\\s+for\\s+|searching\\s+google\\s+for\\s+)(.+?)(?:\\s+(?:on\\s+google|in\\s+browser))?$").find(clean)
            if (searchMatch != null) {
                val query = searchMatch.groupValues[1].trim()
                if (query.isNotBlank() && query.length > 1) {
                    command = com.jarvis.assistant.automation.command.JarvisCommand.SearchWeb(query)
                    matchSource = "ASSISTANT_WEB_SEARCH"
                }
            }
        }

        // --- 5. YouTube Play: "Playing [song] on YouTube", "Playing your favorite song, [song], on YouTube" ---
        else if (clean.startsWith("playing ")) {
            val ytMatch = Regex("^(?:playing\\s+(?:your\\s+favou?rite\\s+song,\\s+)?)(.+?)(?:\\s*,?\\s*on\\s+youtube)?$").find(clean)
            if (ytMatch != null) {
                val song = ytMatch.groupValues[1].trim().trimEnd(',', '!')
                if (song.isNotBlank()) {
                    val finalSong = if (song.equals("music", ignoreCase = true) || song.equals("video", ignoreCase = true) ||
                        song.equals("a video", ignoreCase = true) || song.equals("a song", ignoreCase = true)) {
                        (application as? JarvisApp)?.memoryManager?.resolveSongQuery("my favorite song") ?: "my favorite song"
                    } else {
                        song
                    }
                    command = com.jarvis.assistant.automation.command.JarvisCommand.PlayYouTube(finalSong)
                    matchSource = "ASSISTANT_YOUTUBE_PLAY"
                }
            }
        }

        // --- 5b. YouTube Subscribe: "Subscribing to this channel!" ---
        else if (clean.startsWith("subscribing")) {
            command = com.jarvis.assistant.automation.command.JarvisCommand.SubscribeChannel
            matchSource = "ASSISTANT_YOUTUBE_SUBSCRIBE"
        }

        // --- 5c. YouTube Fullscreen: "Switching to full screen!" ---
        else if (clean.contains("full screen") || clean.contains("fullscreen")) {
            command = com.jarvis.assistant.automation.command.JarvisCommand.ToggleFullscreen
            matchSource = "ASSISTANT_YOUTUBE_FULLSCREEN"
        }

        // --- 5d. WhatsApp Delete: "Deleting the last message for everyone!" / "Deleting the last message!" ---
        else if (clean.startsWith("deleting")) {
            val forEveryone = clean.contains("everyone")
            val contactMatch = Regex("(?:to|for|from)\\s+([a-zA-Z0-9\\s]+?)(?:\\s+(?:for|from)\\s+everyone)?$").find(clean)
            val contact = contactMatch?.groupValues?.getOrNull(1)?.trim()
                ?.takeIf { it.isNotBlank() && it != "everyone" && it != "me" }
            command = com.jarvis.assistant.automation.command.JarvisCommand.WhatsAppDeleteMessage(contact, forEveryone)
            matchSource = "ASSISTANT_WHATSAPP_DELETE"
        }

        // --- 6. WhatsApp Message: "Sending WhatsApp message to [Contact]: [Message]" ---
        else if (clean.startsWith("sending whatsapp message to ") || clean.startsWith("sending message to ")) {
            val waMatch = Regex("^(?:sending\\s+whatsapp\\s+message\\s+to\\s+|sending\\s+message\\s+to\\s+)([a-zA-Z0-9\\s]+?):\\s*(.+)$", RegexOption.IGNORE_CASE).find(rawClean)
            if (waMatch != null) {
                val contact = waMatch.groupValues[1].trim()
                val message = waMatch.groupValues[2].trim()
                if (contact.isNotBlank() && message.isNotBlank()) {
                    command = com.jarvis.assistant.automation.command.JarvisCommand.WhatsAppMessage(contact, message)
                    matchSource = "ASSISTANT_WHATSAPP_SEND"
                }
            }
        }

        // --- 7. Website Navigation: "Opening [url] in browser", "Opening website [url]" ---
        else if (clean.startsWith("opening ") && (clean.contains("in browser") || clean.contains("in chrome") || clean.contains("website") || clean.contains(".com") || clean.contains(".org") || clean.contains(".dev") || clean.contains(".in") || clean.contains(".net") || clean.contains(".io"))) {
            val urlMatch = Regex("^(?:opening\\s+website\\s+|opening\\s+)(.+?)(?:\\s+in\\s+browser|\\s+in\\s+chrome|\\s+website)?$").find(clean)
            if (urlMatch != null) {
                val target = urlMatch.groupValues[1].trim()
                val normalizedUrl = com.jarvis.assistant.automation.phone.DomainNormalizer.normalizeToUrl(target)
                command = com.jarvis.assistant.automation.command.JarvisCommand.OpenWebUrls(listOf(normalizedUrl))
                matchSource = "ASSISTANT_OPEN_WEBSITE"
            }
        }

        // --- 8. Phone / WhatsApp Call: "Calling [Contact]", "Calling [Contact] on WhatsApp" ---
        else if (clean.startsWith("calling ")) {
            val callMatch = Regex("^calling\\s+([a-zA-Z0-9\\s+]+?)(?:\\s+on\\s+whatsapp)?$").find(clean)
            if (callMatch != null) {
                val target = callMatch.groupValues[1].trim()
                if (target.isNotBlank() && target.length >= 2 && !listOf("it", "that", "you", "someone").contains(target)) {
                    command = if (clean.contains("whatsapp")) {
                        com.jarvis.assistant.automation.command.JarvisCommand.WhatsAppCall(target, video = false)
                    } else {
                        com.jarvis.assistant.automation.command.JarvisCommand.PhoneCall(target)
                    }
                    matchSource = "ASSISTANT_CALL"
                }
            }
        }

        // --- 9. App Launch: "Opening [App Name]" (fallback if not a website) ---
        else if (clean.startsWith("opening ")) {
            val appMatch = Regex("^opening\\s+([a-zA-Z0-9\\s]+?)(?:\\s+app)?$").find(clean)
            if (appMatch != null) {
                val app = appMatch.groupValues[1].trim()
                if (app.isNotBlank() && !listOf("website", "tab", "browser", "chrome").contains(app)) {
                    command = com.jarvis.assistant.automation.command.JarvisCommand.OpenApp(app)
                    matchSource = "ASSISTANT_OPEN_APP"
                }
            }
        }

        // --- 10. Background Transition: "Going to the background", "I am going to the background" ---
        else if (clean.contains("going to the background") || clean.contains("going in the background") || clean.contains("going to background")) {
            command = com.jarvis.assistant.automation.command.JarvisCommand.GoToBackground
            matchSource = "ASSISTANT_BACKGROUND"
        }

        if (command != null) {
            lastHandledAssistantCommand = clean
            Log.i("JarvisService", "ASSISTANT TEXT → Detected hardware command [$matchSource]: $command")
            executeDetectedCommand(command, "assistant: $clean")
        }
    }

    private fun executeDetectedCommand(command: com.jarvis.assistant.automation.command.JarvisCommand, source: String) {
        if (command is com.jarvis.assistant.automation.command.JarvisCommand.GoToBackground) {
            minimizeToHomeScreen()
            enterStandby(announce = false)
            return
        }
        val tentativeTaskId = com.jarvis.assistant.automation.state.CentralTaskStateManager.newTaskId("voice")
        val dedup = commandDeduplicator.checkAndRecord(
            rawCommand = source.removePrefix("assistant:").trim(),
            taskId = tentativeTaskId,
            explicitIntent = command::class.simpleName
        )
        if (dedup.isDuplicate) {
            Log.i("JarvisService", "Suppressed duplicate detected command ($source): ${dedup.reason}")
            return
        }
        hasExecutedCommandInCurrentTurn = true
        hasExecutedActionToolInCurrentTurn = true
        lastCommandExecutionTime = System.currentTimeMillis()
        suppressAudioUntilTurnComplete = false
        if (command is com.jarvis.assistant.automation.command.JarvisCommand.PlayYouTube) {
            audioPlayer?.flush()
        }
        val app = application as? JarvisApp ?: return

        if (command is com.jarvis.assistant.automation.command.JarvisCommand.OpenApp) {
            transitionToAcknowledgingAndScheduleThinking("Opening ${command.packageName}…")
            serviceScope.launch(Dispatchers.Default) {
                try {
                    when (val outcome = app.highPriorityAppLaunchQueue.enqueueAndAwait(command.packageName, rawUserInput = source)) {
                        is com.jarvis.assistant.automation.intelligence.HighPriorityLaunchOutcome.Launched -> {
                            com.jarvis.assistant.automation.agent.AgentTaskEngine.notifyForegroundAppSwitch(outcome.app.packageName)
                            app.memoryManager.addShortTermTurn(source, "Opening ${outcome.app.appName}.")
                        }
                        else -> {
                            val fallback = app.commandExecutor.execute(command)
                            app.memoryManager.addShortTermTurn(source, fallback)
                        }
                    }
                } catch (e: Exception) {
                    Log.e("JarvisService", "Urgent OpenApp execution FAILED: ${e.message}", e)
                }
            }
            return
        }

        serviceScope.launch(Dispatchers.Default) {
            try {
                val result = app.commandExecutor.execute(command)
                Log.i("JarvisService", "Command executed successfully: $result (source: $source)")
                app.memoryManager.addShortTermTurn(source, result)
            } catch (e: Exception) {
                Log.e("JarvisService", "Command execution FAILED: ${e.message}", e)
            }
        }
    }

    private fun finalizeTurn() {
        userTranscriptPersistJob?.cancel()
        userTranscriptPersistJob = null
        val rawReply = currentTurnAssistantText.toString().trim()
        val replyNormalized = rawReply.replace(Regex("\\s+"), " ")
        val rawQuery = currentTurnUserText.toString().trim()
        val queryNormalized = rawQuery.replace(Regex("\\s+"), " ")
        val app = application as? JarvisApp
        val sessionIdSnapshot = currentUtteranceSessionId
        val turnSourceSnapshot = currentTurnSource

        if (queryNormalized.isNotEmpty() && app != null) {
            serviceScope.launch(Dispatchers.IO) {
                try { app.memoryManager.learnPreferencesFromConversation(rawQuery) } catch (_: Exception) {}
            }
        }

        if ((rawQuery.isNotEmpty() || rawReply.isNotEmpty()) && app != null) {
            val isOwnerCheckPassed = !preferences.isOwnerVoiceEnabled || !preferences.hasOwnerVoiceProfile() || isCurrentTurnOwnerVoiceVerified
            if (isOwnerCheckPassed) {
                persistVoiceTurnAsync(
                    userText = rawQuery,
                    jarvisText = rawReply,
                    source = turnSourceSnapshot,
                    sessionId = sessionIdSnapshot
                )
                serviceScope.launch(Dispatchers.IO) {
                    try {
                        app.memoryManager.addShortTermTurn(
                            userText = rawQuery.ifEmpty { "Spoken user query" },
                            jarvisText = rawReply.ifEmpty { "[Tool / voice turn]" }
                        )
                    } catch (_: Exception) {}
                }
            }
        }
        currentVoiceTurnId = null
        currentTurnSource = com.jarvis.assistant.data.model.ChatTurn.SOURCE_VOICE
        if (queryNormalized.isNotEmpty()) {
            com.jarvis.assistant.automation.knowledge.KnowledgeGraphManager.upsertCommandNote(
                commandText = queryNormalized,
                status = com.jarvis.assistant.automation.knowledge.SourceStatus.DONE,
                summarySubtitle = replyNormalized.ifEmpty { null }
            )
            lastRecentUserUtterance = queryNormalized
            lastRecentUserUtteranceTimeMs = System.currentTimeMillis()
        }
        currentTurnAssistantText.clear()
        currentTurnUserText.clear()
        _liveUserTranscript.value = ""
        _liveAssistantResponse.value = ""
        hasSpeechInCurrentUtterance = false
        hasSignalledUtteranceEnd = false
        consecutiveVoicedFrames = 0
        totalVoicedFramesInCurrentUtterance = 0
        hasExecutedCommandInCurrentTurn = false
        hasExecutedActionToolInCurrentTurn = false
        lastHandledCommandText = ""
        lastHandledAssistantCommand = ""
        val prefs = (application as? JarvisApp)?.preferences
        val externalMedia = isExternalMediaPlayingNow()
        val isLeaseActive = !externalMedia && (System.currentTimeMillis() - lastOwnerVerifiedTimestamp) < 30_000L
        isCurrentTurnOwnerVoiceVerified = prefs == null || !prefs.isOwnerVoiceEnabled || !prefs.hasOwnerVoiceProfile() || isLeaseActive
        pendingToolCalls.clear()
        synchronized(currentUtteranceAudioStream) { currentUtteranceAudioStream.reset() }
        com.jarvis.assistant.automation.knowledge.KnowledgeGraphManager.onTurnFinished()
        val autoNote = com.jarvis.assistant.automation.knowledge.KnowledgeGraphManager.recordAutoGeneratedTurnNote(
            userText = queryNormalized,
            assistantText = replyNormalized
        )
        if (replyNormalized.isNotEmpty() || queryNormalized.length >= 6) {
            app?.memoryManager?.captureContextualNoteFromTurn(queryNormalized, replyNormalized)
        }
        if (autoNote != null) {
            serviceScope.launch {
                delay(3_400L)
                com.jarvis.assistant.automation.knowledge.KnowledgeGraphManager.onTurnFinished()
            }
        }
    }

    private data class ToolKnowledgeMeta(
        val id: String,
        val type: com.jarvis.assistant.automation.knowledge.SourceType,
        val title: String,
        val subtitle: String,
        val isSearch: Boolean,
        val iconKey: String,
        val iconDataUri: String = "",
        val domain: String = ""
    )

    private fun describeToolForKnowledgeGraph(name: String, args: JSONObject): ToolKnowledgeMeta {
        val query = args.optString("query", "").trim()
        val appName = args.optString("app_name", "").trim()
        val topic = args.optString("topic", "").trim()
        val recipient = args.optString("recipient_name", "").ifBlank { args.optString("contact_name", "") }.trim()
        val combined = "$name $appName $query $topic".lowercase(Locale.ROOT)
        val appIcon = when {
            combined.contains("youtube") -> "youtube"
            combined.contains("messenger") -> "messenger"
            combined.contains("instagram") -> "instagram"
            combined.contains("whatsapp") -> "whatsapp"
            combined.contains("spotify") || combined.contains("music") -> "spotify"
            combined.contains("github") -> "github"
            combined.contains("wikipedia") -> "wikipedia"
            combined.contains("reddit") -> "reddit"
            combined.contains("weather") -> "weather"
            combined.contains("gmail") || combined.contains("mail") -> "mail"
            combined.contains("calendar") || combined.contains("alarm") || combined.contains("clock") -> "calendar"
            combined.contains("phone") || combined.contains("call") || combined.contains("contact") -> "phone"
            combined.contains("maps") -> "maps"
            combined.contains("chrome") || combined.contains("browser") || combined.contains("search") -> "web"
            else -> "tool"
        }
        return when (name) {
            "builtin_chrome_search", "search_in_chrome", "open_website" -> {
                val urlCandidate = args.optJSONArray("urls")?.optString(0).orEmpty().ifBlank { query }
                val target = query.ifBlank { urlCandidate }.ifBlank { "Web query" }
                val extractedDomain = com.jarvis.assistant.automation.knowledge.AppIconUriCache.extractDomain(urlCandidate)
                    .ifBlank { if (target.contains('.')) com.jarvis.assistant.automation.knowledge.AppIconUriCache.extractDomain(target) else "google.com" }
                val siteIcon = com.jarvis.assistant.automation.knowledge.AppIconUriCache.resolveWebsiteIconKey(urlCandidate, extractedDomain)
                val friendlyTitle = if (extractedDomain.isNotBlank() && extractedDomain != "google.com") {
                    extractedDomain.substringBefore('.').replaceFirstChar { it.uppercase() }
                } else {
                    "Web Search"
                }
                val cachedFavicon = com.jarvis.assistant.automation.knowledge.AppIconUriCache.getCachedWebsiteFaviconUri(extractedDomain)
                ToolKnowledgeMeta(
                    id = "web:${target.lowercase(Locale.ROOT).take(40)}",
                    type = com.jarvis.assistant.automation.knowledge.SourceType.WEB_SEARCH,
                    title = friendlyTitle,
                    subtitle = target.take(54),
                    isSearch = true,
                    iconKey = siteIcon,
                    iconDataUri = cachedFavicon,
                    domain = extractedDomain
                )
            }
            "create_motion_video", "fix_video_error" -> ToolKnowledgeMeta(
                id = "asset:motion_video:${topic.lowercase(Locale.ROOT).take(30)}",
                type = com.jarvis.assistant.automation.knowledge.SourceType.GENERATED_ASSET,
                title = "Motion Studio",
                subtitle = topic.ifBlank { "Autonomous Video" }.take(54),
                isSearch = false,
                iconKey = "video"
            )
            "create_website_and_marketing" -> ToolKnowledgeMeta(
                id = "asset:website:${topic.lowercase(Locale.ROOT).take(30)}",
                type = com.jarvis.assistant.automation.knowledge.SourceType.GENERATED_ASSET,
                title = "Web Studio",
                subtitle = topic.ifBlank { "Website Studio" }.take(54),
                isSearch = false,
                iconKey = "web"
            )
            "open_app", "uninstall_app", "download_and_install_apk" -> {
                val resolvedPkg = appName.takeIf { it.isNotBlank() }?.let {
                    com.jarvis.assistant.util.AppLauncher.resolvePackageForApp(this, it)?.packageName
                }
                val iconUri = com.jarvis.assistant.automation.knowledge.AppIconUriCache.getAppIconDataUri(this, resolvedPkg)
                ToolKnowledgeMeta(
                    id = "tool:app:${appName.ifBlank { name }.lowercase(Locale.ROOT).take(30)}",
                    type = com.jarvis.assistant.automation.knowledge.SourceType.CONNECTED_TOOL,
                    title = appName.ifBlank { "App Bridge" }.take(28),
                    subtitle = when (name) {
                        "uninstall_app" -> "Uninstalling app"
                        "download_and_install_apk" -> "Downloading & verifying"
                        else -> "Launching & verifying"
                    },
                    isSearch = false,
                    iconKey = appIcon,
                    iconDataUri = iconUri
                )
            }
            "send_whatsapp_message", "whatsapp_call" -> {
                val waIcon = com.jarvis.assistant.automation.knowledge.AppIconUriCache.getAppIconDataUri(this, "com.whatsapp")
                ToolKnowledgeMeta(
                    id = "tool:whatsapp:${recipient.lowercase(Locale.ROOT).take(24)}",
                    type = com.jarvis.assistant.automation.knowledge.SourceType.CONNECTED_TOOL,
                    title = "WhatsApp",
                    subtitle = recipient.ifBlank { name }.take(54),
                    isSearch = false,
                    iconKey = "whatsapp",
                    iconDataUri = waIcon
                )
            }
            "search_and_play_youtube", "search_youtube" -> {
                val ytIcon = com.jarvis.assistant.automation.knowledge.AppIconUriCache.getAppIconDataUri(this, "com.google.android.youtube")
                ToolKnowledgeMeta(
                    id = "tool:youtube:${query.lowercase(Locale.ROOT).take(30)}",
                    type = com.jarvis.assistant.automation.knowledge.SourceType.CONNECTED_TOOL,
                    title = "YouTube",
                    subtitle = query.ifBlank { "YouTube lookup" }.take(54),
                    isSearch = true,
                    iconKey = "youtube",
                    iconDataUri = ytIcon
                )
            }
            "focus_target",
            "highlight_ranges",
            "highlight_screen_region" -> ToolKnowledgeMeta(
                id = "tool:teaching_overlay",
                type = com.jarvis.assistant.automation.knowledge.SourceType.CONNECTED_TOOL,
                title = "Smart Teaching",
                subtitle = args.optString("caption").ifBlank { args.optString("query_text", "Guiding visual focus") }.take(54),
                isSearch = false,
                iconKey = "tool"
            )
            "show_quiz" -> ToolKnowledgeMeta(
                id = "tool:teaching_quiz",
                type = com.jarvis.assistant.automation.knowledge.SourceType.CONNECTED_TOOL,
                title = "Interactive Quiz",
                subtitle = args.optString("control", "start").replaceFirstChar { it.uppercase() }.take(54),
                isSearch = false,
                iconKey = "tool"
            )
            "camera_control", "vision_mark" -> ToolKnowledgeMeta(
                id = "tool:vision_camera",
                type = com.jarvis.assistant.automation.knowledge.SourceType.CONNECTED_TOOL,
                title = "Vision Camera",
                subtitle = args.optString("summary", args.optString("action", "Inspecting camera view")).take(54),
                isSearch = false,
                iconKey = "tool"
            )
            "download_facebook_data" -> {
                val fbIcon = com.jarvis.assistant.automation.knowledge.AppIconUriCache.getAppIconDataUri(this, "com.facebook.katana")
                ToolKnowledgeMeta(
                    id = "tool:facebook_data_download",
                    type = com.jarvis.assistant.automation.knowledge.SourceType.CONNECTED_TOOL,
                    title = "Facebook Data",
                    subtitle = "Accounts Center export",
                    isSearch = false,
                    iconKey = "tool",
                    iconDataUri = fbIcon
                )
            }
            else -> {
                val fgPkg = com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService.instance
                    ?.getActiveRootNode()?.packageName?.toString()
                    ?.takeIf { it.isNotBlank() && it != applicationContext.packageName }
                val fgIcon = com.jarvis.assistant.automation.knowledge.AppIconUriCache.getAppIconDataUri(this, fgPkg)
                ToolKnowledgeMeta(
                    id = "tool:$name",
                    type = com.jarvis.assistant.automation.knowledge.SourceType.CONNECTED_TOOL,
                    title = name.replace('_', ' ').split(' ').joinToString(" ") { it.replaceFirstChar { c -> c.uppercase() } }.take(28),
                    subtitle = (query.ifBlank { appName }.ifBlank { recipient }.ifBlank { "Executing tool" }).take(54),
                    isSearch = false,
                    iconKey = appIcon,
                    iconDataUri = fgIcon
                )
            }
        }
    }

    private fun stopActiveConversation() {
        beginConversationJob?.cancel()
        beginConversationJob = null
        inactivityJob?.cancel()
        inactivityJob = null
        keyRecoveryJob?.cancel()
        keyRecoveryJob = null
        thinkingTimeoutJob?.cancel()
        thinkingTimeoutJob = null
        calmThinkingJob?.cancel()
        calmThinkingJob = null
        userTranscriptPersistJob?.cancel()
        userTranscriptPersistJob = null
        offlineQueueReplayJob?.cancel()
        offlineQueueReplayJob = null
        activeReplayingOfflineQueueId = null
        com.jarvis.assistant.teaching.VisualScreenGroundingHelper.stopContinuousTracking()
        com.jarvis.assistant.vision.camera.VisionCameraCoordinator.onTrackingNarration = null
        com.jarvis.assistant.vision.camera.VisionCameraCoordinator.onSendVisionContextToLive = null
        com.jarvis.assistant.vision.camera.VisionCameraCoordinator.onSendFrameToLive = null
        com.jarvis.assistant.automation.intelligence.LiveDictationController.resetSession()
        calmStatusPolicy.reset()
        mediaClassTutor.reset()
        cancelAllActiveTools(clearStack = true)
        com.jarvis.assistant.automation.agent.AgentTaskEngine.resetForSession()
        _isSessionOn.value = false
        VoiceSessionService.stop(applicationContext, fromInternal = true)
        finalizeTurn()

        currentTurnAssistantText.clear()
        currentTurnUserText.clear()
        _liveUserTranscript.value = ""
        _liveAssistantResponse.value = ""
        preConnectAudioQueue.clear()
        synchronized(preSpeechRingBuffer) { preSpeechRingBuffer.clear() }
        hasSpeechInCurrentUtterance = false
        hasSignalledUtteranceEnd = false
        suppressAudioUntilTurnComplete = false
        lastSpeechEndTimestampMs = 0L
        loggedLatencyForCurrentTurn = false
        thinkingPhaseStartMs = 0L
        firstThoughtAtMs = 0L
        thinkingTokensSeenInTurn = 0
        lastThinkingTurnSummaryLogged = false
        com.jarvis.assistant.vision.ScreenCaptureManager.getInstance().setAutomationGridActive(false)
        abandonAudioDuckFocus()
        vadMediaDuckFocusHeld = false
        earlyOwnerVerifyAttemptedForTurn = false
        vad.resetUtterance()
        vad.resetPlaybackTracking()

        val recorderToStop = audioRecorder
        audioRecorder = null
        val playerToRelease = audioPlayer
        audioPlayer = null
        val wsToDisconnect = liveWebSocket
        liveWebSocket = null
        val routerToStop = headsetAudioRouter

        setConversationState(ConversationState.IDLE)
        _connectionStatus.value = "READY"
        publishUiAudioLevel(com.jarvis.assistant.audio.AudioFrequencyData(), forceImmediate = true)

        serviceScope.launch(Dispatchers.IO) {
            try { com.jarvis.assistant.wake.WakeWordRuntimeController.detachConversationPcmConsumer(applicationContext) } catch (_: Exception) {}
            try { recorderToStop?.stop() } catch (_: Exception) {}
            try {
                playerToRelease?.flush()
                playerToRelease?.release()
            } catch (_: Exception) {}
            try { wsToDisconnect?.disconnect() } catch (_: Exception) {}
            try { routerToStop?.stop() } catch (_: Exception) {}
        }
    }

    private fun startInactivityTimer() {
        inactivityJob?.cancel()
        inactivityJob = serviceScope.launch {
            while (isActive && _isSessionOn.value) {
                delay(15_000)
                if (System.currentTimeMillis() - lastUserSpeechDetectedTime >= INACTIVITY_TIMEOUT_MS) {
                    enterStandby(announce = false)
                }
            }
        }
    }

    // ---------------------------------------------------------------------
    // Standby / wake-word listening (Silent Continuous 16kHz PCM + Offline Vosk)
    // Zero Android SpeechRecognizer chime loops & zero Gemini API calls in standby.
    // ---------------------------------------------------------------------

    private fun enterStandby(announce: Boolean = false, forceCloseAllOverlays: Boolean = false) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            Handler(Looper.getMainLooper()).post { enterStandby(announce, forceCloseAllOverlays) }
            return
        }
        val bgEnabled = com.jarvis.assistant.wake.WakeWordRuntimeController.isBackgroundMonitoringEnabled(applicationContext)
        if (_isStandby.value && !_isSessionOn.value && !forceCloseAllOverlays) {
            if (bgEnabled) {
                com.jarvis.assistant.wake.WakeWordRuntimeController.ensureBackgroundWakeWordRunning(
                    applicationContext,
                    reason = "standby_reconfirm"
                )
            }
            return
        }
        sessionGeneration.incrementAndGet()
        abandonAudioDuckFocus()
        com.jarvis.assistant.audio.JarvisSoundEffects.playStandbySound()
        isPendingBackgroundTransition = false
        if (forceCloseAllOverlays) {
            isAutonomousTaskRunning = false
            com.jarvis.assistant.automation.state.CentralTaskStateManager.clearOnHangUp("Hung up by user")
        }
        stopActiveConversation()
        stopStandbyRecognizers()
        currentTurnAssistantText.clear()
        currentTurnUserText.clear()
        _liveUserTranscript.value = ""
        _liveAssistantResponse.value = ""
        hasSpeechInCurrentUtterance = false
        hasSignalledUtteranceEnd = false
        _isStandby.value = bgEnabled
        standbyActivatedTime = System.currentTimeMillis()

        val hasVisibleTaskAfterHangUp = !forceCloseAllOverlays &&
            com.jarvis.assistant.automation.state.CentralTaskStateManager.hasVisibleTask()

        if (!hasVisibleTaskAfterHangUp) {
            com.jarvis.assistant.ui.agent.ScreenHighlightOverlay.clear()
            com.jarvis.assistant.teaching.TeachingOverlayCoordinator.stopAllWork()
            com.jarvis.assistant.teaching.TeachingOverlayCoordinator.hideSystemOverlay()
            taskProgressOverlay?.update(null, false)
            taskProgressOverlay?.destroy()
            systemEdgeLightingOverlay?.hide()
            if (forceCloseAllOverlays) {
                VoiceSessionService.stopOnHangUp(applicationContext)
            } else {
                VoiceSessionService.stop(applicationContext, fromInternal = true)
            }
        }

        // Start JarvisWakeWordService synchronously BEFORE calling stopSelf() so Android 14+
        // preserves foreground microphone eligibility across the handoff even with UI/overlay closed!
        com.jarvis.assistant.wake.WakeWordRuntimeController.notifyVoiceSessionEnded(
            context = applicationContext,
            resumeStandby = bgEnabled
        )

        if (!hasVisibleTaskAfterHangUp) {
            handoffStandbyToWakeServiceAndStop(bgEnabled)
        } else {
            updateNotification()
        }
    }

    private fun handoffStandbyToWakeServiceAndStop(bgEnabled: Boolean) {
        if (!bgEnabled) {
            releaseWakeLock()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        // Keep foreground active briefly until JarvisWakeWordService finishes FGS mic promotion
        serviceScope.launch(Dispatchers.Main) {
            val deadline = System.currentTimeMillis() + 1_200L
            while (System.currentTimeMillis() < deadline) {
                if (_isSessionOn.value || !_isStandby.value) return@launch
                if (JarvisWakeWordService.isRunning() && JarvisWakeWordService.isMicPromoted) {
                    delay(80L)
                    break
                }
                delay(40L)
            }
            if (!_isSessionOn.value && _isStandby.value) {
                releaseWakeLock()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun stopStandbyRecognizers() {
        standbyRestartJob?.cancel()
        standbyRestartJob = null
        try {
            pcmWakeEngine?.stop()
        } catch (e: Exception) {
            Log.e("JarvisService", "Error stopping silent PCM wake engine: ${e.message}")
        }
        pcmWakeEngine = null
    }

    private fun exitStandbyListening() {
        _isStandby.value = false
        standbyModelObserverJob?.cancel()
        standbyModelObserverJob = null
        stopStandbyRecognizers()
    }

    private fun startWakeListening() {
        if (!_isStandby.value || _isSessionOn.value) return
        if (!PermissionHelper.hasRecordAudioPermission(this)) return
        com.jarvis.assistant.wake.WakeWordRuntimeController.ensureBackgroundWakeWordRunning(
            applicationContext,
            reason = "conversation_service_standby"
        )
    }

    private fun checkVoskHypothesis(hypothesisJson: String?) {
        if (hypothesisJson.isNullOrBlank() || !_isStandby.value) return
        if (isPhoneCallActive()) return

        // 1. Standby cooldown: ignore microphone input for 800ms after entering standby
        // to prevent ambient chimes or trailing speech from falsely re-triggering wake.
        if (System.currentTimeMillis() - standbyActivatedTime < 800L) {
            Log.d("JarvisService", "Ignored hypothesis during standby cooldown")
            return
        }

        try {
            val json = JSONObject(hypothesisJson)
            val text = json.optString("text", "").trim().lowercase(Locale.ROOT)
            if (text.isEmpty() || text == "[unk]") return

            // Word-level array must be present: never wake blindly without confidence verification.
            val resultArr = json.optJSONArray("result")
            if (resultArr == null || resultArr.length() == 0) {
                Log.d("JarvisService", "WAKE REJECTED: No word-level result array for '$text'. Ignored.")
                return
            }

            var totalConf = 0.0
            val wordList = mutableListOf<String>()
            val wordConfMap = mutableMapOf<String, Double>()
            for (i in 0 until resultArr.length()) {
                val wObj = resultArr.getJSONObject(i)
                val conf = wObj.optDouble("conf", 0.0)
                val w = wObj.optString("word", "").trim().lowercase(Locale.ROOT)
                if (w.isNotEmpty() && w != "[unk]") {
                    totalConf += conf
                    wordList.add(w)
                    wordConfMap[w] = maxOf(wordConfMap[w] ?: 0.0, conf)
                }
            }

            if (wordList.isEmpty()) return

            val cleanPhrase = wordList.joinToString(" ")
            val isMatch = WakeWordMatcher.isWakePhrase(cleanPhrase)

            if (!isMatch) {
                Log.d("JarvisService", "WAKE REJECTED: '$cleanPhrase' is not an exact valid wake phrase.")
                return
            }

            val avgConf = totalConf / wordList.size
            val firstStart = resultArr.getJSONObject(0).optDouble("start", 0.0)
            val lastEnd = resultArr.getJSONObject(resultArr.length() - 1).optDouble("end", 0.0)
            val duration = lastEnd - firstStart

            Log.i("JarvisService", "Vosk candidate hypothesis: '$cleanPhrase' (words=$wordList, avgConf=$avgConf, duration=${duration}s)")

            val heyConf = maxOf(
                wordConfMap["hey"] ?: 0.0,
                wordConfMap["hei"] ?: 0.0,
                wordConfMap["হেই"] ?: 0.0
            )
            val jarvisConf = maxOf(
                wordConfMap["jarvis"] ?: 0.0,
                wordConfMap["jarvish"] ?: 0.0,
                wordConfMap["jarves"] ?: 0.0,
                wordConfMap["vis"] ?: 0.0
            )
            if (wordList.size < 2 || heyConf < 0.50 || jarvisConf < 0.62 || avgConf < 0.64) {
                Log.w("JarvisService", "WAKE REJECTED: strict Hey Jarvis check failed (hey=$heyConf, jarvis=$jarvisConf, avg=$avgConf). Ignored.")
                return
            }

            // 5. Owner Voice Verification (if enabled)
            if (preferences.isOwnerVoiceEnabled && preferences.hasOwnerVoiceProfile()) {
                val spkArray = json.optJSONArray("spk")
                if (spkArray != null && spkArray.length() > 0) {
                    val currentVector = FloatArray(spkArray.length()) { i -> spkArray.getDouble(i).toFloat() }
                    val match = com.jarvis.assistant.audio.OwnerVoiceManager.verifySpeakerVector(currentVector, preferences)
                    if (!match.isMatch) {
                        Log.w("JarvisService", "WAKE REJECTED: Heard '$cleanPhrase', but speaker distance (${match.distance}) > threshold (${match.threshold}). Non-owner ignored!")
                        return
                    } else {
                        lastOwnerVerifiedTimestamp = System.currentTimeMillis()
                        isCurrentTurnOwnerVoiceVerified = true
                        Log.i("JarvisService", "WAKE VERIFIED: Owner voice confirmed for '$cleanPhrase'! (Distance: ${match.distance}, Similarity: ${match.similarityPercent}%)")
                    }
                } else {
                    Log.w("JarvisService", "WAKE REJECTED: No speaker vector found in hypothesis for '$cleanPhrase' while owner voice is enabled. Non-owner ignored!")
                    return
                }
            }

            Log.i("JarvisService", "Vosk confirmed wake word: '$cleanPhrase' (conf=$avgConf, duration=${duration}s)")
            onWakeWordDetected()
        } catch (e: Exception) {
            Log.e("JarvisService", "Error in checkVoskHypothesis: ${e.message}")
        }
    }

    private var currentFocusRequest: Any? = null

    private fun requestAudioDuckFocus() {
        try {
            if (!com.jarvis.assistant.audio.AudioFocusPolicy.shouldRequestDuckFocus(
                    externalMediaPlaying = isExternalMediaPlayingNow(),
                    pausedForClassTutor = mediaClassTutor.isPausedForQuestion
                )
            ) {
                abandonAudioDuckFocus()
                return
            }
            val audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            if (currentFocusRequest != null) return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val focusReq = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANT)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .build()
                currentFocusRequest = focusReq
                audioManager.requestAudioFocus(focusReq)
            } else {
                @Suppress("DEPRECATION")
                audioManager.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            }
            duckFocusWatchdogJob?.cancel()
            duckFocusWatchdogJob = serviceScope.launch {
                delay(6_000L)
                if (audioPlayer?.isPlaying() != true &&
                    tts?.isSpeaking != true &&
                    !com.jarvis.assistant.automation.voice.VoiceResponseManager.isTtsSpeaking.value
                ) {
                    abandonAudioDuckFocus()
                }
            }
        } catch (e: Exception) {
            Log.w("JarvisService", "Failed to request audio duck focus: ${e.message}")
        }
    }

    private fun abandonAudioDuckFocus() {
        duckFocusWatchdogJob?.cancel()
        duckFocusWatchdogJob = null
        try {
            val audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                (currentFocusRequest as? AudioFocusRequest)?.let {
                    audioManager.abandonAudioFocusRequest(it)
                }
                currentFocusRequest = null
            } else {
                @Suppress("DEPRECATION")
                audioManager.abandonAudioFocus(null)
            }
        } catch (_: Exception) {}
    }

    private fun onWakeWordDetected() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            Handler(Looper.getMainLooper()).post { onWakeWordDetected() }
            return
        }
        if (!_isStandby.value || _isSessionOn.value) return
        // Do not acquire sticky duck focus on wake so external media (YouTube/Spotify) keeps 100% volume
        vibrateBriefly()
        com.jarvis.assistant.audio.JarvisSoundEffects.playWakeSound()
        currentTurnAssistantText.clear()
        currentTurnUserText.clear()
        hasSpeechInCurrentUtterance = false
        hasSignalledUtteranceEnd = false
        serviceScope.launch { _wakeEvents.emit(Unit) }
        beginActiveConversation(wakeTriggered = true)
    }

    private fun vibrateBriefly() {
        try {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator?.vibrate(VibrationEffect.createOneShot(40, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vibrator?.vibrate(40)
            }
        } catch (_: Exception) {}
    }

    // ---------------------------------------------------------------------
    // Lifecycle plumbing
    // ---------------------------------------------------------------------

    private fun fullStop() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            Handler(Looper.getMainLooper()).post { fullStop() }
            return
        }
        sessionGeneration.incrementAndGet()
        com.jarvis.assistant.teaching.TeachingOverlayCoordinator.stopAllWork()
        com.jarvis.assistant.teaching.TeachingOverlayCoordinator.hideSystemOverlay()
        stopActiveConversation()
        exitStandbyListening()
        _isStandby.value = false
        com.jarvis.assistant.wake.WakeWordRuntimeController.stopBackgroundWakeWord(applicationContext, disablePreference = false)
        releaseWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld != true) {
            wakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:JarvisConversation")
                .also {
                    it.setReferenceCounted(false)
                    it.acquire(6 * 60 * 60 * 1000L)
                }
        }
        if (wifiLock?.isHeld != true) {
            val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as? android.net.wifi.WifiManager
            wifiLock = wifiManager?.createWifiLock(
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                    android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF
                },
                "$packageName:JarvisWifi"
            )?.also {
                it.setReferenceCounted(false)
                it.acquire()
            }
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.takeIf { it.isHeld }?.release()
        wakeLock = null
        wifiLock?.takeIf { it.isHeld }?.release()
        wifiLock = null
    }

    override fun onDestroy() {
        sessionGeneration.incrementAndGet()
        taskProgressOverlayJob?.cancel()
        taskProgressOverlayJob = null
        taskProgressOverlay?.remove()
        taskProgressOverlay = null
        edgeLightingSyncJob?.cancel()
        edgeLightingSyncJob = null
        systemEdgeLightingOverlay?.destroy()
        systemEdgeLightingOverlay = null
        sessionStateSyncJob?.cancel()
        sessionStateSyncJob = null
        networkObserverJob?.cancel()
        networkObserverJob = null
        userTranscriptPersistJob?.cancel()
        userTranscriptPersistJob = null
        offlineQueueReplayJob?.cancel()
        offlineQueueReplayJob = null
        VoiceSessionService.stop(applicationContext, fromInternal = true)
        stopActiveConversation()
        standbyModelObserverJob?.cancel()
        standbyModelObserverJob = null
        stopStandbyRecognizers()
        com.jarvis.assistant.ui.agent.ScreenHighlightOverlay.clear()
        com.jarvis.assistant.teaching.TeachingOverlayCoordinator.stopAllWork()
        com.jarvis.assistant.teaching.TeachingOverlayCoordinator.hideSystemOverlay()
        if (!com.jarvis.assistant.wake.WakeWordRuntimeController.isBackgroundMonitoringEnabled(applicationContext)) {
            _isStandby.value = false
        }
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (_: Exception) {}
        tts = null
        try {
            pcmWakeEngine?.stop()
        } catch (_: Exception) {}
        pcmWakeEngine = null
        releaseWakeLock()
        com.jarvis.assistant.automation.voice.VoiceResponseManager.attachBackend(null)
        serviceScope.cancel()
        if (activeInstance === this) activeInstance = null
        super.onDestroy()
    }

    // ---------------------------------------------------------------------
    // Command and Call Helpers
    // ---------------------------------------------------------------------

    private fun isExplicitStandbyCommand(text: String): Boolean =
        com.jarvis.assistant.automation.command.StandbyAndCloseCommandMatcher.isExplicitStandbyOrMinimizeCommand(text)

    /** Order-independent argument signature (identical calls arrive with JSON keys in different order). */
    private fun normalizedArgsSignature(args: JSONObject): String {
        val keys = mutableListOf<String>()
        val iter = args.keys()
        while (iter.hasNext()) keys.add(iter.next())
        keys.sort()
        return keys.joinToString(",") { k -> "$k=${args.opt(k)}" }
    }

    /** Whole-word/phrase match (so "stop" does not match "stopped"). */
    private fun containsPhrase(text: String, phrase: String): Boolean =
        Regex("(?<![\\p{L}\\p{N}])" + Regex.escape(phrase) + "(?![\\p{L}\\p{N}])").containsMatchIn(text)

    private fun minimizeToHomeScreen() {
        val app = application as? JarvisApp
        val movedBack = app?.moveAppToBack() == true
        if (movedBack) {
            Log.i("JarvisService", "JARVIS foreground activity moved to back safely")
        } else {
            Log.i("JarvisService", "JARVIS going to background standby; leaving active foreground app intact")
        }
    }

    private fun isPhoneCallActive(): Boolean {
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        if (audioManager.mode == AudioManager.MODE_IN_CALL) return true
        try {
            val telephonyManager = getSystemService(Context.TELEPHONY_SERVICE) as? android.telephony.TelephonyManager
            if (telephonyManager != null && telephonyManager.callState != android.telephony.TelephonyManager.CALL_STATE_IDLE) {
                return true
            }
        } catch (_: Exception) {}
        return false
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        val hasActiveTask = isAutonomousTaskRunning ||
            com.jarvis.assistant.automation.agent.AgentTaskEngine.current() != null ||
            com.jarvis.assistant.automation.state.CentralTaskStateManager.hasVisibleTask()
        val bgEnabled = com.jarvis.assistant.wake.WakeWordRuntimeController.isBackgroundMonitoringEnabled(applicationContext)
        Log.i("JarvisService", "onTaskRemoved: App removed from recents (sessionOn=${_isSessionOn.value}, hasActiveTask=$hasActiveTask).")
        if (_isSessionOn.value && hasActiveTask) {
            acquireWakeLock()
            ensureMicrophoneForegroundService()
            updateNotification()
        } else if (_isSessionOn.value && bgEnabled) {
            // App closed from Recents without an active automation task: drop cleanly to offline wake-word standby
            enterStandby(announce = false, forceCloseAllOverlays = true)
        } else if (_isSessionOn.value) {
            fullStop()
        } else if (bgEnabled) {
            _isStandby.value = true
            com.jarvis.assistant.wake.WakeWordRuntimeController.ensureBackgroundWakeWordRunning(
                applicationContext,
                reason = "conversation_task_removed"
            )
            handoffStandbyToWakeServiceAndStop(bgEnabled = true)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun clearRecoverableNetworkLiveError() {
        val currentCode = _liveError.value?.errorCode ?: return
        if (currentCode in setOf(
                "CONNECTION_ERROR",
                "CONNECTION_FAILED",
                "NETWORK_OFFLINE",
                "CAPTIVE_PORTAL",
                "MOBILE_DATA_RESTRICTED",
                "API_TIMEOUT",
                "API_ENDPOINT_UNREACHABLE",
                "SERVER_ERROR"
            )
        ) {
            _liveError.value = null
        }
    }

    private fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Jarvis Background Voice Service",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Maintains background audio listening, wake-word standby, and voice task processing"
            setShowBadge(false)
        }
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(channel)
    }

    private fun updateNotification() {
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
            .notify(NOTIFICATION_ID, buildNotification())
    }

    private fun buildNotification(): android.app.Notification {
        val (title, text) = when {
            _isMicMuted.value ->
                "Jarvis Muted • Background" to "Microphone is muted. Tap Unmute to speak."
            _isStandby.value ->
                "Jarvis Active • Standby" to "Say \"Hey Jarvis\" to wake up in background"
            _isSessionOn.value && !_connectionStatus.value.equals("LIVE", ignoreCase = true) ->
                "Jarvis Reconnecting" to "Connection: ${_connectionStatus.value}. Standby..."
            _isSessionOn.value && lastResponseTimedOut ->
                "Jarvis Ready" to "Connection active. Speak anytime."
            _isSessionOn.value && _conversationState.value == ConversationState.SPEAKING ->
                "Jarvis Speaking" to "Delivering voice response..."
            _isSessionOn.value && _conversationState.value == ConversationState.ACKNOWLEDGING ->
                "Jarvis Acknowledging" to "Got it — executing right away..."
            _isSessionOn.value && _conversationState.value == ConversationState.THINKING ->
                "Jarvis Processing" to "Analyzing command and screen..."
            _isSessionOn.value && _conversationState.value == ConversationState.LISTENING ->
                "Jarvis Listening • Background" to "Microphone active. Speak your command."
            _isSessionOn.value ->
                "Jarvis Ready • Background" to "Connected. Say your request or \"Hey Jarvis\""
            else -> "Jarvis Assistant" to "Background service active"
        }
        val launchIntent = Intent(Intent.ACTION_VIEW, Uri.parse("jarvis://session/start"), this, MainActivity::class.java).apply {
            putExtra(MainActivity.EXTRA_START_SESSION_IF_DEAD, true)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentIntent = PendingIntent.getActivity(
            this, 0, launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val muteActionTitle = if (_isMicMuted.value) "Unmute" else "Mute"
        val muteIntent = PendingIntent.getService(
            this, 1, Intent(this, JarvisConversationService::class.java).setAction(ACTION_TOGGLE_MIC),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val standbyOrWakeTitle = if (_isStandby.value) "Wake Up" else "Standby"
        val standbyOrWakeAction = if (_isStandby.value) ACTION_START_CONVERSATION else ACTION_HANG_UP_TO_STANDBY
        val standbyIntent = PendingIntent.getService(
            this, 2, Intent(this, JarvisConversationService::class.java).setAction(standbyOrWakeAction),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = PendingIntent.getService(
            this, 3, Intent(this, JarvisConversationService::class.java).setAction(ACTION_STOP_ALL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setAutoCancel(false)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(0, muteActionTitle, muteIntent)
            .addAction(0, standbyOrWakeTitle, standbyIntent)
            .addAction(0, "Stop", stopIntent)
            .build().apply {
                flags = flags or android.app.Notification.FLAG_ONGOING_EVENT or android.app.Notification.FLAG_NO_CLEAR
            }
    }
}
