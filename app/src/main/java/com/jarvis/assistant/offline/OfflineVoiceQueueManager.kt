package com.jarvis.assistant.offline

import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

data class QueuedVoiceTurn(
    val id: String,
    val pcmFileName: String,
    val transcriptText: String,
    val capturedAtMs: Long,
    val screenShareWasActive: Boolean
)

/**
 * Durable FIFO disk queue for spoken audio turns captured while the network or Gemini Live
 * connection is unavailable. Preserves raw 16kHz PCM audio (and optional local STT transcript)
 * across momentary network drops and automatically replays them once Gemini Live connects.
 */
object OfflineVoiceQueueManager {

    private const val TAG = "OfflineVoiceQueue"
    private const val DIR_NAME = "offline_voice_queue"
    private const val INDEX_FILE = "index.json"
    private const val MAX_QUEUED_TURNS = 20
    private const val MAX_TURN_AGE_MS = 30 * 60 * 1000L // 30 minutes
    private const val MIN_PCM_BYTES = 3200 // >= 100ms of 16kHz 16-bit mono PCM

    private val queueLock = Any()

    private val _pendingCount = MutableStateFlow(0)
    val pendingCount: StateFlow<Int> = _pendingCount.asStateFlow()

    private fun queueDir(context: Context): File {
        return File(context.applicationContext.filesDir, DIR_NAME).apply {
            if (!exists()) mkdirs()
        }
    }

    private fun indexFile(context: Context): File = File(queueDir(context), INDEX_FILE)

    private fun loadIndexLocked(context: Context): MutableList<QueuedVoiceTurn> {
        val file = indexFile(context)
        if (!file.exists()) return mutableListOf()
        val now = System.currentTimeMillis()
        val dir = queueDir(context)
        val out = mutableListOf<QueuedVoiceTurn>()
        runCatching {
            val raw = file.readText()
            if (raw.isBlank()) return mutableListOf()
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id").trim()
                val pcmName = obj.optString("pcmFileName").trim()
                val transcript = obj.optString("transcriptText").trim()
                val capturedAt = obj.optLong("capturedAtMs", 0L)
                val screenShare = obj.optBoolean("screenShareWasActive", false)
                if (id.isBlank()) continue
                if (capturedAt > 0L && now - capturedAt > MAX_TURN_AGE_MS) {
                    if (pcmName.isNotBlank()) File(dir, pcmName).delete()
                    continue
                }
                val hasValidPcm = pcmName.isNotBlank() && File(dir, pcmName).let { it.exists() && it.length() >= MIN_PCM_BYTES }
                if (!hasValidPcm && transcript.length < 2) continue
                out += QueuedVoiceTurn(
                    id = id,
                    pcmFileName = if (hasValidPcm) pcmName else "",
                    transcriptText = transcript,
                    capturedAtMs = capturedAt.takeIf { it > 0L } ?: now,
                    screenShareWasActive = screenShare
                )
            }
        }.onFailure {
            Log.w(TAG, "Failed to read queue index: ${it.message}")
        }
        return out
    }

    private fun saveIndexLocked(context: Context, items: List<QueuedVoiceTurn>) {
        val arr = JSONArray()
        items.forEach { item ->
            arr.put(JSONObject().apply {
                put("id", item.id)
                put("pcmFileName", item.pcmFileName)
                put("transcriptText", item.transcriptText)
                put("capturedAtMs", item.capturedAtMs)
                put("screenShareWasActive", item.screenShareWasActive)
            })
        }
        runCatching {
            indexFile(context).writeText(arr.toString())
        }.onFailure {
            Log.w(TAG, "Failed to write queue index: ${it.message}")
        }
        _pendingCount.value = items.size
    }

    fun refreshPendingCount(context: Context): Int = synchronized(queueLock) {
        val items = loadIndexLocked(context)
        saveIndexLocked(context, items)
        items.size
    }

    fun enqueueRecordedTurn(
        context: Context,
        pcmBytes: ByteArray?,
        transcriptText: String = "",
        screenShareWasActive: Boolean = false
    ): QueuedVoiceTurn? = synchronized(queueLock) {
        val cleanTranscript = transcriptText.trim()
        val validPcm = pcmBytes != null && pcmBytes.size >= MIN_PCM_BYTES
        if (!validPcm && cleanTranscript.length < 2) return null

        val dir = queueDir(context)
        val items = loadIndexLocked(context)
        val now = System.currentTimeMillis()

        // Deduplicate back-to-back identical spoken transcript within 10s
        if (cleanTranscript.length >= 2) {
            val last = items.lastOrNull()
            if (last != null &&
                last.transcriptText.equals(cleanTranscript, ignoreCase = true) &&
                (now - last.capturedAtMs) <= 10_000L
            ) {
                return last
            }
        }

        // Enforce bounded FIFO disk footprint
        while (items.size >= MAX_QUEUED_TURNS) {
            val dropped = items.removeAt(0)
            if (dropped.pcmFileName.isNotBlank()) {
                File(dir, dropped.pcmFileName).delete()
            }
        }

        val id = "oq_${now}_${UUID.randomUUID().toString().take(6)}"
        var pcmFileName = ""
        if (validPcm && pcmBytes != null) {
            val candidateName = "$id.pcm"
            val written = runCatching {
                File(dir, candidateName).writeBytes(pcmBytes)
                true
            }.getOrDefault(false)
            if (written) {
                pcmFileName = candidateName
            }
        }

        if (pcmFileName.isBlank() && cleanTranscript.length < 2) {
            return null
        }

        val entry = QueuedVoiceTurn(
            id = id,
            pcmFileName = pcmFileName,
            transcriptText = cleanTranscript,
            capturedAtMs = now,
            screenShareWasActive = screenShareWasActive
        )
        items.add(entry)
        saveIndexLocked(context, items)
        Log.i(TAG, "Queued offline voice turn $id (pcm=${pcmBytes?.size ?: 0}B, text='${cleanTranscript.take(40)}', total=${items.size})")
        return entry
    }

    fun peekNext(context: Context): QueuedVoiceTurn? = synchronized(queueLock) {
        val items = loadIndexLocked(context)
        _pendingCount.value = items.size
        items.firstOrNull()
    }

    fun readPcmBytes(context: Context, item: QueuedVoiceTurn): ByteArray? {
        if (item.pcmFileName.isBlank()) return null
        val file = File(queueDir(context), item.pcmFileName)
        if (!file.exists()) return null
        return runCatching { file.readBytes() }.getOrNull()?.takeIf { it.size >= MIN_PCM_BYTES }
    }

    fun removeById(context: Context, id: String) = synchronized(queueLock) {
        val dir = queueDir(context)
        val items = loadIndexLocked(context)
        val remaining = mutableListOf<QueuedVoiceTurn>()
        for (item in items) {
            if (item.id == id) {
                if (item.pcmFileName.isNotBlank()) {
                    File(dir, item.pcmFileName).delete()
                }
            } else {
                remaining.add(item)
            }
        }
        saveIndexLocked(context, remaining)
    }

    fun clearAll(context: Context) = synchronized(queueLock) {
        val dir = queueDir(context)
        dir.listFiles()?.forEach { it.delete() }
        _pendingCount.value = 0
    }
}
