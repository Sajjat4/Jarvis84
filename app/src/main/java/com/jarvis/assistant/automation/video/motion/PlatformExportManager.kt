package com.jarvis.assistant.automation.video.motion

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileInputStream

/**
 * Verified MP4 Export & Multi-Platform Metadata Manager.
 * Exports rendered MP4 cleanly to MediaStore (`Movies/Jarvis` or `Downloads/Jarvis`)
 * and verifies non-zero written stream bytes before reporting Verified Export.
 */
class PlatformExportManager(private val context: Context) {

    companion object {
        private const val TAG = "PlatformExportManager"
    }

    enum class ExportDestination(val label: String) {
        MOVIES_GALLERY("Movies/Jarvis (Gallery)"),
        DOWNLOADS("Downloads/Jarvis")
    }

    data class ExportResult(
        val success: Boolean,
        val publicUri: Uri?,
        val destinationPath: String,
        val verifiedByteCount: Long,
        val platformNotes: String
    )

    fun exportToPublicGallery(
        project: VideoProjectMetadata,
        sourceVideoFile: File,
        destination: ExportDestination = ExportDestination.MOVIES_GALLERY
    ): ExportResult {
        if (!sourceVideoFile.exists() || sourceVideoFile.length() < 1024L) {
            return ExportResult(false, null, "", 0L, "Rendered MP4 file missing or invalid.")
        }

        val safeTitle = project.title.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(32).ifBlank { "Video" }
        val displayName = "JARVIS_${safeTitle}_${System.currentTimeMillis()}.mp4"

        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val (collectionUri, relPath) = when (destination) {
                    ExportDestination.MOVIES_GALLERY ->
                        MediaStore.Video.Media.EXTERNAL_CONTENT_URI to "${Environment.DIRECTORY_MOVIES}/Jarvis"
                    ExportDestination.DOWNLOADS ->
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI to "${Environment.DIRECTORY_DOWNLOADS}/Jarvis"
                }

                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                    put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }

                val resolver = context.contentResolver
                val uri = resolver.insert(collectionUri, values)
                    ?: return ExportResult(false, null, "", 0L, "Failed to allocate MediaStore URI.")

                var bytesCopied = 0L
                val outStream = resolver.openOutputStream(uri)
                    ?: return ExportResult(false, null, "", 0L, "Failed to open MediaStore output stream.")

                outStream.use { out ->
                    FileInputStream(sourceVideoFile).use { input ->
                        bytesCopied = input.copyTo(out)
                        out.flush()
                    }
                }

                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                resolver.update(uri, values, null, null)

                // Verify stream persisted non-zero bytes
                val verifiedSize = resolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: bytesCopied
                if (verifiedSize <= 1024L && bytesCopied <= 1024L) {
                    return ExportResult(false, null, "", 0L, "Export verification failed: 0 bytes written.")
                }

                Log.i(TAG, "Verified export in MediaStore ($relPath): $uri ($bytesCopied bytes)")
                ExportResult(
                    success = true,
                    publicUri = uri,
                    destinationPath = "$relPath/$displayName",
                    verifiedByteCount = bytesCopied,
                    platformNotes = "Verified MP4 exported to $relPath ($displayName)"
                )
            } else {
                val dir = if (destination == ExportDestination.DOWNLOADS) {
                    File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Jarvis")
                } else {
                    File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "Jarvis")
                }
                if (!dir.exists()) dir.mkdirs()
                val targetFile = File(dir, displayName)
                sourceVideoFile.copyTo(targetFile, overwrite = true)
                if (!targetFile.exists() || targetFile.length() <= 1024L) {
                    return ExportResult(false, null, "", 0L, "Target file verification failed.")
                }
                val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", targetFile)
                ExportResult(true, uri, targetFile.absolutePath, targetFile.length(), "Saved to ${targetFile.absolutePath}")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Public export error: ${e.message}", e)
            ExportResult(false, null, sourceVideoFile.absolutePath, 0L, "Export error: ${e.message}")
        }
    }

    fun generatePlatformMetadata(
        project: VideoProjectMetadata,
        scenes: List<StoryboardScene>
    ): String {
        val topic = project.topic
        val chapters = scenes.joinToString("\n") { s ->
            val sec = s.startMs / 1000
            val time = "%02d:%02d".format(sec / 60, sec % 60)
            "$time ${s.title}"
        }

        return when (project.aspectRatio) {
            VideoAspectRatio.RATIO_9_16 -> {
                """
                === Vertical Short / Reels / TikTok ===
                Title: $topic
                
                #AI #MotionGraphics #JarvisStudio #Shorts #Reels
                """.trimIndent()
            }
            else -> {
                """
                === Widescreen (${project.aspectRatio.ratioString}) ===
                Title: $topic
                
                Chapters:
                $chapters
                
                #MotionDesign #Production #Explainer
                """.trimIndent()
            }
        }
    }

    fun createShareIntent(videoFile: File, title: String): Intent {
        val uri = try {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", videoFile)
        } catch (_: Exception) {
            Uri.fromFile(videoFile)
        }

        return Intent(Intent.ACTION_SEND).apply {
            type = "video/mp4"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, title)
            putExtra(Intent.EXTRA_TEXT, "Created with JARVIS Motion Studio: $title")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }
}
