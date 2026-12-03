package com.jarvis.assistant.background

import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.security.AppIdentityVerifier
import com.jarvis.assistant.util.PermissionHelper
import com.jarvis.assistant.wake.DiagnosticEventType
import com.jarvis.assistant.wake.WakeStartReason
import com.jarvis.assistant.wake.WakeWordDiagnostics
import com.jarvis.assistant.wake.WakeWordNotifications
import com.jarvis.assistant.wake.WakeWordRuntimeController
import com.jarvis.assistant.wake.WakeWordRuntimeSnapshot
import com.jarvis.assistant.wake.WakeWordRuntimeState
import com.jarvis.assistant.wake.WakeWordWatchdogScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Dedicated foreground service for offline wake-word standby monitoring
 * ("Jarvis" / "Hey Jarvis" / "জারবেস") using the downloaded Vosk model.
 *
 * Calls `startForeground()` FIRST synchronously in `onCreate` and `onStartCommand`,
 * degrades safely to `FOREGROUND_SERVICE_TYPE_SPECIAL_USE` if Android withholds background
 * microphone eligibility after reboot/kill, and integrates the hybrid alarm + WorkManager
 * watchdog.
 */
class JarvisWakeWordService : Service() {

    companion object {
        private const val TAG = "JarvisWakeWordService"

        const val ACTION_START_LISTENING = "com.jarvis.assistant.wake.START_LISTENING"
        const val ACTION_STOP_LISTENING = "com.jarvis.assistant.wake.STOP_LISTENING"
        const val ACTION_PAUSE_LISTENING = "com.jarvis.assistant.wake.PAUSE_LISTENING"
        const val ACTION_RESUME_LISTENING = "com.jarvis.assistant.wake.RESUME_LISTENING"
        const val ACTION_REFRESH_STATE = "com.jarvis.assistant.wake.REFRESH_STATE"
        const val ACTION_DETACH_DURING_SESSION = "com.jarvis.assistant.wake.DETACH_DURING_SESSION"
        const val EXTRA_REASON = "extra_reason"
        const val EXTRA_DISABLE_PREF = "extra_disable_pref"

        @Volatile
        private var instance: JarvisWakeWordService? = null

        @Volatile
        var isMicPromoted: Boolean = false
            private set

        fun isRunning(): Boolean = instance != null
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var stateObserverJob: Job? = null
    private var callRecoveryJob: Job? = null
    private var screenReceiver: BroadcastReceiver? = null
    private var partialWakeLock: PowerManager.WakeLock? = null
    private var stoppedExplicitlyOrDetached = false

    override fun onCreate() {
        super.onCreate()
        instance = this
        stoppedExplicitlyOrDetached = false
        WakeWordDiagnostics.initialize(applicationContext)
        WakeWordNotifications.ensureChannels(this)
        promoteForegroundFirst(reason = "onCreate", preferPlaceholder = true)
        registerScreenStateReceiver()
        WakeWordRuntimeController.onServiceAttached(applicationContext, attached = true)

        if (WakeWordNotifications.isStandbyChannelBlocked(this)) {
            WakeWordNotifications.postAttentionNotificationIfAllowed(
                context = this,
                cause = "standby_channel_blocked",
                title = "Standby notification channel hidden",
                message = "Re-enable \"Offline Wake Standby\" notifications so Android doesn't restrict background wake word."
            )
        }

        stateObserverJob = serviceScope.launch {
            WakeWordRuntimeController.runtimeSnapshot.collect { snapshot ->
                updateNotification(snapshot)
                syncWakeLockWithScreenAndState(
                    snapshot.state,
                    snapshot.isScreenOff,
                    snapshot.isScreenOffMonitoringEnabled
                )
                syncCallRecoveryMonitor(snapshot.state)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!AppIdentityVerifier.isTrustedRelease(this)) {
            Log.e(TAG, "Blocked wake service: untrusted release signature")
            stopSelf(startId)
            return START_NOT_STICKY
        }

        val reason = intent?.getStringExtra(EXTRA_REASON) ?: WakeStartReason.ALARM_WATCHDOG.wireName
        val promotedAsMic = promoteForegroundFirst(reason = reason, preferPlaceholder = false)
        if (!promotedAsMic) {
            val degradedOk = WakeWordRuntimeController.runtimeSnapshot.value.isSpecialUseDegraded
            if (!degradedOk) {
                stopSelf(startId)
                return START_NOT_STICKY
            }
        }

        when (intent?.action) {
            ACTION_STOP_LISTENING -> {
                stoppedExplicitlyOrDetached = true
                val disablePref = intent.getBooleanExtra(EXTRA_DISABLE_PREF, true)
                WakeWordWatchdogScheduler.cancelAllWatchdogs(applicationContext)
                WakeWordRuntimeController.stopBackgroundWakeWord(applicationContext, disablePreference = disablePref)
                releaseWakeLock()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_DETACH_DURING_SESSION -> {
                if (JarvisConversationService.isSessionOn.value) {
                    if (WakeWordRuntimeController.isDesiredActive(applicationContext)) {
                        WakeWordRuntimeController.pauseWakeWordListening("active_voice_session")
                        promoteForegroundFirst(reason = "active_voice_session", preferPlaceholder = false)
                    } else {
                        stoppedExplicitlyOrDetached = true
                        releaseWakeLock()
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                        return START_NOT_STICKY
                    }
                }
            }
            ACTION_PAUSE_LISTENING -> {
                WakeWordRuntimeController.pauseWakeWordListening(reason)
            }
            ACTION_REFRESH_STATE -> {
                WakeWordRuntimeController.refreshStatus(applicationContext)
                promoteForegroundFirst(reason = "refresh_state", preferPlaceholder = false)
            }
            ACTION_START_LISTENING,
            ACTION_RESUME_LISTENING -> {
                stoppedExplicitlyOrDetached = false
                if (intent.action == ACTION_RESUME_LISTENING) {
                    (applicationContext as? JarvisApp)?.preferences?.wakeWordDesiredActive = true
                }
                if (WakeWordRuntimeController.isDesiredActive(applicationContext)) {
                    WakeWordWatchdogScheduler.schedulePeriodicHeartbeatWorker(applicationContext)
                    WakeWordWatchdogScheduler.scheduleKeepAliveAlarm(applicationContext, reason = reason)
                    if (promotedAsMic) {
                        WakeWordRuntimeController.activateListeningInService(applicationContext, reason)
                    }
                } else {
                    stoppedExplicitlyOrDetached = true
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return START_NOT_STICKY
                }
            }
            else -> {
                stoppedExplicitlyOrDetached = false
                if (WakeWordRuntimeController.isDesiredActive(applicationContext)) {
                    WakeWordWatchdogScheduler.schedulePeriodicHeartbeatWorker(applicationContext)
                    WakeWordWatchdogScheduler.scheduleKeepAliveAlarm(applicationContext, reason = "os_sticky_restart")
                    if (promotedAsMic) {
                        WakeWordRuntimeController.activateListeningInService(applicationContext, "os_sticky_restart")
                    }
                } else {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return START_NOT_STICKY
                }
            }
        }

        return if (WakeWordRuntimeController.isDesiredActive(applicationContext)) {
            START_STICKY
        } else {
            START_NOT_STICKY
        }
    }

    inner class LocalBinder : Binder() {
        fun getService(): JarvisWakeWordService = this@JarvisWakeWordService
    }

    private val localBinder = LocalBinder()

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        val appCtx = applicationContext
        val keepListening = WakeWordRuntimeController.isDesiredActive(appCtx)
        Log.i(TAG, "onTaskRemoved: app swiped from recents (desiredActive=$keepListening)")
        if (keepListening && PermissionHelper.hasRecordAudioPermission(this)) {
            (appCtx as? JarvisApp)?.preferences?.wakeLastTaskRemovedAtMs = System.currentTimeMillis()
            WakeWordDiagnostics.record(
                DiagnosticEventType.TASK_REMOVED,
                "App swiped from Recents; arming +2s/+10s recovery alarms and keeping standby alive"
            )
            stoppedExplicitlyOrDetached = false
            WakeWordWatchdogScheduler.scheduleTaskRemovedAlarms(appCtx)
            WakeWordWatchdogScheduler.schedulePeriodicHeartbeatWorker(appCtx)
            if (promoteForegroundFirst(reason = WakeStartReason.TASK_REMOVED.wireName, preferPlaceholder = false)) {
                WakeWordRuntimeController.activateListeningInService(appCtx, WakeStartReason.TASK_REMOVED.wireName)
            }
            serviceScope.launch {
                delay(650L)
                if (!stoppedExplicitlyOrDetached &&
                    WakeWordRuntimeController.isDesiredActive(appCtx) &&
                    !JarvisConversationService.isSessionOn.value &&
                    !WakeWordRuntimeController.isWakeEngineRunning()
                ) {
                    WakeWordRuntimeController.ensureBackgroundWakeWordRunning(
                        appCtx,
                        reason = WakeStartReason.TASK_REMOVED.wireName
                    )
                }
            }
        } else {
            WakeWordDiagnostics.record(
                DiagnosticEventType.WAKE_LISTENER_STOPPED,
                "App removed from Recents and wake monitoring disabled or permission missing"
            )
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        WakeWordRuntimeController.onTrimMemory(level)
    }

    override fun onDestroy() {
        unregisterScreenStateReceiver()
        callRecoveryJob?.cancel()
        callRecoveryJob = null
        stateObserverJob?.cancel()
        stateObserverJob = null
        releaseWakeLock()
        val appCtx = applicationContext
        if (!stoppedExplicitlyOrDetached &&
            WakeWordRuntimeController.isDesiredActive(appCtx) &&
            !JarvisConversationService.isSessionOn.value
        ) {
            WakeWordDiagnostics.record(
                DiagnosticEventType.SERVICE_KILLED_OR_FORCE_STOPPED,
                "JarvisWakeWordService destroyed while standby desired; scheduling recovery alarm"
            )
            WakeWordWatchdogScheduler.scheduleKeepAliveAlarm(
                appCtx,
                delayMs = 2_500L,
                reason = "service_destroyed_recovery"
            )
        }
        WakeWordRuntimeController.onServiceAttached(appCtx, attached = false)
        isMicPromoted = false
        if (instance === this) instance = null
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder = localBinder

    private fun syncCallRecoveryMonitor(state: WakeWordRuntimeState) {
        if ((state == WakeWordRuntimeState.PAUSED || state == WakeWordRuntimeState.PAUSED_CALL) &&
            WakeWordRuntimeController.audioSessionManager.isPhoneCallActive(applicationContext)
        ) {
            if (callRecoveryJob?.isActive == true) return
            callRecoveryJob = serviceScope.launch {
                while (isActive) {
                    delay(2_000L)
                    if (!WakeWordRuntimeController.audioSessionManager.isPhoneCallActive(applicationContext)) {
                        if (!JarvisConversationService.isSessionOn.value &&
                            WakeWordRuntimeController.isDesiredActive(applicationContext)
                        ) {
                            WakeWordRuntimeController.activateListeningInService(
                                applicationContext,
                                reason = WakeStartReason.CALL_ENDED.wireName
                            )
                        }
                        break
                    }
                }
            }
        } else if (state == WakeWordRuntimeState.LISTENING ||
            state == WakeWordRuntimeState.DISABLED ||
            state == WakeWordRuntimeState.STOPPED_BY_USER
        ) {
            callRecoveryJob?.cancel()
            callRecoveryJob = null
        }
    }

    /**
     * Calls `startForeground()` synchronously with `MICROPHONE | SPECIAL_USE` (API 34+),
     * falling back cleanly to `SPECIAL_USE` when OS background microphone access is restricted.
     * Returns `true` if microphone FGS succeeded, `false` if degraded or failed.
     */
    private fun promoteForegroundFirst(reason: String, preferPlaceholder: Boolean): Boolean {
        val notification = if (preferPlaceholder) {
            WakeWordNotifications.buildPlaceholderStandbyNotification(this, isDegradedSpecialUse = false)
        } else {
            WakeWordNotifications.buildStandbyNotification(this, WakeWordRuntimeController.runtimeSnapshot.value)
        }

        return try {
            when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> {
                    startForeground(
                        WakeWordNotifications.STANDBY_NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                    )
                }
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> {
                    startForeground(
                        WakeWordNotifications.STANDBY_NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                    )
                }
                else -> {
                    startForeground(WakeWordNotifications.STANDBY_NOTIFICATION_ID, notification)
                }
            }
            if (!preferPlaceholder) {
                WakeWordRuntimeController.onForegroundServiceStartResult(
                    applicationContext,
                    specialUseDegraded = false,
                    reason = reason
                )
            }
            isMicPromoted = true
            true
        } catch (sec: SecurityException) {
            isMicPromoted = false
            Log.w(TAG, "startForeground(microphone) SecurityException ($reason): ${sec.message}")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                return try {
                    val degradedNotif = WakeWordNotifications.buildPlaceholderStandbyNotification(
                        this,
                        isDegradedSpecialUse = true
                    )
                    startForeground(
                        WakeWordNotifications.STANDBY_NOTIFICATION_ID,
                        degradedNotif,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                    )
                    WakeWordRuntimeController.onForegroundServiceStartResult(
                        applicationContext,
                        specialUseDegraded = true,
                        reason = reason
                    )
                    false
                } catch (inner: Throwable) {
                    Log.e(TAG, "startForeground(specialUse) fallback also threw: ${inner.message}")
                    false
                }
            }
            false
        } catch (t: Throwable) {
            isMicPromoted = false
            Log.e(TAG, "startForeground threw: ${t.message}")
            WakeWordDiagnostics.record(
                DiagnosticEventType.SERVICE_KILLED_OR_FORCE_STOPPED,
                "startForeground failed ($reason): ${t.message}"
            )
            false
        }
    }

    private fun registerScreenStateReceiver() {
        if (screenReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> WakeWordRuntimeController.onScreenStateChanged(applicationContext, true)
                    Intent.ACTION_SCREEN_ON,
                    Intent.ACTION_USER_PRESENT -> WakeWordRuntimeController.onScreenStateChanged(applicationContext, false)
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(receiver, filter, RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(receiver, filter)
            }
            screenReceiver = receiver
        }
    }

    private fun unregisterScreenStateReceiver() {
        screenReceiver?.let { runCatching { unregisterReceiver(it) } }
        screenReceiver = null
    }

    private fun syncWakeLockWithScreenAndState(
        state: WakeWordRuntimeState,
        isScreenOff: Boolean,
        screenOffAllowed: Boolean
    ) {
        val aggressive = (applicationContext as? JarvisApp)?.preferences?.aggressiveStandbyEnabled ?: true
        val pm = getSystemService(POWER_SERVICE) as? PowerManager
        val batterySaverOn = pm?.isPowerSaveMode == true
        val shouldHold = isScreenOff &&
            screenOffAllowed &&
            aggressive &&
            !batterySaverOn &&
            state == WakeWordRuntimeState.LISTENING
        if (shouldHold) {
            acquirePartialWakeLock()
        } else {
            releaseWakeLock()
        }
    }

    private fun acquirePartialWakeLock() {
        if (partialWakeLock?.isHeld == true) return
        runCatching {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            partialWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:WakeWordScreenOff").apply {
                setReferenceCounted(false)
                acquire(30 * 60 * 1000L)
            }
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            partialWakeLock?.takeIf { it.isHeld }?.release()
        }
        partialWakeLock = null
    }

    private fun updateNotification(snapshot: WakeWordRuntimeSnapshot) {
        runCatching {
            val nm = getSystemService(NOTIFICATION_SERVICE) as? NotificationManager ?: return
            nm.notify(
                WakeWordNotifications.STANDBY_NOTIFICATION_ID,
                WakeWordNotifications.buildStandbyNotification(this, snapshot)
            )
        }
    }
}
