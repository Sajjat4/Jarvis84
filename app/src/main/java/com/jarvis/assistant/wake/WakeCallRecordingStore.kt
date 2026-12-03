package com.jarvis.assistant.wake

import android.content.Context
import android.util.Log
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.UUID

enum class WakeCallOutcome(val label: String) {
    ACCEPTED("WOKE UP"),
    REJECTED("REJECTED"),
    NO_PHRASE("UNRECOGNIZED"),
    MIC_SILENCED("MIC SILENCED"),
    SYSTEM_ASSIST("ASSIST CALL"),
    ENGINE_ERROR("MODEL / MIC ERROR")
}

data class WakeCallCaptureRecord(
    val id: String,
    val timestampMs: Long,
    val audioFileName: String,
    val durationMs: Long,
    val recognizedText: String,
    val outcome: String,
    val reasonCode: String,
    val reasonDetail: String,
    val confidence: Double,
    val rawRms: Float,
    val boostedRms: Float,
    val peakNormalized: Float,
    val noiseFloor: Float,
    val gateThreshold: Float,
    val avgPreampGain: Float,
    val sensitivity: String,
    val modelId: String,
    val modelTitle: String,
    val isModelLoaded: Boolean,
    val isDefaultAssistant: Boolean,
    val isVoiceInteractionActive: Boolean,
    val isAppClosed: Boolean,
    val isWakeWordEnabled: Boolean,
    val isScreenOff: Boolean,
    val audioRoute: String,
    val sourceType: String,
    val fileSizeBytes: Long
) {
    fun outcomeEnum(): WakeCallOutcome =
        WakeCallOutcome.entries.firstOrNull { it.name == outcome } ?: WakeCallOutcome.NO_PHRASE

    fun isPlayable(): Boolean = audioFileName.isNotBlank() && fileSizeBytes > WavFileCodec.WAV_HEADER_BYTES
}

data class WakeCallCaptureSummary(
    val totalCount: Int = 0,
    val acceptedCount: Int = 0,
    val rejectedOrMissedCount: Int = 0,
    val silencedOrErrorCount: Int = 0,
    val totalStorageBytes: Long = 0L
)

/**
 * Pure Kotlin policy deciding whether a background wake-word call / speech burst should be saved.
 */
object WakeCallCapturePolicy {
    fun shouldCapture(
        saveEnabled: Boolean,
        onlyWhenClosedAndDefaultAssistant: Boolean,
        isAppForeground: Boolean,
        isDefaultAssistant: Boolean,
        isVoiceInteractionActive: Boolean,
        isWakeWordEnabled: Boolean
    ): Boolean {
        if (!saveEnabled || !isWakeWordEnabled) return false
        if (!onlyWhenClosedAndDefaultAssistant) return true
        val appClosed = !isAppForeground
        val assistantActive = isDefaultAssistant || isVoiceInteractionActive
        return appClosed && assistantActive
    }
}

/**
 * Minimal, dependency-free 16kHz Mono PCM16 RIFF/WAVE encoder/reader.
 */
object WavFileCodec {
    const val WAV_HEADER_BYTES = 44
    const val DEFAULT_SAMPLE_RATE = 16000

    fun buildWavHeader(
        pcmDataLength: Int,
        sampleRate: Int = DEFAULT_SAMPLE_RATE,
        channels: Int = 1,
        bitsPerSample: Int = 16
    ): ByteArray {
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val blockAlign = (channels * bitsPerSample / 8).toShort()
        val totalDataLen = pcmDataLength + 36
        return ByteBuffer.allocate(WAV_HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN).apply {
            put('R'.code.toByte())
            put('I'.code.toByte())
            put('F'.code.toByte())
            put('F'.code.toByte())
            putInt(totalDataLen)
            put('W'.code.toByte())
            put('A'.code.toByte())
            put('V'.code.toByte())
            put('E'.code.toByte())
            put('f'.code.toByte())
            put('m'.code.toByte())
            put('t'.code.toByte())
            put(' '.code.toByte())
            putInt(16) // PCM chunk size
            putShort(1.toShort()) // AudioFormat = PCM
            putShort(channels.toShort())
            putInt(sampleRate)
            putInt(byteRate)
            putShort(blockAlign)
            putShort(bitsPerSample.toShort())
            put('d'.code.toByte())
            put('a'.code.toByte())
            put('t'.code.toByte())
            put('a'.code.toByte())
            putInt(pcmDataLength)
        }.array()
    }

    fun writePcm16MonoWav(
        targetFile: File,
        pcmBytes: ByteArray,
        sampleRate: Int = DEFAULT_SAMPLE_RATE
    ) {
        targetFile.parentFile?.mkdirs()
        val tmpFile = File(targetFile.parentFile, "${targetFile.name}.tmp")
        val header = buildWavHeader(pcmBytes.size, sampleRate = sampleRate)
        FileOutputStream(tmpFile).use { out ->
            out.write(header)
            if (pcmBytes.isNotEmpty()) {
                out.write(pcmBytes)
            }
            out.fd.sync()
        }
        if (targetFile.exists()) targetFile.delete()
        if (!tmpFile.renameTo(targetFile)) {
            tmpFile.copyTo(targetFile, overwrite = true)
            tmpFile.delete()
        }
    }

    fun readPcm16Payload(wavFile: File): ByteArray {
        if (!wavFile.exists() || wavFile.length() <= WAV_HEADER_BYTES) return ByteArray(0)
        val all = wavFile.readBytes()
        if (all.size <= WAV_HEADER_BYTES) return ByteArray(0)
        return all.copyOfRange(WAV_HEADER_BYTES, all.size)
    }
}

/**
 * Persistent on-device store for standby wake-word call audio recordings and offline Vosk diagnostic
 * metadata, stored privately inside `filesDir/wake_call_captures/`.
 */
object WakeCallRecordingStore {
    private const val TAG = "WakeCallRecordingStore"
    private const val CAPTURE_DIR_NAME = "wake_call_captures"
    private const val INDEX_FILE_NAME = "recordings_index.json"
    const val MAX_RECORDINGS = 40

    private val lock = Any()
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gson get() = com.jarvis.assistant.util.GsonProvider.shared

    @Volatile
    private var initialized = false

    private val _recordsFlow = MutableStateFlow<List<WakeCallCaptureRecord>>(emptyList())
    val recordsFlow: StateFlow<List<WakeCallCaptureRecord>> = _recordsFlow.asStateFlow()

    private val _summaryFlow = MutableStateFlow(WakeCallCaptureSummary())
    val summaryFlow: StateFlow<WakeCallCaptureSummary> = _summaryFlow.asStateFlow()

    fun getCaptureDirectory(context: Context): File =
        File(context.applicationContext.filesDir, CAPTURE_DIR_NAME)

    fun initialize(context: Context) {
        val appCtx = context.applicationContext
        if (initialized) return
        synchronized(lock) {
            if (initialized) return
            val dir = getCaptureDirectory(appCtx)
            if (!dir.exists()) dir.mkdirs()
            val loaded = loadIndexFromDisk(dir).filter { rec ->
                rec.audioFileName.isBlank() || File(dir, rec.audioFileName).exists()
            }
            updateStateLocked(dir, loaded)
            initialized = true
        }
        val retentionDays = (appCtx as? com.jarvis.assistant.JarvisApp)?.preferences?.wakeRecordingRetentionDays ?: 7
        pruneOlderThanDays(appCtx, retentionDays)
    }

    fun recordCaptureAsync(
        context: Context,
        pcmBytes: ByteArray,
        durationMs: Long,
        recognizedText: String,
        outcome: WakeCallOutcome,
        reasonCode: String,
        reasonDetail: String,
        confidence: Double,
        rawRms: Float,
        boostedRms: Float,
        peakNormalized: Float,
        noiseFloor: Float,
        gateThreshold: Float,
        avgPreampGain: Float,
        sensitivity: String,
        modelId: String,
        modelTitle: String,
        isModelLoaded: Boolean,
        isDefaultAssistant: Boolean,
        isVoiceInteractionActive: Boolean,
        isAppClosed: Boolean,
        isWakeWordEnabled: Boolean,
        isScreenOff: Boolean,
        audioRoute: String,
        sourceType: String = "WAKE_STANDBY",
        timestampMs: Long = System.currentTimeMillis()
    ) {
        val appCtx = context.applicationContext
        val copyPcm = pcmBytes.copyOf()
        ioScope.launch {
            recordCaptureSync(
                context = appCtx,
                pcmBytes = copyPcm,
                durationMs = durationMs,
                recognizedText = recognizedText,
                outcome = outcome,
                reasonCode = reasonCode,
                reasonDetail = reasonDetail,
                confidence = confidence,
                rawRms = rawRms,
                boostedRms = boostedRms,
                peakNormalized = peakNormalized,
                noiseFloor = noiseFloor,
                gateThreshold = gateThreshold,
                avgPreampGain = avgPreampGain,
                sensitivity = sensitivity,
                modelId = modelId,
                modelTitle = modelTitle,
                isModelLoaded = isModelLoaded,
                isDefaultAssistant = isDefaultAssistant,
                isVoiceInteractionActive = isVoiceInteractionActive,
                isAppClosed = isAppClosed,
                isWakeWordEnabled = isWakeWordEnabled,
                isScreenOff = isScreenOff,
                audioRoute = audioRoute,
                sourceType = sourceType,
                timestampMs = timestampMs
            )
        }
    }

    fun recordCaptureSync(
        context: Context,
        pcmBytes: ByteArray,
        durationMs: Long,
        recognizedText: String,
        outcome: WakeCallOutcome,
        reasonCode: String,
        reasonDetail: String,
        confidence: Double,
        rawRms: Float,
        boostedRms: Float,
        peakNormalized: Float,
        noiseFloor: Float,
        gateThreshold: Float,
        avgPreampGain: Float,
        sensitivity: String,
        modelId: String,
        modelTitle: String,
        isModelLoaded: Boolean,
        isDefaultAssistant: Boolean,
        isVoiceInteractionActive: Boolean,
        isAppClosed: Boolean,
        isWakeWordEnabled: Boolean,
        isScreenOff: Boolean,
        audioRoute: String,
        sourceType: String = "WAKE_STANDBY",
        timestampMs: Long = System.currentTimeMillis()
    ): WakeCallCaptureRecord? {
        val appCtx = context.applicationContext
        initialize(appCtx)
        val dir = getCaptureDirectory(appCtx)
        if (!dir.exists()) dir.mkdirs()

        val id = "wcall_${timestampMs}_${UUID.randomUUID().toString().take(6)}"
        val fileName = if (pcmBytes.isNotEmpty()) "$id.wav" else ""
        var savedBytes = 0L
        if (fileName.isNotEmpty()) {
            try {
                val wavFile = File(dir, fileName)
                WavFileCodec.writePcm16MonoWav(wavFile, pcmBytes, WavFileCodec.DEFAULT_SAMPLE_RATE)
                savedBytes = wavFile.length()
            } catch (t: Throwable) {
                Log.w(TAG, "Failed writing WAV capture: ${t.message}")
            }
        }

        val computedDuration = if (durationMs > 0L) {
            durationMs
        } else if (pcmBytes.isNotEmpty()) {
            ((pcmBytes.size / 2L) * 1000L) / WavFileCodec.DEFAULT_SAMPLE_RATE
        } else {
            0L
        }

        val record = WakeCallCaptureRecord(
            id = id,
            timestampMs = timestampMs,
            audioFileName = if (savedBytes > WavFileCodec.WAV_HEADER_BYTES) fileName else "",
            durationMs = computedDuration,
            recognizedText = recognizedText.trim(),
            outcome = outcome.name,
            reasonCode = reasonCode,
            reasonDetail = reasonDetail,
            confidence = confidence,
            rawRms = rawRms,
            boostedRms = boostedRms,
            peakNormalized = peakNormalized,
            noiseFloor = noiseFloor,
            gateThreshold = gateThreshold,
            avgPreampGain = avgPreampGain,
            sensitivity = sensitivity,
            modelId = modelId,
            modelTitle = modelTitle,
            isModelLoaded = isModelLoaded,
            isDefaultAssistant = isDefaultAssistant,
            isVoiceInteractionActive = isVoiceInteractionActive,
            isAppClosed = isAppClosed,
            isWakeWordEnabled = isWakeWordEnabled,
            isScreenOff = isScreenOff,
            audioRoute = audioRoute,
            sourceType = sourceType,
            fileSizeBytes = savedBytes
        )

        synchronized(lock) {
            val current = _recordsFlow.value.toMutableList()
            current.add(0, record)
            while (current.size > MAX_RECORDINGS) {
                val removed = current.removeAt(current.lastIndex)
                if (removed.audioFileName.isNotBlank()) {
                    runCatching { File(dir, removed.audioFileName).delete() }
                }
            }
            persistIndexToDisk(dir, current)
            updateStateLocked(dir, current)
        }
        return record
    }

    fun resolveAudioFile(context: Context, record: WakeCallCaptureRecord): File? {
        if (record.audioFileName.isBlank()) return null
        val file = File(getCaptureDirectory(context), record.audioFileName)
        return file.takeIf { it.exists() && it.length() > WavFileCodec.WAV_HEADER_BYTES }
    }

    fun deleteRecord(context: Context, recordId: String) {
        val appCtx = context.applicationContext
        initialize(appCtx)
        ioScope.launch {
            synchronized(lock) {
                val dir = getCaptureDirectory(appCtx)
                val target = _recordsFlow.value.firstOrNull { it.id == recordId }
                if (target != null && target.audioFileName.isNotBlank()) {
                    runCatching { File(dir, target.audioFileName).delete() }
                }
                val updated = _recordsFlow.value.filterNot { it.id == recordId }
                persistIndexToDisk(dir, updated)
                updateStateLocked(dir, updated)
            }
        }
    }

    fun clearAll(context: Context) {
        val appCtx = context.applicationContext
        initialize(appCtx)
        ioScope.launch {
            synchronized(lock) {
                val dir = getCaptureDirectory(appCtx)
                dir.listFiles()?.forEach { file ->
                    if (file.name.endsWith(".wav") || file.name.endsWith(".tmp")) {
                        runCatching { file.delete() }
                    }
                }
                persistIndexToDisk(dir, emptyList())
                updateStateLocked(dir, emptyList())
            }
        }
    }

    /**
     * Deletes recordings and WAV files older than [retentionDays] days.
     * Returns the count of removed records.
     */
    fun pruneOlderThanDays(
        context: Context,
        retentionDays: Int,
        nowMs: Long = System.currentTimeMillis()
    ): Int {
        val appCtx = context.applicationContext
        val clampedDays = retentionDays.coerceIn(1, 90)
        val cutoffMs = nowMs - clampedDays.toLong() * 86_400_000L
        var removedCount = 0
        synchronized(lock) {
            val dir = getCaptureDirectory(appCtx)
            if (!dir.exists()) return 0
            val current = if (initialized) {
                _recordsFlow.value
            } else {
                loadIndexFromDisk(dir).also { initialized = true }
            }
            val retained = mutableListOf<WakeCallCaptureRecord>()
            for (record in current) {
                if (record.timestampMs in 1 until cutoffMs) {
                    if (record.audioFileName.isNotBlank()) {
                        runCatching { File(dir, record.audioFileName).delete() }
                    }
                    removedCount++
                } else if (record.audioFileName.isBlank() || File(dir, record.audioFileName).exists()) {
                    retained.add(record)
                }
            }
            if (removedCount > 0 || retained.size != current.size) {
                persistIndexToDisk(dir, retained)
                updateStateLocked(dir, retained)
            } else {
                updateStateLocked(dir, retained)
            }
            // Also sweep any orphaned .wav files older than cutoff
            dir.listFiles()?.forEach { file ->
                if (file.name.endsWith(".wav") &&
                    file.lastModified() in 1L until cutoffMs &&
                    retained.none { it.audioFileName == file.name }
                ) {
                    runCatching { file.delete() }
                }
            }
        }
        return removedCount
    }

    fun buildDiagnosticReason(
        outcome: WakeCallOutcome,
        reasonCode: String,
        recognizedText: String,
        confidence: Double,
        sensitivity: String,
        modelLoaded: Boolean,
        modelTitle: String,
        rawRms: Float
    ): String {
        val confStr = String.format(Locale.US, "%.2f", confidence)
        val rmsStr = String.format(Locale.US, "%.4f", rawRms)
        return when (outcome) {
            WakeCallOutcome.ACCEPTED ->
                "Wake phrase '$recognizedText' matched offline model (conf=$confStr, sens=$sensitivity)."
            WakeCallOutcome.MIC_SILENCED ->
                "Android returned zero/muted PCM frames (rawRms=$rmsStr) — OS blocked background microphone access."
            WakeCallOutcome.SYSTEM_ASSIST ->
                "System Digital Assistant gesture/button invoked while app was closed."
            WakeCallOutcome.ENGINE_ERROR ->
                "Offline wake engine stopped: $reasonCode (modelLoaded=$modelLoaded)."
            WakeCallOutcome.REJECTED -> when (reasonCode) {
                "low_confidence", "avg_confidence_too_low" ->
                    "Heard '$recognizedText' but confidence ($confStr) fell below $sensitivity sensitivity threshold."
                "not_wake_phrase" ->
                    "Offline model transcribed '$recognizedText', which did not match any JARVIS wake phrase."
                "speaker_mismatch" ->
                    "Wake phrase '$recognizedText' heard, but Owner Voice biometrics did not match enrolled voice."
                "missing_speaker_vector" ->
                    "Wake phrase '$recognizedText' heard, but Owner Voice requires a speaker embedding that was missing."
                "missing_word_confidence" ->
                    "Heard '$recognizedText' without word confidence metadata from Vosk."
                "standby_cooldown" ->
                    "Speech ignored during brief post-session standby cooldown."
                "debounced_duplicate" ->
                    "Duplicate wake hypothesis suppressed within debounce window."
                else ->
                    "Rejected ($reasonCode): text='$recognizedText', conf=$confStr."
            }
            WakeCallOutcome.NO_PHRASE -> when {
                !modelLoaded ->
                    "Offline model not loaded (${modelTitle.ifBlank { "missing" }}); audio captured with rawRms=$rmsStr."
                rawRms < 0.0005f ->
                    "Audio nearly silent (rawRms=$rmsStr); Vosk could not decode any wake word."
                recognizedText == "[unk]" || recognizedText.isBlank() ->
                    "Offline model ($modelTitle) could not match speech to wake grammar ([unk], rawRms=$rmsStr)."
                else ->
                    "No valid wake phrase decoded ($reasonCode, text='$recognizedText', rawRms=$rmsStr)."
            }
        }
    }

    private fun updateStateLocked(dir: File, list: List<WakeCallCaptureRecord>) {
        _recordsFlow.value = list
        var accepted = 0
        var missed = 0
        var silenced = 0
        var storageBytes = 0L
        for (item in list) {
            storageBytes += item.fileSizeBytes
            when (item.outcomeEnum()) {
                WakeCallOutcome.ACCEPTED, WakeCallOutcome.SYSTEM_ASSIST -> accepted++
                WakeCallOutcome.MIC_SILENCED, WakeCallOutcome.ENGINE_ERROR -> silenced++
                WakeCallOutcome.REJECTED, WakeCallOutcome.NO_PHRASE -> missed++
            }
        }
        if (storageBytes == 0L && dir.exists()) {
            storageBytes = dir.listFiles()?.filter { it.name.endsWith(".wav") }?.sumOf { it.length() } ?: 0L
        }
        _summaryFlow.value = WakeCallCaptureSummary(
            totalCount = list.size,
            acceptedCount = accepted,
            rejectedOrMissedCount = missed,
            silencedOrErrorCount = silenced,
            totalStorageBytes = storageBytes
        )
    }

    private fun loadIndexFromDisk(dir: File): List<WakeCallCaptureRecord> {
        val file = File(dir, INDEX_FILE_NAME)
        if (!file.exists()) return emptyList()
        return runCatching {
            val type = object : TypeToken<List<WakeCallCaptureRecord>>() {}.type
            gson.fromJson<List<WakeCallCaptureRecord>>(file.readText(), type) ?: emptyList()
        }.getOrElse {
            Log.w(TAG, "Failed reading recordings index: ${it.message}")
            emptyList()
        }
    }

    private fun persistIndexToDisk(dir: File, list: List<WakeCallCaptureRecord>) {
        runCatching {
            val target = File(dir, INDEX_FILE_NAME)
            val tmp = File(dir, "$INDEX_FILE_NAME.tmp")
            tmp.writeText(gson.toJson(list))
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        }.onFailure {
            Log.w(TAG, "Failed saving recordings index: ${it.message}")
        }
    }
}
