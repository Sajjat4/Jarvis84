package com.jarvis.assistant.background

import android.app.AlarmManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.wake.DiagnosticEventType
import com.jarvis.assistant.wake.OfflineModelPersistenceManager
import com.jarvis.assistant.wake.WakeStartReason
import com.jarvis.assistant.wake.WakeWordDiagnostics
import com.jarvis.assistant.wake.WakeWordRuntimeController
import com.jarvis.assistant.wake.WakeWordWatchdogScheduler
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Reconciles offline wake-word metadata and restarts or supervises listening after:
 * - Device boot (`BOOT_COMPLETED`)
 * - App update (`MY_PACKAGE_REPLACED`)
 * - Hybrid watchdog alarm (`ACTION_KEEP_ALIVE_ALARM`)
 * - Exact-alarm permission granted (`ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED`)
 *
 * On Android 14+/15+ where `BOOT_COMPLETED` cannot directly start `foregroundServiceType="microphone"`
 * unless exempt, failures are safely caught, optionally degraded to `specialUse`, and surfaced
 * via a rate-limited attention notification without crashing.
 */
class WakeWordBootReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "WakeWordBootReceiver"
        private const val ACTION_EXACT_ALARM_PERMISSION_CHANGED =
            AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val supported = action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED ||
            action == WakeWordWatchdogScheduler.ACTION_KEEP_ALIVE_ALARM ||
            action == ACTION_EXACT_ALARM_PERMISSION_CHANGED
        if (!supported) return

        val appCtx = context.applicationContext
        WakeWordDiagnostics.initialize(appCtx)
        WakeWordRuntimeController.initialize(appCtx)

        if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            val pendingResult = goAsync()
            JarvisApp.instance.appScope.launch {
                try {
                    withTimeoutOrNull(8_000L) {
                        JarvisApp.instance.installedAppRegistry.warmUp()
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Post-boot app index warmup skipped: ${e.message}")
                } finally {
                    pendingResult.finish()
                }
            }
        }

        val reason = when (action) {
            Intent.ACTION_BOOT_COMPLETED -> WakeStartReason.BOOT_COMPLETED.wireName
            Intent.ACTION_MY_PACKAGE_REPLACED -> WakeStartReason.MY_PACKAGE_REPLACED.wireName
            WakeWordWatchdogScheduler.ACTION_KEEP_ALIVE_ALARM ->
                intent.getStringExtra(WakeWordWatchdogScheduler.EXTRA_ALARM_REASON)
                    ?: WakeStartReason.ALARM_WATCHDOG.wireName
            ACTION_EXACT_ALARM_PERMISSION_CHANGED -> WakeStartReason.PERMISSION_GRANTED.wireName
            else -> WakeStartReason.UNKNOWN.wireName
        }

        Log.i(TAG, "Received $action (reason=$reason); reconciling offline wake-word standby")
        WakeWordDiagnostics.record(
            DiagnosticEventType.MODEL_CHECKED,
            "System receiver $action ($reason)"
        )
        OfflineModelPersistenceManager.reconcileAndPersistMetadata(appCtx)

        if (!WakeWordRuntimeController.isDesiredActive(appCtx)) {
            Log.d(TAG, "Wake standby explicitly stopped/disabled by user; skipping auto-start")
            return
        }

        if (action == ACTION_EXACT_ALARM_PERMISSION_CHANGED) {
            WakeWordWatchdogScheduler.scheduleKeepAliveAlarm(
                appCtx,
                reason = reason
            )
        } else {
            WakeWordWatchdogScheduler.schedulePeriodicHeartbeatWorker(appCtx)
            WakeWordWatchdogScheduler.scheduleKeepAliveAlarm(
                appCtx,
                reason = reason
            )
        }

        if (!JarvisConversationService.isSessionOn.value) {
            WakeWordRuntimeController.ensureBackgroundWakeWordRunning(appCtx, reason = reason)
        }
    }
}
