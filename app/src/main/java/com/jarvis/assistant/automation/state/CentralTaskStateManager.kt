package com.jarvis.assistant.automation.state

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * Persistence delegate interface so [CentralTaskStateManager] stays pure-Kotlin unit-testable
 * while seamlessly syncing with Room in production.
 */
interface TaskPersistenceDelegate {
    fun persistTaskSnapshot(task: CentralTaskState)
    fun markTaskCompletedOrCancelled(taskId: String, state: TaskExecutionState, outcome: VerificationOutcome)
}

/**
 * Single authoritative source of truth for all active/recent tasks, Dynamic Island,
 * Floating Overlay Avatar, Notifications, Voice Response gating, and Reliability Dashboard.
 */
object CentralTaskStateManager {

    const val DEFAULT_TERMINAL_HOLD_MS = 2800L
    const val FAILURE_TERMINAL_HOLD_MS = 3200L
    private const val MAX_RECENT_TASKS = 40
    private const val MAX_SEEN_EVENTS = 256

    private val lock = Any()
    private val seenEventIds = LinkedHashSet<String>()
    private val handledTerminalTaskIds = LinkedHashSet<String>()
    private val successVariationCounter = AtomicInteger(0)

    private var persistenceDelegate: TaskPersistenceDelegate? = null
    private var scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var terminalClearJob: Job? = null
    private var nowProvider: () -> Long = { System.currentTimeMillis() }

    private val _activeTask = MutableStateFlow<CentralTaskState?>(null)
    val activeTask: StateFlow<CentralTaskState?> = _activeTask.asStateFlow()

    private val _recentTasks = MutableStateFlow<List<CentralTaskState>>(emptyList())
    val recentTasks: StateFlow<List<CentralTaskState>> = _recentTasks.asStateFlow()

    private val _dashboardMetrics = MutableStateFlow(DashboardMetrics())
    val dashboardMetrics: StateFlow<DashboardMetrics> = _dashboardMetrics.asStateFlow()

    private val _events = MutableSharedFlow<AutomationEvent>(extraBufferCapacity = 64)
    val events: SharedFlow<AutomationEvent> = _events.asSharedFlow()

    fun attachPersistenceDelegate(delegate: TaskPersistenceDelegate?) {
        synchronized(lock) {
            persistenceDelegate = delegate
        }
    }

    internal fun setClockForTests(provider: () -> Long) {
        synchronized(lock) {
            nowProvider = provider
        }
    }

    internal fun resetForTests() {
        synchronized(lock) {
            terminalClearJob?.cancel()
            terminalClearJob = null
            seenEventIds.clear()
            handledTerminalTaskIds.clear()
            _activeTask.value = null
            _recentTasks.value = emptyList()
            _dashboardMetrics.value = DashboardMetrics()
            nowProvider = { System.currentTimeMillis() }
            persistenceDelegate = null
        }
    }

    fun newTaskId(prefix: String = "task"): String {
        return "${prefix}_${UUID.randomUUID().toString().replace("-", "").take(12)}"
    }

    /**
     * Starts a brand-new task, superseding any older terminal or stale task.
     */
    fun startTask(
        command: String,
        intent: String,
        parametersJson: String = "{}",
        taskId: String = newTaskId(),
        requiresNetwork: Boolean = false,
        isIrreversible: Boolean = false,
        maxRetries: Int = 3
    ): CentralTaskState {
        val now = nowProvider()
        val created = CentralTaskState(
            taskId = taskId,
            command = command.trim(),
            intent = intent.trim().ifBlank { "GENERAL_AUTOMATION" },
            parametersJson = parametersJson.ifBlank { "{}" },
            state = TaskExecutionState.INITIALIZING,
            progressPercent = 5,
            currentStep = "Initializing task...",
            verificationOutcome = VerificationOutcome.UNKNOWN,
            createdAtMs = now,
            updatedAtMs = now,
            requiresNetwork = requiresNetwork,
            isIrreversible = isIrreversible,
            maxRetries = maxRetries
        )
        synchronized(lock) {
            terminalClearJob?.cancel()
            terminalClearJob = null
            _activeTask.value = created
            upsertRecentTaskLocked(created)
            persistenceDelegate?.persistTaskSnapshot(created)
        }
        emitUniqueEvent(
            eventId = "start_${created.taskId}",
            taskId = created.taskId,
            type = AutomationEventType.TASK_STARTED,
            state = created.state,
            message = created.command
        )
        return created
    }

    /**
     * Updates state ONLY if [taskId] matches the active task (or no non-terminal task is running).
     * Prevents stale tasks from overwriting newer tasks' UI.
     */
    fun updateState(
        taskId: String,
        newState: TaskExecutionState,
        progressPercent: Int? = null,
        currentStep: String? = null,
        errorMessage: String? = null,
        retryCount: Int? = null
    ): Boolean {
        val now = nowProvider()
        val updated: CentralTaskState
        synchronized(lock) {
            val current = _activeTask.value
            if (current != null && current.taskId != taskId && !current.state.isTerminal) {
                // Reject stale update from an older task while a newer task is running
                return false
            }
            if (current == null || current.taskId != taskId) {
                return false
            }
            if (current.state.isTerminal && newState != current.state) {
                // Terminal state is immutable for the same taskId (completed task cannot silently go back to executing unless explicitly retried via retryTask)
                if (newState != TaskExecutionState.RETRYING) {
                    return false
                }
            }
            val nextProgress = (progressPercent ?: current.progressPercent).coerceIn(0, 100)
            val holdUntil = when (newState) {
                TaskExecutionState.SUCCESS -> now + DEFAULT_TERMINAL_HOLD_MS
                TaskExecutionState.FAILED -> now + FAILURE_TERMINAL_HOLD_MS
                else -> 0L
            }
            updated = current.copy(
                state = newState,
                progressPercent = nextProgress,
                currentStep = currentStep ?: current.currentStep,
                errorMessage = errorMessage ?: if (newState == TaskExecutionState.EXECUTING || newState == TaskExecutionState.RETRYING) null else current.errorMessage,
                retryCount = retryCount ?: current.retryCount,
                updatedAtMs = now,
                terminalHoldUntilMs = holdUntil
            )
            _activeTask.value = updated
            upsertRecentTaskLocked(updated)
            persistenceDelegate?.persistTaskSnapshot(updated)
        }

        val eventType = when (newState) {
            TaskExecutionState.RETRYING -> AutomationEventType.TASK_RETRYING
            TaskExecutionState.WAITING_FOR_NETWORK -> AutomationEventType.TASK_WAITING_FOR_NETWORK
            TaskExecutionState.CANCELLED -> AutomationEventType.TASK_CANCELLED
            else -> AutomationEventType.STATE_CHANGED
        }
        emitUniqueEvent(
            eventId = "state_${taskId}_${newState.name}_${updated.progressPercent}_${updated.retryCount}",
            taskId = taskId,
            type = eventType,
            state = newState,
            message = updated.currentStep
        )
        return true
    }

    /**
     * Upgrades a placeholder/partial task command once late STT transcription arrives.
     */
    fun updateCommandIfPlaceholder(taskId: String, realCommand: String): Boolean {
        val candidate = realCommand.trim()
        if (candidate.isBlank()) return false
        synchronized(lock) {
            val current = _activeTask.value ?: return false
            if (current.taskId != taskId) return false
            val shouldUpgrade = com.jarvis.assistant.automation.agent.AutonomousTaskCoordinator.isPlaceholderGoal(current.command) ||
                candidate.length > current.command.length
            if (!shouldUpgrade) return false
            val updated = current.copy(
                command = candidate,
                updatedAtMs = nowProvider()
            )
            _activeTask.value = updated
            upsertRecentTaskLocked(updated)
            persistenceDelegate?.persistTaskSnapshot(updated)
            return true
        }
    }

    /**
     * Appends structured verification evidence without marking completion yet.
     */
    fun appendEvidence(taskId: String, entry: EvidenceEntry): Boolean {
        synchronized(lock) {
            val current = _activeTask.value ?: return false
            if (current.taskId != taskId) return false
            val updated = current.copy(
                evidenceLogs = (current.evidenceLogs + entry).takeLast(24),
                evidenceSummary = entry.detail,
                updatedAtMs = nowProvider()
            )
            _activeTask.value = updated
            upsertRecentTaskLocked(updated)
            persistenceDelegate?.persistTaskSnapshot(updated)
        }
        emitUniqueEvent(
            eventId = "ev_${taskId}_${entry.id}",
            taskId = taskId,
            type = AutomationEventType.EVIDENCE_RECORDED,
            state = _activeTask.value?.state ?: TaskExecutionState.VERIFYING,
            message = entry.detail,
            outcome = entry.outcome
        )
        return true
    }

    /**
     * Resolves a task strictly based on [VerificationOutcome].
     * VerificationOutcome.UNKNOWN NEVER maps to TaskExecutionState.SUCCESS!
     */
    fun completeWithVerification(
        taskId: String,
        outcome: VerificationOutcome,
        summary: String,
        evidenceLogs: List<EvidenceEntry> = emptyList(),
        holdDurationMs: Long? = null
    ): CentralTaskState? {
        val now = nowProvider()
        val resolvedState = when (outcome) {
            VerificationOutcome.VERIFIED_SUCCESS -> TaskExecutionState.SUCCESS
            VerificationOutcome.VERIFIED_FAILURE,
            VerificationOutcome.PARTIAL_SUCCESS,
            VerificationOutcome.VERIFICATION_TIMEOUT,
            VerificationOutcome.UNKNOWN -> TaskExecutionState.FAILED
        }
        val effectiveHoldMs = holdDurationMs ?: if (resolvedState == TaskExecutionState.SUCCESS) {
            DEFAULT_TERMINAL_HOLD_MS
        } else {
            FAILURE_TERMINAL_HOLD_MS
        }

        val updated: CentralTaskState
        val isDuplicateTerminal: Boolean
        synchronized(lock) {
            val current = _activeTask.value
            val targetBase = when {
                current != null && current.taskId == taskId -> current
                current != null && !current.state.isTerminal -> return null // Stale task cannot overwrite active newer task
                else -> _recentTasks.value.firstOrNull { it.taskId == taskId } ?: return null
            }

            isDuplicateTerminal = !handledTerminalTaskIds.add(taskId)
            val mergedEvidence = (targetBase.evidenceLogs + evidenceLogs).distinctBy { it.id }.takeLast(24)
            updated = targetBase.copy(
                state = resolvedState,
                progressPercent = if (resolvedState == TaskExecutionState.SUCCESS) 100 else targetBase.progressPercent.coerceAtLeast(10),
                currentStep = summary.ifBlank { resolvedState.label },
                verificationOutcome = outcome,
                evidenceSummary = summary,
                evidenceLogs = mergedEvidence,
                errorMessage = if (resolvedState == TaskExecutionState.FAILED) summary else null,
                updatedAtMs = now,
                terminalHoldUntilMs = now + effectiveHoldMs
            )

            _activeTask.value = updated
            upsertRecentTaskLocked(updated)
            if (!isDuplicateTerminal) {
                recordOutcomeMetricsLocked(outcome)
            }
            persistenceDelegate?.persistTaskSnapshot(updated)
            persistenceDelegate?.markTaskCompletedOrCancelled(taskId, resolvedState, outcome)

            scheduleTerminalClearLocked(taskId, effectiveHoldMs)
        }

        val eventType = when (outcome) {
            VerificationOutcome.VERIFIED_SUCCESS -> AutomationEventType.TASK_VERIFIED_SUCCESS
            VerificationOutcome.PARTIAL_SUCCESS -> AutomationEventType.TASK_PARTIAL_SUCCESS
            else -> AutomationEventType.TASK_VERIFIED_FAILURE
        }
        val variation = if (outcome == VerificationOutcome.VERIFIED_SUCCESS) {
            successVariationCounter.incrementAndGet() % 3
        } else {
            0
        }
        emitUniqueEvent(
            eventId = "term_${taskId}_${outcome.name}",
            taskId = taskId,
            type = eventType,
            state = resolvedState,
            message = summary,
            outcome = outcome,
            variationSeed = variation
        )
        return updated
    }

    fun cancelTask(taskId: String, reason: String = "Cancelled by user"): Boolean {
        val now = nowProvider()
        val updated: CentralTaskState
        val isFirstTerminal: Boolean
        synchronized(lock) {
            val current = _activeTask.value
            val targetBase = when {
                current != null && current.taskId == taskId -> current
                else -> _recentTasks.value.firstOrNull { it.taskId == taskId } ?: return false
            }
            isFirstTerminal = handledTerminalTaskIds.add(taskId)
            updated = targetBase.copy(
                state = TaskExecutionState.CANCELLED,
                currentStep = reason,
                errorMessage = reason,
                updatedAtMs = now,
                terminalHoldUntilMs = 0L
            )
            if (current?.taskId == taskId) {
                terminalClearJob?.cancel()
                terminalClearJob = null
                _activeTask.value = null
            }
            upsertRecentTaskLocked(updated)
            if (isFirstTerminal) {
                val m = _dashboardMetrics.value
                _dashboardMetrics.value = m.copy(cancelledExcludedCount = m.cancelledExcludedCount + 1)
            }
            persistenceDelegate?.persistTaskSnapshot(updated)
            persistenceDelegate?.markTaskCompletedOrCancelled(taskId, TaskExecutionState.CANCELLED, targetBase.verificationOutcome)
        }
        emitUniqueEvent(
            eventId = "cancel_$taskId",
            taskId = taskId,
            type = AutomationEventType.TASK_CANCELLED,
            state = TaskExecutionState.CANCELLED,
            message = reason
        )
        return true
    }

    fun recordDeduplicatedCommandExcluded(command: String, intent: String) {
        synchronized(lock) {
            val m = _dashboardMetrics.value
            _dashboardMetrics.value = m.copy(deduplicatedExcludedCount = m.deduplicatedExcludedCount + 1)
        }
    }

    fun updatePendingNetworkCount(count: Int) {
        synchronized(lock) {
            val m = _dashboardMetrics.value
            if (m.pendingNetworkCount != count) {
                _dashboardMetrics.value = m.copy(pendingNetworkCount = count.coerceAtLeast(0))
            }
        }
    }

    /**
     * Restores recent history and AT MOST ONE unfinished active task on app/service startup.
     * Completed or cancelled tasks are NEVER re-executed and never replace a newer active task.
     */
    fun restoreFromPersistence(
        savedTasks: List<CentralTaskState>,
        pendingNetworkCount: Int = 0
    ): CentralTaskState? {
        val now = nowProvider()
        var restoredActive: CentralTaskState? = null
        synchronized(lock) {
            var verifiedSuccess = 0
            var verifiedFail = 0
            var partial = 0
            var timeout = 0
            var unknownRejected = 0
            var cancelled = 0
            var dedup = 0

            val ordered = savedTasks.sortedByDescending { it.updatedAtMs }.take(MAX_RECENT_TASKS)
            ordered.forEach { t ->
                if (t.isDeduplicated) {
                    dedup++
                } else if (t.state == TaskExecutionState.CANCELLED) {
                    cancelled++
                    handledTerminalTaskIds.add(t.taskId)
                } else if (t.state.isTerminal) {
                    handledTerminalTaskIds.add(t.taskId)
                    when (t.verificationOutcome) {
                        VerificationOutcome.VERIFIED_SUCCESS -> verifiedSuccess++
                        VerificationOutcome.VERIFIED_FAILURE -> verifiedFail++
                        VerificationOutcome.PARTIAL_SUCCESS -> partial++
                        VerificationOutcome.VERIFICATION_TIMEOUT -> timeout++
                        VerificationOutcome.UNKNOWN -> unknownRejected++
                    }
                }
            }

            _recentTasks.value = ordered
            _dashboardMetrics.value = DashboardMetrics(
                verifiedSuccessCount = verifiedSuccess,
                verifiedFailureCount = verifiedFail,
                partialSuccessCount = partial,
                verificationTimeoutCount = timeout,
                unknownRejectedCount = unknownRejected,
                cancelledExcludedCount = cancelled,
                deduplicatedExcludedCount = dedup,
                pendingNetworkCount = pendingNetworkCount.coerceAtLeast(0)
            )

            // Restore only if no newer active task already exists in RAM
            if (_activeTask.value == null) {
                val unfinished = ordered.firstOrNull { !it.state.isTerminal && it.state != TaskExecutionState.IDLE }
                if (unfinished != null) {
                    val normalizedState = when (unfinished.state) {
                        TaskExecutionState.EXECUTING,
                        TaskExecutionState.PLANNING,
                        TaskExecutionState.VERIFYING,
                        TaskExecutionState.INITIALIZING -> {
                            if (unfinished.requiresNetwork) TaskExecutionState.WAITING_FOR_NETWORK
                            else TaskExecutionState.RETRYING
                        }
                        else -> unfinished.state
                    }
                    restoredActive = unfinished.copy(
                        state = normalizedState,
                        currentStep = "Restored (${normalizedState.label})",
                        updatedAtMs = now
                    )
                    _activeTask.value = restoredActive
                }
            }
        }

        restoredActive?.let { restored ->
            emitUniqueEvent(
                eventId = "restore_${restored.taskId}_${restored.updatedAtMs}",
                taskId = restored.taskId,
                type = AutomationEventType.TASK_RESTORED,
                state = restored.state,
                message = restored.command
            )
        }
        return restoredActive
    }

    /**
     * Dismisses the terminal Dynamic Island card early (e.g., user tapped Dismiss/End).
     */
    fun dismissTerminalTask(taskId: String? = null) {
        synchronized(lock) {
            val current = _activeTask.value ?: return
            if (taskId != null && current.taskId != taskId) return
            if (current.state.isTerminal) {
                terminalClearJob?.cancel()
                terminalClearJob = null
                _activeTask.value = null
            }
        }
    }

    /**
     * Immediately clears any active or terminal-hold task when the user hangs up
     * so Dynamic Island & floating overlay widgets dismiss completely on standby.
     */
    fun clearOnHangUp(reason: String = "Hung up by user") {
        val currentToCancel: CentralTaskState?
        synchronized(lock) {
            terminalClearJob?.cancel()
            terminalClearJob = null
            currentToCancel = _activeTask.value
            _activeTask.value = null
        }
        if (currentToCancel != null && !currentToCancel.state.isTerminal) {
            cancelTask(currentToCancel.taskId, reason = reason)
        }
    }

    /**
     * Evaluates whether Dynamic Island should currently be visible even outside MainActivity
     * and even if voice session is OFF.
     */
    fun hasVisibleTask(nowMs: Long = nowProvider()): Boolean {
        return _activeTask.value?.shouldDisplayInOverlay(nowMs) == true
    }

    /**
     * Safely triggers event emission with strict eventId deduplication.
     */
    fun emitUniqueEvent(
        eventId: String,
        taskId: String,
        type: AutomationEventType,
        state: TaskExecutionState,
        message: String = "",
        outcome: VerificationOutcome? = null,
        variationSeed: Int = 0
    ): Boolean {
        synchronized(lock) {
            if (!seenEventIds.add(eventId)) {
                return false
            }
            if (seenEventIds.size > MAX_SEEN_EVENTS) {
                val oldest = seenEventIds.firstOrNull()
                if (oldest != null) seenEventIds.remove(oldest)
            }
        }
        _events.tryEmit(
            AutomationEvent(
                eventId = eventId,
                taskId = taskId,
                type = type,
                state = state,
                message = message,
                outcome = outcome,
                variationSeed = variationSeed,
                timestampMs = nowProvider()
            )
        )
        return true
    }

    private fun scheduleTerminalClearLocked(taskId: String, holdMs: Long) {
        terminalClearJob?.cancel()
        terminalClearJob = scope.launch {
            delay(holdMs)
            synchronized(lock) {
                val current = _activeTask.value
                if (current != null && current.taskId == taskId && current.state.isTerminal) {
                    _activeTask.value = null
                }
            }
        }
    }

    private fun upsertRecentTaskLocked(task: CentralTaskState) {
        val list = _recentTasks.value.toMutableList()
        val idx = list.indexOfFirst { it.taskId == task.taskId }
        if (idx >= 0) {
            list[idx] = task
        } else {
            list.add(0, task)
        }
        _recentTasks.value = list.take(MAX_RECENT_TASKS)
    }

    private fun recordOutcomeMetricsLocked(outcome: VerificationOutcome) {
        val m = _dashboardMetrics.value
        _dashboardMetrics.value = when (outcome) {
            VerificationOutcome.VERIFIED_SUCCESS -> m.copy(verifiedSuccessCount = m.verifiedSuccessCount + 1)
            VerificationOutcome.VERIFIED_FAILURE -> m.copy(verifiedFailureCount = m.verifiedFailureCount + 1)
            VerificationOutcome.PARTIAL_SUCCESS -> m.copy(partialSuccessCount = m.partialSuccessCount + 1)
            VerificationOutcome.VERIFICATION_TIMEOUT -> m.copy(verificationTimeoutCount = m.verificationTimeoutCount + 1)
            VerificationOutcome.UNKNOWN -> m.copy(unknownRejectedCount = m.unknownRejectedCount + 1)
        }
    }
}
