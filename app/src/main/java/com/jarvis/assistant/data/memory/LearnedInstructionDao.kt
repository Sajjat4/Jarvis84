package com.jarvis.assistant.data.memory

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface LearnedInstructionDao {

    @Query("SELECT * FROM learned_instructions ORDER BY timestamp DESC")
    fun getAllInstructionsFlow(): Flow<List<LearnedInstructionEntity>>

    @Query("SELECT * FROM learned_instructions ORDER BY timestamp DESC")
    suspend fun getAllInstructions(): List<LearnedInstructionEntity>

    @Query("SELECT * FROM learned_instructions WHERE routineName LIKE '%' || :query || '%' LIMIT 1")
    suspend fun findInstructionByName(query: String): LearnedInstructionEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertInstruction(instruction: LearnedInstructionEntity): Long

    @Update
    suspend fun updateInstruction(instruction: LearnedInstructionEntity)

    @Delete
    suspend fun deleteInstruction(instruction: LearnedInstructionEntity)
}
