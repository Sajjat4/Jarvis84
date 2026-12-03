package com.jarvis.assistant.diagnostics

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

data class VoiceTurnAudioClip(
    val entryId: String,
    val turnSessionId: String,
    val audioFilePath: String,
    val durationSec: Float,
    val sampleRateHz: Int = 16000,
    val recordedAtMs: Long = System.currentTimeMillis()
) {
    val durationMs: Long get() = (durationSec * 1000f).toLong().coerceAtLeast(0L)
}

/**
 * Stores 16 kHz mono PCM16 user voice turns as playable WAV files inside private app storage
 * with automatic age-based pruning (3-day or 7-day retention, defaulting to 7 days).
 */
object VoiceTurnAudioStore {
    private const val TAG = "VoiceTurnAudioStore"
    private const val DIR_NAME = "jarvis_voice_turns"
    const val SAMPLE_RATE_HZ = 16000
    const val DEFAULT_RETENTION_DAYS = 7
    const val MIN_VALID_PCM_BYTES = 1600 // 50ms @ 16kHz 16-bit mono
    private const val ONE_DAY_MS = 86_400_000L

    fun normalizeRetentionDays(days: Int): Int = if (days <= 3) 3 else 7

    fun getVoiceClipsDir(context: Context): File =
        File(context.filesDir, DIR_NAME).apply { if (!exists()) mkdirs() }

    /**
     * Writes raw 16kHz mono PCM16 audio into a standard 44-byte RIFF/WAVE file and returns clip metadata.
     */
    fun saveTurnPcmAsWav(
        context: Context,
        pcmBytes: ByteArray,
        turnSessionId: String = "",
        recordedAtMs: Long = System.currentTimeMillis(),
        retentionDays: Int = DEFAULT_RETENTION_DAYS,
        sampleRateHz: Int = SAMPLE_RATE_HZ
    ): VoiceTurnAudioClip? {
        if (pcmBytes.size < MIN_VALID_PCM_BYTES) return null
        return try {
            val dir = getVoiceClipsDir(context)
            val entryId = "vclip_${recordedAtMs}_${UUID.randomUUID().toString().take(6)}"
            val outFile = File(dir, "$entryId.wav")
            writeWavFile(outFile, pcmBytes, sampleRateHz)
            val bytesPerSec = (sampleRateHz * 2).toFloat().coerceAtLeast(1f)
            val durationSec = pcmBytes.size.toFloat() / bytesPerSec
            pruneExpiredClips(context, retentionDays, nowMs = recordedAtMs)
            VoiceTurnAudioClip(
                entryId = entryId,
                turnSessionId = turnSessionId,
                audioFilePath = outFile.absolutePath,
                durationSec = durationSec,
                sampleRateHz = sampleRateHz,
                recordedAtMs = recordedAtMs
            )
        } catch (e: Exception) {
            Log.w(TAG, "Failed saving WAV turn clip: ${e.message}")
            null
        }
    }

    /**
     * Pure-JVM WAV encoder usable directly in storage and unit tests.
     */
    fun writeWavFile(outFile: File, pcmBytes: ByteArray, sampleRateHz: Int = SAMPLE_RATE_HZ) {
        outFile.parentFile?.let { if (!it.exists()) it.mkdirs() }
        val totalDataLen = pcmBytes.size + 36
        val byteRate = sampleRateHz * 2 // 1 channel * 16-bit / 8
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(totalDataLen)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16) // PCM subchunk size
            putShort(1.toShort()) // AudioFormat = PCM
            putShort(1.toShort()) // NumChannels = 1
            putInt(sampleRateHz)
            putInt(byteRate)
            putShort(2.toShort()) // BlockAlign = 2
            putShort(16.toShort()) // BitsPerSample = 16
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(pcmBytes.size)
        }.array()

        FileOutputStream(outFile).use { fos ->
            fos.write(header)
            fos.write(pcmBytes)
            fos.flush()
        }
    }

    fun pruneExpiredClips(
        context: Context,
        retentionDays: Int = DEFAULT_RETENTION_DAYS,
        nowMs: Long = System.currentTimeMillis()
    ): Int {
        return pruneDirectory(getVoiceClipsDir(context), retentionDays, nowMs)
    }

    fun pruneDirectory(
        dir: File,
        retentionDays: Int = DEFAULT_RETENTION_DAYS,
        nowMs: Long = System.currentTimeMillis()
    ): Int {
        if (!dir.exists() || !dir.isDirectory) return 0
        val normalizedDays = normalizeRetentionDays(retentionDays)
        val cutoffMs = nowMs - (normalizedDays * ONE_DAY_MS)
        var deleted = 0
        val files = dir.listFiles() ?: return 0
        for (file in files) {
            if (!file.isFile) continue
            val tsFromName = parseTimestampFromFilename(file.name)
            val effectiveTs = tsFromName ?: file.lastModified()
            if (effectiveTs < cutoffMs) {
                if (runCatching { file.delete() }.getOrDefault(false)) {
                    deleted++
                }
            }
        }
        return deleted
    }

    fun clearAll(context: Context) {
        val dir = File(context.filesDir, DIR_NAME)
        if (!dir.exists()) return
        dir.listFiles()?.forEach { f -> runCatching { f.delete() } }
    }

    fun formatDurationLabel(durationMs: Long): String {
        val totalSec = (durationMs / 1000.0)
        return if (totalSec < 60.0) {
            String.format(java.util.Locale.US, "%.1fs", totalSec.coerceAtLeast(0.1))
        } else {
            val mins = (totalSec / 60).toInt()
            val secs = (totalSec % 60).toInt()
            String.format(java.util.Locale.US, "%d:%02ds", mins, secs)
        }
    }

    private fun parseTimestampFromFilename(name: String): Long? {
        if (!name.startsWith("vclip_")) return null
        val rest = name.removePrefix("vclip_")
        val idx = rest.indexOf('_')
        if (idx <= 0) return null
        return rest.substring(0, idx).toLongOrNull()
    }
}
