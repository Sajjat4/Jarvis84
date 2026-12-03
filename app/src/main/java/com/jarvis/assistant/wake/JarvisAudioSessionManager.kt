package com.jarvis.assistant.wake

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.telephony.TelephonyManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

enum class MicrophoneOwner {
    NONE,
    OFFLINE_WAKE_WORD,
    HANDOFF_TO_ACTIVE_ASR,
    ACTIVE_ASR,
    RELEASING_ASR
}

/**
 * Coordinates single-owner microphone arbitration & zero-gap warm fan-out between:
 * - Passive offline Vosk wake-word listening ([MicrophoneOwner.OFFLINE_WAKE_WORD])
 * - Active voice conversation ASR ([MicrophoneOwner.ACTIVE_ASR])
 */
class JarvisAudioSessionManager(
    private val handoffDelayMs: Long = 160L,
    private val resumeDelayMs: Long = 280L,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
) {
    interface WakeEngineControl {
        fun isRunning(): Boolean
        fun start(): Boolean
        fun stop(reason: String)
        suspend fun stopAndAwait(reason: String) {
            stop(reason)
        }
    }

    private val mutex = Mutex()

    private val _owner = MutableStateFlow(MicrophoneOwner.NONE)
    val owner: StateFlow<MicrophoneOwner> = _owner.asStateFlow()

    private val _focusState = MutableStateFlow("NONE")
    val focusState: StateFlow<String> = _focusState.asStateFlow()

    private val _audioRoute = MutableStateFlow("Built-in Mic")
    val audioRoute: StateFlow<String> = _audioRoute.asStateFlow()

    private val _isPausedBySystem = MutableStateFlow(false)
    val isPausedBySystem: StateFlow<Boolean> = _isPausedBySystem.asStateFlow()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var audioManager: AudioManager? = null

    @Volatile
    private var currentFocusRequest: Any? = null

    @Volatile
    private var wakeControl: WakeEngineControl? = null

    @Volatile
    private var onFocusLostPause: (() -> Unit)? = null

    @Volatile
    private var onFocusRegainedResume: (() -> Unit)? = null

    @Volatile
    private var onRouteChanged: ((String) -> Unit)? = null

    private var deviceCallback: AudioDeviceCallback? = null
    private val recoveryManager = WakeWordServiceRecoveryManager()

    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                _focusState.value = "LOST($focusChange)"
                WakeWordDiagnostics.record(
                    DiagnosticEventType.AUDIO_FOCUS_LOST,
                    "Audio focus lost ($focusChange); pausing wake listener"
                )
                if (_owner.value == MicrophoneOwner.OFFLINE_WAKE_WORD) {
                    _isPausedBySystem.value = true
                    wakeControl?.stop("audio_focus_lost")
                    _owner.value = MicrophoneOwner.NONE
                    onFocusLostPause?.invoke()
                }
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                _focusState.value = "GAINED"
                WakeWordDiagnostics.record(
                    DiagnosticEventType.AUDIO_FOCUS_GAINED,
                    "Audio focus regained; eligible to resume wake listener"
                )
                if (_isPausedBySystem.value) {
                    _isPausedBySystem.value = false
                    onFocusRegainedResume?.invoke()
                }
            }
        }
    }

    fun attachSystemContext(
        context: Context,
        onLostPause: () -> Unit,
        onRegainedResume: () -> Unit,
        onAudioRouteUpdated: (String) -> Unit
    ) {
        val appCtx = context.applicationContext
        appContext = appCtx
        audioManager = appCtx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        onFocusLostPause = onLostPause
        onFocusRegainedResume = onRegainedResume
        onRouteChanged = onAudioRouteUpdated
        registerDeviceCallbackIfNeeded()
        updateDetectedAudioRoute()
    }

    fun attachWakeControl(control: WakeEngineControl?) {
        wakeControl = control
    }

    fun isPhoneCallActive(context: Context? = appContext): Boolean {
        val ctx = context ?: return false
        return try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            if (am != null && (am.mode == AudioManager.MODE_IN_CALL ||
                    am.mode == AudioManager.MODE_IN_COMMUNICATION ||
                    am.mode == AudioManager.MODE_RINGTONE)
            ) {
                return true
            }
            val tm = ctx.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
            tm != null && tm.callState != TelephonyManager.CALL_STATE_IDLE
        } catch (_: Throwable) {
            false
        }
    }

    suspend fun startWakeWordCapture(control: WakeEngineControl = wakeControl ?: throw IllegalStateException("No WakeEngineControl attached")): Boolean {
        return mutex.withLock {
            if (_owner.value == MicrophoneOwner.ACTIVE_ASR ||
                _owner.value == MicrophoneOwner.HANDOFF_TO_ACTIVE_ASR
            ) {
                return@withLock false
            }
            if (isPhoneCallActive()) {
                _owner.value = MicrophoneOwner.NONE
                _isPausedBySystem.value = true
                return@withLock false
            }
            if (_owner.value == MicrophoneOwner.OFFLINE_WAKE_WORD && control.isRunning()) {
                return@withLock true
            }
            val started = control.start()
            if (started) {
                _owner.value = MicrophoneOwner.OFFLINE_WAKE_WORD
                _isPausedBySystem.value = false
                recoveryManager.reset()
            } else {
                _owner.value = MicrophoneOwner.NONE
            }
            started
        }
    }

    /**
     * Releases passive wake-word AudioRecord before starting active ASR session so
     * two AudioRecord handles never fight over the hardware microphone (fallback path
     * when warm PCM fan-out is unavailable).
     */
    suspend fun acquireForActiveAsr(
        onReadyForActiveAsr: suspend () -> Boolean
    ): Boolean {
        val startedAt = System.currentTimeMillis()
        WakeWordDiagnostics.record(
            DiagnosticEventType.MICROPHONE_HANDOFF_STARTED,
            "Transferring microphone from ${_owner.value.name} to ACTIVE_ASR"
        )
        return mutex.withLock {
            _owner.value = MicrophoneOwner.HANDOFF_TO_ACTIVE_ASR
            try {
                wakeControl?.stopAndAwait("handoff_to_active_asr")
            } catch (_: Throwable) {}
            if (handoffDelayMs > 0L) {
                delay(handoffDelayMs)
            }
            val asrStarted = onReadyForActiveAsr()
            if (asrStarted) {
                _owner.value = MicrophoneOwner.ACTIVE_ASR
                val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(0L)
                WakeWordDiagnostics.recordMicHandoffDuration(elapsed)
                WakeWordDiagnostics.record(
                    DiagnosticEventType.MICROPHONE_HANDOFF_COMPLETED,
                    "Microphone active for Gemini ASR in ${elapsed}ms"
                )
            } else {
                _owner.value = MicrophoneOwner.NONE
                abandonAssistantFocus()
            }
            asrStarted
        }
    }

    fun markHandoffToActiveAsrStarting() {
        _owner.value = MicrophoneOwner.HANDOFF_TO_ACTIVE_ASR
        _isPausedBySystem.value = false
    }

    fun markActiveAsrStarted() {
        _owner.value = MicrophoneOwner.ACTIVE_ASR
        _isPausedBySystem.value = false
    }

    fun markPassThroughFanOutEndedBackToWake(wakeEngineRunning: Boolean) {
        _owner.value = if (wakeEngineRunning) MicrophoneOwner.OFFLINE_WAKE_WORD else MicrophoneOwner.NONE
        _isPausedBySystem.value = false
    }

    fun clearActiveAsrOwnershipOnStop() {
        abandonAssistantFocus()
        if (_owner.value == MicrophoneOwner.ACTIVE_ASR ||
            _owner.value == MicrophoneOwner.HANDOFF_TO_ACTIVE_ASR ||
            _owner.value == MicrophoneOwner.RELEASING_ASR
        ) {
            _owner.value = MicrophoneOwner.NONE
        }
    }

    suspend fun releaseFromActiveAsr(
        resumeWakeWord: Boolean,
        control: WakeEngineControl? = wakeControl
    ): Boolean {
        return mutex.withLock {
            _owner.value = MicrophoneOwner.RELEASING_ASR
            abandonAssistantFocus()
            if (resumeDelayMs > 0L) {
                delay(resumeDelayMs)
            }
            if (!resumeWakeWord || control == null || isPhoneCallActive()) {
                _owner.value = MicrophoneOwner.NONE
                return@withLock false
            }
            val started = control.start()
            if (started) {
                _owner.value = MicrophoneOwner.OFFLINE_WAKE_WORD
                recoveryManager.reset()
                WakeWordDiagnostics.record(
                    DiagnosticEventType.MICROPHONE_HANDOFF_COMPLETED,
                    "Microphone handed back to offline wake-word detector"
                )
            } else {
                _owner.value = MicrophoneOwner.NONE
                WakeWordDiagnostics.record(
                    DiagnosticEventType.MICROPHONE_BUSY,
                    "Microphone busy when restoring wake-word listener"
                )
            }
            started
        }
    }

    suspend fun stopWakeWordCapture(reason: String) {
        mutex.withLock {
            try {
                wakeControl?.stopAndAwait(reason)
            } catch (_: Throwable) {}
            if (_owner.value == MicrophoneOwner.OFFLINE_WAKE_WORD) {
                _owner.value = MicrophoneOwner.NONE
            }
        }
    }

    fun requestAssistantTransientDuckFocus() {
        val am = audioManager ?: return
        val externalActive = try {
            am.isMusicActive
        } catch (_: Throwable) {
            false
        }
        if (!com.jarvis.assistant.audio.AudioFocusPolicy.shouldRequestDuckFocus(externalActive)) {
            abandonAssistantFocus()
            _focusState.value = if (externalActive) "COEXIST_MEDIA" else "IDLE"
            return
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANT)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setOnAudioFocusChangeListener(focusChangeListener)
                    .build()
                currentFocusRequest = req
                val res = am.requestAudioFocus(req)
                _focusState.value = if (res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) "GRANTED_DUCK" else "DENIED($res)"
            } else {
                @Suppress("DEPRECATION")
                val res = am.requestAudioFocus(
                    focusChangeListener,
                    AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
                )
                _focusState.value = if (res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) "GRANTED_DUCK" else "DENIED($res)"
            }
        } catch (_: Throwable) {
            _focusState.value = "ERROR"
        }
    }

    fun abandonAssistantFocus() {
        val am = audioManager ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                (currentFocusRequest as? AudioFocusRequest)?.let { req ->
                    am.abandonAudioFocusRequest(req)
                }
                currentFocusRequest = null
            } else {
                @Suppress("DEPRECATION")
                am.abandonAudioFocus(focusChangeListener)
            }
            _focusState.value = "NONE"
        } catch (_: Throwable) {}
    }

    private fun registerDeviceCallbackIfNeeded() {
        if (deviceCallback != null) return
        val am = audioManager ?: return
        val cb = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                updateDetectedAudioRoute()
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                updateDetectedAudioRoute()
            }
        }
        deviceCallback = cb
        runCatching { am.registerAudioDeviceCallback(cb, null) }
    }

    fun updateDetectedAudioRoute() {
        val am = audioManager ?: return
        val route = try {
            val inputs = am.getDevices(AudioManager.GET_DEVICES_INPUTS)
            when {
                inputs.any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET } -> "Bluetooth Headset"
                inputs.any { it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET || it.type == AudioDeviceInfo.TYPE_USB_HEADSET } -> "Wired / USB Headset"
                else -> "Built-in Mic"
            }
        } catch (_: Throwable) {
            "Built-in Mic"
        }
        if (_audioRoute.value != route) {
            _audioRoute.value = route
            onRouteChanged?.invoke(route)
        }
    }

    fun releaseSystemCallbacks() {
        val am = audioManager
        deviceCallback?.let { cb ->
            runCatching { am?.unregisterAudioDeviceCallback(cb) }
        }
        deviceCallback = null
        abandonAssistantFocus()
        scope.launch { stopWakeWordCapture("manager_released") }
    }
}
