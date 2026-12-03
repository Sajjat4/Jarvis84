package com.jarvis.assistant.data.memory

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface ConversationTurnDao {

    @Query("SELECT * FROM conversation_turns ORDER BY timestampMs ASC, updatedAtMs ASC")
    fun observeAllTurns(): Flow<List<ConversationTurnEntity>>

    @Query("SELECT * FROM conversation_turns ORDER BY timestampMs ASC, updatedAtMs ASC")
    suspend fun getAllTurns(): List<ConversationTurnEntity>

    @Query(
        """
        SELECT * FROM conversation_turns
        WHERE rawUserTranscript LIKE '%' || :query || '%' ESCAPE '\'
           OR rawAssistantTranscript LIKE '%' || :query || '%' ESCAPE '\'
           OR source LIKE '%' || :query || '%' ESCAPE '\'
        ORDER BY timestampMs ASC, updatedAtMs ASC
        """
    )
    fun searchTurnsFlow(query: String): Flow<List<ConversationTurnEntity>>

    @Query(
        """
        SELECT * FROM conversation_turns
        WHERE rawUserTranscript LIKE '%' || :query || '%' ESCAPE '\'
           OR rawAssistantTranscript LIKE '%' || :query || '%' ESCAPE '\'
           OR source LIKE '%' || :query || '%' ESCAPE '\'
        ORDER BY timestampMs ASC, updatedAtMs ASC
        """
    )
    suspend fun searchTurns(query: String): List<ConversationTurnEntity>

    @Query("SELECT * FROM conversation_turns WHERE id = :id LIMIT 1")
    suspend fun getTurnById(id: String): ConversationTurnEntity?

    @Query("SELECT COUNT(*) FROM conversation_turns")
    suspend fun getTurnCount(): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertTurn(turn: ConversationTurnEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAllIfAbsent(turns: List<ConversationTurnEntity>)

    @Query("DELETE FROM conversation_turns WHERE id = :id")
    suspend fun deleteTurnById(id: String)

    @Query("DELETE FROM conversation_turns")
    suspend fun clearAllTurns()
}
