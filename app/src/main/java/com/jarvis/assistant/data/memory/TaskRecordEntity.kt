package com.jarvis.assistant.data.memory

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "task_records",
    indices = [
        Index(value = ["state"]),
        Index(value = ["updatedAtMs"])
    ]
)
data class TaskRecordEntity(
    @PrimaryKey
    val taskId: String,
    val command: String,
    val intent: String,
    val parametersJson: String,
    val state: String,
    val verificationOutcome: String,
    val progressPercent: Int,
    val currentStep: String,
    val evidenceSummary: String,
    val evidenceJson: String,
    val errorMessage: String?,
    val retryCount: Int,
    val maxRetries: Int,
    val requiresNetwork: Boolean,
    val isIrreversible: Boolean,
    val isDeduplicated: Boolean,
    val createdAtMs: Long,
    val updatedAtMs: Long
)
