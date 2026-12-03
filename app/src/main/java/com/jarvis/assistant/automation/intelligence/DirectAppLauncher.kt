package com.jarvis.assistant.automation.intelligence

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService
import com.jarvis.assistant.data.appintelligence.InstalledAppRecord
import com.jarvis.assistant.data.appintelligence.InstalledAppRegistry
import com.jarvis.assistant.util.ActivityLauncherHelper
import com.jarvis.assistant.util.AppLauncher

enum class MissingAppAction {
    OPEN_WEBSITE,
    OPEN_PLAY_STORE,
    CANCEL
}

data class MissingAppOption(
    val action: MissingAppAction,
    val label: String,
    val enabled: Boolean = true
)

data class PendingNotInstalledPrompt(
    val appName: String,
    val knownPackageId: String?,
    val verifiedWebsiteUrl: String?,
    val promptMessage: String,
    val options: List<MissingAppOption>,
    val originalTaskDescription: String? = null
)

sealed class DirectLaunchResult {
    data class Launched(
        val app: InstalledAppRecord,
        val launchTimeMs: Long,
        val verifiedForeground: Boolean,
        val resolutionTimeMs: Long = 0L,
        val resolutionTimeNs: Long = 0L
    ) : DirectLaunchResult()

    data class DisabledApp(
        val app: InstalledAppRecord,
        val promptMessage: String
    ) : DirectLaunchResult()

    data class DisambiguationRequired(
        val query: String,
        val candidates: List<InstalledAppRecord>,
        val promptMessage: String
    ) : DirectLaunchResult()

    data class NotInstalled(
        val prompt: PendingNotInstalledPrompt
    ) : DirectLaunchResult()

    data class Failed(
        val appName: String,
        val reason: String
    ) : DirectLaunchResult()
}

interface PlatformAppLaunchDriver {
    fun launchPackage(record: InstalledAppRecord, appNumber: Int? = null): Boolean
    fun getForegroundPackageName(): String?
}

class AndroidAppLaunchDriver(private val context: Context) : PlatformAppLaunchDriver {
    override fun launchPackage(record: InstalledAppRecord, appNumber: Int?): Boolean {
        if (appNumber != null && appNumber > 1) {
            val res = AppLauncher.openAppResult(context, record.packageName, appNumber)
            if (res is AppLauncher.OpenAppResult.Success) return true
        }
        val baseIntent: Intent? = if (!record.launchActivity.isNullOrBlank()) {
            Intent.makeMainActivity(ComponentName(record.packageName, record.launchActivity))
        } else {
            context.packageManager.getLaunchIntentForPackage(record.packageName)
        }
        val intent = (baseIntent ?: context.packageManager.getLaunchIntentForPackage(record.packageName))
            ?.apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED or
                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                )
            } ?: return false

        if (ActivityLauncherHelper.startActivitySafely(context, intent)) {
            return true
        }
        return AppLauncher.launchPackageOrAlias(context, record.packageName)
    }

    override fun getForegroundPackageName(): String? {
        return try {
            JarvisAccessibilityService.instance?.getActiveRootNode()?.packageName?.toString()
        } catch (_: Throwable) {
            null
        }
    }
}

/**
 * High-speed Direct App Launcher backed by the warm InstalledAppRegistry and AppAliasResolver.
 * Resolves and launches installed apps directly via PackageManager/ComponentName in <5ms,
 * asks clearly when multiple apps match, and implements the exact 3-option Not-Installed flow
 * without ever auto-downloading unknown APKs or fabricating website URLs.
 */
class DirectAppLauncher(
    private val registry: InstalledAppRegistry,
    private val appDriver: PlatformAppLaunchDriver,
    private val browserDriver: BrowserLaunchDriver,
    private val fallbackAppResolver: ((String) -> InstalledAppRecord?)? = null
) {

    fun launch(query: String, appNumber: Int? = null, originalTask: String? = null): DirectLaunchResult {
        val startedNs = System.nanoTime()
        val evaluation = AppNameMatcher.matchWithMetrics(query, registry.getInstalledApps())
        val resolution = evaluation.result
        val resolutionNs = evaluation.resolutionTimeNs

        return when (resolution) {
            is AppResolutionResult.ExactMatch -> launchRecord(resolution.record, appNumber, startedNs, resolutionNs)
            is AppResolutionResult.AliasMatch -> launchRecord(resolution.record, appNumber, startedNs, resolutionNs)
            is AppResolutionResult.FuzzyMatch -> launchRecord(resolution.record, appNumber, startedNs, resolutionNs)
            is AppResolutionResult.DisabledApp -> DirectLaunchResult.DisabledApp(
                app = resolution.record,
                promptMessage = "${resolution.record.appName} is currently disabled on your device. Please enable it in App Info to open it."
            )
            is AppResolutionResult.DisambiguationRequired -> {
                val names = resolution.candidates.take(4).mapIndexed { index, app -> "${index + 1}. ${app.appName}" }.joinToString(", ")
                DirectLaunchResult.DisambiguationRequired(
                    query = resolution.query,
                    candidates = resolution.candidates,
                    promptMessage = "Multiple matching apps found for '${resolution.query}': $names. Which one would you like to open?"
                )
            }
            is AppResolutionResult.NotInstalled -> {
                val fallbackRecord = fallbackAppResolver?.invoke(query)
                if (fallbackRecord != null) {
                    if (!fallbackRecord.isEnabled) {
                        return DirectLaunchResult.DisabledApp(
                            app = fallbackRecord,
                            promptMessage = "${fallbackRecord.appName} is currently disabled on your device. Please enable it in App Info to open it."
                        )
                    }
                    return launchRecord(fallbackRecord, appNumber, startedNs, resolutionNs)
                }
                val displayName = resolution.canonicalName.ifBlank { query.trim() }
                val promptMessage =
                    "I couldn't find $displayName installed on your device. Would you like to open its website or install the application?"
                val options = buildList {
                    if (!resolution.verifiedWebsiteUrl.isNullOrBlank()) {
                        add(MissingAppOption(MissingAppAction.OPEN_WEBSITE, "Open Official Website", enabled = true))
                    } else {
                        add(MissingAppOption(MissingAppAction.OPEN_WEBSITE, "Website Unavailable", enabled = false))
                    }
                    add(MissingAppOption(MissingAppAction.OPEN_PLAY_STORE, "Install from Play Store", enabled = true))
                    add(MissingAppOption(MissingAppAction.CANCEL, "Cancel", enabled = true))
                }
                DirectLaunchResult.NotInstalled(
                    PendingNotInstalledPrompt(
                        appName = displayName,
                        knownPackageId = resolution.knownPackageId,
                        verifiedWebsiteUrl = resolution.verifiedWebsiteUrl,
                        promptMessage = promptMessage,
                        options = options,
                        originalTaskDescription = originalTask
                    )
                )
            }
        }
    }

    fun launchExactRecord(record: InstalledAppRecord, appNumber: Int? = null, resolutionTimeNs: Long = 0L): DirectLaunchResult {
        if (!record.isEnabled) {
            return DirectLaunchResult.DisabledApp(
                app = record,
                promptMessage = "${record.appName} is currently disabled on your device. Please enable it in App Info to open it."
            )
        }
        return launchRecord(record, appNumber, System.nanoTime(), resolutionTimeNs)
    }

    fun handleMissingAppChoice(prompt: PendingNotInstalledPrompt, action: MissingAppAction): String {
        return when (action) {
            MissingAppAction.OPEN_WEBSITE -> {
                val url = prompt.verifiedWebsiteUrl
                if (url.isNullOrBlank()) {
                    "I don't have a verified official website URL for ${prompt.appName}. Would you like me to open Google Play Store instead?"
                } else {
                    val opened = browserDriver.openUrl(url, preferCustomTabs = false)
                    if (opened) {
                        "Opening ${prompt.appName}'s official website ($url)."
                    } else {
                        "I couldn't launch the browser to open $url."
                    }
                }
            }
            MissingAppAction.OPEN_PLAY_STORE -> {
                val opened = browserDriver.openPlayStore(prompt.knownPackageId, prompt.appName)
                if (opened) {
                    "Opening ${prompt.appName} on Google Play Store."
                } else {
                    "I couldn't open Google Play Store for ${prompt.appName}."
                }
            }
            MissingAppAction.CANCEL -> {
                "Okay, cancelled opening ${prompt.appName}."
            }
        }
    }

    private fun launchRecord(
        record: InstalledAppRecord,
        appNumber: Int?,
        startedNs: Long,
        resolutionTimeNs: Long = 0L
    ): DirectLaunchResult {
        val launched = appDriver.launchPackage(record, appNumber)
        val elapsedMs = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(0L)
        if (!launched) {
            return DirectLaunchResult.Failed(
                appName = record.appName,
                reason = "Failed to start ${record.appName} (${record.packageName})."
            )
        }
        val fgPkg = appDriver.getForegroundPackageName()
        val verified = fgPkg == null || fgPkg.equals(record.packageName, ignoreCase = true)
        return DirectLaunchResult.Launched(
            app = record,
            launchTimeMs = elapsedMs,
            verifiedForeground = verified,
            resolutionTimeMs = (resolutionTimeNs / 1_000_000L).coerceAtLeast(0L),
            resolutionTimeNs = resolutionTimeNs
        )
    }
}
