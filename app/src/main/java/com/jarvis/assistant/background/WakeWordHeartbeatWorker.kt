package com.jarvis.assistant.background

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.wake.DiagnosticEventType
import com.jarvis.assistant.wake.WakeStartReason
import com.jarvis.assistant.wake.WakeWordDiagnostics
import com.jarvis.assistant.wake.WakeWordRuntimeController
import com.jarvis.assistant.wake.WakeWordWatchdogScheduler

/**
 * 15-minute WorkManager watchdog that verifies whether [JarvisWakeWordService] is alive
 * and actively capturing before attempting recovery. When OS background-start restrictions
 * prevent starting an FGS from a Worker, [WakeWordRuntimeController] degrades cleanly to
 * a rate-limited attention notification rather than crashing.
 */
class WakeWordHeartbeatWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    companion object {
        private const val TAG = "WakeHeartbeatWorker"
        const val HEALTHY_HEARTBEAT_WINDOW_MS = 90_000L
    }

    override suspend fun doWork(): Result {
        val appCtx = applicationContext
        WakeWordDiagnostics.initialize(appCtx)
        WakeWordRuntimeController.initialize(appCtx)

        if (!WakeWordRuntimeController.isDesiredActive(appCtx)) {
            Log.d(TAG, "Wake standby not desired; skipping recovery")
            return Result.success()
        }

        if (JarvisConversationService.isSessionOn.value) {
            return Result.success()
        }

        val prefs = (appCtx as? JarvisApp)?.preferences
        val lastHeartbeatAt = prefs?.wakeLastHeartbeatAtMs ?: 0L
        val heartbeatAge = if (lastHeartbeatAt > 0L) {
            (System.currentTimeMillis() - lastHeartbeatAt).coerceAtLeast(0L)
        } else {
            Long.MAX_VALUE
        }
        val serviceAlive = JarvisWakeWordService.isRunning()
        val engineRunning = WakeWordRuntimeController.isWakeEngineRunning()

        if (serviceAlive && engineRunning && heartbeatAge < HEALTHY_HEARTBEAT_WINDOW_MS) {
            WakeWordDiagnostics.record(
                DiagnosticEventType.WATCHDOG_HEARTBEAT,
                "Worker check healthy (age=${heartbeatAge}ms)"
            )
            return Result.success()
        }

        Log.i(
            TAG,
            "Worker check detected inactive listener (serviceAlive=$serviceAlive, engine=$engineRunning, age=${heartbeatAge}ms); recovering"
        )
        WakeWordRuntimeController.ensureBackgroundWakeWordRunning(
            appCtx,
            reason = WakeStartReason.WORKER_WATCHDOG.wireName
        )
        if (WakeWordRuntimeController.isDesiredActive(appCtx)) {
            WakeWordWatchdogScheduler.scheduleKeepAliveAlarm(
                appCtx,
                reason = WakeStartReason.WORKER_WATCHDOG.wireName
            )
        }
        return Result.success()
    }
}
