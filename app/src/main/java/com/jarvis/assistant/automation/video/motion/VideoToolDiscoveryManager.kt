package com.jarvis.assistant.automation.video.motion

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.util.Log

/**
 * Point 2: Autonomous Video Tool Discovery System.
 * Discovers available tools across 3 categories:
 * Category A: Local Android Applications (CapCut, InShot, VN Video Editor, KineMaster)
 * Category B: Free Online Video Creation Tools (browser based web tools)
 * Category C: Local Video Generation and Editing Engine (Native Android MediaCodec/Canvas)
 */
class VideoToolDiscoveryManager(private val context: Context) {

    companion object {
        private const val TAG = "VideoToolDiscovery"

        val POPULAR_LOCAL_EDITORS = mapOf(
            "CapCut" to "com.lemon.lvoverseas",
            "InShot" to "com.camerasideas.instashot",
            "VN Video Editor" to "com.frontrow.vlog",
            "KineMaster" to "com.nexstreaming.app.kinemasterfree",
            "VivaCut" to "com.videoeditorpro.android",
            "Filmora" to "com.wondershare.filmorago"
        )

        val ONLINE_FREE_TOOLS = listOf(
            OnlineToolCapability("Canva Video", "https://www.canva.com", "Free tier, high quality motion templates, no watermark on free assets"),
            OnlineToolCapability("Clipchamp", "https://clipchamp.com", "Free 1080p export, multi-layer timeline, speech-to-text captions"),
            OnlineToolCapability("Kapwing", "https://www.kapwing.com", "Free quick smart subtitles, video trimming and meme formats")
        )
    }

    data class LocalEditorCapability(
        val name: String,
        val packageName: String,
        val isInstalled: Boolean,
        val canExportMp4: Boolean = true,
        val supportsMotionGraphics: Boolean = true,
        val supportsSubtitles: Boolean = true
    )

    data class OnlineToolCapability(
        val name: String,
        val url: String,
        val description: String,
        val freeExportSupported: Boolean = true
    )

    data class ToolDiscoveryReport(
        val selectedStrategy: VideoToolStrategy,
        val localInstalledEditors: List<LocalEditorCapability>,
        val onlineToolsAvailable: List<OnlineToolCapability>,
        val nativeLocalEngineReady: Boolean,
        val recommendationSummary: String
    )

    enum class VideoToolStrategy {
        NATIVE_LOCAL_ENGINE,   // Standalone on-device MediaCodec + Canvas Motion Graphics
        HYBRID_LOCAL_APP,       // Local editing app (CapCut / InShot) integration
        ONLINE_WEB_TOOL         // Web browser guided automation
    }

    fun discoverAvailableTools(): ToolDiscoveryReport {
        val pm = context.packageManager
        val localList = mutableListOf<LocalEditorCapability>()

        for ((name, pkg) in POPULAR_LOCAL_EDITORS) {
            var installed = false
            try {
                pm.getPackageInfo(pkg, 0)
                installed = true
            } catch (_: Exception) {}
            localList.add(LocalEditorCapability(name, pkg, installed))
        }

        val installedEditors = localList.filter { it.isInstalled }
        
        // Native local engine is always available on all supported Android devices via MediaCodec & Canvas
        val nativeEngineReady = true

        val strategy = when {
            // Native engine provides 100% autonomous, zero-friction, zero-watermark generation without external dependencies
            nativeEngineReady -> VideoToolStrategy.NATIVE_LOCAL_ENGINE
            installedEditors.isNotEmpty() -> VideoToolStrategy.HYBRID_LOCAL_APP
            else -> VideoToolStrategy.ONLINE_WEB_TOOL
        }

        val summary = when (strategy) {
            VideoToolStrategy.NATIVE_LOCAL_ENGINE ->
                "Jarvis Native Local Motion Engine is ready with hardware acceleration. Zero external app dependency, 100% free and automated."
            VideoToolStrategy.HYBRID_LOCAL_APP ->
                "Found ${installedEditors.first().name} installed on device. Will use app intent and timeline coordination."
            VideoToolStrategy.ONLINE_WEB_TOOL ->
                "Using cloud web motion tools for rendering via browser engine."
        }

        Log.i(TAG, "Tool discovery report: Strategy=$strategy, InstalledEditors=${installedEditors.size}")

        return ToolDiscoveryReport(
            selectedStrategy = strategy,
            localInstalledEditors = localList,
            onlineToolsAvailable = ONLINE_FREE_TOOLS,
            nativeLocalEngineReady = nativeEngineReady,
            recommendationSummary = summary
        )
    }
}
