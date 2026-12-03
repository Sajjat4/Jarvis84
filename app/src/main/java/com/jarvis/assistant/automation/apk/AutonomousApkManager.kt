package com.jarvis.assistant.automation.apk

import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.util.Log
import android.widget.Toast
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.URLDecoder
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern

/**
 * Autonomous APK Downloader & Package Installer.
 * Provides direct APK downloading from free, open-source, and web sources (GitHub, F-Droid, APKMirror, APKPure)
 * without requiring Google Play Store accounts or lock-ins.
 * Bypasses ad overlays, countdown redirects, and initiates zero-friction Android installation.
 */
class AutonomousApkManager(private val context: Context) {

    companion object {
        private const val TAG = "AutonomousApkManager"

        // Well-known open source and direct APK repositories
        val POPULAR_DIRECT_PACKAGES = linkedMapOf(
            "demo app" to "https://f-droid.org/F-Droid.apk",
            "demo" to "https://f-droid.org/F-Droid.apk",
            "newpipe" to "https://github.com/TeamNewPipe/NewPipe/releases/download/v0.27.2/NewPipe_v0.27.2.apk",
            "vlc" to "https://download.videolan.org/pub/videolan/vlc-android/3.5.4/VLC-Android-3.5.4-arm64-v8a.apk",
            "fdroid" to "https://f-droid.org/F-Droid.apk",
            "termux" to "https://github.com/termux/termux-app/releases/download/v0.118.1/termux-app_v0.118.1+github-debug_arm64-v8a.apk",
            "firefox" to "https://download.mozilla.org/?product=fennec-latest&os=android&lang=multi",
            "brave" to "https://d.apkpure.net/b/APK/com.brave.browser?version=latest",
            "signal" to "https://updates.signal.org/android/Signal-Android-website-prod-universal-release.apk",
            "telegram" to "https://telegram.org/dl/android/apk",
            "wikipedia" to "https://d.apkpure.net/b/APK/org.wikipedia?version=latest",
            "bitwarden" to "https://d.apkpure.net/b/APK/com.x8bit.bitwarden?version=latest",
            "localsend" to "https://d.apkpure.net/b/APK/org.localsend.localsend_app?version=latest",
            "syncthing" to "https://d.apkpure.net/b/APK/com.nutomic.syncthingandroid?version=latest",
            "mpv" to "https://d.apkpure.net/b/APK/is.xyz.mpv?version=latest",
            "koreader" to "https://d.apkpure.net/b/APK/org.koreader.launcher?version=latest",
            "organic maps" to "https://d.apkpure.net/b/APK/app.organicmaps?version=latest",
            "osmand" to "https://d.apkpure.net/b/APK/net.osmand?version=latest",
            "k-9 mail" to "https://d.apkpure.net/b/APK/com.fsck.k9?version=latest",
            "capcut" to "https://d.apkpure.net/b/APK/com.lemon.lvoverseas?version=latest",
            "inshot" to "https://d.apkpure.net/b/APK/com.camerasideas.instashot?version=latest",
            "whatsapp" to "https://d.apkpure.net/b/APK/com.whatsapp?version=latest",
            "instagram" to "https://d.apkpure.net/b/APK/com.instagram.android?version=latest",
            "discord" to "https://d.apkpure.net/b/APK/com.discord?version=latest",
            "spotify" to "https://d.apkpure.net/b/APK/com.spotify.music?version=latest",
            "imo" to "https://d.apkpure.net/b/APK/com.imo.android.imoim?version=latest",
            "messenger" to "https://d.apkpure.net/b/APK/com.facebook.orca?version=latest",
            "snapchat" to "https://d.apkpure.net/b/APK/com.snapchat.android?version=latest",
            "reddit" to "https://d.apkpure.net/b/APK/com.reddit.frontpage?version=latest",
            "tiktok" to "https://d.apkpure.net/b/APK/com.zhiliaoapp.musically?version=latest",
            "chrome" to "https://d.apkpure.net/b/APK/com.android.chrome?version=latest",
            "zoom" to "https://d.apkpure.net/b/APK/us.zoom.videomeetings?version=latest",
            "canva" to "https://d.apkpure.net/b/APK/com.canva.editor?version=latest",
            "duolingo" to "https://d.apkpure.net/b/APK/com.duolingo?version=latest",
            "obsidian" to "https://d.apkpure.net/b/APK/md.obsidian?version=latest",
            "notion" to "https://d.apkpure.net/b/APK/notion.id?version=latest",
            "shazam" to "https://d.apkpure.net/b/APK/com.shazam.android?version=latest",
            "protonvpn" to "https://d.apkpure.net/b/APK/ch.protonvpn.android?version=latest"
        )

        private val SUPPORTED_APP_DISPLAY_NAMES = linkedMapOf(
            "newpipe" to "NewPipe",
            "vlc" to "VLC Media Player",
            "fdroid" to "F-Droid",
            "termux" to "Termux",
            "firefox" to "Firefox",
            "brave" to "Brave Browser",
            "signal" to "Signal",
            "telegram" to "Telegram",
            "wikipedia" to "Wikipedia",
            "bitwarden" to "Bitwarden",
            "localsend" to "LocalSend",
            "syncthing" to "Syncthing",
            "mpv" to "mpv Video Player",
            "koreader" to "KOReader",
            "organic maps" to "Organic Maps",
            "osmand" to "OsmAnd Maps",
            "k-9 mail" to "K-9 Mail",
            "capcut" to "CapCut",
            "inshot" to "InShot",
            "whatsapp" to "WhatsApp",
            "instagram" to "Instagram",
            "discord" to "Discord",
            "spotify" to "Spotify",
            "imo" to "IMO",
            "messenger" to "Messenger",
            "snapchat" to "Snapchat",
            "reddit" to "Reddit",
            "tiktok" to "TikTok",
            "chrome" to "Chrome",
            "zoom" to "Zoom",
            "canva" to "Canva",
            "duolingo" to "Duolingo",
            "obsidian" to "Obsidian",
            "notion" to "Notion",
            "shazam" to "Shazam",
            "protonvpn" to "Proton VPN"
        )

        /**
         * Returns ONLY clean display names of directly downloadable apps (zero URLs or repository sources).
         */
        fun getSupportedAppNames(): List<String> = SUPPORTED_APP_DISPLAY_NAMES.values.toList()

        fun isValidApkHeader(headerBytes: ByteArray): Boolean {
            return headerBytes.size >= 4 &&
                headerBytes[0] == 0x50.toByte() &&
                headerBytes[1] == 0x4B.toByte() &&
                headerBytes[2] == 0x03.toByte() &&
                headerBytes[3] == 0x04.toByte()
        }

        fun isValidApkFile(file: File): Boolean {
            if (!file.exists() || file.length() < 4) return false
            return try {
                file.inputStream().use { input ->
                    val header = ByteArray(4)
                    val read = input.read(header)
                    read == 4 && isValidApkHeader(header)
                }
            } catch (_: Exception) {
                false
            }
        }
    }

    private val httpClient = com.jarvis.assistant.network.HttpClientProvider.newBuilder()
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(18, TimeUnit.SECONDS)
        .build()

    data class ApkDownloadResult(
        val success: Boolean,
        val appName: String,
        val filePath: String? = null,
        val message: String,
        val downloadedFrom: String? = null
    )

    /**
     * Autonomously resolves APK link, downloads it, and prompts installation.
     */
    suspend fun resolveAndDownloadApk(
        query: String,
        onStatusUpdate: (String) -> Unit = {}
    ): ApkDownloadResult = withContext(Dispatchers.IO) {
        val cleanQuery = query.trim()
        val queryLower = cleanQuery.lowercase()
        Log.i(TAG, "Starting autonomous APK resolution for: $cleanQuery")

        onStatusUpdate("Searching direct APK repositories for '$cleanQuery'...")

        // 1. Direct URL check
        if (cleanQuery.startsWith("http://") || cleanQuery.startsWith("https://")) {
            return@withContext downloadDirectFile(cleanQuery, "downloaded_app.apk", onStatusUpdate)
        }

        // 2. Direct catalog check (fall through on mirror errors to GitHub/F-Droid/web fallback)
        for ((key, directUrl) in POPULAR_DIRECT_PACKAGES) {
            if (queryLower.contains(key)) {
                onStatusUpdate("Found verified release for '$key'. Downloading APK...")
                val directResult = downloadDirectFile(directUrl, "${key.replace(" ", "_")}.apk", onStatusUpdate)
                if (directResult.success) {
                    return@withContext directResult
                }
                Log.w(TAG, "Direct catalog mirror failed for '$key' (${directResult.message}); trying fallbacks")
            }
        }

        // 3. GitHub Releases search for open source apps
        try {
            onStatusUpdate("Checking GitHub Releases & Open Source mirrors...")
            val ghResult = searchGitHubRelease(cleanQuery)
            if (ghResult != null) {
                onStatusUpdate("Found direct release asset on GitHub! Downloading...")
                return@withContext downloadDirectFile(ghResult, "${cleanQuery.replace("\\s+".toRegex(), "_")}.apk", onStatusUpdate)
            }
        } catch (e: Exception) {
            Log.w(TAG, "GitHub search failed: ${e.message}")
        }

        // 4. F-Droid direct search
        try {
            onStatusUpdate("Checking F-Droid Open-Source directory...")
            val fdroidUrl = searchFDroid(cleanQuery)
            if (fdroidUrl != null) {
                onStatusUpdate("Found F-Droid package. Downloading APK...")
                return@withContext downloadDirectFile(fdroidUrl, "${cleanQuery.replace("\\s+".toRegex(), "_")}.apk", onStatusUpdate)
            }
        } catch (e: Exception) {
            Log.w(TAG, "F-Droid search failed: ${e.message}")
        }

        // 5. APKPure direct package mirror resolver (only if query already looks like a package name)
        if (cleanQuery.contains('.')) {
            val pkgName = cleanQuery.replace(" ", "")
            val apkPureUrl = "https://d.apkpure.net/b/APK/$pkgName?version=latest"
            onStatusUpdate("Fetching APK from direct mirror repository...")
            val fallbackResult = downloadDirectFile(apkPureUrl, "${pkgName}.apk", onStatusUpdate)
            if (fallbackResult.success) {
                return@withContext fallbackResult
            }
        }

        // If direct stream fails, launch web browser to direct APK mirror
        val webFallbackUrl = "https://apkpure.net/search?q=${Uri.encode(cleanQuery)}"
        withContext(Dispatchers.Main) {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(webFallbackUrl)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }

        ApkDownloadResult(
            success = false,
            appName = cleanQuery,
            message = "No verified direct APK binary was downloadable automatically for '$cleanQuery'. Opened direct APK search portal as fallback.",
            downloadedFrom = webFallbackUrl
        )
    }

    private suspend fun searchGitHubRelease(appName: String): String? = withContext(Dispatchers.IO) {
        val searchUrl = "https://api.github.com/search/repositories?q=${Uri.encode(appName)}+language:Kotlin+language:Java&sort=stars&order=desc"
        val request = Request.Builder()
            .url(searchUrl)
            .header("User-Agent", "Jarvis-Autonomous-Agent")
            .build()

        val topRepo = httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return@withContext null
            val body = response.body?.string() ?: return@withContext null
            val json = JSONObject(body)
            val items = json.optJSONArray("items") ?: return@withContext null
            if (items.length() == 0) return@withContext null
            items.getJSONObject(0).optString("full_name")
        }
        if (topRepo.isBlank()) return@withContext null

        val releaseUrl = "https://api.github.com/repos/$topRepo/releases/latest"
        val relRequest = Request.Builder().url(releaseUrl).header("User-Agent", "Jarvis-Autonomous-Agent").build()
        httpClient.newCall(relRequest).execute().use { relResponse ->
            if (!relResponse.isSuccessful) return@withContext null
            val relBody = relResponse.body?.string() ?: return@withContext null
            val relJson = JSONObject(relBody)
            val assets = relJson.optJSONArray("assets") ?: return@withContext null

            for (i in 0 until assets.length()) {
                val asset = assets.getJSONObject(i)
                val name = asset.optString("name")
                val downloadUrl = asset.optString("browser_download_url")
                if (name.endsWith(".apk", ignoreCase = true) && downloadUrl.isNotBlank()) {
                    return@withContext downloadUrl
                }
            }
            null
        }
    }

    private suspend fun searchFDroid(appName: String): String? = withContext(Dispatchers.IO) {
        val queryUrl = "https://search.f-droid.org/?q=${Uri.encode(appName)}"
        val request = Request.Builder().url(queryUrl).header("User-Agent", "Mozilla/5.0 (Android; Mobile)").build()
        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return@withContext null
            val html = response.body?.string() ?: return@withContext null

            // Search for direct apk links
            val pattern = Pattern.compile("href=\"(https://f-droid\\.org/repo/[^\"]+\\.apk)\"")
            val matcher = pattern.matcher(html)
            if (matcher.find()) {
                return@withContext matcher.group(1)
            }
            null
        }
    }

    private suspend fun downloadDirectFile(
        fileUrl: String,
        suggestedFileName: String,
        onStatusUpdate: (String) -> Unit
    ): ApkDownloadResult = withContext(Dispatchers.IO) {
        try {
            onStatusUpdate("Connecting to download server...")
            val request = Request.Builder()
                .url(fileUrl)
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36")
                .build()

            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext ApkDownloadResult(
                        success = false,
                        appName = suggestedFileName,
                        message = "Server returned error: HTTP ${response.code}"
                    )
                }

                val contentType = response.header("Content-Type").orEmpty()
                if (contentType.contains("text/html", ignoreCase = true)) {
                    return@withContext ApkDownloadResult(
                        success = false,
                        appName = suggestedFileName,
                        message = "Mirror returned an HTML web page instead of a direct APK binary."
                    )
                }

                val downloadsDir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                    ?: File(context.cacheDir, "downloads").apply { mkdirs() }
                val sanitizedName = if (suggestedFileName.endsWith(".apk")) suggestedFileName else "$suggestedFileName.apk"
                val targetFile = File(downloadsDir, sanitizedName)

                onStatusUpdate("Downloading APK package to device storage...")
                val body = response.body ?: return@withContext ApkDownloadResult(false, suggestedFileName, message = "Empty response body")

                body.byteStream().use { input ->
                    FileOutputStream(targetFile).use { output ->
                        input.copyTo(output)
                    }
                }

                if (targetFile.exists() && targetFile.length() > 1024 && isValidApkFile(targetFile)) {
                    onStatusUpdate("Download completed (${targetFile.length() / (1024 * 1024)} MB). Triggering Package Installer...")
                    promptInstallApk(targetFile)
                    return@withContext ApkDownloadResult(
                        success = true,
                        appName = suggestedFileName,
                        filePath = targetFile.absolutePath,
                        message = "APK downloaded successfully! Package installer opened.",
                        downloadedFrom = fileUrl
                    )
                } else {
                    if (targetFile.exists()) targetFile.delete()
                    return@withContext ApkDownloadResult(false, suggestedFileName, message = "Downloaded file was not a valid APK archive.")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Download error: ${e.message}", e)
            return@withContext ApkDownloadResult(
                success = false,
                appName = suggestedFileName,
                message = "Download failed: ${e.message}"
            )
        }
    }

    /**
     * Launches Android Package Installer directly with FileProvider.
     */
    fun promptInstallApk(apkFile: File) {
        try {
            val authority = "${context.packageName}.fileprovider"
            val apkUri = FileProvider.getUriForFile(context, authority, apkFile)

            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(apkUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(installIntent)
            Log.i(TAG, "Package installer intent dispatched for: ${apkFile.name}")
        } catch (e: Exception) {
            Log.e(TAG, "Could not open package installer: ${e.message}", e)
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                Toast.makeText(context, "APK downloaded at: ${apkFile.absolutePath}", Toast.LENGTH_LONG).show()
            }
        }
    }
}
