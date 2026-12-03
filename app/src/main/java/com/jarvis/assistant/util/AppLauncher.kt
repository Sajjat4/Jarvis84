package com.jarvis.assistant.util

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.os.Process
import android.os.UserHandle
import android.os.UserManager

/**
 * Lets JARVIS open any app installed on the device by spoken name,
 * e.g. "open YouTube", "open camera", "launch WhatsApp".
 *
 * Supports Dual Apps / Cloned Apps / Multi-user profiles (e.g. Samsung Dual Messenger,
 * Xiaomi Dual Apps, OnePlus Parallel Apps, Android Work Profile) by querying LauncherApps
 * across all active UserHandles.
 */
object AppLauncher {

    data class InstalledApp(
        val label: String,
        val packageName: String,
        val userHandle: UserHandle? = null,
        val componentName: ComponentName? = null,
        val isDualOrWorkProfile: Boolean = false
    )

    sealed class OpenAppResult {
        data class Success(val app: InstalledApp) : OpenAppResult()
        data class MultipleFound(val appName: String, val matches: List<InstalledApp>) : OpenAppResult()
        data class NotFound(val appName: String) : OpenAppResult()
        object Failure : OpenAppResult()
    }

    @Volatile
    private var cachedApps: List<InstalledApp> = emptyList()
    @Volatile
    private var cachedByExactLabel: Map<String, List<InstalledApp>> = emptyMap()
    @Volatile
    private var cachedByPackage: Map<String, List<InstalledApp>> = emptyMap()
    @Volatile
    private var lastCacheBuildMs: Long = 0L
    private val cacheLock = Any()
    private const val CACHE_TTL_MS = 120_000L
    private val dualAppCache = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    private val launchIntentCache = java.util.concurrent.ConcurrentHashMap<String, Intent>()

    /**
     * Pre-warms the launchable apps index on a background thread so voice app launches
     * resolve in <5ms instead of querying LauncherApps/PackageManager on demand.
     */
    fun warmUpCache(context: Context, force: Boolean = false): List<InstalledApp> {
        val now = System.currentTimeMillis()
        if (!force && cachedApps.isNotEmpty() && (now - lastCacheBuildMs) < CACHE_TTL_MS) {
            return cachedApps
        }
        synchronized(cacheLock) {
            val recheckNow = System.currentTimeMillis()
            if (!force && cachedApps.isNotEmpty() && (recheckNow - lastCacheBuildMs) < CACHE_TTL_MS) {
                return cachedApps
            }
            if (force) {
                dualAppCache.clear()
                launchIntentCache.clear()
            }
            val fresh = scanLaunchableApps(context)
            cachedApps = fresh
            cachedByExactLabel = fresh.groupBy { it.label.lowercase().trim() }
            cachedByPackage = fresh.groupBy { it.packageName.lowercase() }
            lastCacheBuildMs = recheckNow
            return fresh
        }
    }

    /**
     * Returns every user-launchable app across all user profiles (main user + dual app profiles),
     * backed by a warm in-memory index.
     */
    fun getLaunchableApps(context: Context, forceRefresh: Boolean = false): List<InstalledApp> {
        return warmUpCache(context, force = forceRefresh)
    }

    private fun scanLaunchableApps(context: Context): List<InstalledApp> {
        val apps = mutableListOf<InstalledApp>()
        val pm = context.packageManager

        // 1. Query LauncherApps across all user profiles (handles Dual Apps / Cloned Apps / Work Profile)
        val launcherApps = context.getSystemService(Context.LAUNCHER_APPS_SERVICE) as? LauncherApps
        val userManager = context.getSystemService(Context.USER_SERVICE) as? UserManager

        if (launcherApps != null && userManager != null) {
            try {
                val profiles: List<UserHandle> = userManager.userProfiles ?: listOf(Process.myUserHandle())
                val myUser = Process.myUserHandle()
                for (profile in profiles) {
                    val isDualOrWork = profile != myUser
                    val activityList = launcherApps.getActivityList(null, profile)
                    for (item in activityList) {
                        val pkg = item.applicationInfo.packageName
                        val label = item.label.toString()
                        apps.add(
                            InstalledApp(
                                label = label,
                                packageName = pkg,
                                userHandle = profile,
                                componentName = item.componentName,
                                isDualOrWorkProfile = isDualOrWork
                            )
                        )
                    }
                }
            } catch (e: Exception) {
                android.util.Log.e("AppLauncher", "LauncherApps query failed", e)
            }
        }

        // 2. Fallback / supplement with PackageManager for current user if LauncherApps returned nothing
        if (apps.isEmpty()) {
            val intent = Intent(Intent.ACTION_MAIN, null).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
            }
            val resolveInfos = try {
                pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
            } catch (e: Exception) {
                android.util.Log.e("AppLauncher", "queryIntentActivities failed", e)
                emptyList()
            }
            for (ri in resolveInfos) {
                val pkg = ri.activityInfo?.packageName ?: continue
                if (!ri.activityInfo.enabled) continue
                if (pm.getLaunchIntentForPackage(pkg) == null) continue
                val label = ri.loadLabel(pm).toString()
                val component = ComponentName(pkg, ri.activityInfo.name)
                apps.add(
                    InstalledApp(
                        label = label,
                        packageName = pkg,
                        userHandle = null,
                        componentName = component,
                        isDualOrWorkProfile = false
                    )
                )
            }
        }

        // De-duplicate by combination of package name and user profile
        return apps
            .distinctBy { Pair(it.packageName, it.userHandle) }
            .sortedWith(compareBy({ it.label.lowercase() }, { it.isDualOrWorkProfile }))
    }

    private val SPOKEN_ALIASES: Map<String, List<String>> = mapOf(
        "google pay" to listOf("gpay", "google pay"),
        "gpay" to listOf("gpay", "google pay"),
        "phone pay" to listOf("phonepe"),
        "phonepay" to listOf("phonepe"),
        "pubg" to listOf("bgmi", "pubg mobile", "pubg"),
        "pubg mobile" to listOf("bgmi", "pubg mobile", "pubg"),
        "free fire" to listOf("free fire max", "free fire"),
        "ff" to listOf("free fire max", "free fire"),
        "insta" to listOf("instagram"),
        "whats app" to listOf("whatsapp"),
        "snap chat" to listOf("snapchat"),
        "snap" to listOf("snapchat"),
        "fb" to listOf("facebook"),
        "yt" to listOf("youtube"),
        "photos" to listOf("photos", "google photos"),
        "google photos" to listOf("photos", "google photos"),
        "google photo" to listOf("photos", "google photos"),
        "photo" to listOf("photos", "google photos"),
        "chatgpt" to listOf("chatgpt", "chat gpt"),
        "chat gpt" to listOf("chatgpt", "chat gpt"),
        "gemini" to listOf("gemini", "google gemini"),
        "google gemini" to listOf("gemini", "google gemini"),
        "bard" to listOf("gemini", "google gemini")
    )

    /**
     * Finds matching launchable apps for a spoken query using the warm O(1) index first.
     */
    fun findMatchingApps(context: Context, spokenName: String): List<InstalledApp> {
        val rawQuery = spokenName.trim().lowercase()
        if (rawQuery.isEmpty()) return emptyList()

        val cleanQuery = rawQuery
            .replace(Regex("\\b(1|2|first|second|1st|2nd|dual|clone|main|original|primary|মূল|ক্লোন|ডুয়াল|বিকল্প|আসল|দ্বিতীয়|প্রথম)\\b"), "")
            .trim()
            .ifEmpty { rawQuery }

        val firstPass = matchAgainstIndex(getLaunchableApps(context), rawQuery, cleanQuery)
        if (firstPass.isNotEmpty()) return firstPass

        // Alias / Bangla / Banglish / Fuzzy resolution via AppAliasResolver
        val aliasHit = resolveViaAliasResolver(getLaunchableApps(context), spokenName)
        if (aliasHit.isNotEmpty()) return aliasHit

        // Refresh once on miss in case the app was just installed
        val refreshed = getLaunchableApps(context, forceRefresh = true)
        val secondPass = matchAgainstIndex(refreshed, rawQuery, cleanQuery)
        if (secondPass.isNotEmpty()) return secondPass
        return resolveViaAliasResolver(refreshed, spokenName)
    }

    private fun resolveViaAliasResolver(apps: List<InstalledApp>, spokenName: String): List<InstalledApp> {
        val records = apps.map { app ->
            com.jarvis.assistant.data.appintelligence.InstalledAppRecord(
                packageName = app.packageName,
                appName = app.label,
                normalizedName = com.jarvis.assistant.automation.intelligence.AppAliasResolver.normalizeToken(app.label),
                aliases = com.jarvis.assistant.automation.intelligence.AppAliasResolver.buildAliasesForApp(app.label, app.packageName),
                launchActivity = app.componentName?.className,
                category = "other",
                versionName = "",
                isInstalled = true,
                isLaunchable = true,
                lastUpdatedMs = 0L
            )
        }
        return when (val res = com.jarvis.assistant.automation.intelligence.AppAliasResolver.resolveInstalled(spokenName, records)) {
            is com.jarvis.assistant.automation.intelligence.AppResolutionResult.ExactMatch ->
                apps.filter { it.packageName == res.record.packageName }
            is com.jarvis.assistant.automation.intelligence.AppResolutionResult.AliasMatch ->
                apps.filter { it.packageName == res.record.packageName }
            is com.jarvis.assistant.automation.intelligence.AppResolutionResult.FuzzyMatch ->
                apps.filter { it.packageName == res.record.packageName }
            is com.jarvis.assistant.automation.intelligence.AppResolutionResult.DisambiguationRequired -> {
                val pkgs = res.candidates.map { it.packageName }.toSet()
                apps.filter { it.packageName in pkgs }
            }
            else -> emptyList()
        }
    }

    private fun matchAgainstIndex(
        apps: List<InstalledApp>,
        rawQuery: String,
        cleanQuery: String
    ): List<InstalledApp> {
        val exactMap = cachedByExactLabel
        val pkgMap = cachedByPackage

        SPOKEN_ALIASES[cleanQuery]?.let { candidates ->
            for (candidate in candidates) {
                val hit = exactMap[candidate] ?: apps.filter { it.label.lowercase() == candidate }
                if (hit.isNotEmpty()) return hit
            }
            for (candidate in candidates) {
                val hit = apps.filter { it.label.lowercase().contains(candidate) }
                if (hit.isNotEmpty()) return hit
            }
        }

        pkgMap[cleanQuery]?.let { if (it.isNotEmpty()) return it }
        exactMap[cleanQuery]?.let { if (it.isNotEmpty()) return it }

        val exactMatches = apps.filter { it.label.lowercase() == cleanQuery }
        if (exactMatches.isNotEmpty()) return exactMatches

        val startsWithMatches = apps.filter { it.label.lowercase().startsWith(cleanQuery) }
        if (startsWithMatches.isNotEmpty()) return startsWithMatches

        val containsMatches = apps.filter { it.label.lowercase().contains(cleanQuery) }
        if (containsMatches.isNotEmpty()) return containsMatches

        val pkgMatches = apps.filter { it.packageName.lowercase().contains(cleanQuery.replace(" ", "")) }
        if (pkgMatches.isNotEmpty()) return pkgMatches

        if (cleanQuery != rawQuery) {
            exactMap[rawQuery]?.let { if (it.isNotEmpty()) return it }
            val rawContains = apps.filter { it.label.lowercase().contains(rawQuery) }
            if (rawContains.isNotEmpty()) return rawContains
        }

        return emptyList()
    }

    /**
     * Checks if dual app / app cloning is enabled specifically for [packageName] on this device.
     * Cached in memory per package to keep repeated launches under 1ms.
     */
    fun isDualAppEnabled(context: Context, packageName: String): Boolean {
        if (packageName.isBlank()) return false
        val pkgLower = packageName.lowercase()
        dualAppCache[pkgLower]?.let { return it }

        var found = false
        try {
            val cr = context.contentResolver
            val settingKeys = listOf(
                "double_app_start_list",
                "clone_app_list",
                "app_clone_list",
                "multi_app_installed_list",
                "dual_app_official_list",
                "clone_apps"
            )
            for (key in settingKeys) {
                val v1 = android.provider.Settings.Secure.getString(cr, key)
                if (!v1.isNullOrEmpty() && v1.lowercase().contains(pkgLower)) { found = true; break }

                val v2 = android.provider.Settings.System.getString(cr, key)
                if (!v2.isNullOrEmpty() && v2.lowercase().contains(pkgLower)) { found = true; break }

                val v3 = android.provider.Settings.Global.getString(cr, key)
                if (!v3.isNullOrEmpty() && v3.lowercase().contains(pkgLower)) { found = true; break }
            }
        } catch (_: Exception) {
            // ignore
        }

        dualAppCache[pkgLower] = found
        return found
    }

    /**
     * Attempts to open an app based on [spokenName] and optional [appNumber] (1 or 2).
     */
    fun openAppResult(context: Context, spokenName: String, appNumber: Int? = null): OpenAppResult {
        val matches = findMatchingApps(context, spokenName)
        if (matches.isEmpty()) return OpenAppResult.NotFound(spokenName)

        var targetIndex: Int? = appNumber?.let { it - 1 }
        val rawLower = spokenName.lowercase()
        if (targetIndex == null) {
            if (rawLower.contains(Regex("\\b(2|2nd|second|dual|clone|ক্লোন|ডুয়াল|দ্বিতীয়)\\b"))) {
                targetIndex = 1
            } else if (rawLower.contains(Regex("\\b(1|1st|first|main|original|primary|মূল|আসল|প্রথম)\\b"))) {
                targetIndex = 0
            }
        }

        val isDual = matches.size >= 2 || isDualAppEnabled(context, matches[0].packageName)

        if (!isDual && targetIndex != 1) {
            val success = launchInstalledApp(context, matches[0], 1)
            return if (success) OpenAppResult.Success(matches[0]) else OpenAppResult.Failure
        }

        if (targetIndex != null && targetIndex in matches.indices) {
            val targetNum = targetIndex + 1
            val selectedApp = matches[targetIndex]
            val success = launchInstalledApp(context, selectedApp, targetNum)
            return if (success) OpenAppResult.Success(selectedApp) else OpenAppResult.Failure
        }

        if (targetIndex != null && matches.size == 1) {
            val targetNum = targetIndex + 1
            val success = launchInstalledApp(context, matches[0], targetNum)
            return if (success) OpenAppResult.Success(matches[0]) else OpenAppResult.Failure
        }

        val displayMatches = if (matches.size >= 2) matches else listOf(
            matches[0],
            matches[0].copy(label = "${matches[0].label} 2", isDualOrWorkProfile = true)
        )
        return OpenAppResult.MultipleFound(spokenName, displayMatches)
    }

    fun openApp(context: Context, spokenName: String): InstalledApp? {
        return when (val res = openAppResult(context, spokenName, null)) {
            is OpenAppResult.Success -> res.app
            is OpenAppResult.MultipleFound -> {
                if (launchInstalledApp(context, res.matches[0], 1)) res.matches[0] else null
            }
            else -> null
        }
    }

    fun launchApp(context: Context, appName: String, appNumber: Int? = null): Boolean {
        return when (openAppResult(context, appName, appNumber)) {
            is OpenAppResult.Success -> true
            is OpenAppResult.MultipleFound -> true
            else -> false
        }
    }

    /**
     * Ultra-fast package or alias launch helper for real-time task switching.
     */
    fun launchPackageOrAlias(context: Context, packageOrAlias: String): Boolean {
        val clean = packageOrAlias.trim()
        if (clean.isBlank()) return false
        warmUpCache(context)
        val exactPkg = cachedByPackage[clean.lowercase()]?.firstOrNull()
        if (exactPkg != null) {
            return launchInstalledApp(context, exactPkg, 1)
        }
        return launchApp(context, clean, null)
    }

    fun launchInstalledApp(context: Context, app: InstalledApp, appNumber: Int = 1): Boolean {
        return try {
            val launcherApps = context.getSystemService(Context.LAUNCHER_APPS_SERVICE) as? LauncherApps
            val userManager = context.getSystemService(Context.USER_SERVICE) as? UserManager
            val profiles = try { userManager?.userProfiles ?: emptyList() } catch (_: Exception) { emptyList() }
            val secondaryProfile = profiles.firstOrNull { it != Process.myUserHandle() }

            if (appNumber == 2 && launcherApps != null && secondaryProfile != null && app.componentName != null) {
                launcherApps.startMainActivity(app.componentName, secondaryProfile, null, null)
                return true
            }

            // Fast cached Intent resolution without repeating PackageManager Binder IPC
            val baseIntent = launchIntentCache[app.packageName] ?: run {
                val resolved = if (app.componentName != null) {
                    Intent.makeMainActivity(app.componentName)
                } else {
                    context.packageManager.getLaunchIntentForPackage(app.packageName)
                }
                if (resolved != null) {
                    launchIntentCache[app.packageName] = resolved
                }
                resolved
            } ?: return false

            val launchIntent = Intent(baseIntent).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED or
                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                )
            }

            if (appNumber == 2) {
                launchIntent.putExtra("multi_user_id", 999)
                launchIntent.putExtra("userId", 999)
                launchIntent.putExtra("clone_id", 1)
                launchIntent.putExtra("is_clone_app", true)
                launchIntent.putExtra("is_clone", true)
                launchIntent.putExtra("clone_app", true)
                launchIntent.putExtra("vivo_clone_id", 1)
                launchIntent.putExtra("android.intent.extra.USER_HANDLE", 95)
            } else {
                launchIntent.putExtra("multi_user_id", 0)
                launchIntent.putExtra("userId", 0)
                launchIntent.putExtra("clone_id", 0)
                launchIntent.putExtra("is_clone_app", false)
                launchIntent.putExtra("is_clone", false)
                launchIntent.putExtra("clone_app", false)
                launchIntent.putExtra("vivo_clone_id", 0)
                launchIntent.putExtra("android.intent.extra.USER_HANDLE", 0)
            }

            val launched = ActivityLauncherHelper.startActivitySafely(context, launchIntent)
            if (launched) {
                return true
            }
            if (launcherApps != null && app.userHandle != null && app.componentName != null) {
                val targetUser = if (appNumber == 2 && secondaryProfile != null) secondaryProfile else app.userHandle
                try {
                    launcherApps.startMainActivity(app.componentName, targetUser, null, null)
                    true
                } catch (_: Exception) {
                    false
                }
            } else {
                false
            }
        } catch (e: Exception) {
            android.util.Log.e("AppLauncher", "Failed to launch ${app.packageName} (${app.userHandle})", e)
            false
        }
    }

    fun resolvePackageForApp(context: Context, spokenName: String): InstalledApp? {
        val clean = spokenName.trim()
        if (clean.isBlank()) return null
        val matches = findMatchingApps(context, clean)
        if (matches.isNotEmpty()) return matches.first()
        if (clean.contains('.')) {
            return try {
                val ai = context.packageManager.getApplicationInfo(clean, 0)
                val label = context.packageManager.getApplicationLabel(ai)?.toString() ?: clean
                InstalledApp(label = label, packageName = clean)
            } catch (_: Exception) {
                null
            }
        }
        return null
    }

    fun isAppInstalled(context: Context, spokenName: String): Boolean {
        return findMatchingApps(context, spokenName).isNotEmpty()
    }
}
