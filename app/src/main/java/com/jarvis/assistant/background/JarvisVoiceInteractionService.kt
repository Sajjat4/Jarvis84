package com.jarvis.assistant.background

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.service.voice.VoiceInteractionService
import android.util.Log
import com.jarvis.assistant.util.PermissionHelper
import com.jarvis.assistant.wake.DiagnosticEventType
import com.jarvis.assistant.wake.OfflineModelPersistenceManager
import com.jarvis.assistant.wake.WakeWordDiagnostics
import com.jarvis.assistant.wake.WakeWordRuntimeController
import com.jarvis.assistant.wake.WakeWordRuntimeState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Standard Android [VoiceInteractionService] integration for JARVIS.
 *
 * Strictly uses public Android assistant APIs without claiming privileged
 * system hotword permissions unavailable to normal third-party apps.
 * Bridges system assistant readiness directly with [WakeWordRuntimeController],
 * pins [JarvisWakeWordService] via an OS-bound connection so swiping the main UI
 * from Recents doesn't strand wake monitoring, and supervises stuck states cleanly.
 */
class JarvisVoiceInteractionService : VoiceInteractionService() {

    companion object {
        private const val TAG = "JarvisVoiceInteractSvc"
        private const val INITIAL_WATCHDOG_DELAY_MS = 2_000L
        private const val WATCHDOG_INTERVAL_MS = 6_000L
    }

    private var serviceScope: CoroutineScope? = null
    private var watchdogJob: Job? = null
    @Volatile
    private var isWakeServiceBound = false

    private val wakeServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            isWakeServiceBound = true
            Log.i(TAG, "Bound JarvisWakeWordService to active VoiceInteractionService")
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            isWakeServiceBound = false
            Log.w(TAG, "JarvisWakeWordService binding lost while assistant active; recovering")
            val appCtx = applicationContext
            if (WakeWordRuntimeController.isDesiredActive(appCtx) &&
                !JarvisConversationService.isSessionOn.value &&
                PermissionHelper.hasRecordAudioPermission(appCtx)
            ) {
                WakeWordRuntimeController.ensureBackgroundWakeWordRunning(
                    appCtx,
                    reason = "voice_interaction_binding_lost"
                )
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "JarvisVoiceInteractionService onCreate")
        WakeWordDiagnostics.record(
            DiagnosticEventType.RUNTIME_STATE_CHANGED,
            "VoiceInteractionService created"
        )
        WakeWordRuntimeController.initialize(applicationContext)
    }

    override fun onReady() {
        super.onReady()
        Log.i(TAG, "JarvisVoiceInteractionService onReady")
        WakeWordDiagnostics.record(
            DiagnosticEventType.RUNTIME_STATE_CHANGED,
            "VoiceInteractionService ready as system assistant"
        )
        OfflineModelPersistenceManager.reconcileAndPersistMetadata(applicationContext)
        WakeWordRuntimeController.onVoiceInteractionStateChanged(applicationContext, active = true)
        bindWakeServiceIfNeeded()
        startWatchdog()
    }

    private fun bindWakeServiceIfNeeded() {
        val appCtx = applicationContext
        if (isWakeServiceBound) return
        if (!WakeWordRuntimeController.isDesiredActive(appCtx) ||
            !PermissionHelper.hasRecordAudioPermission(appCtx)
        ) {
            return
        }
        runCatching {
            val intent = Intent(appCtx, JarvisWakeWordService::class.java)
            val bound = bindService(intent, wakeServiceConnection, Context.BIND_AUTO_CREATE)
            if (bound) isWakeServiceBound = true
        }.onFailure { err ->
            Log.w(TAG, "Failed binding JarvisWakeWordService: ${err.message}")
        }
    }

    private fun unbindWakeServiceSafely() {
        if (!isWakeServiceBound) return
        isWakeServiceBound = false
        runCatching { unbindService(wakeServiceConnection) }
    }

    private fun startWatchdog() {
        watchdogJob?.cancel()
        if (serviceScope == null) {
            serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        }
        watchdogJob = serviceScope?.launch {
            delay(INITIAL_WATCHDOG_DELAY_MS)
            while (isActive) {
                checkAndRecoverWakeService()
                delay(WATCHDOG_INTERVAL_MS)
            }
        }
    }

    private fun checkAndRecoverWakeService() {
        val appCtx = applicationContext
        if (!WakeWordRuntimeController.isDesiredActive(appCtx)) {
            unbindWakeServiceSafely()
            return
        }
        if (JarvisConversationService.isSessionOn.value) return
        if (!PermissionHelper.hasRecordAudioPermission(appCtx)) {
            unbindWakeServiceSafely()
            return
        }
        if (WakeWordRuntimeController.audioSessionManager.isPhoneCallActive(appCtx)) return

        val snap = WakeWordRuntimeController.runtimeSnapshot.value
        if (snap.isScreenOff && !snap.isScreenOffMonitoringEnabled) return

        // Avoid interrupting active startup/handoff/model-loading transitions
        if (snap.state in setOf(
                WakeWordRuntimeState.MODEL_LOADING,
                WakeWordRuntimeState.WAKE_WORD_DETECTED,
                WakeWordRuntimeState.SESSION_STARTING,
                WakeWordRuntimeState.SESSION_ACTIVE,
                WakeWordRuntimeState.MODEL_NOT_DOWNLOADED
            )
        ) {
            return
        }

        val modelReport = OfflineModelPersistenceManager.inspectExistingModel(appCtx)
        if (!modelReport.isValid) return

        bindWakeServiceIfNeeded()

        val serviceAlive = JarvisWakeWordService.isRunning()
        val engineCapturing = WakeWordRuntimeController.isWakeEngineRunning()
        if (!serviceAlive || !engineCapturing) {
            Log.i(
                TAG,
                "VoiceInteraction watchdog recovering wake listener (serviceAlive=$serviceAlive, engineCapturing=$engineCapturing, state=${snap.state})"
            )
            WakeWordRuntimeController.ensureBackgroundWakeWordRunning(
                appCtx,
                reason = if (!serviceAlive) "voice_interaction_watchdog" else "voice_interaction_engine_stalled"
            )
        }
    }

    override fun onLaunchVoiceAssistFromKeyguard() {
        super.onLaunchVoiceAssistFromKeyguard()
        Log.i(TAG, "onLaunchVoiceAssistFromKeyguard triggered")
        val args = Bundle().apply {
            putBoolean("from_keyguard", true)
        }
        runCatching {
            showSession(args, android.service.voice.VoiceInteractionSession.SHOW_SOURCE_ASSIST_GESTURE)
        }
    }

    override fun onShutdown() {
        Log.i(TAG, "JarvisVoiceInteractionService onShutdown")
        watchdogJob?.cancel()
        watchdogJob = null
        unbindWakeServiceSafely()
        WakeWordRuntimeController.onVoiceInteractionStateChanged(applicationContext, active = false)
        super.onShutdown()
    }

    override fun onDestroy() {
        watchdogJob?.cancel()
        watchdogJob = null
        unbindWakeServiceSafely()
        serviceScope?.cancel()
        serviceScope = null
        WakeWordRuntimeController.onVoiceInteractionStateChanged(applicationContext, active = false)
        super.onDestroy()
    }
}

