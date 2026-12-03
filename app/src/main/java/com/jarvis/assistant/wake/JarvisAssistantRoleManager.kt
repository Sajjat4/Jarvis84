package com.jarvis.assistant.wake

import android.app.role.RoleManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.service.voice.VoiceInteractionService
import com.jarvis.assistant.background.JarvisVoiceInteractionService
import com.jarvis.assistant.util.PermissionHelper

data class AssistantRoleStatus(
    val roleSupported: Boolean,
    val isDefaultAssistant: Boolean,
    val isVoiceInteractionServiceActive: Boolean,
    val isBatteryUnrestricted: Boolean,
    val summaryLabel: String,
    val guidanceText: String
)

/**
 * Manages integration with Android's system Assistant Role ([RoleManager.ROLE_ASSISTANT])
 * and [VoiceInteractionService] status verification cleanly via official system chooser flows.
 */
object JarvisAssistantRoleManager {

    fun inspectStatus(context: Context): AssistantRoleStatus {
        val appCtx = context.applicationContext
        val component = ComponentName(appCtx, JarvisVoiceInteractionService::class.java)
        val roleSupported = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val rm = appCtx.getSystemService(Context.ROLE_SERVICE) as? RoleManager
            rm?.isRoleAvailable(RoleManager.ROLE_ASSISTANT) == true
        } else {
            true
        }

        val isRoleHeld = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                val rm = appCtx.getSystemService(Context.ROLE_SERVICE) as? RoleManager
                rm?.isRoleHeld(RoleManager.ROLE_ASSISTANT) == true
            }.getOrDefault(false)
        } else {
            false
        }

        val isVoiceServiceActive = runCatching {
            VoiceInteractionService.isActiveService(appCtx, component)
        }.getOrDefault(false)

        val settingsMatched = runCatching {
            val currentAssistant = Settings.Secure.getString(appCtx.contentResolver, "assistant")
            currentAssistant?.contains(appCtx.packageName) == true
        }.getOrDefault(false)

        val isDefault = isRoleHeld || isVoiceServiceActive || settingsMatched
        val batteryUnrestricted = PermissionHelper.hasBatteryOptimizationPermission(appCtx)

        val summary = when {
            isDefault && isVoiceServiceActive -> "Active Default Assistant"
            isDefault -> "Selected as Default Assistant"
            roleSupported -> "Not Set as Default Assistant"
            else -> "Assistant Role Not Supported by Device"
        }

        val guidance = buildString {
            if (isDefault) {
                append("JARVIS is configured as your device's system assistant. ")
            } else {
                append("Select JARVIS in Android's Default Digital Assistant chooser for tighter OS lifecycle priority and power/assist gesture launch. ")
            }
            if (!batteryUnrestricted) {
                append("Battery optimization is currently active; allow Unrestricted Battery in Android Settings so background listening isn't killed by OEM power savers.")
            } else {
                append("Unrestricted battery access is granted.")
            }
        }

        return AssistantRoleStatus(
            roleSupported = roleSupported,
            isDefaultAssistant = isDefault,
            isVoiceInteractionServiceActive = isVoiceServiceActive,
            isBatteryUnrestricted = batteryUnrestricted,
            summaryLabel = summary,
            guidanceText = guidance
        )
    }

    /**
     * Builds the most direct Intent to open the device's Digital Assistant / Default Apps settings.
     * Prefers direct Assist picker if Settings exposes an Assist activity; otherwise opens
     * Android Default Apps (`MANAGE_DEFAULT_APPS_SETTINGS`), which works reliably across Vivo,
     * Xiaomi, Oppo, Realme, Samsung, and AOSP where `createRequestRoleIntent` often silently cancels.
     */
    fun buildDirectAssistantSettingsCandidates(
        context: Context,
        forActivityResultLauncher: Boolean = true
    ): List<Intent> {
        val candidates = mutableListOf<Intent>()
        val pm = context.packageManager

        fun Intent.withOptionalNewTask(): Intent {
            if (!forActivityResultLauncher) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            return this
        }

        // 1. If device Settings routes ACTION_VOICE_INPUT_SETTINGS directly to ManageAssistActivity / Assist screen
        val voiceInputIntent = Intent(Settings.ACTION_VOICE_INPUT_SETTINGS).withOptionalNewTask()
        val voiceResolved = runCatching { pm.resolveActivity(voiceInputIntent, 0) }.getOrNull()
        val voiceClsName = voiceResolved?.activityInfo?.name.orEmpty()
        val voicePkgName = voiceResolved?.activityInfo?.packageName.orEmpty()
        if (voiceResolved != null &&
            voiceClsName.contains("Assist", ignoreCase = true) &&
            !voicePkgName.contains("tts", ignoreCase = true)
        ) {
            candidates.add(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS).withOptionalNewTask())
        }

        // 2. Standard Android Default Apps settings (Digital assistant app sits right inside this screen)
        candidates.add(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS).withOptionalNewTask())

        // 3. Voice Input settings fallback (even if activity class name isn't named Assist)
        candidates.add(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS).withOptionalNewTask())

        // 4. General Android Settings ultimate fallback
        candidates.add(Intent(Settings.ACTION_SETTINGS).withOptionalNewTask())

        return candidates
    }

    /**
     * Launches the Android Digital Assistant / Default Apps Settings screen directly.
     * @return the Intent action that succeeded, or null if all attempts failed.
     */
    fun launchDirectAssistantSettings(
        context: Context,
        launchVia: (Intent) -> Unit
    ): String? {
        val candidates = buildDirectAssistantSettingsCandidates(context, forActivityResultLauncher = true)
        for (intent in candidates) {
            val launched = runCatching {
                launchVia(intent)
                true
            }.getOrDefault(false)
            if (launched) {
                return intent.action
            }
        }
        return null
    }

    /**
     * Returns an Intent for Android's official Assistant Role request dialog (API 29+)
     * or falls back cleanly to System Default Apps / Voice Input settings.
     */
    fun createAssistantSelectionIntent(context: Context): Intent {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val rm = context.getSystemService(Context.ROLE_SERVICE) as? RoleManager
            if (rm != null && rm.isRoleAvailable(RoleManager.ROLE_ASSISTANT) && !rm.isRoleHeld(RoleManager.ROLE_ASSISTANT)) {
                return rm.createRequestRoleIntent(RoleManager.ROLE_ASSISTANT)
            }
        }
        return createVoiceSettingsFallbackIntent(context, forActivityResultLauncher = true)
    }

    fun createVoiceSettingsFallbackIntent(
        context: Context? = null,
        forActivityResultLauncher: Boolean = false
    ): Intent {
        if (context != null) {
            for (candidate in buildDirectAssistantSettingsCandidates(context, forActivityResultLauncher)) {
                val resolved = runCatching { context.packageManager.resolveActivity(candidate, 0) }.getOrNull()
                if (resolved != null) return candidate
            }
        }
        return Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS).apply {
            if (!forActivityResultLauncher) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }
}
