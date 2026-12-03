package com.jarvis.assistant.wake

import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.audio.PcmFanOutListener
import com.jarvis.assistant.audio.PcmWakeWordEngine
import com.jarvis.assistant.audio.WakeSensitivity
import com.jarvis.assistant.automation.session.SessionStateManager
import com.jarvis.assistant.automation.session.VoiceSessionState
import com.jarvis.assistant.background.JarvisConversationService
import com.jarvis.assistant.background.JarvisWakeWordService
import com.jarvis.assistant.util.PermissionHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * Single Application-scoped coordinator for offline wake-word standby detection.
 *
 * Completely independent of Activity/ViewModel lifetimes so closing UI, ending a
 * session, or swiping from Recents never interrupts standby wake monitoring.
 */
object WakeWordRuntimeController {

    private const val TAG = "WakeWordRuntimeCtrl"
    private const val SUPERVISOR_INTERVAL_MS = 5_000L
    private const val PCM_STALL_TIMEOUT_MS = 3_500L
    private const val WAKE_HANDOFF_WAKELOCK_MS = 15_000L

    private val controllerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val adapter = ExistingOfflineWakeWordAdapter()
    val audioSessionManager = JarvisAudioSessionManager(scope = controllerScope)
    private val recoveryManager = WakeWordServiceRecoveryManager()

    private val _runtimeSnapshot = MutableStateFlow(WakeWordRuntimeSnapshot())
    val runtimeSnapshot: StateFlow<WakeWordRuntimeSnapshot> = _runtimeSnapshot.asStateFlow()

    private val _wakeDetectionEvents = MutableSharedFlow<WakeWordDetectionEvent>(extraBufferCapacity = 8)
    val wakeDetectionEvents: SharedFlow<WakeWordDetectionEvent> = _wakeDetectionEvents.asSharedFlow()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var isServiceAttached = false

    @Volatile
    private var isSpecialUseDegradedFlag = false

    @Volatile
    private var isVoiceInteractionAttached = false

    @Volatile
    private var isScreenCurrentlyOff = false

    @Volatile
    private var activeWakeSessionId: String? = null

    @Volatile
    private var pendingSessionDetachJob: Job? = null

    @Volatile
    private var supervisorJob: Job? = null

    private val passThroughAttachedForSession = AtomicBoolean(false)

    fun initialize(context: Context) {
        val appCtx = context.applicationContext
        WakeWordDiagnostics.initialize(appCtx)
        if (appContext != null) {
            refreshStatus(appCtx)
            return
        }
        appContext = appCtx
        audioSessionManager.attachSystemContext(
            context = appCtx,
            onLostPause = {
                updateSnapshot(
                    state = WakeWordRuntimeState.PAUSED_FOCUS_LOSS,
                    isMicCapturing = false,
                    detail = "Paused: audio focus claimed by another app or call"
                )
            },
            onRegainedResume = {
                val ctx = appContext ?: return@attachSystemContext
                if (isDesiredActive(ctx) && !JarvisConversationService.isSessionOn.value) {
                    ensureBackgroundWakeWordRunning(
                        ctx,
                        reason = WakeStartReason.AUDIO_FOCUS_REGAINED.wireName
                    )
                }
            },
            onAudioRouteUpdated = { route ->
                _runtimeSnapshot.value = _runtimeSnapshot.value.copy(activeAudioRoute = route)
            }
        )
        refreshStatus(appCtx)
    }

    fun onServiceAttached(context: Context, attached: Boolean) {
        isServiceAttached = attached
        val ctx = context.applicationContext
        initialize(ctx)
        _runtimeSnapshot.value = _runtimeSnapshot.value.copy(isForegroundServiceActive = attached)
        if (attached) {
            startSupervisorLoop(ctx)
        } else {
            supervisorJob?.cancel()
            supervisorJob = null
            isSpecialUseDegradedFlag = false
            val nextState = when {
                !isBackgroundMonitoringEnabled(ctx) -> WakeWordRuntimeState.DISABLED
                !isDesiredActive(ctx) -> WakeWordRuntimeState.STOPPED_BY_USER
                else -> WakeWordRuntimeState.STOPPED
            }
            updateSnapshot(
                state = nextState,
                isMicCapturing = false,
                detail = when (nextState) {
                    WakeWordRuntimeState.DISABLED -> "Background monitoring disabled"
                    WakeWordRuntimeState.STOPPED_BY_USER -> "Stopped by user"
                    else -> "Wake-word service stopped"
                }
            )
        }
    }

    fun onForegroundServiceStartResult(
        context: Context,
        specialUseDegraded: Boolean,
        reason: String
    ) {
        val ctx = context.applicationContext
        isSpecialUseDegradedFlag = specialUseDegraded
        val normalizedReason = WakeStartReason.normalize(reason)
        (ctx as? JarvisApp)?.preferences?.wakeLastStartReason = normalizedReason
        _runtimeSnapshot.value = _runtimeSnapshot.value.copy(
            isSpecialUseDegraded = specialUseDegraded,
            lastStartReason = normalizedReason
        )
        if (specialUseDegraded) {
            WakeWordDiagnostics.record(
                DiagnosticEventType.BLOCKED_BG_MIC,
                "Degraded to specialUse foreground service (mic withheld by OS for $normalizedReason)"
            )
            updateSnapshot(
                state = WakeWordRuntimeState.BLOCKED_BG_MIC,
                isMicCapturing = false,
                detail = "OS withheld background mic after $normalizedReason; tap notification to re-arm",
                error = "background_mic_withheld"
            )
            WakeWordNotifications.postAttentionNotificationIfAllowed(
                context = ctx,
                cause = "blocked_bg_mic",
                title = "Tap to resume JARVIS wake listening",
                message = "Android withheld background microphone access after $normalizedReason. Tap to re-arm \"Hey Jarvis\" / \"হেই জার্ভিস\"."
            )
        } else {
            WakeWordDiagnostics.record(
                DiagnosticEventType.SERVICE_STARTED,
                "Microphone foreground service ready ($normalizedReason)"
            )
        }
    }

    fun onVoiceInteractionStateChanged(context: Context, active: Boolean) {
        isVoiceInteractionAttached = active
        val ctx = context.applicationContext
        initialize(ctx)
        _runtimeSnapshot.value = _runtimeSnapshot.value.copy(
            isVoiceInteractionActive = active,
            isDefaultAssistant = active || JarvisAssistantRoleManager.inspectStatus(ctx).isDefaultAssistant
        )
        if (active && isDesiredActive(ctx) && !JarvisConversationService.isSessionOn.value) {
            ensureBackgroundWakeWordRunning(
                ctx,
                reason = WakeStartReason.VOICE_INTERACTION.wireName
            )
        }
    }

    fun onScreenStateChanged(context: Context, screenOff: Boolean) {
        isScreenCurrentlyOff = screenOff
        _runtimeSnapshot.value = _runtimeSnapshot.value.copy(isScreenOff = screenOff)
        WakeWordDiagnostics.record(
            DiagnosticEventType.SCREEN_STATE_CHANGED,
            if (screenOff) "Screen OFF" else "Screen ON"
        )
        val appCtx = context.applicationContext
        if (screenOff && !isScreenOffMonitoringEnabled(appCtx)) {
            pauseWakeWordListening("screen_off_policy_disabled")
        } else if (!screenOff && isDesiredActive(appCtx) &&
            !JarvisConversationService.isSessionOn.value
        ) {
            val state = _runtimeSnapshot.value.state
            if (state.isPausedState() ||
                state == WakeWordRuntimeState.STOPPED ||
                state == WakeWordRuntimeState.RECOVERING ||
                state == WakeWordRuntimeState.AUDIO_BUSY ||
                state == WakeWordRuntimeState.ERROR ||
                state == WakeWordRuntimeState.BLOCKED_BG_MIC ||
                !adapter.isRunning()
            ) {
                ensureBackgroundWakeWordRunning(appCtx, reason = WakeStartReason.SCREEN_ON.wireName)
            }
        }
    }

    /**
     * Preserves the Vosk acoustic model across OS trim-memory callbacks to avoid
     * cold re-initialization spikes during background wake operation.
     */
    @Suppress("UNUSED_PARAMETER")
    fun onTrimMemory(level: Int) {
        // Intentionally never unloads VoskModelManager.model during wake standby.
    }

    fun refreshStatus(context: Context) {
        val ctx = context.applicationContext
        val report = OfflineModelPersistenceManager.reconcileAndPersistMetadata(ctx)
        val hasMic = PermissionHelper.hasRecordAudioPermission(ctx)
        val micPrivacyBlocked = PcmWakeWordEngine.isMicPrivacyBlocked(ctx)
        val roleStatus = JarvisAssistantRoleManager.inspectStatus(ctx)
        val bgEnabled = isBackgroundMonitoringEnabled(ctx)
        val desired = isDesiredActive(ctx)
        val screenOffEnabled = isScreenOffMonitoringEnabled(ctx)
        val sensitivity = getWakeSensitivity(ctx)
        adapter.setSensitivity(sensitivity)
        val grammarVal = if (report.isValid) {
            adapter.lastGrammarValidation ?: adapter.validateGrammarForContext(ctx)
        } else {
            null
        }
        val prefs = (ctx as? JarvisApp)?.preferences

        val current = _runtimeSnapshot.value
        val nextState = when {
            !bgEnabled -> WakeWordRuntimeState.DISABLED
            !desired -> WakeWordRuntimeState.STOPPED_BY_USER
            !hasMic -> WakeWordRuntimeState.BLOCKED_PERMISSION
            micPrivacyBlocked -> WakeWordRuntimeState.BLOCKED_MIC_OFF
            !report.isValid -> WakeWordRuntimeState.MODEL_NOT_DOWNLOADED
            JarvisConversationService.isSessionOn.value -> WakeWordRuntimeState.SESSION_ACTIVE
            isSpecialUseDegradedFlag -> WakeWordRuntimeState.BLOCKED_BG_MIC
            adapter.isRunning() -> if (passThroughAttachedForSession.get()) {
                WakeWordRuntimeState.PAUSED_HANDOFF
            } else {
                WakeWordRuntimeState.LISTENING
            }
            current.state.isPausedState() -> current.state
            current.state.isBlockedState() -> current.state
            current.state == WakeWordRuntimeState.AUDIO_BUSY -> WakeWordRuntimeState.AUDIO_BUSY
            current.state == WakeWordRuntimeState.RECOVERING -> WakeWordRuntimeState.RECOVERING
            isServiceAttached -> WakeWordRuntimeState.READY
            else -> WakeWordRuntimeState.STOPPED
        }

        _runtimeSnapshot.value = current.copy(
            state = nextState,
            modelReady = report.isValid,
            modelId = report.modelId,
            modelTitle = report.modelTitle,
            modelDiskSizeMb = report.diskSizeMb,
            sensitivityLabel = sensitivity.prefValue,
            isBackgroundMonitoringEnabled = bgEnabled,
            isScreenOffMonitoringEnabled = screenOffEnabled,
            isMicCapturingForWakeWord = adapter.isRunning(),
            isForegroundServiceActive = isServiceAttached,
            isSpecialUseDegraded = isSpecialUseDegradedFlag,
            isVoiceInteractionActive = isVoiceInteractionAttached || roleStatus.isVoiceInteractionServiceActive,
            isDefaultAssistant = roleStatus.isDefaultAssistant,
            hasRecordAudioPermission = hasMic,
            isScreenOff = isScreenCurrentlyOff,
            audioFocusState = audioSessionManager.focusState.value,
            activeAudioRoute = audioSessionManager.audioRoute.value,
            modelLoadTimeMs = WakeWordDiagnostics.lastModelInitTimeMs,
            recoveryAttemptCount = recoveryManager.currentAttemptCount(),
            lastStartReason = prefs?.wakeLastStartReason ?: current.lastStartReason,
            lastHeartbeatAtMs = prefs?.wakeLastHeartbeatAtMs ?: current.lastHeartbeatAtMs,
            bengaliWakeSupported = grammarVal?.bengaliWakeSupported ?: current.bengaliWakeSupported,
            validatedGrammarPhrasesCount = grammarVal?.validatedPhrases?.size ?: current.validatedGrammarPhrasesCount,
            droppedGrammarTokens = grammarVal?.droppedTokens ?: current.droppedGrammarTokens,
            grammarValidationMessage = grammarVal?.statusMessage ?: current.grammarValidationMessage,
            lastLatencyStamp = WakeWordDiagnostics.getLatestLatencyStamp() ?: current.lastLatencyStamp
        )
    }

    fun ensureRunning(context: Context, reason: String) =
        ensureBackgroundWakeWordRunning(context, reason)

    fun ensureBackgroundWakeWordRunning(context: Context, reason: String) {
        pendingSessionDetachJob?.cancel()
        pendingSessionDetachJob = null
        val ctx = context.applicationContext
        initialize(ctx)

        val normalizedReason = WakeStartReason.normalize(reason)
        (ctx as? JarvisApp)?.preferences?.wakeLastStartReason = normalizedReason
        _runtimeSnapshot.value = _runtimeSnapshot.value.copy(lastStartReason = normalizedReason)

        if (!isBackgroundMonitoringEnabled(ctx)) {
            updateSnapshot(
                state = WakeWordRuntimeState.DISABLED,
                isMicCapturing = false,
                detail = "Background wake-word monitoring disabled in settings"
            )
            return
        }
        if (!isDesiredActive(ctx)) {
            updateSnapshot(
                state = WakeWordRuntimeState.STOPPED_BY_USER,
                isMicCapturing = false,
                detail = "Offline wake-word stopped by user"
            )
            return
        }
        if (!PermissionHelper.hasRecordAudioPermission(ctx)) {
            WakeWordDiagnostics.record(
                DiagnosticEventType.BLOCKED_PERMISSION,
                "RECORD_AUDIO denied ($normalizedReason)"
            )
            updateSnapshot(
                state = WakeWordRuntimeState.BLOCKED_PERMISSION,
                isMicCapturing = false,
                detail = "Microphone permission required for offline wake word",
                error = "RECORD_AUDIO denied"
            )
            return
        }
        if (PcmWakeWordEngine.isMicPrivacyBlocked(ctx)) {
            WakeWordDiagnostics.record(
                DiagnosticEventType.BLOCKED_MIC_OFF,
                "Hardware/OS microphone toggle is OFF ($normalizedReason)"
            )
            updateSnapshot(
                state = WakeWordRuntimeState.BLOCKED_MIC_OFF,
                isMicCapturing = false,
                detail = "System Microphone toggle is OFF in Quick Settings",
                error = "SENSOR_PRIVACY_MICROPHONE_OFF"
            )
            return
        }

        WakeWordWatchdogScheduler.schedulePeriodicHeartbeatWorker(ctx)

        val intent = Intent(ctx, JarvisWakeWordService::class.java).apply {
            action = JarvisWakeWordService.ACTION_START_LISTENING
            putExtra(JarvisWakeWordService.EXTRA_REASON, normalizedReason)
        }
        try {
            ContextCompat.startForegroundService(ctx, intent)
        } catch (e: Throwable) {
            runCatching { Log.w(TAG, "Background FGS start restricted ($normalizedReason): ${e.message}") }
            WakeWordDiagnostics.record(
                DiagnosticEventType.BLOCKED_BG_START,
                "FGS start blocked ($normalizedReason): ${e.message}. ${WakeWordServiceRecoveryManager.describePlatformEligibility(ctx, isVoiceInteractionAttached)}"
            )
            updateSnapshot(
                state = WakeWordRuntimeState.BLOCKED_BG_START,
                isMicCapturing = false,
                detail = "Android restricted background launch ($normalizedReason); tap notification to resume",
                error = e.message
            )
            WakeWordNotifications.postAttentionNotificationIfAllowed(
                context = ctx,
                cause = "blocked_bg_start",
                title = "Tap to resume JARVIS wake listening",
                message = "Background launch was restricted by Android ($normalizedReason). Tap here to resume \"Hey Jarvis\" / \"হেই জার্ভিস\"."
            )
        }
    }

    fun stopBackgroundWakeWord(context: Context, disablePreference: Boolean = false) {
        val ctx = context.applicationContext
        val prefs = (ctx as? JarvisApp)?.preferences
        if (disablePreference) {
            prefs?.continueListeningWhenUiClosed = false
        }
        prefs?.wakeWordDesiredActive = false
        isSpecialUseDegradedFlag = false
        supervisorJob?.cancel()
        supervisorJob = null
        recoveryManager.reset()
        WakeWordWatchdogScheduler.cancelAllWatchdogs(ctx)
        controllerScope.launch {
            audioSessionManager.stopWakeWordCapture("user_requested_stop")
        }
        val intent = Intent(ctx, JarvisWakeWordService::class.java).apply {
            action = JarvisWakeWordService.ACTION_STOP_LISTENING
            putExtra(JarvisWakeWordService.EXTRA_DISABLE_PREF, disablePreference)
        }
        runCatching { ctx.startService(intent) }
        updateSnapshot(
            state = if (disablePreference) WakeWordRuntimeState.DISABLED else WakeWordRuntimeState.STOPPED_BY_USER,
            isMicCapturing = false,
            detail = if (disablePreference) "Offline wake-word disabled by user" else "Offline wake-word stopped by user"
        )
    }

    fun resumeFromUserAction(context: Context, reason: String = WakeStartReason.USER_TOGGLE.wireName) {
        val ctx = context.applicationContext
        (ctx as? JarvisApp)?.preferences?.apply {
            continueListeningWhenUiClosed = true
            wakeWordDesiredActive = true
        }
        ensureBackgroundWakeWordRunning(ctx, reason)
    }

    /**
     * Called inside [JarvisWakeWordService] (after `startForeground()` succeeded)
     * to actually start or verify the Vosk PCM wake listener.
     */
    fun activateListeningInService(context: Context, reason: String) {
        val ctx = context.applicationContext
        initialize(ctx)
        val normalizedReason = WakeStartReason.normalize(reason)

        if (!isBackgroundMonitoringEnabled(ctx)) {
            updateSnapshot(WakeWordRuntimeState.DISABLED, false, "Background monitoring disabled")
            return
        }
        if (!isDesiredActive(ctx)) {
            updateSnapshot(WakeWordRuntimeState.STOPPED_BY_USER, false, "Stopped by user")
            return
        }
        WakeWordWatchdogScheduler.schedulePeriodicHeartbeatWorker(ctx)
        if (JarvisConversationService.isSessionOn.value) {
            updateSnapshot(WakeWordRuntimeState.SESSION_ACTIVE, false, "Active voice session using microphone")
            return
        }
        if (isScreenCurrentlyOff && !isScreenOffMonitoringEnabled(ctx)) {
            updateSnapshot(WakeWordRuntimeState.PAUSED, false, "Paused while screen is off")
            return
        }
        if (!PermissionHelper.hasRecordAudioPermission(ctx)) {
            updateSnapshot(WakeWordRuntimeState.BLOCKED_PERMISSION, false, "Microphone permission missing", "RECORD_AUDIO revoked")
            return
        }
        if (PcmWakeWordEngine.isMicPrivacyBlocked(ctx)) {
            updateSnapshot(WakeWordRuntimeState.BLOCKED_MIC_OFF, false, "Microphone switch OFF", "Sensor privacy mic off")
            return
        }
        if (audioSessionManager.isPhoneCallActive(ctx)) {
            updateSnapshot(WakeWordRuntimeState.PAUSED_CALL, false, "Paused during phone call")
            return
        }

        if (adapter.isRunning() && audioSessionManager.owner.value == MicrophoneOwner.OFFLINE_WAKE_WORD) {
            recoveryManager.reset()
            isSpecialUseDegradedFlag = false
            val sens = getWakeSensitivity(ctx)
            updateSnapshot(
                WakeWordRuntimeState.LISTENING,
                true,
                "Listening offline for \"Hey Jarvis\" (${sens.prefValue} • $normalizedReason)"
            )
            return
        }

        val report = OfflineModelPersistenceManager.reconcileAndPersistMetadata(ctx)
        if (!report.isValid) {
            updateSnapshot(
                WakeWordRuntimeState.MODEL_NOT_DOWNLOADED,
                false,
                "Download Banglish/English model in Settings to enable offline wake word"
            )
            return
        }

        updateSnapshot(
            WakeWordRuntimeState.MODEL_LOADING,
            false,
            "Loading ${report.modelTitle}..."
        )

        adapter.ensureModelLoaded(ctx, controllerScope) { loaded, verifiedReport, durationMs ->
            if (!loaded) {
                updateSnapshot(
                    WakeWordRuntimeState.ERROR,
                    false,
                    "Failed loading offline wake model from disk",
                    "Vosk native Model() load returned false"
                )
                return@ensureModelLoaded
            }

            val grammar = adapter.lastGrammarValidation
            _runtimeSnapshot.value = _runtimeSnapshot.value.copy(
                modelReady = true,
                modelId = verifiedReport.modelId,
                modelTitle = verifiedReport.modelTitle,
                modelDiskSizeMb = verifiedReport.diskSizeMb,
                modelLoadTimeMs = durationMs,
                bengaliWakeSupported = grammar?.bengaliWakeSupported ?: false,
                validatedGrammarPhrasesCount = grammar?.validatedPhrases?.size ?: 0,
                droppedGrammarTokens = grammar?.droppedTokens ?: emptyList(),
                grammarValidationMessage = grammar?.statusMessage.orEmpty()
            )

            val control = object : JarvisAudioSessionManager.WakeEngineControl {
                override fun isRunning(): Boolean = adapter.isRunning()
                override fun start(): Boolean {
                    return adapter.startListening(
                        context = ctx,
                        scope = controllerScope,
                        onWakeWordDetected = { eval -> handleWakeDetection(ctx, eval) },
                        onEngineStoppedOrError = { errReason -> handleEngineFailure(ctx, errReason) },
                        onPartialText = { partial ->
                            _runtimeSnapshot.value = _runtimeSnapshot.value.copy(lastPartialText = partial)
                        },
                        onRmsLevel = { rms ->
                            _runtimeSnapshot.value = _runtimeSnapshot.value.copy(liveRmsLevel = rms)
                        },
                        onAudioSilencedByOs = { silenced ->
                            if (silenced) {
                                updateSnapshot(
                                    WakeWordRuntimeState.BLOCKED_BG_MIC,
                                    false,
                                    "Audio silenced by OS while in background"
                                )
                            }
                        }
                    )
                }

                override fun stop(reason: String) {
                    adapter.stopListening(reason)
                }

                override suspend fun stopAndAwait(reason: String) {
                    adapter.stopListeningAndAwait(reason)
                }
            }
            audioSessionManager.attachWakeControl(control)

            controllerScope.launch {
                val started = audioSessionManager.startWakeWordCapture(control)
                if (started) {
                    recoveryManager.reset()
                    isSpecialUseDegradedFlag = false
                    (ctx as? JarvisApp)?.preferences?.wakeLastHeartbeatAtMs = System.currentTimeMillis()
                    val sens = getWakeSensitivity(ctx)
                    updateSnapshot(
                        WakeWordRuntimeState.LISTENING,
                        true,
                        "Listening offline for \"Hey Jarvis\" (${sens.prefValue} • $normalizedReason)"
                    )
                } else {
                    handleEngineFailure(ctx, "microphone_unavailable")
                }
            }
        }
    }

    /**
     * Zero-gap PCM fan-out handoff for [JarvisConversationService]: keeps hardware AudioRecord open,
     * streams 300 ms pre-roll + live 20 ms frames directly to [listener], and pauses Vosk inference.
     */
    fun attachConversationPcmConsumer(
        preRollMs: Int = 300,
        listener: PcmFanOutListener
    ): Boolean {
        if (!adapter.isRunning()) return false
        val entered = adapter.enterPassThroughHandoff(preRollMs, listener)
        if (entered) {
            passThroughAttachedForSession.set(true)
            audioSessionManager.markActiveAsrStarted()
            updateSnapshot(
                WakeWordRuntimeState.SESSION_ACTIVE,
                false,
                "Warm PCM fan-out handoff active (zero hardware mic gap)"
            )
        }
        return entered
    }

    fun detachConversationPcmConsumer(context: Context) {
        val ctx = context.applicationContext
        if (passThroughAttachedForSession.compareAndSet(true, false)) {
            adapter.exitPassThroughHandoff()
            audioSessionManager.markPassThroughFanOutEndedBackToWake(adapter.isRunning())
            refreshStatus(ctx)
        }
    }

    fun pauseWakeWordListening(reason: String) {
        controllerScope.launch {
            pauseWakeWordAndAwaitRelease(reason)
        }
    }

    suspend fun pauseWakeWordAndAwaitRelease(reason: String) {
        if (passThroughAttachedForSession.get()) {
            // Warm fan-out owns AudioRecord cleanly during active session; do not kill the shared stream
            return
        }
        audioSessionManager.stopWakeWordCapture(reason)
        if (!JarvisConversationService.isSessionOn.value) {
            updateSnapshot(WakeWordRuntimeState.PAUSED, false, "Paused ($reason)")
        }
    }

    private fun startSupervisorLoop(context: Context) {
        if (supervisorJob?.isActive == true) return
        val ctx = context.applicationContext
        supervisorJob = controllerScope.launch {
            var degradedTicks = 0
            while (isActive && isServiceAttached) {
                delay(SUPERVISOR_INTERVAL_MS)
                val now = System.currentTimeMillis()
                if (!isDesiredActive(ctx) || JarvisConversationService.isSessionOn.value) {
                    degradedTicks = 0
                    continue
                }
                if (isSpecialUseDegradedFlag || _runtimeSnapshot.value.state.isBlockedState()) {
                    degradedTicks++
                    val canSelfHealNow =
                        PermissionHelper.hasRecordAudioPermission(ctx) &&
                            !PcmWakeWordEngine.isMicPrivacyBlocked(ctx) &&
                            (
                                JarvisApp.isAppForeground.value ||
                                    JarvisAssistantRoleManager.inspectStatus(ctx).isDefaultAssistant ||
                                    degradedTicks >= 9
                                )
                    if (canSelfHealNow) {
                        degradedTicks = 0
                        WakeWordDiagnostics.record(
                            DiagnosticEventType.SERVICE_RECOVERED,
                            "Supervisor attempting wake-mic self-recovery from degraded/blocked state"
                        )
                        ensureBackgroundWakeWordRunning(ctx, reason = "supervisor_degraded_recovery")
                    }
                    continue
                }
                degradedTicks = 0
                if (adapter.isRunning()) {
                    val lastFrameAt = adapter.getLastAudioFrameTimestampMs()
                    if (lastFrameAt > 0L && (now - lastFrameAt) > PCM_STALL_TIMEOUT_MS) {
                        WakeWordDiagnostics.record(
                            DiagnosticEventType.PCM_STALL_DETECTED,
                            "No PCM frames for ${now - lastFrameAt}ms; restarting wake listener"
                        )
                        adapter.stopListening("pcm_stall_watchdog")
                        handleEngineFailure(ctx, "pcm_stall_watchdog")
                    } else {
                        (ctx as? JarvisApp)?.preferences?.wakeLastHeartbeatAtMs = now
                        _runtimeSnapshot.value = _runtimeSnapshot.value.copy(lastHeartbeatAtMs = now)
                        WakeWordDiagnostics.record(
                            DiagnosticEventType.WATCHDOG_HEARTBEAT,
                            "Heartbeat healthy"
                        )
                    }
                } else {
                    ensureBackgroundWakeWordRunning(ctx, reason = "supervisor_adapter_idle")
                }
            }
        }
    }

    /**
     * Triggered cleanly when [ExistingOfflineWakeWordAdapter] confirms "Hey Jarvis" / "হেই জার্ভিস".
     * Enforces T0->T1->T2->T3 latency stamping, lock-aware UI routing, timed WakeLock (<= 15 s),
     * and zero-gap PCM fan-out handoff to [JarvisConversationService].
     */
    private fun handleWakeDetection(context: Context, eval: WakeEvaluationResult) {
        val ctx = context.applicationContext
        if (JarvisConversationService.isSessionOn.value) return
        val now = System.currentTimeMillis()
        val sessionId = "wake_${now}_${UUID.randomUUID().toString().take(6)}"
        activeWakeSessionId = sessionId

        val t0 = eval.wordEndTimestampMs.takeIf { it > 0L } ?: now
        val stamp = WakeWordDiagnostics.beginLatencyStamp(
            sessionId = sessionId,
            phrase = eval.phrase,
            t0WordEndMs = t0,
            t1DetectedMs = now
        )

        val event = WakeWordDetectionEvent(
            eventId = sessionId,
            phrase = eval.phrase,
            confidence = eval.confidence,
            speakerVerified = eval.speakerVerified,
            detectionLatencyMs = eval.detectionLatencyMs
        )
        _wakeDetectionEvents.tryEmit(event)

        _runtimeSnapshot.value = _runtimeSnapshot.value.copy(
            state = WakeWordRuntimeState.PAUSED_HANDOFF,
            isMicCapturingForWakeWord = adapter.isRunning(),
            activeWakeSessionId = sessionId,
            lastDetectedPhrase = eval.phrase,
            lastDetectionConfidence = eval.confidence,
            lastDetectionTimestampMs = event.timestampMs,
            lastLatencyStamp = stamp,
            statusDetail = "Wake word detected: \"${eval.phrase}\""
        )

        SessionStateManager.notifyWakeWordDetected(sessionId, eval.phrase)
        audioSessionManager.markHandoffToActiveAsrStarting()

        controllerScope.launch {
            var wakeLock: PowerManager.WakeLock? = null
            try {
                wakeLock = runCatching {
                    val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
                    pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "${ctx.packageName}:WakeHandoff").apply {
                        setReferenceCounted(false)
                        acquire(WAKE_HANDOFF_WAKELOCK_MS)
                    }
                }.getOrNull()

                WakeRouter.routeWake(ctx, sessionId, eval.phrase)

                updateSnapshot(
                    WakeWordRuntimeState.SESSION_STARTING,
                    adapter.isRunning(),
                    "Transferring warm PCM stream to voice session..."
                )
                SessionStateManager.updateState(VoiceSessionState.CONNECTING)

                val startConvIntent = Intent(ctx, JarvisConversationService::class.java).apply {
                    action = JarvisConversationService.ACTION_START_CONVERSATION
                    putExtra(JarvisConversationService.EXTRA_WAKE_TRIGGERED, true)
                    putExtra(JarvisConversationService.EXTRA_WAKE_SESSION_ID, sessionId)
                    putExtra(JarvisConversationService.EXTRA_WAKE_PHRASE, eval.phrase)
                }
                ContextCompat.startForegroundService(ctx, startConvIntent)
            } catch (t: Throwable) {
                audioSessionManager.clearActiveAsrOwnershipOnStop()
                passThroughAttachedForSession.set(false)
                adapter.exitPassThroughHandoff()
                WakeWordDiagnostics.record(
                    DiagnosticEventType.MICROPHONE_BUSY,
                    "Failed starting JarvisConversationService after wake word: ${t.message}"
                )
                updateSnapshot(
                    WakeWordRuntimeState.ERROR,
                    false,
                    "Could not start voice session: ${t.message}",
                    t.message
                )
                SessionStateManager.updateState(VoiceSessionState.ENDED)
                ensureBackgroundWakeWordRunning(ctx, reason = "wake_launch_failed_recover")
            } finally {
                runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
            }
        }
    }

    /**
     * Called by [JarvisConversationService] once Gemini conversation ASR is live.
     */
    fun notifyVoiceSessionStarted(sessionId: String? = null) {
        if (!sessionId.isNullOrBlank()) activeWakeSessionId = sessionId
        audioSessionManager.markActiveAsrStarted()
        updateSnapshot(
            WakeWordRuntimeState.SESSION_ACTIVE,
            false,
            "Active voice session running"
        )
        pendingSessionDetachJob?.cancel()
        val ctx = appContext ?: return
        pendingSessionDetachJob = controllerScope.launch {
            delay(650L)
            if (JarvisConversationService.isSessionOn.value && isServiceAttached) {
                val detachIntent = Intent(ctx, JarvisWakeWordService::class.java).apply {
                    action = JarvisWakeWordService.ACTION_DETACH_DURING_SESSION
                }
                runCatching { ctx.startService(detachIntent) }
            }
        }
    }

    /**
     * Called by [JarvisConversationService] when conversation stops or drops to standby.
     * Guarantees [PAUSED_HANDOFF] returns cleanly to [LISTENING] (or [STOPPED_BY_USER] / [DISABLED])
     * even if exceptions occur mid-handoff.
     */
    fun notifyVoiceSessionEnded(context: Context, resumeStandby: Boolean) {
        val ctx = context.applicationContext
        pendingSessionDetachJob?.cancel()
        pendingSessionDetachJob = null
        try {
            if (passThroughAttachedForSession.getAndSet(false)) {
                adapter.exitPassThroughHandoff()
            }
            adapter.markStandbyActivated()
            activeWakeSessionId = null
            audioSessionManager.clearActiveAsrOwnershipOnStop()
        } finally {
            val shouldResume = resumeStandby && isDesiredActive(ctx)
            if (shouldResume) {
                if (adapter.isRunning()) {
                    audioSessionManager.markPassThroughFanOutEndedBackToWake(true)
                    val sens = getWakeSensitivity(ctx)
                    updateSnapshot(
                        WakeWordRuntimeState.LISTENING,
                        true,
                        "Resumed offline listening (${sens.prefValue})"
                    )
                } else {
                    ensureBackgroundWakeWordRunning(
                        ctx,
                        reason = WakeStartReason.SESSION_ENDED.wireName
                    )
                }
            } else {
                updateSnapshot(
                    if (isBackgroundMonitoringEnabled(ctx)) WakeWordRuntimeState.STOPPED_BY_USER else WakeWordRuntimeState.DISABLED,
                    false,
                    "Voice session ended"
                )
            }
        }
    }

    private fun handleEngineFailure(context: Context, reason: String) {
        val ctx = context.applicationContext
        if (!isDesiredActive(ctx) || JarvisConversationService.isSessionOn.value) return
        if (!PermissionHelper.hasRecordAudioPermission(ctx)) {
            updateSnapshot(WakeWordRuntimeState.BLOCKED_PERMISSION, false, "Microphone permission revoked", reason)
            return
        }

        val isInitialAttempt = recoveryManager.currentAttemptCount() == 0
        if (isInitialAttempt && reason != "mic_silenced_zeros") {
            val prefs = (ctx as? JarvisApp)?.preferences
            val roleStatus = JarvisAssistantRoleManager.inspectStatus(ctx)
            val snap = _runtimeSnapshot.value
            val isWakeEnabled = isBackgroundMonitoringEnabled(ctx)
            val shouldSave = WakeCallCapturePolicy.shouldCapture(
                saveEnabled = prefs?.saveWakeWordCallAudioEnabled ?: true,
                onlyWhenClosedAndDefaultAssistant = prefs?.saveWakeAudioOnlyClosedAssistant ?: true,
                isAppForeground = JarvisApp.isAppForeground.value,
                isDefaultAssistant = roleStatus.isDefaultAssistant || snap.isDefaultAssistant,
                isVoiceInteractionActive = roleStatus.isVoiceInteractionServiceActive || snap.isVoiceInteractionActive,
                isWakeWordEnabled = isWakeEnabled
            )
            if (shouldSave) {
                val sensLabel = getWakeSensitivity(ctx).prefValue
                val modelLoaded = adapter.isModelLoadedInMemory()
                val detail = WakeCallRecordingStore.buildDiagnosticReason(
                    outcome = WakeCallOutcome.ENGINE_ERROR,
                    reasonCode = reason,
                    recognizedText = "",
                    confidence = 0.0,
                    sensitivity = sensLabel,
                    modelLoaded = modelLoaded,
                    modelTitle = snap.modelTitle,
                    rawRms = 0f
                )
                WakeCallRecordingStore.recordCaptureAsync(
                    context = ctx,
                    pcmBytes = ByteArray(0),
                    durationMs = 0L,
                    recognizedText = "",
                    outcome = WakeCallOutcome.ENGINE_ERROR,
                    reasonCode = reason,
                    reasonDetail = detail,
                    confidence = 0.0,
                    rawRms = 0f,
                    boostedRms = 0f,
                    peakNormalized = 0f,
                    noiseFloor = 0f,
                    gateThreshold = 0f,
                    avgPreampGain = 1.0f,
                    sensitivity = sensLabel,
                    modelId = snap.modelId,
                    modelTitle = snap.modelTitle,
                    isModelLoaded = modelLoaded,
                    isDefaultAssistant = roleStatus.isDefaultAssistant || snap.isDefaultAssistant,
                    isVoiceInteractionActive = roleStatus.isVoiceInteractionServiceActive || snap.isVoiceInteractionActive,
                    isAppClosed = !JarvisApp.isAppForeground.value,
                    isWakeWordEnabled = isWakeEnabled,
                    isScreenOff = snap.isScreenOff,
                    audioRoute = snap.activeAudioRoute,
                    sourceType = "ENGINE_ERROR"
                )
            }
        }

        val stateBeforeRetry = when {
            reason == "mic_silenced_zeros" -> WakeWordRuntimeState.BLOCKED_BG_MIC
            reason.contains("AudioRecord", ignoreCase = true) || reason.contains("busy", ignoreCase = true) ->
                WakeWordRuntimeState.AUDIO_BUSY
            else -> WakeWordRuntimeState.RECOVERING
        }
        updateSnapshot(
            stateBeforeRetry,
            false,
            "Microphone unavailable ($reason) — scheduling backoff recovery",
            reason
        )

        recoveryManager.scheduleRecovery(
            scope = controllerScope,
            reason = reason,
            onAttemptRecovery = { attempt ->
                if (!isDesiredActive(ctx) || JarvisConversationService.isSessionOn.value) {
                    return@scheduleRecovery false
                }
                _runtimeSnapshot.value = _runtimeSnapshot.value.copy(
                    state = WakeWordRuntimeState.RECOVERING,
                    recoveryAttemptCount = attempt,
                    statusDetail = "Recovery attempt #$attempt..."
                )
                if (!adapter.isModelLoadedInMemory()) {
                    suspendCancellableCoroutine<Boolean> { cont ->
                        adapter.ensureModelLoaded(ctx, controllerScope) { loaded, _, _ ->
                            if (cont.isActive) cont.resume(loaded)
                        }
                    }
                }
                var recovered = false
                if (adapter.isModelLoadedInMemory()) {
                    recovered = audioSessionManager.startWakeWordCapture()
                }
                if (recovered) {
                    updateSnapshot(
                        WakeWordRuntimeState.LISTENING,
                        true,
                        "Recovered offline wake-word listening"
                    )
                }
                recovered
            },
            onExhausted = { finalReason ->
                updateSnapshot(
                    WakeWordRuntimeState.ERROR,
                    false,
                    "Microphone busy or blocked by another app ($finalReason)",
                    finalReason
                )
                WakeWordNotifications.postAttentionNotificationIfAllowed(
                    context = ctx,
                    cause = "recovery_exhausted",
                    title = "Tap to resume JARVIS wake listening",
                    message = "Offline wake listener could not reclaim the microphone ($finalReason)."
                )
            }
        )
    }

    fun isBackgroundMonitoringEnabled(context: Context): Boolean {
        val prefs = (context.applicationContext as? JarvisApp)?.preferences
        return prefs?.continueListeningWhenUiClosed ?: true
    }

    fun isScreenOffMonitoringEnabled(context: Context): Boolean {
        val prefs = (context.applicationContext as? JarvisApp)?.preferences
        return prefs?.screenOffMonitoringEnabled ?: true
    }

    fun getWakeSensitivity(context: Context): WakeSensitivity {
        val prefs = (context.applicationContext as? JarvisApp)?.preferences
        return WakeSensitivity.fromPref(prefs?.wakeUpSensitivity)
    }

    fun updateWakeSensitivity(context: Context, sensitivityName: String) {
        val ctx = context.applicationContext
        val prefs = (ctx as? JarvisApp)?.preferences
        prefs?.wakeUpSensitivity = sensitivityName
        val resolved = WakeSensitivity.fromPref(prefs?.wakeUpSensitivity ?: sensitivityName)
        adapter.setSensitivity(resolved)
        _runtimeSnapshot.value = _runtimeSnapshot.value.copy(sensitivityLabel = resolved.prefValue)
        if (adapter.isRunning() && isDesiredActive(ctx) && !JarvisConversationService.isSessionOn.value) {
            controllerScope.launch {
                audioSessionManager.stopWakeWordCapture("sensitivity_changed_${resolved.prefValue}")
                ensureBackgroundWakeWordRunning(ctx, reason = "sensitivity_${resolved.prefValue}")
            }
        }
    }

    fun isWakeEngineRunning(): Boolean = adapter.isRunning()

    fun isDesiredActive(context: Context): Boolean {
        val prefs = (context.applicationContext as? JarvisApp)?.preferences
        return (prefs?.continueListeningWhenUiClosed ?: true) && (prefs?.wakeWordDesiredActive ?: true)
    }

    fun buildDiagnosticsReport(): String =
        WakeWordDiagnostics.buildHumanReadableReport(_runtimeSnapshot.value)

    private fun updateSnapshot(
        state: WakeWordRuntimeState,
        isMicCapturing: Boolean,
        detail: String,
        error: String? = null
    ) {
        val prev = _runtimeSnapshot.value
        if (prev.state != state || prev.statusDetail != detail) {
            WakeWordDiagnostics.record(
                DiagnosticEventType.RUNTIME_STATE_CHANGED,
                "${prev.state.name} -> ${state.name}: $detail"
            )
        }
        _runtimeSnapshot.value = prev.copy(
            state = state,
            isMicCapturingForWakeWord = isMicCapturing,
            isForegroundServiceActive = isServiceAttached,
            isSpecialUseDegraded = isSpecialUseDegradedFlag,
            audioFocusState = audioSessionManager.focusState.value,
            activeAudioRoute = audioSessionManager.audioRoute.value,
            recoveryAttemptCount = recoveryManager.currentAttemptCount(),
            statusDetail = detail,
            lastErrorReason = error,
            lastLatencyStamp = WakeWordDiagnostics.getLatestLatencyStamp() ?: prev.lastLatencyStamp
        )
    }
}
