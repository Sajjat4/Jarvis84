package com.jarvis.assistant.automation.video.motion.multimodal

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import com.jarvis.assistant.automation.video.motion.AudioImportDecoder
import com.jarvis.assistant.automation.video.motion.VideoAspectRatio
import com.jarvis.assistant.automation.video.motion.VideoSourceInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs

data class AnalyzedVideoBundleResult(
    val sourceInfo: VideoSourceInfo,
    val extractedAudioWavPath: String?,
    val recommendedAspectRatio: VideoAspectRatio
)

/**
 * Analyzes an imported source video for Video-to-Video production:
 * - Copies video locally for reliable non-destructive rendering
 * - Measures real duration, dimensions, rotation, FPS, and audio presence
 * - Extracts keyframes & dominant palette colors
 * - Detects major visual scene cut timestamps via frame luminance histograms
 * - Optionally extracts original audio track to 44.1kHz WAV for mixing/preservation
 */
class VideoSourceAnalyzer(private val context: Context) {

    suspend fun importAndAnalyzeVideo(
        uri: Uri,
        displayName: String,
        sourceDir: File,
        extractAudio: Boolean = true
    ): Result<AnalyzedVideoBundleResult> = withContext(Dispatchers.IO) {
        runCatching {
            if (!sourceDir.exists()) sourceDir.mkdirs()
            val localVideo = File(sourceDir, "source_video.mp4")
            val inp = context.contentResolver.openInputStream(uri)
                ?: throw IllegalStateException("Cannot open selected video URI.")
            inp.use { stream ->
                FileOutputStream(localVideo).use { out -> stream.copyTo(out) }
            }
            if (!localVideo.exists() || localVideo.length() < 512L) {
                throw IllegalStateException("Imported source video is empty or unreadable.")
            }

            val retriever = MediaMetadataRetriever()
            var durationMs = 0L
            var rawW = 1280
            var rawH = 720
            var rotationDeg = 0
            var hasAudio = false

            val keyframeDir = File(sourceDir, "keyframes").apply { mkdirs() }
            val thumbPaths = mutableListOf<String>()
            val paletteHexes = linkedSetOf<String>()
            val cutTimestamps = mutableListOf<Long>()

            try {
                retriever.setDataSource(localVideo.absolutePath)
                durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 6000L
                rawW = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 1280
                rawH = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 720
                rotationDeg = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                hasAudio = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes"

                val sampleCount = (durationMs / 4000L).toInt().coerceIn(4, 10)
                var prevLuma = -1f
                for (i in 0 until sampleCount) {
                    val tUs = ((i.toFloat() / sampleCount.toFloat()) * durationMs * 1000f).toLong().coerceAtLeast(0L)
                    val frame = retriever.getFrameAtTime(tUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: continue
                    val thumbFile = File(keyframeDir, "kf_%02d.jpg".format(i))
                    FileOutputStream(thumbFile).use { fos ->
                        frame.compress(Bitmap.CompressFormat.JPEG, 82, fos)
                    }
                    thumbPaths.add(thumbFile.absolutePath)
                    val (avgHex, luma) = inspectFrameColorAndLuma(frame)
                    paletteHexes.add(avgHex)
                    if (prevLuma >= 0f && abs(luma - prevLuma) > 22f && tUs > 900_000L) {
                        cutTimestamps.add(tUs / 1000L)
                    }
                    prevLuma = luma
                    frame.recycle()
                }
            } finally {
                runCatching { retriever.release() }
            }

            val fpsEstimate = readFpsFromExtractor(localVideo)
            val orientedW = if (rotationDeg == 90 || rotationDeg == 270) rawH else rawW
            val orientedH = if (rotationDeg == 90 || rotationDeg == 270) rawW else rawH
            val aspectRatio = inferAspectRatio(orientedW, orientedH)

            var audioWavPath: String? = null
            if (extractAudio && hasAudio) {
                val wavOut = File(sourceDir, "source_video_audio.wav")
                if (AudioImportDecoder.decodeCompressedToWav(localVideo, wavOut) && wavOut.exists() && wavOut.length() > 128L) {
                    audioWavPath = wavOut.absolutePath
                }
            }

            val info = VideoSourceInfo(
                sourcePath = localVideo.absolutePath,
                displayName = displayName.ifBlank { localVideo.name },
                durationMs = durationMs.coerceAtLeast(1500L),
                width = orientedW,
                height = orientedH,
                rotationDeg = rotationDeg,
                fpsEstimate = fpsEstimate,
                hasAudioTrack = hasAudio,
                sceneCutTimestampsMs = cutTimestamps,
                dominantColorsHex = paletteHexes.toList().ifEmpty { listOf("#00F0FF", "#7928CA") },
                keyframeThumbnailPaths = thumbPaths,
                detectedStyleLabel = if (cutTimestamps.size >= 3) "Fast-Cut Footage" else "Smooth Cinematic Footage"
            )

            AnalyzedVideoBundleResult(
                sourceInfo = info,
                extractedAudioWavPath = audioWavPath,
                recommendedAspectRatio = aspectRatio
            )
        }
    }

    private fun readFpsFromExtractor(videoFile: File): Float {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(videoFile.absolutePath)
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                if (fmt.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true &&
                    fmt.containsKey(MediaFormat.KEY_FRAME_RATE)
                ) {
                    return fmt.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat().coerceIn(15f, 120f)
                }
            }
            30f
        } catch (_: Exception) {
            30f
        } finally {
            runCatching { extractor.release() }
        }
    }

    private fun inferAspectRatio(w: Int, h: Int): VideoAspectRatio {
        val r = w.toFloat() / h.coerceAtLeast(1).toFloat()
        return when {
            r < 0.85f -> VideoAspectRatio.RATIO_9_16
            r in 0.85f..1.18f -> VideoAspectRatio.RATIO_1_1
            else -> VideoAspectRatio.RATIO_16_9
        }
    }

    private fun inspectFrameColorAndLuma(bmp: Bitmap): Pair<String, Float> {
        val w = bmp.width
        val h = bmp.height
        if (w <= 0 || h <= 0) return "#00F0FF" to 128f
        var sumR = 0L
        var sumG = 0L
        var sumB = 0L
        var count = 0
        val stepX = (w / 10).coerceAtLeast(1)
        val stepY = (h / 10).coerceAtLeast(1)
        var y = 0
        while (y < h) {
            var x = 0
            while (x < w) {
                val px = bmp.getPixel(x, y)
                sumR += (px shr 16) and 0xFF
                sumG += (px shr 8) and 0xFF
                sumB += px and 0xFF
                count++
                x += stepX
            }
            y += stepY
        }
        if (count == 0) return "#00F0FF" to 128f
        val r = (sumR / count).toInt().coerceIn(0, 255)
        val g = (sumG / count).toInt().coerceIn(0, 255)
        val b = (sumB / count).toInt().coerceIn(0, 255)
        val luma = 0.299f * r + 0.587f * g + 0.114f * b
        return String.format("#%02X%02X%02X", r, g, b) to luma
    }
}
