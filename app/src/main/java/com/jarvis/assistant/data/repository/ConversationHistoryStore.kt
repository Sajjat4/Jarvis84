package com.jarvis.assistant.data.repository

import com.jarvis.assistant.data.memory.ConversationTurnDao
import com.jarvis.assistant.data.memory.ConversationTurnEntity
import com.jarvis.assistant.data.model.ChatTurn
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * Persistence contract for durable conversation transcript history.
 * Backed by Room/SQLite in production and cleanly injectable for JVM tests.
 */
interface ConversationHistoryStore {
    fun observeAllTurns(): Flow<List<ChatTurn>>
    suspend fun getAllTurns(): List<ChatTurn>
    fun searchTurnsFlow(query: String): Flow<List<ChatTurn>>
    suspend fun searchTurns(query: String): List<ChatTurn>
    suspend fun getTurnCount(): Int
    suspend fun upsertTurn(turn: ChatTurn)
    suspend fun insertAllIfAbsent(turns: List<ChatTurn>)
    suspend fun deleteTurnById(id: String)
    suspend fun clearAllTurns()

    companion object {
        fun escapeLikeQuery(raw: String): String {
            return raw
                .replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_")
        }
    }
}

class RoomConversationHistoryStore(
    private val dao: ConversationTurnDao
) : ConversationHistoryStore {

    override fun observeAllTurns(): Flow<List<ChatTurn>> =
        dao.observeAllTurns().map { list -> list.map { it.toDomain() } }

    override suspend fun getAllTurns(): List<ChatTurn> =
        dao.getAllTurns().map { it.toDomain() }

    override fun searchTurnsFlow(query: String): Flow<List<ChatTurn>> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return observeAllTurns()
        val escaped = ConversationHistoryStore.escapeLikeQuery(trimmed)
        return dao.searchTurnsFlow(escaped).map { list -> list.map { it.toDomain() } }
    }

    override suspend fun searchTurns(query: String): List<ChatTurn> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return getAllTurns()
        val escaped = ConversationHistoryStore.escapeLikeQuery(trimmed)
        return dao.searchTurns(escaped).map { it.toDomain() }
    }

    override suspend fun getTurnCount(): Int = dao.getTurnCount()

    override suspend fun upsertTurn(turn: ChatTurn) {
        dao.upsertTurn(ConversationTurnEntity.fromDomain(turn))
    }

    override suspend fun insertAllIfAbsent(turns: List<ChatTurn>) {
        if (turns.isEmpty()) return
        dao.insertAllIfAbsent(turns.map { ConversationTurnEntity.fromDomain(it) })
    }

    override suspend fun deleteTurnById(id: String) {
        dao.deleteTurnById(id)
    }

    override suspend fun clearAllTurns() {
        dao.clearAllTurns()
    }
}
