package com.jarvis.assistant.data.memory

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.jarvis.assistant.automation.state.CentralTaskState
import com.jarvis.assistant.automation.state.CentralTaskStateManager
import com.jarvis.assistant.automation.state.EvidenceEntry
import com.jarvis.assistant.automation.state.TaskExecutionState
import com.jarvis.assistant.automation.state.TaskPersistenceDelegate
import com.jarvis.assistant.automation.state.VerificationOutcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Connects [CentralTaskStateManager] to Room (`TaskRecordDao` & `PendingTaskDao`) so active/recent tasks
 * and verified reliability metrics survive Activity destruction and process restarts.
 */
class RoomTaskPersistenceDelegate(
    private val database: MemoryDatabase
) : TaskPersistenceDelegate {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gson get() = com.jarvis.assistant.util.GsonProvider.shared
    private val evidenceListType = object : TypeToken<List<EvidenceEntry>>() {}.type

    override fun persistTaskSnapshot(task: CentralTaskState) {
        scope.launch {
            try {
                database.taskRecordDao().upsert(task.toEntity())
            } catch (_: Exception) {}
        }
    }

    override fun markTaskCompletedOrCancelled(
        taskId: String,
        state: TaskExecutionState,
        outcome: VerificationOutcome
    ) {
        scope.launch {
            try {
                database.taskRecordDao().updateTerminalState(
                    taskId = taskId,
                    state = state.name,
                    outcome = outcome.name,
                    updatedAtMs = System.currentTimeMillis()
                )
                if (state == TaskExecutionState.SUCCESS || state == TaskExecutionState.CANCELLED) {
                    database.pendingTaskDao().deleteById(taskId)
                }
                val pendingCount = database.pendingTaskDao().countActivePending()
                CentralTaskStateManager.updatePendingNetworkCount(pendingCount)
            } catch (_: Exception) {}
        }
    }

    suspend fun restoreIntoCentralManager(): CentralTaskState? {
        return try {
            val recent = database.taskRecordDao().getRecent(50).map { it.toDomain() }
            val pendingCount = database.pendingTaskDao().countActivePending()
            CentralTaskStateManager.restoreFromPersistence(recent, pendingCount)
        } catch (_: Exception) {
            null
        }
    }

    private fun CentralTaskState.toEntity(): TaskRecordEntity {
        val redactedCommand = if (isIrreversible && command.length > 48) {
            command.take(36) + "…"
        } else {
            command
        }
        return TaskRecordEntity(
            taskId = taskId,
            command = redactedCommand,
            intent = intent,
            parametersJson = if (isIrreversible) "{}" else parametersJson.take(1024),
            state = state.name,
            verificationOutcome = verificationOutcome.name,
            progressPercent = progressPercent,
            currentStep = currentStep.take(240),
            evidenceSummary = evidenceSummary.take(400),
            evidenceJson = gson.toJson(evidenceLogs),
            errorMessage = errorMessage?.take(300),
            retryCount = retryCount,
            maxRetries = maxRetries,
            requiresNetwork = requiresNetwork,
            isIrreversible = isIrreversible,
            isDeduplicated = isDeduplicated,
            createdAtMs = createdAtMs,
            updatedAtMs = updatedAtMs
        )
    }

    private fun TaskRecordEntity.toDomain(): CentralTaskState {
        val parsedEvidence: List<EvidenceEntry> = try {
            gson.fromJson(evidenceJson, evidenceListType) ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
        val parsedState = runCatching { TaskExecutionState.valueOf(state) }
            .getOrDefault(TaskExecutionState.FAILED)
        val parsedOutcome = runCatching { VerificationOutcome.valueOf(verificationOutcome) }
            .getOrDefault(VerificationOutcome.UNKNOWN)
        return CentralTaskState(
            taskId = taskId,
            command = command,
            intent = intent,
            parametersJson = parametersJson,
            state = parsedState,
            progressPercent = progressPercent,
            currentStep = currentStep,
            verificationOutcome = parsedOutcome,
            evidenceSummary = evidenceSummary,
            evidenceLogs = parsedEvidence,
            retryCount = retryCount,
            maxRetries = maxRetries,
            errorMessage = errorMessage,
            createdAtMs = createdAtMs,
            updatedAtMs = updatedAtMs,
            terminalHoldUntilMs = 0L,
            requiresNetwork = requiresNetwork,
            isIrreversible = isIrreversible,
            isDeduplicated = isDeduplicated
        )
    }
}
