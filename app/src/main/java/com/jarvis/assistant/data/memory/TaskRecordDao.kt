package com.jarvis.assistant.data.memory

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

@Dao
interface TaskRecordDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(record: TaskRecordEntity)

    @Query("SELECT * FROM task_records ORDER BY updatedAtMs DESC LIMIT :limit")
    suspend fun getRecent(limit: Int = 50): List<TaskRecordEntity>

    @Query("SELECT * FROM task_records WHERE taskId = :taskId LIMIT 1")
    suspend fun getById(taskId: String): TaskRecordEntity?

    @Query("UPDATE task_records SET state = :state, verificationOutcome = :outcome, updatedAtMs = :updatedAtMs WHERE taskId = :taskId")
    suspend fun updateTerminalState(taskId: String, state: String, outcome: String, updatedAtMs: Long)

    @Query("DELETE FROM task_records WHERE updatedAtMs < :olderThanMs AND state IN ('SUCCESS', 'FAILED', 'CANCELLED')")
    suspend fun pruneOldTerminalRecords(olderThanMs: Long)
}
