package com.jarvis.assistant.data.memory

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface PendingTaskDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(task: PendingTaskEntity)

    @Query("SELECT * FROM pending_tasks WHERE status IN ('WAITING_FOR_NETWORK', 'RETRYING', 'QUEUED', 'AWAITING_CONFIRMATION') ORDER BY createdAt ASC")
    suspend fun getRunnableAndWaitingTasks(): List<PendingTaskEntity>

    @Query("SELECT * FROM pending_tasks ORDER BY createdAt DESC")
    fun observeAll(): Flow<List<PendingTaskEntity>>

    @Query("SELECT COUNT(*) FROM pending_tasks WHERE status IN ('WAITING_FOR_NETWORK', 'RETRYING', 'QUEUED', 'AWAITING_CONFIRMATION')")
    suspend fun countActivePending(): Int

    @Query("SELECT * FROM pending_tasks WHERE taskId = :taskId LIMIT 1")
    suspend fun getById(taskId: String): PendingTaskEntity?

    @Query("UPDATE pending_tasks SET status = :status, retryCount = :retryCount, lastError = :lastError, nextRetryAtMs = :nextRetryAtMs WHERE taskId = :taskId")
    suspend fun updateRetryState(taskId: String, status: String, retryCount: Int, lastError: String, nextRetryAtMs: Long)

    @Query("DELETE FROM pending_tasks WHERE taskId = :taskId")
    suspend fun deleteById(taskId: String)

    @Query("DELETE FROM pending_tasks WHERE status IN ('WAITING_FOR_NETWORK', 'RETRYING', 'QUEUED', 'AWAITING_CONFIRMATION')")
    suspend fun cancelAllPending()
}
