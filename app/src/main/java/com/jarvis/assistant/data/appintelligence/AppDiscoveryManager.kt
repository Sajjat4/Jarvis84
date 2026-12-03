package com.jarvis.assistant.data.appintelligence

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import com.jarvis.assistant.automation.intelligence.AppAliasResolver
import java.util.Locale

/**
 * Discovers installed and launchable applications on the device using Android's
 * PackageManager and LauncherApps-compatible <queries> intent resolution (no QUERY_ALL_PACKAGES).
 */
open class AppDiscoveryManager(private val context: Context) {

    private val pm: PackageManager = context.packageManager

    open fun discoverAllLaunchableApps(): List<InstalledAppRecord> {
        val now = System.currentTimeMillis()
        val records = linkedMapOf<String, InstalledAppRecord>()

        val mainIntent = Intent(Intent.ACTION_MAIN, null).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }

        val resolved = queryLauncherActivities(mainIntent, PackageManager.MATCH_ALL.toLong())

        for (ri in resolved) {
            val activityInfo = ri.activityInfo ?: continue
            val pkg = activityInfo.packageName ?: continue
            val label = try {
                ri.loadLabel(pm).toString().trim()
            } catch (_: Exception) {
                pkg
            }.ifBlank { pkg }

            val appInfo = activityInfo.applicationInfo
            val isEnabled = (appInfo?.enabled ?: true) && activityInfo.enabled
            val isSystem = ((appInfo?.flags ?: 0) and ApplicationInfo.FLAG_SYSTEM) != 0
            val versionName = resolveVersionName(pkg)
            val category = resolveCategory(appInfo, pkg, label)
            val aliases = AppAliasResolver.buildAliasesForApp(label, pkg)

            // Keep first primary launcher activity per package
            if (!records.containsKey(pkg)) {
                records[pkg] = InstalledAppRecord(
                    packageName = pkg,
                    appName = label,
                    normalizedName = AppAliasResolver.normalizeToken(label),
                    aliases = aliases,
                    launchActivity = activityInfo.name,
                    category = category,
                    versionName = versionName,
                    isInstalled = true,
                    isLaunchable = isEnabled,
                    lastUpdatedMs = now,
                    isSystemApp = isSystem,
                    isEnabled = isEnabled
                )
            }
        }

        // Supplement with disabled launcher components so disabled apps report actionable state instead of NotInstalled
        val resolvedIncludingDisabled = queryLauncherActivities(
            mainIntent,
            (PackageManager.MATCH_ALL or PackageManager.MATCH_DISABLED_COMPONENTS).toLong()
        )
        for (ri in resolvedIncludingDisabled) {
            val activityInfo = ri.activityInfo ?: continue
            val pkg = activityInfo.packageName ?: continue
            if (records.containsKey(pkg)) continue
            val appInfo = activityInfo.applicationInfo
            val isEnabled = (appInfo?.enabled ?: true) && activityInfo.enabled
            val isSystem = ((appInfo?.flags ?: 0) and ApplicationInfo.FLAG_SYSTEM) != 0
            val label = try {
                ri.loadLabel(pm).toString().trim()
            } catch (_: Exception) {
                pkg
            }.ifBlank { pkg }
            records[pkg] = InstalledAppRecord(
                packageName = pkg,
                appName = label,
                normalizedName = AppAliasResolver.normalizeToken(label),
                aliases = AppAliasResolver.buildAliasesForApp(label, pkg),
                launchActivity = activityInfo.name,
                category = resolveCategory(appInfo, pkg, label),
                versionName = resolveVersionName(pkg),
                isInstalled = true,
                isLaunchable = isEnabled,
                lastUpdatedMs = now,
                isSystemApp = isSystem,
                isEnabled = isEnabled
            )
        }

        // Supplement with LauncherApps across all active user profiles (handles OEM launchers, dual apps, work profile)
        try {
            val launcherApps = context.getSystemService(Context.LAUNCHER_APPS_SERVICE) as? android.content.pm.LauncherApps
            val userManager = context.getSystemService(Context.USER_SERVICE) as? android.os.UserManager
            if (launcherApps != null && userManager != null) {
                for (profile in userManager.userProfiles.orEmpty()) {
                    for (item in launcherApps.getActivityList(null, profile)) {
                        val pkg = item.applicationInfo?.packageName ?: continue
                        if (records.containsKey(pkg)) continue
                        val appInfo = item.applicationInfo
                        val isEnabled = appInfo?.enabled ?: true
                        val isSystem = ((appInfo?.flags ?: 0) and ApplicationInfo.FLAG_SYSTEM) != 0
                        val label = item.label?.toString()?.trim().orEmpty().ifBlank { pkg }
                        records[pkg] = InstalledAppRecord(
                            packageName = pkg,
                            appName = label,
                            normalizedName = AppAliasResolver.normalizeToken(label),
                            aliases = AppAliasResolver.buildAliasesForApp(label, pkg),
                            launchActivity = item.componentName?.className,
                            category = resolveCategory(appInfo, pkg, label),
                            versionName = resolveVersionName(pkg),
                            isInstalled = true,
                            isLaunchable = isEnabled,
                            lastUpdatedMs = now,
                            isSystemApp = isSystem,
                            isEnabled = isEnabled
                        )
                    }
                }
            }
        } catch (_: Exception) {}

        // Also verify explicitly declared known packages in case OEM hides them from MAIN/LAUNCHER or they are disabled
        for (knownPkg in AppAliasResolver.knownPackageCatalog().keys) {
            if (records.containsKey(knownPkg)) continue
            val single = discoverPackage(knownPkg, now)
            if (single != null) {
                records[knownPkg] = single
            }
        }

        return records.values.sortedBy { it.appName.lowercase(Locale.ROOT) }
    }

    private fun queryLauncherActivities(intent: Intent, flags: Long): List<android.content.pm.ResolveInfo> {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(flags))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(intent, flags.toInt())
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun discoverPackage(packageName: String, timestampMs: Long = System.currentTimeMillis()): InstalledAppRecord? {
        if (packageName.isBlank()) return null
        return try {
            val appInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getApplicationInfo(
                    packageName,
                    PackageManager.ApplicationInfoFlags.of(PackageManager.MATCH_DISABLED_COMPONENTS.toLong())
                )
            } else {
                @Suppress("DEPRECATION")
                pm.getApplicationInfo(packageName, PackageManager.MATCH_DISABLED_COMPONENTS)
            }
            val launchIntent = pm.getLaunchIntentForPackage(packageName)
            val isEnabled = appInfo.enabled
            val isSystem = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            val label = try {
                pm.getApplicationLabel(appInfo).toString().trim()
            } catch (_: Exception) {
                packageName
            }.ifBlank { packageName }

            InstalledAppRecord(
                packageName = packageName,
                appName = label,
                normalizedName = AppAliasResolver.normalizeToken(label),
                aliases = AppAliasResolver.buildAliasesForApp(label, packageName),
                launchActivity = launchIntent?.component?.className,
                category = resolveCategory(appInfo, packageName, label),
                versionName = resolveVersionName(packageName),
                isInstalled = true,
                isLaunchable = launchIntent != null && isEnabled,
                lastUpdatedMs = timestampMs,
                isSystemApp = isSystem,
                isEnabled = isEnabled
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun resolveVersionName(packageName: String): String {
        return try {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(packageName, 0)
            }
            info.versionName ?: ""
        } catch (_: Exception) {
            ""
        }
    }

    private fun resolveCategory(appInfo: ApplicationInfo?, pkg: String, label: String): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && appInfo != null) {
            when (appInfo.category) {
                ApplicationInfo.CATEGORY_SOCIAL -> return "social"
                ApplicationInfo.CATEGORY_VIDEO -> return "video"
                ApplicationInfo.CATEGORY_AUDIO -> return "music"
                ApplicationInfo.CATEGORY_PRODUCTIVITY -> return "productivity"
                ApplicationInfo.CATEGORY_GAME -> return "game"
                ApplicationInfo.CATEGORY_MAPS -> return "maps"
                ApplicationInfo.CATEGORY_NEWS -> return "news"
                ApplicationInfo.CATEGORY_IMAGE -> return "photo"
            }
        }
        val lower = "$pkg $label".lowercase(Locale.ROOT)
        return when {
            lower.contains("whatsapp") || lower.contains("telegram") || lower.contains("messenger") || lower.contains("signal") -> "messaging"
            lower.contains("youtube") || lower.contains("netflix") || lower.contains("video") -> "video"
            lower.contains("chatgpt") || lower.contains("gemini") || lower.contains("claude") || lower.contains("copilot") -> "ai"
            lower.contains("chrome") || lower.contains("browser") || lower.contains("firefox") -> "browser"
            lower.contains("bkash") || lower.contains("nagad") || lower.contains("gpay") || lower.contains("pay") -> "finance"
            else -> "other"
        }
    }
}
