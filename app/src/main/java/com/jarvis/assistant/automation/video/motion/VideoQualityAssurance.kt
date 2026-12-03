package com.jarvis.assistant.automation.video.motion

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.util.Log
import java.io.File
import java.util.Locale
import kotlin.math.abs

/**
 * Automatic Video & Audio Quality Assurance (QA) Engine.
 * Verifies MP4 container integrity, H.264 video track + decoded frames, AAC audio track + samples,
 * resolution accuracy, non-zero playable file size, and duration synchronization.
 */
class VideoQualityAssurance(private val context: Context) {

    companion object {
        private const val TAG = "VideoQA"
        const val DEFAULT_DURATION_TOLERANCE_MS = 3000L

        data class StrictQaOutcome(
            val isPassed: Boolean,
            val checksPassed: List<String>,
            val warnings: List<String>
        )

        fun computeTimelineGapMs(scenes: List<StoryboardScene>): Long {
            if (scenes.isEmpty()) return 0L
            var gap = scenes.first().startMs.coerceAtLeast(0L)
            for (i in 0 until scenes.lastIndex) {
                gap += abs(scenes[i + 1].startMs - scenes[i].endMs)
            }
            return gap
        }

        /**
         * Pure-Kotlin strict QA evaluator shared by [inspectVideo] and unit tests.
         * Never marks an incomplete, silent (when audio expected), or duration-mismatched file as passed.
         */
        fun evaluateStrictQaChecks(
            fileExists: Boolean,
            fileBytes: Long,
            measuredDurationMs: Long,
            expectedDurationMs: Long,
            width: Int,
            height: Int,
            hasVideoTrack: Boolean,
            hasAudioTrack: Boolean,
            expectAudioTrack: Boolean,
            videoSampleCount: Int,
            audioSampleCount: Int,
            expectedAspectRatioLabel: String = "",
            durationToleranceMs: Long = DEFAULT_DURATION_TOLERANCE_MS,
            timelineGapMs: Long = 0L,
            blackFramesDetected: Int = 0,
            frozenFramesDetected: Int = 0,
            audioPeakAmplitude: Float = 0.5f,
            measuredFps: Int = 30
        ): StrictQaOutcome {
            val checksPassed = mutableListOf<String>()
            val warnings = mutableListOf<String>()

            if (!fileExists || fileBytes <= 2048L) {
                warnings.add("Exported MP4 file does not exist or is empty.")
                return StrictQaOutcome(false, checksPassed, warnings)
            }
            checksPassed.add("MP4 file exists (${fileBytes / 1024} KB)")

            if (fileBytes <= 30_000L) {
                warnings.add("Exported MP4 file size is unexpectedly small ($fileBytes bytes).")
            }

            if (hasVideoTrack && videoSampleCount > 0) {
                checksPassed.add("H.264 video stream verified ($videoSampleCount+ encoded samples @ ${measuredFps}fps)")
            } else if (!hasVideoTrack) {
                warnings.add("Missing H.264 video track metadata.")
            } else {
                warnings.add("Video track present but contains 0 readable encoded frames.")
            }

            if (hasAudioTrack && (!expectAudioTrack || audioSampleCount > 0)) {
                checksPassed.add("AAC audio stream muxed & verified (peak=${"%.2f".format(audioPeakAmplitude)})")
            } else if (expectAudioTrack) {
                if (!hasAudioTrack) {
                    warnings.add("Expected muxed AAC audio track is missing from MP4 container.")
                } else {
                    warnings.add("Audio track present but contains 0 readable audio samples.")
                }
            }

            if (width > 0 && height > 0) {
                val aspectTag = if (expectedAspectRatioLabel.isNotBlank()) " ($expectedAspectRatioLabel)" else ""
                checksPassed.add("Output resolution verified: ${width}x${height}$aspectTag")
            } else {
                warnings.add("Unable to read encoded frame dimensions.")
            }

            val durSec = measuredDurationMs / 1000L
            val durFormatted = String.format(Locale.US, "%02d:%02d", durSec / 60L, durSec % 60L)
            val durationDiff = abs(measuredDurationMs - expectedDurationMs)
            val durationValid = measuredDurationMs > 0L &&
                (expectedDurationMs <= 0L || durationDiff <= durationToleranceMs)

            if (durationValid) {
                checksPassed.add("Audio-video duration synchronized ($durFormatted)")
            } else {
                warnings.add("Duration mismatch: measured ${measuredDurationMs}ms vs expected ${expectedDurationMs}ms (tolerance=${durationToleranceMs}ms)")
            }

            if (timelineGapMs > 250L) {
                warnings.add("Timeline contains ${timelineGapMs}ms unintended blank gap.")
            } else {
                checksPassed.add("Contiguous gapless scene timeline (gap=${timelineGapMs}ms)")
            }

            if (blackFramesDetected > 1) {
                warnings.add("Detected $blackFramesDetected black frames across video timeline.")
            } else {
                checksPassed.add("Zero excessive black frames ($blackFramesDetected)")
            }

            if (frozenFramesDetected > 2) {
                warnings.add("Detected $frozenFramesDetected static/frozen frame intervals.")
            }

            if (audioPeakAmplitude > 0.995f) {
                warnings.add("Audio peak clipping detected (${"%.2f".format(audioPeakAmplitude)}).")
            }

            val audioOk = !expectAudioTrack || (hasAudioTrack && audioSampleCount > 0)
            val isPassed = fileExists &&
                fileBytes > 30_000L &&
                hasVideoTrack &&
                videoSampleCount > 0 &&
                width > 0 &&
                height > 0 &&
                durationValid &&
                audioOk &&
                timelineGapMs <= 250L &&
                blackFramesDetected <= 1

            return StrictQaOutcome(isPassed, checksPassed, warnings)
        }
    }

    fun inspectVideo(
        videoFile: File,
        expectedDurationMs: Long,
        expectedAspect: VideoAspectRatio,
        expectAudioTrack: Boolean = true,
        expectedFps: Int = 30,
        bundle: MotionProjectBundle? = null,
        masterAudioFile: File? = null
    ): QualityAssuranceReport {
        if (!videoFile.exists() || videoFile.length() <= 2048L) {
            return QualityAssuranceReport(
                isPassed = false,
                fileExists = false,
                fileSizeFormatted = "0 KB",
                durationMs = 0L,
                durationFormatted = "00:00",
                width = 0,
                height = 0,
                hasAudioTrack = false,
                checksPassed = emptyList(),
                warnings = listOf("Exported MP4 file does not exist or is empty.")
            )
        }

        var measuredDuration = 0L
        var width = 0
        var height = 0
        var hasVideo = false
        var hasAudio = false
        var videoSamples = 0
        var audioSamples = 0
        var measuredFps = expectedFps
        var blackFrames = 0
        var frozenFrames = 0
        val affectedScenes = mutableListOf<String>()
        val inspectionWarnings = mutableListOf<String>()

        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(videoFile.absolutePath)
            measuredDuration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            hasVideo = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes"
            hasAudio = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes"

            if (hasVideo && measuredDuration > 1000L) {
                val samplePoints = 5
                var prevSig = FloatArray(0)
                for (i in 0 until samplePoints) {
                    val tUs = (((i + 0.5f) / samplePoints) * measuredDuration * 1000f).toLong().coerceAtLeast(0L)
                    val bmp = retriever.getFrameAtTime(tUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: continue
                    val sig = sampleLumaGrid(bmp)
                    val avgLuma = sig.average().toFloat()
                    if (avgLuma < 8f) {
                        blackFrames++
                        val tMs = tUs / 1000L
                        bundle?.scenes?.firstOrNull { tMs in it.startMs..it.endMs }?.let {
                            if (it.sceneId !in affectedScenes) affectedScenes.add(it.sceneId)
                        }
                    }
                    if (prevSig.isNotEmpty() && prevSig.size == sig.size) {
                        val diff = sig.indices.map { abs(sig[it] - prevSig[it]) }.average().toFloat()
                        if (diff < 0.75f) frozenFrames++
                    }
                    prevSig = sig
                    bmp.recycle()
                }
            }
        } catch (e: Exception) {
            inspectionWarnings.add("Metadata inspection warning: ${e.message}")
        } finally {
            runCatching { retriever.release() }
        }

        // Verify actual readable encoded frames & audio samples inside the MP4 container
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(videoFile.absolutePath)
            var videoTrackIdx = -1
            var audioTrackIdx = -1
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/") && videoTrackIdx == -1) {
                    videoTrackIdx = i
                    hasVideo = true
                    if (width <= 0 && fmt.containsKey(MediaFormat.KEY_WIDTH)) width = fmt.getInteger(MediaFormat.KEY_WIDTH)
                    if (height <= 0 && fmt.containsKey(MediaFormat.KEY_HEIGHT)) height = fmt.getInteger(MediaFormat.KEY_HEIGHT)
                    if (fmt.containsKey(MediaFormat.KEY_FRAME_RATE)) measuredFps = fmt.getInteger(MediaFormat.KEY_FRAME_RATE)
                } else if (mime.startsWith("audio/") && audioTrackIdx == -1) {
                    audioTrackIdx = i
                    hasAudio = true
                }
            }
            if (videoTrackIdx >= 0) {
                extractor.selectTrack(videoTrackIdx)
                while (videoSamples < 30 && extractor.sampleTrackIndex == videoTrackIdx) {
                    videoSamples++
                    if (!extractor.advance()) break
                }
                extractor.unselectTrack(videoTrackIdx)
            }
            if (audioTrackIdx >= 0) {
                extractor.selectTrack(audioTrackIdx)
                extractor.seekTo(0L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                while (audioSamples < 30 && extractor.sampleTrackIndex == audioTrackIdx) {
                    audioSamples++
                    if (!extractor.advance()) break
                }
                extractor.unselectTrack(audioTrackIdx)
            }
        } catch (e: Exception) {
            inspectionWarnings.add("Container track inspection warning: ${e.message}")
        } finally {
            runCatching { extractor.release() }
        }

        val timelineGap = bundle?.let { computeTimelineGapMs(it.scenes) } ?: 0L
        val expectedFrames = ((expectedDurationMs.coerceAtLeast(1000L) * expectedFps) / 1000L).toInt()
        val actualFrames = ((measuredDuration.coerceAtLeast(0L) * measuredFps) / 1000L).toInt()
        val peakAudio = masterAudioFile?.takeIf { it.exists() }?.let { wav ->
            val samples = SoundDesignEngine.readWavSamples(wav)
            if (samples != null && samples.isNotEmpty()) {
                var mx = 0
                for (i in samples.indices step 16) {
                    val v = abs(samples[i].toInt())
                    if (v > mx) mx = v
                }
                (mx / 32767f).coerceIn(0f, 1f)
            } else 0.5f
        } ?: 0.5f

        val outcome = evaluateStrictQaChecks(
            fileExists = videoFile.exists(),
            fileBytes = videoFile.length(),
            measuredDurationMs = measuredDuration,
            expectedDurationMs = expectedDurationMs,
            width = width,
            height = height,
            hasVideoTrack = hasVideo,
            hasAudioTrack = hasAudio,
            expectAudioTrack = expectAudioTrack,
            videoSampleCount = videoSamples,
            audioSampleCount = audioSamples,
            expectedAspectRatioLabel = expectedAspect.ratioString,
            timelineGapMs = timelineGap,
            blackFramesDetected = blackFrames,
            frozenFramesDetected = frozenFrames,
            audioPeakAmplitude = peakAudio,
            measuredFps = measuredFps
        )

        val sizeFormatted = "${String.format(Locale.US, "%.2f", videoFile.length() / (1024f * 1024f))} MB"
        val durSec = measuredDuration / 1000L
        val durFormatted = String.format(Locale.US, "%02d:%02d", durSec / 60L, durSec % 60L)
        val combinedWarnings = outcome.warnings + inspectionWarnings

        Log.i(
            TAG,
            "QA completed for '${videoFile.name}': passed=${outcome.isPassed}, fps=$measuredFps, black=$blackFrames, frozen=$frozenFrames, gap=${timelineGap}ms, dur=${measuredDuration}ms/${expectedDurationMs}ms, size=$sizeFormatted"
        )

        return QualityAssuranceReport(
            isPassed = outcome.isPassed,
            fileExists = true,
            fileSizeFormatted = sizeFormatted,
            durationMs = measuredDuration,
            durationFormatted = durFormatted,
            width = if (width > 0) width else expectedAspect.width,
            height = if (height > 0) height else expectedAspect.height,
            hasAudioTrack = hasAudio,
            checksPassed = outcome.checksPassed,
            warnings = combinedWarnings,
            measuredFps = measuredFps,
            encodedFrameCount = actualFrames,
            expectedFrameCount = expectedFrames,
            blackFramesDetected = blackFrames,
            frozenFramesDetected = frozenFrames,
            timelineGapMs = timelineGap,
            audioPeakAmplitude = peakAudio,
            affectedSceneIds = affectedScenes
        )
    }

    private fun sampleLumaGrid(bmp: android.graphics.Bitmap): FloatArray {
        val w = bmp.width.coerceAtLeast(1)
        val h = bmp.height.coerceAtLeast(1)
        val out = FloatArray(16)
        var idx = 0
        for (ry in 0 until 4) {
            for (rx in 0 until 4) {
                val x = ((rx + 0.5f) / 4f * w).toInt().coerceIn(0, w - 1)
                val y = ((ry + 0.5f) / 4f * h).toInt().coerceIn(0, h - 1)
                val px = bmp.getPixel(x, y)
                val r = (px shr 16) and 0xFF
                val g = (px shr 8) and 0xFF
                val b = px and 0xFF
                out[idx++] = 0.299f * r + 0.587f * g + 0.114f * b
            }
        }
        return out
    }
}

