package com.jarvis.assistant.wake

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.jarvis.assistant.background.WakeWordBootReceiver
import com.jarvis.assistant.background.WakeWordHeartbeatWorker
import java.util.concurrent.TimeUnit

/**
 * Coordinates the hybrid resurrection watchdog for always-on offline wake-word standby:
 * 1. Exact/doze-aware [AlarmManager] keep-alive & task-removed recovery alarms
 *    (with `canScheduleExactAlarms()` guard on Android 12+/14+ and `SecurityException` fallback).
 * 2. 15-minute [WorkManager] heartbeat worker ([WakeWordHeartbeatWorker]) that checks liveness
 *    first and never interrupts a healthy listener.
 */
object WakeWordWatchdogScheduler {

    private const val TAG = "WakeWatchdogSched"
    const val ACTION_KEEP_ALIVE_ALARM = "com.jarvis.assistant.wake.KEEP_ALIVE_ALARM"
    const val EXTRA_ALARM_REASON = "extra_alarm_reason"
    const val UNIQUE_HEARTBEAT_WORK_NAME = "jarvis_wake_heartbeat_watchdog"

    const val REQUEST_CODE_KEEP_ALIVE = 4301
    const val REQUEST_CODE_TASK_REMOVED_2S = 4302
    const val REQUEST_CODE_TASK_REMOVED_10S = 4303

    const val DEFAULT_KEEP_ALIVE_INTERVAL_MS = 5 * 60 * 1000L

    fun canScheduleExactAlarmsCompat(alarmManager: AlarmManager?): Boolean {
        if (alarmManager == null) return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { alarmManager.canScheduleExactAlarms() }.getOrDefault(false)
        } else {
            true
        }
    }

    /**
     * Schedules a single keep-alive or resurrection alarm after [delayMs].
     * Returns true if scheduled (exact or inexact idle-allowed), false if AlarmManager unavailable.
     */
    fun scheduleKeepAliveAlarm(
        context: Context,
        delayMs: Long = DEFAULT_KEEP_ALIVE_INTERVAL_MS,
        reason: String = WakeStartReason.ALARM_WATCHDOG.wireName,
        requestCode: Int = REQUEST_CODE_KEEP_ALIVE,
        nowProvider: () -> Long = System::currentTimeMillis
    ): Boolean {
        val appCtx = context.applicationContext
        val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return false
        val triggerAt = nowProvider() + delayMs.coerceAtLeast(1_000L)
        val pending = buildAlarmPendingIntent(appCtx, requestCode, reason)
        val canExact = canScheduleExactAlarmsCompat(am)

        val modeUsed = try {
            if (canExact) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pending)
                "exact_and_allow_while_idle"
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pending)
                "inexact_and_allow_while_idle"
            }
        } catch (sec: SecurityException) {
            Log.w(TAG, "Exact alarm SecurityException ($reason): ${sec.message}; falling back to setAndAllowWhileIdle")
            runCatching {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pending)
            }.onFailure {
                return false
            }
            "fallback_inexact_security_exception"
        } catch (t: Throwable) {
            Log.w(TAG, "Failed scheduling alarm ($reason): ${t.message}")
            return false
        }

        WakeWordDiagnostics.record(
            DiagnosticEventType.ALARM_SCHEDULED,
            "Scheduled $modeUsed in ${delayMs}ms (req=$requestCode, reason=$reason)"
        )
        return true
    }

    fun scheduleTaskRemovedAlarms(
        context: Context,
        nowProvider: () -> Long = System::currentTimeMillis
    ) {
        scheduleKeepAliveAlarm(
            context = context,
            delayMs = 2_000L,
            reason = WakeStartReason.TASK_REMOVED.wireName,
            requestCode = REQUEST_CODE_TASK_REMOVED_2S,
            nowProvider = nowProvider
        )
        scheduleKeepAliveAlarm(
            context = context,
            delayMs = 10_000L,
            reason = WakeStartReason.TASK_REMOVED.wireName,
            requestCode = REQUEST_CODE_TASK_REMOVED_10S,
            nowProvider = nowProvider
        )
    }

    fun schedulePeriodicHeartbeatWorker(context: Context): Boolean {
        val appCtx = context.applicationContext
        return try {
            val request = PeriodicWorkRequestBuilder<WakeWordHeartbeatWorker>(
                15,
                TimeUnit.MINUTES
            ).build()
            WorkManager.getInstance(appCtx).enqueueUniquePeriodicWork(
                UNIQUE_HEARTBEAT_WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request
            )
            true
        } catch (t: Throwable) {
            Log.w(TAG, "Failed scheduling periodic WorkManager watchdog: ${t.message}")
            false
        }
    }

    fun cancelAllWatchdogs(context: Context) {
        val appCtx = context.applicationContext
        val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        if (am != null) {
            for (req in listOf(
                REQUEST_CODE_KEEP_ALIVE,
                REQUEST_CODE_TASK_REMOVED_2S,
                REQUEST_CODE_TASK_REMOVED_10S
            )) {
                runCatching {
                    val intent = Intent(appCtx, WakeWordBootReceiver::class.java).apply {
                        action = ACTION_KEEP_ALIVE_ALARM
                    }
                    val pi = PendingIntent.getBroadcast(
                        appCtx,
                        req,
                        intent,
                        PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
                    )
                    if (pi != null) {
                        am.cancel(pi)
                        pi.cancel()
                    }
                }
            }
        }
        runCatching {
            WorkManager.getInstance(appCtx).cancelUniqueWork(UNIQUE_HEARTBEAT_WORK_NAME)
        }
    }

    private fun buildAlarmPendingIntent(
        context: Context,
        requestCode: Int,
        reason: String
    ): PendingIntent {
        val intent = Intent(context, WakeWordBootReceiver::class.java).apply {
            action = ACTION_KEEP_ALIVE_ALARM
            putExtra(EXTRA_ALARM_REASON, reason)
        }
        return PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}
