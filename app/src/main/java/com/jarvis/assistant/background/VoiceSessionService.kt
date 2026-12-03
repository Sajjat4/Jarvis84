package com.jarvis.assistant.background

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.R
import com.jarvis.assistant.automation.session.SessionStateManager
import com.jarvis.assistant.automation.state.CentralTaskState
import com.jarvis.assistant.automation.state.CentralTaskStateManager
import com.jarvis.assistant.automation.state.TaskExecutionState
import com.jarvis.assistant.ui.agent.FloatingVoiceController
import com.jarvis.assistant.ui.home.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Dedicated Foreground Service handling persistent voice sessions AND background
 * autonomous task overlays/Dynamic Island across app switching & process recreation.
 */
class VoiceSessionService : Service() {

    companion object {
        const val TAG = "VoiceSessionService"
        const val ACTION_START_VOICE = "com.jarvis.assistant.START_VOICE_SESSION"
        const val ACTION_START_TASK_ISLAND = "com.jarvis.assistant.START_TASK_ISLAND"
        const val ACTION_STOP_VOICE = "com.jarvis.assistant.STOP_VOICE_SESSION"
        const val ACTION_FORCE_STOP_VOICE = "com.jarvis.assistant.FORCE_STOP_VOICE_SESSION"
        const val ACTION_PAUSE_VOICE = "com.jarvis.assistant.PAUSE_VOICE_SESSION"
        const val ACTION_RESUME_VOICE = "com.jarvis.assistant.RESUME_VOICE_SESSION"

        private const val CHANNEL_ID = "voice_session_channel"
        private const val NOTIFICATION_ID = 42

        @Volatile
        private var instance: VoiceSessionService? = null

        private val commandSeq = java.util.concurrent.atomic.AtomicLong(0L)
        private val latestStartSeq = java.util.concurrent.atomic.AtomicLong(0L)

        const val EXTRA_CMD_SEQ = "extra_cmd_seq"
        const val EXTRA_FROM_INTERNAL = "extra_from_internal"

        fun isRunning(): Boolean = instance != null

        internal fun resetCommandSequencesForTests() {
            commandSeq.set(0L)
            latestStartSeq.set(0L)
        }

        internal fun shouldIgnoreStaleStopCommand(stopSeq: Long, latestStart: Long): Boolean {
            return stopSeq > 0L && stopSeq < latestStart
        }

        /**
         * Pure-Kotlin Dynamic Island visibility policy used by [VoiceSessionService] and verified in tests.
         */
        fun shouldShowDynamicIsland(
            sessionOn: Boolean,
            isForeground: Boolean,
            isDynamicIslandEnabled: Boolean,
            isFloatingVoiceControlEnabled: Boolean,
            activeTask: CentralTaskState?,
            nowMs: Long = System.currentTimeMillis(),
            isScreenSharing: Boolean = false,
            isStandby: Boolean = false
        ): Boolean {
            if (!isDynamicIslandEnabled && !isFloatingVoiceControlEnabled) return false
            val hasVisibleTask = activeTask?.shouldDisplayInOverlay(nowMs) == true
            val hasActiveWork = hasVisibleTask && activeTask?.state?.isActiveWork == true
            if (isStandby) {
                if (hasActiveWork && isDynamicIslandEnabled && !isForeground) return true
                if (isScreenSharing && !isForeground) return true
                return false
            }
            if (hasVisibleTask && !isForeground) return true
            if (hasActiveWork && isDynamicIslandEnabled) {
                return true
            }
            if (isScreenSharing && !isForeground) return true
            return sessionOn && !isForeground
        }

        fun ensureOverlayIfNeeded(context: Context) {
            val appCtx = context.applicationContext
            val prefs = (appCtx as? JarvisApp)?.preferences ?: return
            if (!prefs.isDynamicIslandEnabled && !prefs.isFloatingVoiceControlEnabled) return
            if (!com.jarvis.assistant.util.PermissionHelper.hasOverlayPermission(appCtx)) return

            val activeTask = CentralTaskStateManager.activeTask.value
            val shouldShow = shouldShowDynamicIsland(
                sessionOn = JarvisConversationService.isSessionOn.value,
                isForeground = JarvisApp.isAppForeground.value,
                isDynamicIslandEnabled = prefs.isDynamicIslandEnabled,
                isFloatingVoiceControlEnabled = prefs.isFloatingVoiceControlEnabled,
                activeTask = activeTask,
                isScreenSharing = com.jarvis.assistant.vision.ScreenCaptureManager.getInstance().isSharing.value,
                isStandby = JarvisConversationService.isStandby.value
            )
            if (shouldShow && (!isRunning() || !FloatingVoiceController.hasActiveOverlay())) {
                val forTask = activeTask?.shouldDisplayInOverlay() == true
                start(appCtx, forTask = forTask)
            }
        }

        fun start(context: Context, forTask: Boolean = false) {
            val seq = commandSeq.incrementAndGet()
            latestStartSeq.set(seq)
            val intent = Intent(context, VoiceSessionService::class.java).apply {
                action = if (forTask) ACTION_START_TASK_ISLAND else ACTION_START_VOICE
                putExtra(EXTRA_CMD_SEQ, seq)
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to start VoiceSessionService: ${e.message}")
            }
        }

        fun stop(context: Context, fromInternal: Boolean = false) {
            // Do NOT kill background Dynamic Island service if an automation task or terminal hold is still active!
            if (fromInternal && CentralTaskStateManager.hasVisibleTask()) {
                Log.i(TAG, "Keeping VoiceSessionService alive because a background task is still visible")
                return
            }
            val seq = commandSeq.incrementAndGet()
            val intent = Intent(context, VoiceSessionService::class.java).apply {
                action = ACTION_STOP_VOICE
                putExtra(EXTRA_FROM_INTERNAL, fromInternal)
                putExtra(EXTRA_CMD_SEQ, seq)
            }
            try {
                context.startService(intent)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to stop VoiceSessionService: ${e.message}")
            }
        }

        fun stopOnHangUp(context: Context) {
            CentralTaskStateManager.clearOnHangUp("Hung up by user")
            FloatingVoiceController.resetPassThrough()
            val svc = instance
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                svc?.floatingVoiceController?.hide()
                FloatingVoiceController.forceHideActive()
            } else {
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    svc?.floatingVoiceController?.hide()
                    FloatingVoiceController.forceHideActive()
                }
            }
            val seq = commandSeq.incrementAndGet()
            val intent = Intent(context, VoiceSessionService::class.java).apply {
                action = ACTION_FORCE_STOP_VOICE
                putExtra(EXTRA_CMD_SEQ, seq)
            }
            try {
                context.startService(intent)
            } catch (_: Exception) {
                try {
                    context.stopService(Intent(context, VoiceSessionService::class.java))
                } catch (_: Exception) {}
            }
        }

        fun refreshOverlay() {
            val svc = instance ?: return
            svc.serviceScope.launch(Dispatchers.Main) {
                svc.floatingVoiceController?.refreshAppearance()
            }
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var floatingVoiceController: FloatingVoiceController? = null
    private var syncJob: Job? = null
    private var audioLevelJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        createNotificationChannel()
        acquireLocks()
        floatingVoiceController = FloatingVoiceController(this)
        startStateObservers()
    }

    private fun startStateObservers() {
        if (syncJob?.isActive == true && audioLevelJob?.isActive == true) return
        syncJob?.cancel()
        audioLevelJob?.cancel()

        // Observe SessionStateManager, CentralTaskStateManager, ScreenCapture, Standby, and app foreground state together
        syncJob = serviceScope.launch {
            combine(
                combine(
                    SessionStateManager.voiceState,
                    JarvisApp.isAppForeground,
                    JarvisConversationService.isSessionOn
                ) { state, isForeground, sessionOn ->
                    Triple(state, isForeground, sessionOn)
                },
                combine(
                    CentralTaskStateManager.activeTask,
                    com.jarvis.assistant.vision.ScreenCaptureManager.getInstance().isSharing,
                    JarvisConversationService.isStandby
                ) { activeTask, isScreenSharing, isStandby ->
                    Triple(activeTask, isScreenSharing, isStandby)
                }
            ) { (state, isForeground, sessionOn), (activeTask, isScreenSharing, isStandby) ->
                val prefs = (application as JarvisApp).preferences
                val showIsland = shouldShowDynamicIsland(
                    sessionOn = sessionOn,
                    isForeground = isForeground,
                    isDynamicIslandEnabled = prefs.isDynamicIslandEnabled,
                    isFloatingVoiceControlEnabled = prefs.isFloatingVoiceControlEnabled,
                    activeTask = activeTask,
                    isScreenSharing = isScreenSharing,
                    isStandby = isStandby
                )
                Triple(showIsland, state, activeTask)
            }.collect { (showIsland, state, activeTask) ->
                updatePersistentNotification(activeTask)
                if (showIsland) {
                    var attachedNow = floatingVoiceController?.show() == true
                    if (!attachedNow) {
                        kotlinx.coroutines.delay(180L)
                        attachedNow = floatingVoiceController?.show() == true
                    }
                    if (attachedNow) {
                        floatingVoiceController?.syncWithCentralTask(activeTask, state)
                    }
                } else {
                    floatingVoiceController?.hide()
                }
            }
        }

        // Forward full spectral audio levels only while floating Dynamic Island overlay is actually active on screen
        audioLevelJob = serviceScope.launch {
            var lastPushMs = 0L
            var lastWasZero = true
            SessionStateManager.audioFrequency.collect { freq ->
                val controller = floatingVoiceController ?: return@collect
                if (!com.jarvis.assistant.ui.agent.FloatingVoiceController.hasActiveOverlay()) return@collect
                val isZero = freq.amplitude <= 0.01f
                if (isZero && lastWasZero) return@collect
                val now = android.os.SystemClock.elapsedRealtime()
                if (!isZero && now - lastPushMs < 42L) return@collect
                lastPushMs = now
                lastWasZero = isZero
                controller.updateAudioSpectrum(freq.amplitude, freq.bass, freq.high)
            }
        }
    }

    private fun evaluateCurrentShowIsland(): Boolean {
        val prefs = (application as JarvisApp).preferences
        return shouldShowDynamicIsland(
            sessionOn = JarvisConversationService.isSessionOn.value,
            isForeground = JarvisApp.isAppForeground.value,
            isDynamicIslandEnabled = prefs.isDynamicIslandEnabled,
            isFloatingVoiceControlEnabled = prefs.isFloatingVoiceControlEnabled,
            activeTask = CentralTaskStateManager.activeTask.value,
            isScreenSharing = com.jarvis.assistant.vision.ScreenCaptureManager.getInstance().isSharing.value,
            isStandby = JarvisConversationService.isStandby.value
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val isTaskIslandIntent = intent?.action == ACTION_START_TASK_ISLAND
        val intentSeq = intent?.getLongExtra(EXTRA_CMD_SEQ, 0L) ?: 0L
        ensureForegroundNotification(CentralTaskStateManager.activeTask.value, isTaskIslandIntent)
        startStateObservers()

        when (intent?.action) {
            ACTION_START_VOICE, ACTION_START_TASK_ISLAND -> {
                if (intentSeq > latestStartSeq.get()) {
                    latestStartSeq.set(intentSeq)
                }
                Log.i(TAG, "Persistent background session/task island confirmed (${intent.action})")
                val currentTask = CentralTaskStateManager.activeTask.value
                if (evaluateCurrentShowIsland()) {
                    val shown = floatingVoiceController?.show() == true
                    if (shown) {
                        floatingVoiceController?.syncWithCentralTask(currentTask, SessionStateManager.voiceState.value)
                        if (isTaskIslandIntent) {
                            floatingVoiceController?.triggerStartingOrMarkingPulse()
                        }
                    } else {
                        serviceScope.launch {
                            kotlinx.coroutines.delay(180L)
                            if (evaluateCurrentShowIsland() && floatingVoiceController?.show() == true) {
                                floatingVoiceController?.syncWithCentralTask(
                                    CentralTaskStateManager.activeTask.value,
                                    SessionStateManager.voiceState.value
                                )
                            }
                        }
                    }
                }
            }
            ACTION_PAUSE_VOICE -> {
                SessionStateManager.requestPause()
            }
            ACTION_RESUME_VOICE -> {
                SessionStateManager.requestResume()
            }
            ACTION_STOP_VOICE -> {
                if (shouldIgnoreStaleStopCommand(intentSeq, latestStartSeq.get()) || evaluateCurrentShowIsland()) {
                    Log.i(TAG, "Ignoring stale/superseded ACTION_STOP_VOICE (stopSeq=$intentSeq, latestStart=${latestStartSeq.get()})")
                    return START_STICKY
                }
                val fromInternal = intent.getBooleanExtra(EXTRA_FROM_INTERNAL, false)
                if (fromInternal && CentralTaskStateManager.hasVisibleTask()) {
                    return START_STICKY
                }
                if (!fromInternal) {
                    SessionStateManager.requestHangUp()
                }
                FloatingVoiceController.resetPassThrough()
                floatingVoiceController?.hide()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_FORCE_STOP_VOICE -> {
                if (shouldIgnoreStaleStopCommand(intentSeq, latestStartSeq.get())) {
                    Log.i(TAG, "Ignoring stale ACTION_FORCE_STOP_VOICE (stopSeq=$intentSeq < latestStart=${latestStartSeq.get()})")
                    return START_STICKY
                }
                FloatingVoiceController.resetPassThrough()
                floatingVoiceController?.hide()
                FloatingVoiceController.forceHideActive()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
        }

        return START_STICKY
    }

    private fun ensureForegroundNotification(activeTask: CentralTaskState?, isTaskIslandIntent: Boolean = false) {
        val notification = buildPersistentNotification(activeTask)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                // JarvisConversationService owns MICROPHONE FGS; VoiceSessionService only needs MEDIA_PLAYBACK
                // so Android 14-16 allows starting/restarting cleanly when backgrounded or after hang-up.
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            } catch (e: Exception) {
                Log.w(TAG, "Foreground service start failed, falling back: ${e.message}")
                com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logError(
                    action = "voice_session_fgs_fallback",
                    detail = e.message ?: "startForeground failed"
                )
                try {
                    startForeground(NOTIFICATION_ID, notification)
                } catch (_: Exception) {}
            }
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updatePersistentNotification(activeTask: CentralTaskState?) {
        try {
            val manager = getSystemService(NotificationManager::class.java) ?: return
            manager.notify(NOTIFICATION_ID, buildPersistentNotification(activeTask))
        } catch (_: Exception) {}
    }

    private fun buildPersistentNotification(activeTask: CentralTaskState?): Notification {
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = if (activeTask != null && activeTask.state != TaskExecutionState.IDLE) {
            "JARVIS · ${activeTask.state.label} (${activeTask.progressPercent}%)"
        } else {
            "JARVIS Voice Session Active"
        }
        val body = if (activeTask != null && activeTask.state != TaskExecutionState.IDLE) {
            "[${activeTask.taskId.takeLast(6)}] ${activeTask.command.ifBlank { activeTask.currentStep }}"
        } else {
            "Persistent voice & automation control active in background"
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(body)
            .setSmallIcon(R.drawable.ic_sparkle)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Voice & Automation Service",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps Dynamic Island, voice streaming, and background automation active"
                setShowBadge(false)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(channel)
        }
    }

    private fun acquireLocks() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Jarvis::VoiceSessionWakeLock").apply {
                acquire(60 * 60 * 1000L)
            }
        } catch (e: Exception) {
            Log.w(TAG, "WakeLock acquisition failed: ${e.message}")
        }

        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            wifiLock = wm?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "Jarvis::VoiceSessionWifiLock")?.apply {
                acquire()
            }
        } catch (e: Exception) {
            Log.w(TAG, "WifiLock acquisition failed: ${e.message}")
        }
    }

    override fun onDestroy() {
        instance = null
        syncJob?.cancel()
        audioLevelJob?.cancel()
        floatingVoiceController?.hide()
        floatingVoiceController = null
        wakeLock?.takeIf { it.isHeld }?.release()
        wakeLock = null
        wifiLock?.takeIf { it.isHeld }?.release()
        wifiLock = null
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
