package com.jarvis.assistant.wake

import android.app.AlarmManager
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import com.jarvis.assistant.audio.OfflineVoiceModelManager
import com.jarvis.assistant.util.PermissionHelper

enum class OemFamily(val displayName: String) {
    XIAOMI_HYPEROS_MIUI("Xiaomi / Redmi / POCO (HyperOS / MIUI)"),
    SAMSUNG("Samsung (One UI)"),
    OPPO_REALME_ONEPLUS("OPPO / Realme / OnePlus (ColorOS / OxygenOS)"),
    VIVO_IQOO("vivo / iQOO (Funtouch / OriginOS)"),
    HUAWEI_HONOR("Huawei / Honor (EMUI / MagicOS)"),
    AOSP_OTHER("Standard Android / Pixel")
}

data class ReliabilityCheckItem(
    val id: String,
    val title: String,
    val description: String,
    val passed: Boolean,
    val weight: Int,
    val actionLabel: String? = null
)

data class OemManualStep(
    val id: String,
    val title: String,
    val description: String,
    val hasDeepLink: Boolean = false
)

data class ReliabilityReport(
    val oemFamily: OemFamily,
    val healthScore: Int,
    val checks: List<ReliabilityCheckItem>,
    val manualSteps: List<OemManualStep>,
    val summaryHeadline: String
)

/**
 * Inspects OS permissions, OEM background survival settings, channels, and model readiness
 * to compute a 0..100 Always-On Reliability health score and open OEM-specific deep links.
 */
object OemReliabilityInspector {

    const val STEP_AUTOSTART = "oem_autostart"
    const val STEP_BATTERY_NO_RESTRICTIONS = "oem_no_restrictions"
    const val STEP_LOCK_RECENTS = "oem_lock_recents"
    const val STEP_LOCKSCREEN_PERMISSION = "oem_lockscreen_display"

    fun detectOemFamily(
        manufacturer: String = Build.MANUFACTURER ?: "",
        brand: String = Build.BRAND ?: "",
        display: String = Build.DISPLAY ?: ""
    ): OemFamily {
        val m = "$manufacturer $brand $display".lowercase()
        return when {
            m.contains("xiaomi") || m.contains("redmi") || m.contains("poco") || m.contains("hyperos") || m.contains("miui") ->
                OemFamily.XIAOMI_HYPEROS_MIUI
            m.contains("samsung") ->
                OemFamily.SAMSUNG
            m.contains("oppo") || m.contains("realme") || m.contains("oneplus") ->
                OemFamily.OPPO_REALME_ONEPLUS
            m.contains("vivo") || m.contains("iqoo") ->
                OemFamily.VIVO_IQOO
            m.contains("huawei") || m.contains("honor") ->
                OemFamily.HUAWEI_HONOR
            else -> OemFamily.AOSP_OTHER
        }
    }

    fun buildManualStepsForOem(family: OemFamily): List<OemManualStep> = when (family) {
        OemFamily.XIAOMI_HYPEROS_MIUI -> listOf(
            OemManualStep(
                id = STEP_AUTOSTART,
                title = "Enable Background Autostart",
                description = "Settings → Apps → Permissions → Background autostart → Turn ON for JARVIS.",
                hasDeepLink = true
            ),
            OemManualStep(
                id = STEP_BATTERY_NO_RESTRICTIONS,
                title = "Set Battery Saver to 'No restrictions'",
                description = "App Info → Battery saver → Choose 'No restrictions' (never MIUI Battery Saver).",
                hasDeepLink = true
            ),
            OemManualStep(
                id = STEP_LOCK_RECENTS,
                title = "Lock JARVIS in Recents",
                description = "Open Recents, long-press the JARVIS card, and tap the Lock icon so swipe-clear spares it.",
                hasDeepLink = false
            ),
            OemManualStep(
                id = STEP_LOCKSCREEN_PERMISSION,
                title = "Allow Lockscreen & Pop-up Windows",
                description = "App Info → Other permissions → Enable 'Show on Lock screen' and 'Display pop-up windows while running in background'.",
                hasDeepLink = true
            )
        )
        OemFamily.SAMSUNG -> listOf(
            OemManualStep(
                id = STEP_BATTERY_NO_RESTRICTIONS,
                title = "Exclude from Sleeping Apps",
                description = "Settings → Battery → Background usage limits → Never auto sleeping apps → Add JARVIS.",
                hasDeepLink = true
            ),
            OemManualStep(
                id = STEP_LOCK_RECENTS,
                title = "Keep Open in Recents (Keep open for quick launching)",
                description = "Recents → Tap JARVIS app icon → 'Keep open'.",
                hasDeepLink = false
            )
        )
        OemFamily.OPPO_REALME_ONEPLUS -> listOf(
            OemManualStep(
                id = STEP_AUTOSTART,
                title = "Allow Auto-launch & Background Activity",
                description = "App Info → Battery usage → Enable 'Allow foreground activity', 'Allow background activity', and 'Allow auto launch'.",
                hasDeepLink = true
            ),
            OemManualStep(
                id = STEP_LOCK_RECENTS,
                title = "Lock JARVIS in Recent Tasks",
                description = "Open Recents → Tap 3-dots on JARVIS card → Lock.",
                hasDeepLink = false
            )
        )
        OemFamily.VIVO_IQOO -> listOf(
            OemManualStep(
                id = STEP_AUTOSTART,
                title = "Allow High Background Power Usage & Autostart",
                description = "iManager / Settings → Battery → High background power consumption → Allow JARVIS + Autostart ON.",
                hasDeepLink = true
            ),
            OemManualStep(
                id = STEP_LOCK_RECENTS,
                title = "Lockdown JARVIS in Speed-up / Recents",
                description = "Swipe up Recents → Pull down or tap top icon on JARVIS → Lockdown.",
                hasDeepLink = false
            )
        )
        OemFamily.HUAWEI_HONOR -> listOf(
            OemManualStep(
                id = STEP_AUTOSTART,
                title = "Switch App Launch to Manage Manually",
                description = "Settings → Battery → App launch → JARVIS → Turn OFF Manage automatically and enable Auto-launch, Secondary launch, Run in background.",
                hasDeepLink = true
            )
        )
        OemFamily.AOSP_OTHER -> listOf(
            OemManualStep(
                id = STEP_BATTERY_NO_RESTRICTIONS,
                title = "Verify Unrestricted Battery Usage",
                description = "App Info → App battery usage → Allow background usage → Unrestricted.",
                hasDeepLink = true
            )
        )
    }

    /**
     * Pure deterministic health scoring helper suitable for unit testing without Android Context.
     */
    fun computeHealthScore(
        hasRecordAudio: Boolean,
        hasNotifications: Boolean,
        standbyChannelActive: Boolean,
        batteryUnrestricted: Boolean,
        exactAlarmsAllowed: Boolean,
        fullScreenIntentAllowed: Boolean,
        overlayAllowed: Boolean,
        modelReady: Boolean,
        defaultAssistant: Boolean,
        completedManualStepsCount: Int,
        totalManualStepsCount: Int
    ): Int {
        var score = 0
        if (hasRecordAudio) score += 20
        if (hasNotifications && standbyChannelActive) score += 10
        if (batteryUnrestricted) score += 20
        if (exactAlarmsAllowed) score += 10
        if (fullScreenIntentAllowed || overlayAllowed) score += 10
        if (modelReady) score += 15
        if (defaultAssistant) score += 5
        val manualBonus = if (totalManualStepsCount > 0) {
            ((completedManualStepsCount.coerceIn(0, totalManualStepsCount) * 10f) / totalManualStepsCount).toInt()
        } else {
            10
        }
        score += manualBonus
        return score.coerceIn(0, 100)
    }

    fun inspect(context: Context, completedStepIds: Set<String> = emptySet()): ReliabilityReport {
        val appCtx = context.applicationContext
        val family = detectOemFamily()
        val hasMic = PermissionHelper.hasRecordAudioPermission(appCtx)
        val hasNotif = PermissionHelper.hasNotificationPermission(appCtx)
        val standbyChannelOk = !WakeWordNotifications.isStandbyChannelBlocked(appCtx)
        val batteryOk = PermissionHelper.hasBatteryOptimizationPermission(appCtx)

        val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        val exactAlarmsOk = WakeWordWatchdogScheduler.canScheduleExactAlarmsCompat(am)

        val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        val fullScreenOk = if (Build.VERSION.SDK_INT >= 34) {
            runCatching { nm?.canUseFullScreenIntent() == true }.getOrDefault(true)
        } else {
            true
        }

        val overlayOk = PermissionHelper.hasOverlayPermission(appCtx)
        val modelReport = OfflineModelPersistenceManager.reconcileAndPersistMetadata(appCtx)
        val modelReady = modelReport.isValid ||
            OfflineVoiceModelManager.state.value is com.jarvis.assistant.audio.OfflineModelDownloadState.Ready
        val assistantRole = JarvisAssistantRoleManager.inspectStatus(appCtx)

        val checks = listOf(
            ReliabilityCheckItem(
                id = "check_mic",
                title = "Microphone Permission",
                description = if (hasMic) "Granted for offline standby & voice sessions" else "Required for always-on wake-word capture",
                passed = hasMic,
                weight = 20,
                actionLabel = if (hasMic) null else "Grant"
            ),
            ReliabilityCheckItem(
                id = "check_notifications",
                title = "Standby & Alert Notifications",
                description = when {
                    !hasNotif -> "Notification permission denied — cannot display recovery alerts"
                    !standbyChannelOk -> "Standby notification channel was muted/blocked in OS settings"
                    else -> "Active (Silent Standby + High-Priority Recovery alerts enabled)"
                },
                passed = hasNotif && standbyChannelOk,
                weight = 10,
                actionLabel = if (hasNotif && standbyChannelOk) null else "Enable"
            ),
            ReliabilityCheckItem(
                id = "check_battery",
                title = "Unrestricted Battery Usage",
                description = if (batteryOk) "Battery optimizations ignored for JARVIS" else "OS power saver can kill JARVIS shortly after screen off",
                passed = batteryOk,
                weight = 20,
                actionLabel = if (batteryOk) null else "Unrestrict"
            ),
            ReliabilityCheckItem(
                id = "check_exact_alarm",
                title = "Exact Resurrection Alarms",
                description = if (exactAlarmsOk) "Permitted — +2s / +10s & keep-alive alarms run on time" else "Denied — Android Doze delays alarm resurrection watches",
                passed = exactAlarmsOk,
                weight = 10,
                actionLabel = if (exactAlarmsOk) null else "Allow"
            ),
            ReliabilityCheckItem(
                id = "check_overlay_fsi",
                title = "Lockscreen & Overlay Wake UI",
                description = when {
                    overlayOk && fullScreenOk -> "Floating Orb overlay + Full-Screen Intent permitted"
                    overlayOk -> "Floating Orb permitted (Full-Screen Intent optional)"
                    fullScreenOk -> "Full-Screen Intent permitted (Floating Orb overlay missing)"
                    else -> "Both Overlay and Full-Screen Intent denied — wake falls back to voice-only"
                },
                passed = overlayOk && fullScreenOk,
                weight = 10,
                actionLabel = if (overlayOk && fullScreenOk) null else "Configure"
            ),
            ReliabilityCheckItem(
                id = "check_model",
                title = "Offline Vosk Acoustic Model",
                description = if (modelReady) "Installed (${modelReport.modelTitle.ifBlank { "Offline Pack" }})" else "Missing am/final.mdl — download model in Settings",
                passed = modelReady,
                weight = 15,
                actionLabel = if (modelReady) null else "Open App"
            ),
            ReliabilityCheckItem(
                id = "check_assistant",
                title = "Default Digital Assistant Role (Recommended)",
                description = if (assistantRole.isDefaultAssistant) "JARVIS is Default Digital Assistant (highest OS priority)" else "Selecting JARVIS gives VoiceInteractionService eligibility across restarts",
                passed = assistantRole.isDefaultAssistant,
                weight = 5,
                actionLabel = if (assistantRole.isDefaultAssistant) null else "Set Default"
            )
        )

        val manualSteps = buildManualStepsForOem(family)
        val completedCount = manualSteps.count { completedStepIds.contains(it.id) }
        val score = computeHealthScore(
            hasRecordAudio = hasMic,
            hasNotifications = hasNotif,
            standbyChannelActive = standbyChannelOk,
            batteryUnrestricted = batteryOk,
            exactAlarmsAllowed = exactAlarmsOk,
            fullScreenIntentAllowed = fullScreenOk,
            overlayAllowed = overlayOk,
            modelReady = modelReady,
            defaultAssistant = assistantRole.isDefaultAssistant,
            completedManualStepsCount = completedCount,
            totalManualStepsCount = manualSteps.size
        )

        val headline = when {
            score >= 90 -> "Excellent — hardened for always-on standby"
            score >= 70 -> "Good — review remaining OEM/alarm items for overnight survival"
            else -> "At Risk — OEM power management will likely stop wake listening"
        }

        return ReliabilityReport(
            oemFamily = family,
            healthScore = score,
            checks = checks,
            manualSteps = manualSteps,
            summaryHeadline = headline
        )
    }

    fun openExactAlarmSettings(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val intent = Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
                data = Uri.parse("package:${context.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (tryStartActivity(context, intent)) return true
        }
        return openAppDetailsSettings(context)
    }

    fun openFullScreenIntentSettings(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= 34) {
            val intent = Intent("android.settings.MANAGE_APP_USE_FULL_SCREEN_INTENT").apply {
                data = Uri.parse("package:${context.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (tryStartActivity(context, intent)) return true
        }
        return openNotificationChannelSettings(context)
    }

    fun openNotificationChannelSettings(context: Context): Boolean {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:${context.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        return tryStartActivity(context, intent)
    }

    fun openOemStepSettings(context: Context, family: OemFamily, stepId: String): Boolean {
        val pkg = context.packageName
        val candidates = mutableListOf<Intent>()
        when (family) {
            OemFamily.XIAOMI_HYPEROS_MIUI -> {
                if (stepId == STEP_AUTOSTART) {
                    candidates += Intent().apply {
                        component = ComponentName(
                            "com.miui.securitycenter",
                            "com.miui.permcenter.autostart.AutoStartManagementActivity"
                        )
                    }
                }
                if (stepId == STEP_BATTERY_NO_RESTRICTIONS) {
                    candidates += Intent().apply {
                        component = ComponentName(
                            "com.miui.powerkeeper",
                            "com.miui.powerkeeper.ui.HiddenAppsConfigActivity"
                        )
                        putExtra("package_name", pkg)
                        putExtra("package_label", "JARVIS")
                    }
                }
                if (stepId == STEP_LOCKSCREEN_PERMISSION) {
                    candidates += Intent("miui.intent.action.APP_PERM_EDITOR").apply {
                        setClassName(
                            "com.miui.securitycenter",
                            "com.miui.permcenter.permissions.PermissionsEditorActivity"
                        )
                        putExtra("extra_pkgname", pkg)
                    }
                }
            }
            OemFamily.OPPO_REALME_ONEPLUS -> {
                candidates += Intent().apply {
                    component = ComponentName(
                        "com.coloros.safecenter",
                        "com.coloros.safecenter.permission.startup.StartupAppListActivity"
                    )
                }
                candidates += Intent().apply {
                    component = ComponentName(
                        "com.oplus.battery",
                        "com.oplus.powermanager.fuelgaue.PowerUsageModelActivity"
                    )
                }
            }
            OemFamily.VIVO_IQOO -> {
                candidates += Intent().apply {
                    component = ComponentName(
                        "com.iqoo.secure",
                        "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"
                    )
                }
                candidates += Intent().apply {
                    component = ComponentName(
                        "com.vivo.permissionmanager",
                        "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"
                    )
                }
            }
            OemFamily.SAMSUNG -> {
                candidates += Intent().apply {
                    component = ComponentName(
                        "com.samsung.android.lool",
                        "com.samsung.android.sm.battery.ui.BatteryActivity"
                    )
                }
            }
            OemFamily.HUAWEI_HONOR -> {
                candidates += Intent().apply {
                    component = ComponentName(
                        "com.huawei.systemmanager",
                        "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"
                    )
                }
            }
            OemFamily.AOSP_OTHER -> Unit
        }

        for (candidate in candidates) {
            candidate.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (tryStartActivity(context, candidate)) return true
        }
        return openAppDetailsSettings(context)
    }

    fun openAppDetailsSettings(context: Context): Boolean {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return tryStartActivity(context, intent)
    }

    fun openDontKillMyAppGuide(context: Context): Boolean {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://dontkillmyapp.com/")).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return tryStartActivity(context, intent)
    }

    private fun tryStartActivity(context: Context, intent: Intent): Boolean {
        return runCatching {
            val resolved = context.packageManager.resolveActivity(intent, 0) ?: return@runCatching false
            if (resolved.activityInfo == null) return@runCatching false
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }
}
