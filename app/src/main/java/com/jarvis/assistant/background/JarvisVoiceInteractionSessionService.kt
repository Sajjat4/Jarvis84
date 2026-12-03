package com.jarvis.assistant.background

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.util.Log
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import com.jarvis.assistant.automation.session.SessionStateManager
import com.jarvis.assistant.wake.DiagnosticEventType
import com.jarvis.assistant.wake.WakeWordDiagnostics
import com.jarvis.assistant.wake.WakeWordRuntimeController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * Handles system-level Assistant invocations (power button / home gesture / keyguard assist)
 * cleanly through standard [VoiceInteractionSessionService] + [VoiceInteractionSession].
 */
class JarvisVoiceInteractionSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession {
        return JarvisAssistantSession(this)
    }
}

class JarvisAssistantSession(context: Context) : VoiceInteractionSession(context) {

    companion object {
        private const val TAG = "JarvisAssistSession"
    }

    private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var launchJob: Job? = null

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        val sessionId = "assist_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}"
        Log.i(TAG, "System assistant session shown (flags=$showFlags, sessionId=$sessionId)")
        WakeWordDiagnostics.record(
            DiagnosticEventType.MICROPHONE_HANDOFF_STARTED,
            "System assist gesture invoked session=$sessionId"
        )
        SessionStateManager.notifyWakeWordDetected(sessionId, "System Assist")

        val appCtx = context.applicationContext
        val prefs = (appCtx as? com.jarvis.assistant.JarvisApp)?.preferences
        val isWakeEnabled = WakeWordRuntimeController.isBackgroundMonitoringEnabled(appCtx)
        val shouldSave = com.jarvis.assistant.wake.WakeCallCapturePolicy.shouldCapture(
            saveEnabled = prefs?.saveWakeWordCallAudioEnabled ?: true,
            onlyWhenClosedAndDefaultAssistant = prefs?.saveWakeAudioOnlyClosedAssistant ?: true,
            isAppForeground = com.jarvis.assistant.JarvisApp.isAppForeground.value,
            isDefaultAssistant = true,
            isVoiceInteractionActive = true,
            isWakeWordEnabled = isWakeEnabled
        )
        if (shouldSave) {
            val snap = WakeWordRuntimeController.runtimeSnapshot.value
            val sensLabel = WakeWordRuntimeController.getWakeSensitivity(appCtx).prefValue
            val detail = com.jarvis.assistant.wake.WakeCallRecordingStore.buildDiagnosticReason(
                outcome = com.jarvis.assistant.wake.WakeCallOutcome.SYSTEM_ASSIST,
                reasonCode = "voice_interaction_on_show",
                recognizedText = "System Assist (flags=$showFlags)",
                confidence = 1.0,
                sensitivity = sensLabel,
                modelLoaded = snap.modelReady,
                modelTitle = snap.modelTitle,
                rawRms = 0f
            )
            com.jarvis.assistant.wake.WakeCallRecordingStore.recordCaptureAsync(
                context = appCtx,
                pcmBytes = ByteArray(0),
                durationMs = 0L,
                recognizedText = "System Assist (flags=$showFlags)",
                outcome = com.jarvis.assistant.wake.WakeCallOutcome.SYSTEM_ASSIST,
                reasonCode = "voice_interaction_on_show",
                reasonDetail = detail,
                confidence = 1.0,
                rawRms = 0f,
                boostedRms = 0f,
                peakNormalized = 0f,
                noiseFloor = 0f,
                gateThreshold = 0f,
                avgPreampGain = 1.0f,
                sensitivity = sensLabel,
                modelId = snap.modelId,
                modelTitle = snap.modelTitle,
                isModelLoaded = snap.modelReady,
                isDefaultAssistant = true,
                isVoiceInteractionActive = true,
                isAppClosed = !com.jarvis.assistant.JarvisApp.isAppForeground.value,
                isWakeWordEnabled = isWakeEnabled,
                isScreenOff = snap.isScreenOff,
                audioRoute = snap.activeAudioRoute,
                sourceType = "SYSTEM_ASSIST"
            )
        }

        launchJob?.cancel()
        launchJob = sessionScope.launch {
            WakeWordRuntimeController.pauseWakeWordAndAwaitRelease("system_assist_session")
            val intent = Intent(context, JarvisConversationService::class.java).apply {
                action = JarvisConversationService.ACTION_START_CONVERSATION
                putExtra(JarvisConversationService.EXTRA_WAKE_TRIGGERED, true)
                putExtra(JarvisConversationService.EXTRA_WAKE_SESSION_ID, sessionId)
                putExtra(JarvisConversationService.EXTRA_WAKE_PHRASE, "System Assist")
            }
            val started = runCatching {
                ContextCompat.startForegroundService(context, intent)
                true
            }.onFailure { err ->
                Log.e(TAG, "Unable to launch JarvisConversationService from assist session: ${err.message}")
            }.getOrDefault(false)

            if (started) {
                delay(20L)
            }
            runCatching { hide() }
        }
    }

    override fun onDestroy() {
        launchJob?.cancel()
        sessionScope.cancel()
        super.onDestroy()
    }

    override fun onCreateContentView(): View {
        return View(context).apply {
            alpha = 0f
            layoutParams = ViewGroup.LayoutParams(1, 1)
        }
    }
}

