package com.jarvis.assistant.data.memory

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "pending_tasks",
    indices = [
        Index(value = ["status"]),
        Index(value = ["createdAt"])
    ]
)
data class PendingTaskEntity(
    @PrimaryKey
    val taskId: String,
    val command: String,
    val intent: String,
    val parametersJson: String,
    val createdAt: Long,
    val status: String,
    val retryCount: Int,
    val lastError: String,
    val isIrreversible: Boolean = false,
    val requiresWifi: Boolean = false,
    val nextRetryAtMs: Long = 0L
)
