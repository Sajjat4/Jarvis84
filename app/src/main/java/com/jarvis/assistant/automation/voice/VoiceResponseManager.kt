package com.jarvis.assistant.automation.voice

import android.util.Log
import com.jarvis.assistant.util.StringSimilarityUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.UUID

enum class VoiceResponseType {
    ACKNOWLEDGEMENT,
    PROGRESS,
    CALM_STATUS,
    COMPLETION,
    FAILURE,
    NETWORK_RECOVERY,
    CONFIRMATION,
    STREAM_SENTENCE
}

data class VoiceResponseEvent(
    val taskId: String,
    val responseId: String = "resp_${UUID.randomUUID().toString().replace("-", "").take(12)}",
    val sessionId: String,
    val text: String,
    val type: VoiceResponseType,
    val timestampMs: Long = System.currentTimeMillis(),
    val queueAdd: Boolean = false
)

data class DispatchResult(
    val accepted: Boolean,
    val reason: String,
    val event: VoiceResponseEvent
)

/**
 * Pure Kotlin idempotency guard ensuring zero duplicate confirmations, double TTS echoes,
 * or cross-emitter repetitions for the same task/turn.
 */
class ResponseIdempotencyManager(
    private val semanticCooldownMs: Long = 6_000L,
    private val maxHistory: Int = 128
) {
    private val lock = Any()
    private val seenResponseIds = LinkedHashSet<String>()
    private val taskTypeKeys = LinkedHashSet<String>()
    private val recentTexts = ArrayDeque<Pair<Long, String>>()

    fun shouldAccept(event: VoiceResponseEvent, nowMs: Long = event.timestampMs): Pair<Boolean, String> {
        val cleanText = event.text.trim()
        if (cleanText.isBlank()) return false to "empty_text"

        synchronized(lock) {
            if (seenResponseIds.contains(event.responseId)) {
                return false to "duplicate_response_id"
            }

            if (event.type in setOf(
                    VoiceResponseType.ACKNOWLEDGEMENT,
                    VoiceResponseType.COMPLETION,
                    VoiceResponseType.FAILURE
                )
            ) {
                val taskKey = "${event.taskId}::${event.type.name}"
                if (taskTypeKeys.contains(taskKey)) {
                    return false to "duplicate_task_phase:$taskKey"
                }
            }

            val normalized = cleanText.lowercase(Locale.ROOT)
                .replace(Regex("[^\\p{L}\\p{N} ]+"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()

            while (recentTexts.isNotEmpty() && nowMs - recentTexts.first().first > semanticCooldownMs) {
                recentTexts.removeFirst()
            }

            if (event.type == VoiceResponseType.STREAM_SENTENCE) {
                seenResponseIds.add(event.responseId)
                if (seenResponseIds.size > maxHistory) {
                    seenResponseIds.firstOrNull()?.let { seenResponseIds.remove(it) }
                }
                recentTexts.addLast(nowMs to normalized)
                return true to "accepted_stream_sentence"
            }

            val nearDuplicate = recentTexts.any { (_, prevNorm) ->
                if (prevNorm == normalized) return@any true
                val tokensA = prevNorm.split(' ').filter { it.length > 1 }.toSet()
                val tokensB = normalized.split(' ').filter { it.length > 1 }.toSet()
                if (tokensA.isEmpty() || tokensB.isEmpty()) return@any false
                val intersection = tokensA.intersect(tokensB).size.toFloat()
                val union = tokensA.union(tokensB).size.toFloat()
                val jaccard = if (union > 0f) intersection / union else 0f
                jaccard >= 0.76f || StringSimilarityUtils.calculateSimilarity(prevNorm, normalized) >= 0.85f
            }
            if (nearDuplicate) {
                return false to "semantic_cooldown_duplicate"
            }

            seenResponseIds.add(event.responseId)
            if (seenResponseIds.size > maxHistory) {
                seenResponseIds.firstOrNull()?.let { seenResponseIds.remove(it) }
            }

            if (event.type in setOf(
                    VoiceResponseType.ACKNOWLEDGEMENT,
                    VoiceResponseType.COMPLETION,
                    VoiceResponseType.FAILURE
                )
            ) {
                taskTypeKeys.add("${event.taskId}::${event.type.name}")
                if (taskTypeKeys.size > maxHistory) {
                    taskTypeKeys.firstOrNull()?.let { taskTypeKeys.remove(it) }
                }
            }

            recentTexts.addLast(nowMs to normalized)
            return true to "accepted"
        }
    }

    fun clear() {
        synchronized(lock) {
            seenResponseIds.clear()
            taskTypeKeys.clear()
            recentTexts.clear()
        }
    }
}

/**
 * Single centralized voice response & TTS coordinator for the entire JARVIS app.
 * Prevents concurrent or repeated TTS playback and exposes accurate TTS active-window metadata
 * to stop JARVIS from hearing and reacting to its own spoken output.
 */
object VoiceResponseManager {
    private const val TAG = "VoiceResponseManager"

    interface SpeakerBackend {
        fun isLiveAudioPreferred(): Boolean
        fun speakText(event: VoiceResponseEvent)
        fun emitUiMessage(message: String)
        fun stopAll()
    }

    private val idempotency = ResponseIdempotencyManager()
    private val queue = Channel<VoiceResponseEvent>(capacity = 64)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private fun safeLogInfo(msg: String) {
        try { Log.i(TAG, msg) } catch (_: Throwable) {}
    }

    private fun safeLogWarn(msg: String) {
        try { Log.w(TAG, msg) } catch (_: Throwable) {}
    }

    @Volatile
    private var backend: SpeakerBackend? = null

    @Volatile
    private var nowProvider: () -> Long = { System.currentTimeMillis() }

    private val _isTtsSpeaking = MutableStateFlow(false)
    val isTtsSpeaking: StateFlow<Boolean> = _isTtsSpeaking.asStateFlow()

    @Volatile
    var lastSpokenText: String = ""
        private set

    @Volatile
    var lastSpokenStartedAtMs: Long = 0L
        private set

    @Volatile
    var lastSpokenEndedAtMs: Long = 0L
        private set

    private val dispatchedHistory = mutableListOf<VoiceResponseEvent>()

    init {
        scope.launch {
            for (event in queue) {
                try {
                    val activeBackend = backend
                    lastSpokenText = event.text
                    lastSpokenStartedAtMs = nowProvider()
                    if (activeBackend != null) {
                        activeBackend.emitUiMessage(event.text)
                        activeBackend.speakText(event)
                    }
                } catch (e: Exception) {
                    safeLogWarn("Serialized voice dispatch error: ${e.message}")
                }
            }
        }
    }

    fun attachBackend(speakerBackend: SpeakerBackend?) {
        backend = speakerBackend
    }

    fun hasAttachedBackend(): Boolean = backend != null

    fun markTtsStarted(utteranceText: String? = null) {
        _isTtsSpeaking.value = true
        if (!utteranceText.isNullOrBlank()) {
            lastSpokenText = utteranceText
        }
        lastSpokenStartedAtMs = nowProvider()
    }

    fun markTtsFinished() {
        _isTtsSpeaking.value = false
        lastSpokenEndedAtMs = nowProvider()
    }

    fun recordAssistantLiveSpeech(text: String, sessionId: String = "live", taskId: String = "conversation") {
        val clean = text.trim()
        if (clean.isBlank()) return
        lastSpokenText = clean
        lastSpokenEndedAtMs = nowProvider()
        // Register in idempotency so a local TTS fallback cannot repeat what Gemini Live already spoke!
        idempotency.shouldAccept(
            VoiceResponseEvent(
                taskId = taskId,
                responseId = "live_${taskId}_${clean.hashCode()}",
                sessionId = sessionId,
                text = clean,
                type = VoiceResponseType.COMPLETION,
                timestampMs = lastSpokenEndedAtMs
            ),
            nowMs = lastSpokenEndedAtMs
        )
    }

    fun enqueue(
        taskId: String,
        sessionId: String,
        text: String,
        type: VoiceResponseType,
        responseId: String = "resp_${taskId}_${type.name}_${text.trim().hashCode()}",
        silentMode: Boolean = false,
        queueAdd: Boolean = false
    ): DispatchResult {
        val now = nowProvider()
        val event = VoiceResponseEvent(
            taskId = taskId,
            responseId = responseId,
            sessionId = sessionId,
            text = text.trim(),
            type = type,
            timestampMs = now,
            queueAdd = queueAdd
        )
        val (accepted, reason) = idempotency.shouldAccept(event, now)
        if (!accepted) {
            safeLogInfo("Dropped duplicate voice response ($reason): '${event.text.take(60)}'")
            return DispatchResult(false, reason, event)
        }
        synchronized(dispatchedHistory) {
            dispatchedHistory.add(event)
            if (dispatchedHistory.size > 60) dispatchedHistory.removeAt(0)
        }
        if (silentMode && type != VoiceResponseType.CONFIRMATION && type != VoiceResponseType.FAILURE) {
            backend?.emitUiMessage(event.text)
            return DispatchResult(true, "accepted_silent_ui_only", event)
        }
        queue.trySend(event)
        return DispatchResult(true, reason, event)
    }

    /**
     * Enqueues a completed streamed sentence directly in FIFO order without flushing the currently
     * speaking sentence, allowing the LLM to continue generating while earlier sentences speak.
     */
    fun enqueueStreamedSentence(
        taskId: String,
        sessionId: String,
        sentence: String,
        sequenceIndex: Int,
        silentMode: Boolean = false
    ): DispatchResult {
        val clean = sentence.trim()
        val uniqueId = "stream_${taskId}_${sequenceIndex}_${System.nanoTime()}"
        return enqueue(
            taskId = taskId,
            sessionId = sessionId,
            text = clean,
            type = VoiceResponseType.STREAM_SENTENCE,
            responseId = uniqueId,
            silentMode = silentMode,
            queueAdd = sequenceIndex > 1
        )
    }

    fun stopAllPlayback() {
        _isTtsSpeaking.value = false
        lastSpokenEndedAtMs = nowProvider()
        backend?.stopAll()
    }

    internal fun getDispatchedHistoryForTests(): List<VoiceResponseEvent> =
        synchronized(dispatchedHistory) { dispatchedHistory.toList() }

    internal fun setClockForTests(provider: () -> Long) {
        nowProvider = provider
    }

    internal fun resetForTests() {
        idempotency.clear()
        synchronized(dispatchedHistory) { dispatchedHistory.clear() }
        _isTtsSpeaking.value = false
        lastSpokenText = ""
        lastSpokenStartedAtMs = 0L
        lastSpokenEndedAtMs = 0L
        nowProvider = { System.currentTimeMillis() }
        backend = null
    }
}
