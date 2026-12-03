package com.jarvis.assistant.automation.video.motion

import android.content.Context
import android.os.StatFs
import android.util.Log
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileWriter

/**
 * Manages filesystem persistence and project checkpoints for Jarvis Video Projects.
 * Persists full MotionProjectBundle (`bundle.json`), storyboards, scripts, audio/visual assets,
 * and supplies project history for Diversity Validation.
 */
class VideoProjectRepository(private val context: Context) {

    companion object {
        private const val TAG = "VideoProjectRepository"
        private const val ROOT_DIR_NAME = "JarvisVideoProjects"

        @Volatile
        private var instance: VideoProjectRepository? = null

        fun getInstance(context: Context): VideoProjectRepository {
            return instance ?: synchronized(this) {
                instance ?: VideoProjectRepository(context.applicationContext).also { instance = it }
            }
        }
    }

    private val gson: Gson get() = com.jarvis.assistant.util.GsonProvider.pretty

    private val baseProjectsDir: File
        get() {
            val dir = File(context.filesDir, ROOT_DIR_NAME)
            if (!dir.exists()) {
                dir.mkdirs()
            }
            return dir
        }

    fun createProjectDirectory(projectId: String): File {
        val projDir = File(baseProjectsDir, projectId)
        if (!projDir.exists()) {
            projDir.mkdirs()
        }
        File(projDir, "audio").mkdirs()
        File(projDir, "images").mkdirs()
        File(projDir, "assets").mkdirs()
        File(projDir, "subtitles").mkdirs()
        File(projDir, "animations").mkdirs()
        File(projDir, "exports").mkdirs()
        File(projDir, "logs").mkdirs()
        return projDir
    }

    fun getProjectDirectory(projectId: String): File = File(baseProjectsDir, projectId)

    suspend fun saveProjectBundle(bundle: MotionProjectBundle) = withContext(Dispatchers.IO) {
        try {
            val projDir = createProjectDirectory(bundle.metadata.projectId)
            bundle.metadata.updatedAtMs = System.currentTimeMillis()
            val bundleFile = File(projDir, "bundle.json")
            FileWriter(bundleFile).use { writer ->
                gson.toJson(bundle, writer)
            }
            saveProjectMetadata(bundle.metadata)
            bundle.script?.let { saveScript(bundle.metadata.projectId, it) }
            if (bundle.scenes.isNotEmpty()) {
                saveStoryboard(bundle.metadata.projectId, bundle.scenes)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save MotionProjectBundle: ${e.message}", e)
        }
    }

    suspend fun loadProjectBundle(projectId: String): MotionProjectBundle? = withContext(Dispatchers.IO) {
        val projDir = getProjectDirectory(projectId)
        val bundleFile = File(projDir, "bundle.json")
        if (bundleFile.exists()) {
            try {
                val parsed = gson.fromJson(bundleFile.readText(), MotionProjectBundle::class.java)
                if (parsed != null) return@withContext parsed
            } catch (e: Exception) {
                Log.w(TAG, "bundle.json parse warning, falling back: ${e.message}")
            }
        }

        val meta = loadProjectMetadata(projectId) ?: return@withContext null
        val script = loadScript(projectId)
        val scenes = loadStoryboard(projectId)?.toMutableList() ?: mutableListOf()
        val direction = meta.creativeDirection ?: CreativeDirection(
            palettePrimaryHex = meta.visualTheme.primaryColorHex,
            paletteSecondaryHex = meta.visualTheme.secondaryColorHex,
            paletteBgHex = meta.visualTheme.bgHex
        )
        MotionProjectBundle(
            metadata = meta,
            creativeDirection = direction,
            script = script,
            scenes = scenes,
            isDraftReadyForPreview = scenes.isNotEmpty()
        )
    }

    suspend fun saveProjectMetadata(metadata: VideoProjectMetadata) = withContext(Dispatchers.IO) {
        try {
            metadata.updatedAtMs = System.currentTimeMillis()
            val projDir = getProjectDirectory(metadata.projectId)
            if (!projDir.exists()) projDir.mkdirs()

            val jsonFile = File(projDir, "project.json")
            FileWriter(jsonFile).use { writer ->
                gson.toJson(metadata, writer)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save project metadata: ${e.message}", e)
        }
    }

    suspend fun loadProjectMetadata(projectId: String): VideoProjectMetadata? = withContext(Dispatchers.IO) {
        try {
            val jsonFile = File(getProjectDirectory(projectId), "project.json")
            if (!jsonFile.exists()) return@withContext null
            gson.fromJson(jsonFile.readText(), VideoProjectMetadata::class.java)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to read project metadata: ${e.message}", e)
            null
        }
    }

    suspend fun saveScript(projectId: String, script: VideoScript) = withContext(Dispatchers.IO) {
        try {
            val projDir = getProjectDirectory(projectId)
            if (!projDir.exists()) projDir.mkdirs()
            File(projDir, "script.json").writeText(gson.toJson(script))
            File(projDir, "script.txt").writeText(script.fullFormattedText)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save script: ${e.message}", e)
        }
    }

    suspend fun loadScript(projectId: String): VideoScript? = withContext(Dispatchers.IO) {
        try {
            val file = File(getProjectDirectory(projectId), "script.json")
            if (!file.exists()) return@withContext null
            gson.fromJson(file.readText(), VideoScript::class.java)
        } catch (_: Exception) {
            null
        }
    }

    suspend fun saveStoryboard(projectId: String, scenes: List<StoryboardScene>) = withContext(Dispatchers.IO) {
        try {
            val projDir = getProjectDirectory(projectId)
            if (!projDir.exists()) projDir.mkdirs()
            File(projDir, "storyboard.json").writeText(gson.toJson(scenes))
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save storyboard: ${e.message}", e)
        }
    }

    suspend fun loadStoryboard(projectId: String): List<StoryboardScene>? = withContext(Dispatchers.IO) {
        try {
            val file = File(getProjectDirectory(projectId), "storyboard.json")
            if (!file.exists()) return@withContext null
            val arr = gson.fromJson(file.readText(), Array<StoryboardScene>::class.java)
            arr?.toList()
        } catch (_: Exception) {
            null
        }
    }

    suspend fun listAllProjects(): List<VideoProjectMetadata> = withContext(Dispatchers.IO) {
        val list = mutableListOf<VideoProjectMetadata>()
        val dirs = baseProjectsDir.listFiles() ?: return@withContext list
        for (dir in dirs) {
            if (dir.isDirectory) {
                val jsonFile = File(dir, "project.json")
                if (jsonFile.exists()) {
                    try {
                        val meta = gson.fromJson(jsonFile.readText(), VideoProjectMetadata::class.java)
                        if (meta != null) list.add(meta)
                    } catch (_: Exception) {}
                }
            }
        }
        list.sortByDescending { it.updatedAtMs }
        list
    }

    suspend fun loadRecentProjectsWithStoryboards(limit: Int = 6): List<Pair<VideoProjectMetadata, List<StoryboardScene>>> =
        withContext(Dispatchers.IO) {
            val projects = listAllProjects().take(limit)
            val result = mutableListOf<Pair<VideoProjectMetadata, List<StoryboardScene>>>()
            for (meta in projects) {
                val scenes = loadStoryboard(meta.projectId).orEmpty()
                if (scenes.isNotEmpty()) {
                    result.add(meta to scenes)
                }
            }
            result
        }

    fun getAudioDir(projectId: String): File = File(getProjectDirectory(projectId), "audio").apply { mkdirs() }

    fun getAssetsDir(projectId: String): File = File(getProjectDirectory(projectId), "assets").apply { mkdirs() }

    fun getImagesDir(projectId: String): File = File(getProjectDirectory(projectId), "images").apply { mkdirs() }

    fun getExportsDir(projectId: String): File = File(getProjectDirectory(projectId), "exports").apply { mkdirs() }

    fun getAvailableStorageBytes(): Long {
        return try {
            val stat = StatFs(context.filesDir.absolutePath)
            stat.availableBytes
        } catch (_: Exception) {
            500_000_000L
        }
    }
}
