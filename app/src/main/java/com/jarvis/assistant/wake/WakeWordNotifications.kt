package com.jarvis.assistant.wake

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.R
import com.jarvis.assistant.background.JarvisWakeWordService
import com.jarvis.assistant.ui.home.MainActivity

/**
 * Dual-channel notification manager for offline wake-word standby:
 * - [CHANNEL_STANDBY] (`IMPORTANCE_MIN`): silent persistent ongoing status with Pause & Open actions.
 * - [CHANNEL_ATTENTION] (`IMPORTANCE_HIGH`): high-priority alerts for recovery ("Tap to resume"),
 *   blocked standby channels, and lockscreen Full-Screen Intent wakes.
 */
object WakeWordNotifications {

    const val CHANNEL_STANDBY = "jarvis_wake_word_standby"
    const val CHANNEL_ATTENTION = "jarvis_wake_word_attention"
    private const val LEGACY_CHANNEL_ID = "jarvis_wake_word_channel"

    const val STANDBY_NOTIFICATION_ID = 43
    const val ATTENTION_NOTIFICATION_ID = 44
    const val FULL_SCREEN_WAKE_NOTIFICATION_ID = 45

    const val ATTENTION_COOLDOWN_MS = 30 * 60 * 1000L

    fun ensureChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val appCtx = context.applicationContext
        val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return

        runCatching { nm.deleteNotificationChannel(LEGACY_CHANNEL_ID) }

        val standbyChannel = NotificationChannel(
            CHANNEL_STANDBY,
            appCtx.getString(R.string.wake_channel_standby_name),
            NotificationManager.IMPORTANCE_MIN
        ).apply {
            description = appCtx.getString(R.string.wake_channel_standby_desc)
            setShowBadge(false)
            setSound(null, null)
            enableVibration(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }

        val attentionChannel = NotificationChannel(
            CHANNEL_ATTENTION,
            appCtx.getString(R.string.wake_channel_attention_name),
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = appCtx.getString(R.string.wake_channel_attention_desc)
            setShowBadge(true)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }

        nm.createNotificationChannel(standbyChannel)
        nm.createNotificationChannel(attentionChannel)
    }

    fun isStandbyChannelBlocked(context: Context): Boolean {
        val appCtx = context.applicationContext
        val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return true
        if (!nm.areNotificationsEnabled()) return true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            ensureChannels(appCtx)
            val ch = nm.getNotificationChannel(CHANNEL_STANDBY)
            if (ch != null && ch.importance == NotificationManager.IMPORTANCE_NONE) {
                return true
            }
        }
        return false
    }

    fun canPostNotifications(context: Context): Boolean {
        val appCtx = context.applicationContext
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                appCtx,
                android.Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return false
        }
        val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return false
        return nm.areNotificationsEnabled()
    }

    /**
     * Minimal valid foreground notification built synchronously inside `onCreate`/`onStartCommand`
     * so `startForeground()` is always the very first call before heavy initialization.
     */
    fun buildPlaceholderStandbyNotification(
        context: Context,
        isDegradedSpecialUse: Boolean = false
    ): Notification {
        val appCtx = context.applicationContext
        ensureChannels(appCtx)
        val openPending = buildOpenJarvisPendingIntent(appCtx, requestCode = 10)
        val text = if (isDegradedSpecialUse) {
            "Offline wake standby awaiting mic eligibility. Tap Open JARVIS to resume."
        } else {
            "Starting offline \"Jarvis\" / \"জারবেস\" wake listener..."
        }
        return NotificationCompat.Builder(appCtx, CHANNEL_STANDBY)
            .setSmallIcon(R.drawable.ic_mic_jarvis)
            .setContentTitle("JARVIS Offline Standby")
            .setContentText(text)
            .setContentIntent(openPending)
            .setOngoing(true)
            .setAutoCancel(false)
            .setSilent(true)
            .setShowWhen(false)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build().apply {
                flags = flags or Notification.FLAG_ONGOING_EVENT or Notification.FLAG_NO_CLEAR
            }
    }

    fun buildStandbyNotification(
        context: Context,
        snapshot: WakeWordRuntimeSnapshot
    ): Notification {
        val appCtx = context.applicationContext
        ensureChannels(appCtx)

        val isPaused = snapshot.state.isPausedState() || snapshot.state.isBlockedState()
        val (title, text) = when {
            snapshot.state == WakeWordRuntimeState.LISTENING && snapshot.isMicCapturingForWakeWord ->
                "JARVIS Offline Mic Active" to
                    "Listening for \"Jarvis\" / \"Hey Jarvis\" / \"জারবেস\" (${snapshot.sensitivityLabel}). Turn off or Pause anytime."
            snapshot.state == WakeWordRuntimeState.SESSION_ACTIVE ||
                snapshot.state == WakeWordRuntimeState.SESSION_STARTING ->
                "JARVIS Live Mic Active" to
                    "Live conversation active (standby wake handoff complete)."
            snapshot.state == WakeWordRuntimeState.PAUSED_HANDOFF ->
                "JARVIS Handing Off Mic" to
                    "Transferring audio stream smoothly to active session..."
            snapshot.state == WakeWordRuntimeState.BLOCKED_BG_MIC ->
                "JARVIS Standby Degraded" to
                    "Android withheld background microphone access (${snapshot.lastStartReason.ifBlank { "boot" }}). Tap Open JARVIS to re-arm mic."
            snapshot.state == WakeWordRuntimeState.BLOCKED_BG_START ->
                "JARVIS Needs Tap To Resume" to
                    "Background start restricted by OS. Tap Open JARVIS to resume wake listening."
            snapshot.state == WakeWordRuntimeState.BLOCKED_PERMISSION ->
                "JARVIS Mic Permission Required" to
                    "Microphone permission missing or revoked. Tap Open JARVIS to grant."
            snapshot.state == WakeWordRuntimeState.BLOCKED_MIC_OFF ->
                "Device Microphone Switch Off" to
                    "System Microphone access toggle is turned OFF in Quick Settings / Privacy."
            snapshot.state == WakeWordRuntimeState.MODEL_LOADING ||
                snapshot.state == WakeWordRuntimeState.STARTING ->
                "JARVIS Offline Mic Starting" to
                    "Warming offline Vosk recognizer..."
            snapshot.state == WakeWordRuntimeState.PAUSED ||
                snapshot.state == WakeWordRuntimeState.PAUSED_CALL ||
                snapshot.state == WakeWordRuntimeState.PAUSED_FOCUS_LOSS ->
                "JARVIS Offline Mic Paused" to snapshot.statusDetail
            snapshot.state == WakeWordRuntimeState.AUDIO_BUSY ->
                "JARVIS Offline Mic Waiting" to
                    "Microphone in use by another app. Recovering automatically..."
            snapshot.state == WakeWordRuntimeState.RECOVERING ->
                "JARVIS Offline Mic Recovering" to snapshot.statusDetail
            snapshot.state == WakeWordRuntimeState.MODEL_NOT_DOWNLOADED ->
                "JARVIS Offline Model Required" to
                    "Download offline speech model in Settings to activate always-on wake word."
            snapshot.state == WakeWordRuntimeState.ERROR ->
                "JARVIS Offline Mic Needs Attention" to snapshot.statusDetail
            else ->
                "JARVIS Offline Standby Ready" to
                    "Offline standby active. Say \"Jarvis\" / \"জারবেস\" or tap Open JARVIS."
        }

        val openPending = buildOpenJarvisPendingIntent(appCtx, requestCode = 10)
        val repostOnDeletePending = PendingIntent.getService(
            appCtx,
            12,
            Intent(appCtx, JarvisWakeWordService::class.java).apply {
                action = JarvisWakeWordService.ACTION_REFRESH_STATE
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val secondaryActionLabel = if (isPaused) {
            appCtx.getString(R.string.wake_action_resume)
        } else {
            appCtx.getString(R.string.wake_action_pause)
        }
        val secondaryActionIntent = PendingIntent.getService(
            appCtx,
            13,
            Intent(appCtx, JarvisWakeWordService::class.java).apply {
                action = if (isPaused) {
                    JarvisWakeWordService.ACTION_RESUME_LISTENING
                } else {
                    JarvisWakeWordService.ACTION_PAUSE_LISTENING
                }
                putExtra(
                    JarvisWakeWordService.EXTRA_REASON,
                    if (isPaused) WakeStartReason.NOTIFICATION_TAP.wireName else "notification_pause_action"
                )
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(appCtx, CHANNEL_STANDBY)
            .setSmallIcon(R.drawable.ic_mic_jarvis)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(openPending)
            .setDeleteIntent(repostOnDeletePending)
            .setOngoing(true)
            .setAutoCancel(false)
            .setSilent(true)
            .setShowWhen(false)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(0, appCtx.getString(R.string.wake_action_open), openPending)
            .addAction(0, secondaryActionLabel, secondaryActionIntent)
            .build().apply {
                flags = flags or Notification.FLAG_ONGOING_EVENT or Notification.FLAG_NO_CLEAR
            }
    }

    /**
     * Posts a rate-limited high-priority recovery/attention prompt (at most once per 30 min per cause).
     * Returns true if notification was posted, false if rate-limited or blocked.
     */
    fun postAttentionNotificationIfAllowed(
        context: Context,
        cause: String,
        title: String,
        message: String,
        nowMs: Long = System.currentTimeMillis(),
        targetIntent: Intent? = null,
        lastShownProvider: (String) -> Long = { c ->
            (context.applicationContext as? JarvisApp)?.preferences?.getWakeAttentionLastShownMs(c) ?: 0L
        },
        lastShownRecorder: (String, Long) -> Unit = { c, ts ->
            (context.applicationContext as? JarvisApp)?.preferences?.setWakeAttentionLastShownMs(c, ts)
        }
    ): Boolean {
        val appCtx = context.applicationContext
        val lastShown = lastShownProvider(cause)
        if (lastShown > 0L && (nowMs - lastShown) < ATTENTION_COOLDOWN_MS) {
            return false
        }
        if (!canPostNotifications(appCtx)) {
            return false
        }

        ensureChannels(appCtx)
        val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return false
        val clickIntent = (targetIntent ?: Intent(appCtx, MainActivity::class.java)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra("extra_wake_attention_cause", cause)
        }
        val pending = PendingIntent.getActivity(
            appCtx,
            100 + (cause.hashCode() and 0xFF),
            clickIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(appCtx, CHANNEL_ATTENTION)
            .setSmallIcon(R.drawable.ic_mic_jarvis)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setContentIntent(pending)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()

        return runCatching {
            nm.notify(ATTENTION_NOTIFICATION_ID, notification)
            lastShownRecorder(cause, nowMs)
            WakeWordDiagnostics.record(
                DiagnosticEventType.ATTENTION_NOTIFICATION_POSTED,
                "Posted attention prompt ($cause): $title"
            )
            true
        }.getOrDefault(false)
    }

    fun postFullScreenWakeNotification(
        context: Context,
        sessionId: String,
        phrase: String
    ): Boolean {
        val appCtx = context.applicationContext
        if (!canPostNotifications(appCtx)) return false
        ensureChannels(appCtx)
        val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return false

        val launchIntent = Intent(appCtx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(MainActivity.EXTRA_WAKE_LOCKSCREEN_LAUNCH, true)
            putExtra(MainActivity.EXTRA_WAKE_SESSION_ID, sessionId)
            putExtra(MainActivity.EXTRA_WAKE_PHRASE, phrase)
        }
        val fullScreenPending = PendingIntent.getActivity(
            appCtx,
            201,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(appCtx, CHANNEL_ATTENTION)
            .setSmallIcon(R.drawable.ic_mic_jarvis)
            .setContentTitle("JARVIS Awake")
            .setContentText("Heard \"$phrase\" — listening for your command")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .setTimeoutAfter(12_000L)
            .setContentIntent(fullScreenPending)
            .setFullScreenIntent(fullScreenPending, true)

        return runCatching {
            nm.notify(FULL_SCREEN_WAKE_NOTIFICATION_ID, builder.build())
            true
        }.getOrDefault(false)
    }

    fun cancelFullScreenWakeNotification(context: Context) {
        val nm = context.applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return
        runCatching { nm.cancel(FULL_SCREEN_WAKE_NOTIFICATION_ID) }
    }

    private fun buildOpenJarvisPendingIntent(context: Context, requestCode: Int): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("extra_wake_resume_from_notification", true)
        }
        return PendingIntent.getActivity(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}
