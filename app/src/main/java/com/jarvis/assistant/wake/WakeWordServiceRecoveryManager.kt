package com.jarvis.assistant.wake

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import com.jarvis.assistant.util.PermissionHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Bounded exponential backoff & recovery planner for offline wake-word listening.
 * Prevents infinite busy-retry spin loops while ensuring automatic recovery from
 * transient microphone contention, focus interruptions, or service restarts.
 */
class WakeWordServiceRecoveryManager(
    private val maxRetryAttempts: Int = DEFAULT_BACKOFF_SCHEDULE_MS.size,
    private val baseDelayMs: Long? = null,
    private val maxDelayMs: Long = 30_000L
) {
    private var attemptCount = 0
    private var recoveryJob: Job? = null

    fun currentAttemptCount(): Int = attemptCount

    fun reset() {
        attemptCount = 0
        recoveryJob?.cancel()
        recoveryJob = null
    }

    fun nextBackoffDelayMs(): Long? {
        if (attemptCount >= maxRetryAttempts) return null
        val computed = if (baseDelayMs != null) {
            val shift = attemptCount.coerceAtMost(6)
            (baseDelayMs shl shift).coerceAtMost(maxDelayMs)
        } else {
            val idx = attemptCount.coerceAtMost(DEFAULT_BACKOFF_SCHEDULE_MS.lastIndex)
            DEFAULT_BACKOFF_SCHEDULE_MS[idx].coerceAtMost(maxDelayMs)
        }
        attemptCount++
        return computed
    }

    fun scheduleRecovery(
        scope: CoroutineScope,
        reason: String,
        onAttemptRecovery: suspend (attempt: Int) -> Boolean,
        onExhausted: (reason: String) -> Unit
    ): Boolean {
        val delayMs = nextBackoffDelayMs()
        if (delayMs == null) {
            WakeWordDiagnostics.record(
                DiagnosticEventType.WAKE_LISTENER_STOPPED,
                "Recovery attempts exhausted ($maxRetryAttempts) for: $reason"
            )
            onExhausted(reason)
            return false
        }
        val currentAttempt = attemptCount
        recoveryJob?.cancel()
        recoveryJob = scope.launch {
            val startedAt = System.currentTimeMillis()
            WakeWordDiagnostics.record(
                DiagnosticEventType.RUNTIME_STATE_CHANGED,
                "Scheduled recovery #$currentAttempt in ${delayMs}ms ($reason)"
            )
            delay(delayMs)
            val recovered = onAttemptRecovery(currentAttempt)
            if (recovered) {
                WakeWordDiagnostics.recordRecoveryDuration(System.currentTimeMillis() - startedAt)
                WakeWordDiagnostics.record(
                    DiagnosticEventType.SERVICE_RECOVERED,
                    "Recovered wake listener on attempt #$currentAttempt ($reason)"
                )
                reset()
            }
        }
        return true
    }

    companion object {
        val DEFAULT_BACKOFF_SCHEDULE_MS = listOf(
            200L,
            500L,
            1_000L,
            2_000L,
            5_000L,
            10_000L,
            20_000L,
            30_000L
        )

        /**
         * Inspects Android OS restrictions (Android 14+ while-in-use microphone FGS rules,
         * battery optimization, and background restrictions) for honest diagnostics.
         */
        fun describePlatformEligibility(context: Context, isVoiceInteractionActive: Boolean): String {
            val appCtx = context.applicationContext
            val batteryIgnored = PermissionHelper.hasBatteryOptimizationPermission(appCtx)
            val hasMic = PermissionHelper.hasRecordAudioPermission(appCtx)
            val am = appCtx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val bgRestricted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                am?.isBackgroundRestricted == true
            } else {
                false
            }
            return buildString {
                append("micPerm=$hasMic")
                append(", batteryUnrestricted=$batteryIgnored")
                append(", bgRestricted=$bgRestricted")
                append(", voiceInteractionActive=$isVoiceInteractionActive")
                append(", sdk=${Build.VERSION.SDK_INT}")
            }
        }
    }
}
