package com.jarvis.assistant.wake

import android.app.KeyguardManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import com.jarvis.assistant.background.VoiceSessionService
import com.jarvis.assistant.ui.home.MainActivity

data class WakeEnvironment(
    val isScreenOn: Boolean,
    val isLocked: Boolean,
    val hasOverlayPermission: Boolean,
    val canUseFullScreenIntent: Boolean
)

enum class WakeRouteAction {
    SHOW_OVERLAY_DIRECT,
    FULL_SCREEN_INTENT,
    SHOW_WHEN_LOCKED_ACTIVITY,
    VOICE_ONLY_LOCKED
}

/**
 * Policy-compliant lock-aware router executed immediately when an offline wake phrase triggers.
 * Never attempts silent keyguard dismissal and safely degrades to Full-Screen Intent or Voice-Only
 * when Background Activity Launch or overlay restrictions apply.
 */
object WakeRouter {

    private const val TAG = "WakeRouter"

    fun decideRoute(env: WakeEnvironment): WakeRouteAction {
        return when {
            !env.isLocked && env.hasOverlayPermission -> WakeRouteAction.SHOW_OVERLAY_DIRECT
            !env.isLocked && !env.hasOverlayPermission -> WakeRouteAction.SHOW_WHEN_LOCKED_ACTIVITY
            env.isLocked && env.canUseFullScreenIntent -> WakeRouteAction.FULL_SCREEN_INTENT
            env.isLocked && !env.canUseFullScreenIntent && env.isScreenOn -> WakeRouteAction.SHOW_WHEN_LOCKED_ACTIVITY
            else -> WakeRouteAction.VOICE_ONLY_LOCKED
        }
    }

    fun inspectEnvironment(context: Context): WakeEnvironment {
        val appCtx = context.applicationContext
        val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val km = appCtx.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager

        val isScreenOn = runCatching { pm?.isInteractive ?: true }.getOrDefault(true)
        val isLocked = runCatching { km?.isKeyguardLocked ?: false }.getOrDefault(false)
        val hasOverlay = runCatching { Settings.canDrawOverlays(appCtx) }.getOrDefault(false)
        val canFsi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching { nm?.canUseFullScreenIntent() ?: true }.getOrDefault(true)
        } else {
            true
        }

        return WakeEnvironment(
            isScreenOn = isScreenOn,
            isLocked = isLocked,
            hasOverlayPermission = hasOverlay,
            canUseFullScreenIntent = canFsi
        )
    }

    fun routeWake(
        context: Context,
        sessionId: String,
        phrase: String
    ): WakeRouteAction {
        val appCtx = context.applicationContext
        val env = inspectEnvironment(appCtx)
        val planned = decideRoute(env)
        WakeWordDiagnostics.record(
            DiagnosticEventType.WAKE_ROUTER_ACTION,
            "Routing wake ($phrase) -> ${planned.name} (screenOn=${env.isScreenOn}, locked=${env.isLocked}, overlay=${env.hasOverlayPermission}, fsi=${env.canUseFullScreenIntent})"
        )

        var executedAction = planned
        when (planned) {
            WakeRouteAction.SHOW_OVERLAY_DIRECT -> {
                runCatching {
                    VoiceSessionService.start(appCtx)
                    WakeWordDiagnostics.markLatencyT2UiVisible(sessionId)
                }.onFailure { err ->
                    Log.w(TAG, "Direct overlay start failed: ${err.message}")
                    executedAction = WakeRouteAction.VOICE_ONLY_LOCKED
                }
            }
            WakeRouteAction.FULL_SCREEN_INTENT -> {
                val posted = WakeWordNotifications.postFullScreenWakeNotification(
                    context = appCtx,
                    sessionId = sessionId,
                    phrase = phrase
                )
                if (posted) {
                    WakeWordDiagnostics.markLatencyT2UiVisible(sessionId)
                } else {
                    executedAction = WakeRouteAction.VOICE_ONLY_LOCKED
                }
            }
            WakeRouteAction.SHOW_WHEN_LOCKED_ACTIVITY -> {
                val launched = tryLaunchWakeActivity(appCtx, sessionId, phrase, lockedLaunch = env.isLocked)
                if (launched) {
                    WakeWordDiagnostics.markLatencyT2UiVisible(sessionId)
                } else {
                    executedAction = WakeRouteAction.VOICE_ONLY_LOCKED
                    WakeWordNotifications.postAttentionNotificationIfAllowed(
                        context = appCtx,
                        cause = "wake_locked_tap",
                        title = "JARVIS heard \"$phrase\"",
                        message = "Tap to view JARVIS on screen — audio response continues hands-free."
                    )
                }
            }
            WakeRouteAction.VOICE_ONLY_LOCKED -> {
                WakeWordNotifications.postAttentionNotificationIfAllowed(
                    context = appCtx,
                    cause = "wake_locked_voice_only",
                    title = "JARVIS awake (Voice-Only)",
                    message = "Heard \"$phrase\" while locked. Speak your request now."
                )
            }
        }
        return executedAction
    }

    private fun tryLaunchWakeActivity(
        context: Context,
        sessionId: String,
        phrase: String,
        lockedLaunch: Boolean
    ): Boolean {
        return try {
            val intent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(MainActivity.EXTRA_WAKE_LOCKSCREEN_LAUNCH, lockedLaunch)
                putExtra(MainActivity.EXTRA_WAKE_SESSION_ID, sessionId)
                putExtra(MainActivity.EXTRA_WAKE_PHRASE, phrase)
            }
            context.startActivity(intent)
            true
        } catch (t: Throwable) {
            Log.w(TAG, "Background activity launch blocked/failed: ${t.message}")
            false
        }
    }
}
