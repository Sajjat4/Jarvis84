package com.jarvis.assistant.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.jarvis.assistant.R
import com.jarvis.assistant.automation.BrowserAutomationState
import com.jarvis.assistant.automation.BrowserAutomationUiState
import com.jarvis.assistant.automation.WebAutomationController
import com.jarvis.assistant.browser.JarvisBrowserActivity
import com.jarvis.assistant.security.AppIdentityVerifier
import com.jarvis.assistant.security.DomainValidator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Persistent Foreground Service (`dataSync`) that owns background browser automation lifecycle,
 * maintains a managed WakeLock, and displays live status notification with Open/Pause/Done/Stop actions.
 */
class BrowserAutomationService : Service() {

    companion object {
        private const val TAG = "BrowserAutoService"

        const val ACTION_START = "com.jarvis.assistant.browser.ACTION_START"
        const val ACTION_PAUSE_RESUME = "com.jarvis.assistant.browser.ACTION_PAUSE_RESUME"
        const val ACTION_DONE_HANDOVER = "com.jarvis.assistant.browser.ACTION_DONE_HANDOVER"
        const val ACTION_STOP = "com.jarvis.assistant.browser.ACTION_STOP"

        const val CHANNEL_ID = "jarvis_browser_automation_channel"
        const val HANDOVER_ALERT_CHANNEL_ID = "jarvis_browser_handover_alert_channel"
        const val NOTIFICATION_ID = 4421
        const val HANDOVER_NOTIFICATION_ID = 4422

        @Volatile
        private var running = false

        fun isRunning(): Boolean = running

        fun clearHandoverAlert(context: Context) {
            runCatching {
                val nm = context.applicationContext.getSystemService(NOTIFICATION_SERVICE) as? NotificationManager
                nm?.cancel(HANDOVER_NOTIFICATION_ID)
            }
        }

        fun start(context: Context) {
            val appCtx = context.applicationContext
            val intent = Intent(appCtx, BrowserAutomationService::class.java).apply {
                action = ACTION_START
            }
            runCatching {
                ContextCompat.startForegroundService(appCtx, intent)
            }.onFailure { err ->
                Log.w(TAG, "startForegroundService failed: ${err.message}")
            }
        }

        fun stop(context: Context) {
            val appCtx = context.applicationContext
            if (!running) return
            val intent = Intent(appCtx, BrowserAutomationService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { appCtx.startService(intent) }
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observerJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastAlertedHandoverSig: String = ""

    override fun onCreate() {
        super.onCreate()
        running = true
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!AppIdentityVerifier.isTrustedRelease(this)) {
            Log.e(TAG, "Blocked BrowserAutomationService: untrusted signature")
            stopSelf(startId)
            return START_NOT_STICKY
        }

        ensureChannel()
        val controller = WebAutomationController.getInstance(applicationContext)

        when (intent?.action) {
            ACTION_STOP -> {
                controller.stopAutomation("Stopped from notification")
                shutdownService()
                return START_NOT_STICKY
            }
            ACTION_PAUSE_RESUME -> {
                val state = controller.uiState.value.state
                if (state == BrowserAutomationState.USER_CONTROL || state == BrowserAutomationState.HANDOVER_REQUIRED) {
                    controller.onUserDoneWithHandover()
                } else if (controller.uiState.value.isAutomationActive) {
                    controller.pauseForManualControl("Paused from notification")
                } else {
                    controller.resumeAutomation()
                }
            }
            ACTION_DONE_HANDOVER -> {
                controller.onUserDoneWithHandover()
            }
        }

        promoteForeground(buildNotification(controller.uiState.value))
        controller.onServiceRunningChanged(true)
        acquireWakeLock()
        observeUiState(controller)
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        observerJob?.cancel()
        observerJob = null
        releaseWakeLock()
        WebAutomationController.getInstance(applicationContext).onServiceRunningChanged(false)
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun observeUiState(controller: WebAutomationController) {
        if (observerJob?.isActive == true) return
        observerJob = serviceScope.launch {
            controller.uiState.collect { ui ->
                if (ui.state == BrowserAutomationState.IDLE) {
                    clearHandoverAlert(applicationContext)
                    shutdownService()
                    return@collect
                }
                if (ui.isAutomationActive) {
                    controller.ensureWebViewTimersAwake()
                }
                val nm = getSystemService(NOTIFICATION_SERVICE) as? NotificationManager
                nm?.notify(NOTIFICATION_ID, buildNotification(ui))

                val needsHandover = ui.passwordCard != null ||
                    ui.captcha?.detected == true ||
                    ui.state == BrowserAutomationState.HANDOVER_REQUIRED
                if (needsHandover) {
                    val sig = "${ui.state}|${ui.currentUrl}|${ui.passwordCard?.origin.orEmpty()}|${ui.captcha?.kind?.name.orEmpty()}"
                    val shouldNotifyAlert = !JarvisBrowserActivity.isForeground || isDeviceLockedOrScreenOff()
                    if (shouldNotifyAlert && lastAlertedHandoverSig != sig) {
                        lastAlertedHandoverSig = sig
                        nm?.notify(HANDOVER_NOTIFICATION_ID, buildHandoverAlertNotification(ui))
                    }
                } else {
                    lastAlertedHandoverSig = ""
                    clearHandoverAlert(applicationContext)
                }
            }
        }
    }

    private fun isDeviceLockedOrScreenOff(): Boolean {
        val km = getSystemService(KEYGUARD_SERVICE) as? android.app.KeyguardManager
        val pm = getSystemService(POWER_SERVICE) as? PowerManager
        return (km?.isKeyguardLocked == true) || (pm?.isInteractive == false)
    }

    private fun shutdownService() {
        releaseWakeLock()
        lastAlertedHandoverSig = ""
        clearHandoverAlert(applicationContext)
        WebAutomationController.getInstance(applicationContext).onServiceRunningChanged(false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun promoteForeground(notification: Notification) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "startForeground dataSync fallback: ${t.message}")
            runCatching { startForeground(NOTIFICATION_ID, notification) }
        }
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.browser_service_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.browser_service_channel_desc)
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
            }
            nm.createNotificationChannel(channel)
        }
        if (nm.getNotificationChannel(HANDOVER_ALERT_CHANNEL_ID) == null) {
            val alertChannel = NotificationChannel(
                HANDOVER_ALERT_CHANNEL_ID,
                getString(R.string.browser_handover_alert_channel_name),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = getString(R.string.browser_handover_alert_channel_desc)
                enableVibration(true)
            }
            nm.createNotificationChannel(alertChannel)
        }
    }

    private fun buildNotification(ui: BrowserAutomationUiState): Notification {
        val openIntent = Intent(this, JarvisBrowserActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            4401,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, BrowserAutomationService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this,
            4402,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val isHandover = ui.state == BrowserAutomationState.HANDOVER_REQUIRED ||
            ui.state == BrowserAutomationState.USER_CONTROL

        val toggleIntent = Intent(this, BrowserAutomationService::class.java).apply {
            action = if (isHandover) ACTION_DONE_HANDOVER else ACTION_PAUSE_RESUME
        }
        val togglePending = PendingIntent.getService(
            this,
            4403,
            toggleIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val domainLabel = DomainValidator.extractDisplayDomain(ui.currentUrl).ifBlank { "Smart Browser" }
        val title = when (ui.state) {
            BrowserAutomationState.HANDOVER_REQUIRED,
            BrowserAutomationState.USER_CONTROL ->
                getString(R.string.browser_notif_handover_title, domainLabel)
            BrowserAutomationState.COMPLETED ->
                getString(R.string.browser_notif_done_title, domainLabel)
            else ->
                getString(R.string.browser_notif_active_title, domainLabel)
        }
        val toggleLabel = when {
            isHandover -> getString(R.string.browser_action_done)
            ui.isAutomationActive -> getString(R.string.browser_action_pause)
            else -> getString(R.string.browser_action_resume)
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(ui.statusMessage)
            .setContentIntent(openPending)
            .setOngoing(ui.isAutomationActive || isHandover)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .addAction(0, toggleLabel, togglePending)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, getString(R.string.browser_action_stop), stopPending)
            .build()
    }

    private fun buildHandoverAlertNotification(ui: BrowserAutomationUiState): Notification {
        val openIntent = Intent(this, JarvisBrowserActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            4411,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val domainLabel = DomainValidator.extractDisplayDomain(ui.currentUrl).ifBlank { "Smart Browser" }
        val bodyText = if (ui.passwordCard != null) {
            getString(R.string.browser_handover_password_prompt)
        } else {
            ui.captcha?.reason?.ifBlank { ui.statusMessage } ?: ui.statusMessage
        }
        return NotificationCompat.Builder(this, HANDOVER_ALERT_CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(getString(R.string.browser_notif_handover_title, domainLabel))
            .setContentText(bodyText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(bodyText))
            .setContentIntent(openPending)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .build()
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        runCatching {
            val pm = getSystemService(POWER_SERVICE) as? PowerManager ?: return
            wakeLock = pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "$packageName:JarvisBrowserAutomation"
            ).apply {
                setReferenceCounted(false)
                acquire(30 * 60 * 1000L)
            }
        }
    }

    private fun releaseWakeLock() {
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null
    }
}
