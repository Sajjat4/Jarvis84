package com.jarvis.assistant.data.repository

import com.jarvis.assistant.data.model.ChatTurn
import com.jarvis.assistant.data.preferences.AppPreferences
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

class ChatRepository @JvmOverloads constructor(
    private val preferences: AppPreferences? = null,
    private val historyStore: ConversationHistoryStore? = null,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) {

    private val ioScope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val persistenceMutex = Mutex()
    private val initialLoadComplete = CompletableDeferred<Unit>()
    private val pendingWriteGeneration = AtomicLong(0L)

    @Volatile
    private var lastWriteJob: Job? = null

    @Volatile
    private var completedWriteGeneration: Long = 0L

    private val _turns = MutableStateFlow<List<ChatTurn>>(emptyList())
    val turns: StateFlow<List<ChatTurn>> = _turns.asStateFlow()

    @Volatile
    private var historyClearedOrModified = false

    init {
        ioScope.launch {
            try {
                hydrateFromStorage()
            } finally {
                if (!initialLoadComplete.isCompleted) {
                    initialLoadComplete.complete(Unit)
                }
            }
        }
    }

    private suspend fun hydrateFromStorage() {
        val store = historyStore
        val legacyTurns = try {
            preferences?.loadChatHistory().orEmpty()
        } catch (_: Exception) {
            emptyList()
        }

        if (store == null) {
            synchronized(this@ChatRepository) {
                if (!historyClearedOrModified && _turns.value.isEmpty() && legacyTurns.isNotEmpty()) {
                    _turns.value = legacyTurns.sortedBy { it.timestamp }
                }
            }
            return
        }

        persistenceMutex.withLock {
            if (legacyTurns.isNotEmpty()) {
                val migrated = legacyTurns.map { turn ->
                    turn.copy(
                        userTranscript = turn.userTranscript.trim(),
                        jarvisResponse = turn.jarvisResponse.trim(),
                        source = turn.source.ifBlank { ChatTurn.SOURCE_VOICE },
                        updatedAtMs = if (turn.updatedAtMs > 0L) turn.updatedAtMs else turn.timestamp
                    )
                }
                store.insertAllIfAbsent(migrated)
                try {
                    preferences?.clearChatHistory()
                } catch (_: Exception) {
                }
            }

            val persistedTurns = store.getAllTurns()
            synchronized(this@ChatRepository) {
                if (!historyClearedOrModified) {
                    _turns.value = persistedTurns
                } else {
                    val liveTurns = _turns.value
                    val merged = LinkedHashMap<String, ChatTurn>(persistedTurns.size + liveTurns.size)
                    persistedTurns.forEach { merged[it.id] = it }
                    liveTurns.forEach { merged[it.id] = it }
                    _turns.value = merged.values.sortedWith(
                        compareBy<ChatTurn> { it.timestamp }.thenBy { it.updatedAtMs }
                    )
                }
            }
        }
    }

    suspend fun awaitInitialLoad() {
        initialLoadComplete.await()
    }

    suspend fun awaitIdle() {
        initialLoadComplete.await()
        while (true) {
            val targetJob = synchronized(this) { lastWriteJob }
            if (targetJob == null || targetJob.isCompleted) break
            targetJob.join()
        }
        persistenceMutex.withLock { }
    }

    @Synchronized
    fun addTurn(
        userText: String,
        jarvisText: String,
        source: String = ChatTurn.SOURCE_VOICE,
        sessionId: String = ""
    ): String {
        return upsertVoiceTurn(
            turnId = null,
            userText = userText,
            jarvisText = jarvisText,
            source = source,
            sessionId = sessionId
        )
    }

    /**
     * Records a local/system TTS utterance or status announcement as a raw transcript turn
     * when it is not duplicating the latest assistant response.
     */
    @Synchronized
    fun recordSystemOrAnnouncementTurn(
        text: String,
        source: String = ChatTurn.SOURCE_TTS,
        sessionId: String = ""
    ): String {
        val rawClean = text.trim()
        if (rawClean.isEmpty()) return ""
        val last = _turns.value.lastOrNull()
        if (last != null &&
            last.jarvisResponse == rawClean &&
            (System.currentTimeMillis() - last.updatedAtMs) < 4000L
        ) {
            return last.id
        }
        return upsertVoiceTurn(
            turnId = null,
            userText = "",
            jarvisText = rawClean,
            source = source.ifBlank { ChatTurn.SOURCE_TTS },
            sessionId = sessionId
        )
    }

    /**
     * Inserts a new turn or updates an existing turn by [turnId] without losing previously
     * captured raw user or assistant text when streaming, interrupted, or finalized.
     * Preserves verbatim raw newlines and formatting inside transcripts.
     */
    @Synchronized
    fun upsertVoiceTurn(
        turnId: String?,
        userText: String,
        jarvisText: String,
        source: String = ChatTurn.SOURCE_VOICE,
        sessionId: String = ""
    ): String {
        historyClearedOrModified = true
        val rawUser = userText.trim()
        val rawJarvis = jarvisText.trim()

        if (rawUser.isEmpty() && rawJarvis.isEmpty()) return turnId.orEmpty()

        val now = System.currentTimeMillis()
        val currentList = _turns.value.toMutableList()
        if (!turnId.isNullOrBlank()) {
            val idx = currentList.indexOfFirst { it.id == turnId }
            if (idx >= 0) {
                val existing = currentList[idx]
                val mergedUser = rawUser.ifEmpty { existing.userTranscript }
                val mergedJarvis = rawJarvis.ifEmpty { existing.jarvisResponse }
                val resolvedSource = when {
                    existing.source == ChatTurn.SOURCE_TEXT -> ChatTurn.SOURCE_TEXT
                    source.isNotBlank() -> source
                    else -> existing.source
                }
                val resolvedSession = sessionId.ifBlank { existing.sessionId }
                if (existing.userTranscript == mergedUser &&
                    existing.jarvisResponse == mergedJarvis &&
                    existing.source == resolvedSource &&
                    existing.sessionId == resolvedSession
                ) {
                    return existing.id
                }
                val updatedTurn = existing.copy(
                    userTranscript = mergedUser,
                    jarvisResponse = mergedJarvis,
                    source = resolvedSource,
                    sessionId = resolvedSession,
                    updatedAtMs = now
                )
                currentList[idx] = updatedTurn
                _turns.value = currentList
                persistUpsertAsync(updatedTurn, currentList)
                return existing.id
            }
        }

        if (currentList.isNotEmpty()) {
            val last = currentList.last()
            if (last.userTranscript == rawUser && last.jarvisResponse == rawJarvis) {
                return last.id
            }
        }

        val resolvedId = turnId?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()
        val newTurn = ChatTurn(
            id = resolvedId,
            userTranscript = rawUser,
            jarvisResponse = rawJarvis,
            timestamp = now,
            source = source.ifBlank { ChatTurn.SOURCE_VOICE },
            sessionId = sessionId,
            updatedAtMs = now
        )

        currentList.add(newTurn)
        _turns.value = currentList
        persistUpsertAsync(newTurn, currentList)
        return newTurn.id
    }

    @Synchronized
    fun deleteTurn(turnId: String) {
        if (turnId.isBlank()) return
        historyClearedOrModified = true
        val currentList = _turns.value.toMutableList()
        val removed = currentList.removeAll { it.id == turnId }
        if (!removed) return
        _turns.value = currentList
        val gen = pendingWriteGeneration.incrementAndGet()
        enqueuePersistence {
            if (gen >= completedWriteGeneration) {
                completedWriteGeneration = gen
            }
            val store = historyStore
            if (store != null) {
                store.deleteTurnById(turnId)
            } else {
                preferences?.saveChatHistory(currentList)
            }
        }
    }

    @Synchronized
    fun clearHistory() {
        historyClearedOrModified = true
        _turns.value = emptyList()
        val gen = pendingWriteGeneration.incrementAndGet()
        enqueuePersistence {
            completedWriteGeneration = gen
            historyStore?.clearAllTurns()
            try {
                preferences?.clearChatHistory()
            } catch (_: Exception) {
            }
        }
    }

    /**
     * SQLite-backed live search Flow over all raw user and assistant transcripts.
     */
    fun searchTurnsFlow(query: String): Flow<List<ChatTurn>> {
        val cleanQuery = query.trim()
        val store = historyStore
        return if (store != null) {
            if (cleanQuery.isEmpty()) turns else store.searchTurnsFlow(cleanQuery)
        } else {
            turns.map { list ->
                filterTurnsInMemory(list, cleanQuery)
            }
        }
    }

    suspend fun searchTurnsOnce(query: String): List<ChatTurn> {
        val cleanQuery = query.trim()
        val store = historyStore
        return if (store != null) {
            awaitIdle()
            store.searchTurns(cleanQuery)
        } else {
            filterTurnsInMemory(_turns.value, cleanQuery)
        }
    }

    /**
     * Sub-millisecond lock-free topic recall across hydrated dialogue turns without blocking on
     * pending Room writes.
     */
    fun searchTurnsFast(query: String, limit: Int = 6): List<ChatTurn> {
        val snapshot = _turns.value
        if (snapshot.isEmpty()) return emptyList()
        val tokens = query.trim().lowercase(Locale.ROOT)
            .split(Regex("[^\\p{L}\\p{N}]+"))
            .filter { it.length >= 2 }
        if (tokens.isEmpty()) return snapshot.takeLast(limit)

        return snapshot.asReversed()
            .mapNotNull { turn ->
                val haystack = "${turn.userTranscript} ${turn.jarvisResponse}".lowercase(Locale.ROOT)
                val hits = tokens.count { haystack.contains(it) }
                if (hits > 0) turn to hits else null
            }
            .sortedWith(compareByDescending<Pair<ChatTurn, Int>> { it.second }.thenByDescending { it.first.timestamp })
            .take(limit)
            .map { it.first }
    }

    fun buildRawTranscriptText(
        turnsToExport: List<ChatTurn> = _turns.value,
        includeMetadata: Boolean = true
    ): String {
        if (turnsToExport.isEmpty()) return ""
        return buildString {
            turnsToExport.forEachIndexed { idx, turn ->
                val rawUser = turn.userTranscript.trim()
                val rawAssistant = turn.jarvisResponse.trim()
                if (includeMetadata) {
                    append('[')
                        .append(turn.formattedFullTimestamp)
                        .append(" • ")
                        .append(turn.sourceLabel)
                        .append("]\n")
                }
                if (rawUser.isNotEmpty()) {
                    append("You:\n").append(rawUser).append('\n')
                }
                if (rawAssistant.isNotEmpty()) {
                    append("JARVIS:\n").append(rawAssistant).append('\n')
                }
                if (idx < turnsToExport.lastIndex) {
                    append('\n')
                }
            }
        }.trim()
    }

    private fun persistUpsertAsync(turn: ChatTurn, snapshot: List<ChatTurn>) {
        val gen = pendingWriteGeneration.incrementAndGet()
        enqueuePersistence {
            if (gen >= completedWriteGeneration) {
                completedWriteGeneration = gen
            }
            val store = historyStore
            if (store != null) {
                store.upsertTurn(turn)
            } else {
                preferences?.saveChatHistory(snapshot)
            }
        }
    }

    @Synchronized
    private fun enqueuePersistence(block: suspend () -> Unit) {
        val previous = lastWriteJob
        lastWriteJob = ioScope.launch {
            try {
                previous?.join()
            } catch (_: Exception) {
            }
            initialLoadComplete.await()
            persistenceMutex.withLock {
                block()
            }
        }
    }

    private fun filterTurnsInMemory(list: List<ChatTurn>, query: String): List<ChatTurn> {
        if (query.isEmpty()) return list
        val lower = query.lowercase(Locale.ROOT)
        return list.filter { turn ->
            turn.userTranscript.lowercase(Locale.ROOT).contains(lower) ||
                turn.jarvisResponse.lowercase(Locale.ROOT).contains(lower) ||
                turn.source.lowercase(Locale.ROOT).contains(lower)
        }
    }
}
