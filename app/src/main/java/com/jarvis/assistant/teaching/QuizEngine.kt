package com.jarvis.assistant.teaching

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Module 4: Quiz Engine.
 * Strict coroutine-safe State Machine:
 *   IDLE -> SHOWING_OPTIONS -> EXPLAINING -> CONTINUOUS_RUNNING
 *
 * - Wrong option: soft red + X + short reason
 * - Correct option: soft green + check
 * - Explanation order: vocabulary -> meaning -> grammar -> example
 * - Controls: Pause, Resume, Stop, Skip, Repeat
 * - Cancellation guarantee: on coroutine cancellation never starts the next item.
 */
class QuizEngine(
    private val scope: CoroutineScope,
    private val stepDurationMs: Long = 1_600L,
    private val onSpeakSegment: (suspend (text: String, step: ExplanationStep?) -> Unit)? = null,
    private val onFocusTarget: ((targetId: String, category: HighlightCategory) -> Unit)? = null
) {

    private val _state = MutableStateFlow<QuizState>(QuizState.Idle)
    val state: StateFlow<QuizState> = _state.asStateFlow()

    private val _isPaused = MutableStateFlow(false)
    val isPaused: StateFlow<Boolean> = _isPaused.asStateFlow()

    private val _completedItemIds = MutableStateFlow<List<String>>(emptyList())
    val completedItemIds: StateFlow<List<String>> = _completedItemIds.asStateFlow()

    private var activeJob: Job? = null
    private var continuousQueue: List<QuizItem> = emptyList()
    private var continuousIndex: Int = 0
    private var isContinuousMode: Boolean = false
    private var waitForStepCommand: Boolean = false
    private var stepGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
    private var currentSingleItem: QuizItem? = null
    private var lastExplanationStepIndex: Int = 0
    private var lastWasCorrect: Boolean = true

    fun startSingleQuiz(item: QuizItem, waitForNextCommand: Boolean = false) {
        cancelActiveJobOnly()
        isContinuousMode = false
        waitForStepCommand = waitForNextCommand
        continuousQueue = listOf(item)
        continuousIndex = 0
        currentSingleItem = item
        _isPaused.value = false
        _state.value = QuizState.ShowingOptions(item = item)
        if (item.targetId.isNotBlank()) {
            onFocusTarget?.invoke(item.targetId, HighlightCategory.IMPORTANT)
        }
    }

    fun startContinuous(items: List<QuizItem>, autoAdvanceFromOptionDelayMs: Long = 900L) {
        if (items.isEmpty()) {
            stop()
            return
        }
        cancelActiveJobOnly()
        isContinuousMode = true
        waitForStepCommand = false
        continuousQueue = items
        continuousIndex = 0
        currentSingleItem = items.first()
        _isPaused.value = false
        _completedItemIds.value = emptyList()
        launchContinuousFrom(index = 0, autoAdvanceDelayMs = autoAdvanceFromOptionDelayMs)
    }

    /**
     * Switches immediately into Continuous coroutine mode when the user says "Continuous"
     * or taps the Continuous glass control.
     */
    fun switchToContinuous(items: List<QuizItem> = continuousQueue) {
        val queue = items.ifEmpty { listOfNotNull(currentSingleItem) }
        if (queue.isEmpty()) return
        val cur = _state.value
        if (cur is QuizState.Explaining && activeJob?.isActive == true) {
            continuousQueue = queue
            isContinuousMode = true
            waitForStepCommand = false
            _isPaused.value = false
            _state.value = QuizState.ContinuousRunning(
                queue = queue,
                currentIndex = continuousIndex.coerceIn(0, queue.lastIndex),
                isPaused = false,
                subState = cur.copy(isPaused = false, waitingForNextCommand = false)
            )
            stepGate?.complete(Unit)
            stepGate = null
            return
        }
        stepGate?.complete(Unit)
        stepGate = null
        startContinuous(queue, autoAdvanceFromOptionDelayMs = 650L)
    }

    /**
     * Advances from the current explanation step in Step-by-Step mode when the user
     * gives the next command ("পরেরটা" / "next" / tap Next).
     */
    fun nextStep() {
        val cur = _state.value
        if (cur is QuizState.ShowingOptions) {
            val correct = cur.item.options.firstOrNull { it.isCorrect } ?: cur.item.options.firstOrNull()
            if (correct != null) {
                selectOption(correct.id)
                return
            }
        }
        stepGate?.complete(Unit)
        stepGate = null
    }

    fun selectOption(optionId: String) {
        val current = _state.value
        val showing = when (current) {
            is QuizState.ShowingOptions -> current
            is QuizState.ContinuousRunning -> current.subState as? QuizState.ShowingOptions
            else -> null
        } ?: return

        val chosen = showing.item.options.firstOrNull { it.id == optionId } ?: return
        val isCorrect = chosen.isCorrect
        val reason = if (isCorrect) {
            "সঠিক উত্তর!"
        } else {
            chosen.wrongReason.ifBlank { "ভুল উত্তর — সঠিক ব্যাখ্যা নিচে দেখুন" }
        }
        lastWasCorrect = isCorrect

        val updatedShowing = showing.copy(
            selectedOptionId = chosen.id,
            isCorrectSelection = isCorrect,
            feedbackReason = reason
        )
        _state.value = if (isContinuousMode) {
            QuizState.ContinuousRunning(
                queue = continuousQueue,
                currentIndex = continuousIndex,
                isPaused = _isPaused.value,
                subState = updatedShowing
            )
        } else {
            updatedShowing
        }

        if (showing.item.targetId.isNotBlank()) {
            onFocusTarget?.invoke(
                showing.item.targetId,
                if (isCorrect) HighlightCategory.QUIZ_CORRECT else HighlightCategory.QUIZ_WRONG
            )
        }

        // Transition SHOWING_OPTIONS -> EXPLAINING following strict order
        startExplanationSequence(item = showing.item, isCorrect = isCorrect, startStepIdx = 0)
    }

    fun pause() {
        if (_state.value is QuizState.Idle) return
        _isPaused.value = true
        cancelActiveJobOnly()
        when (val cur = _state.value) {
            is QuizState.Explaining -> {
                _state.value = cur.copy(isPaused = true)
            }
            is QuizState.ContinuousRunning -> {
                val sub = (cur.subState as? QuizState.Explaining)?.copy(isPaused = true) ?: cur.subState
                _state.value = cur.copy(isPaused = true, subState = sub)
            }
            else -> Unit
        }
    }

    fun resume() {
        if (!_isPaused.value) return
        _isPaused.value = false
        when (val cur = _state.value) {
            is QuizState.Explaining -> {
                startExplanationSequence(
                    item = cur.item,
                    isCorrect = cur.isCorrectSelection,
                    startStepIdx = lastExplanationStepIndex
                )
            }
            is QuizState.ContinuousRunning -> {
                val sub = cur.subState
                if (sub is QuizState.Explaining) {
                    startExplanationSequence(
                        item = sub.item,
                        isCorrect = sub.isCorrectSelection,
                        startStepIdx = lastExplanationStepIndex
                    )
                } else {
                    launchContinuousFrom(index = continuousIndex, autoAdvanceDelayMs = 450L)
                }
            }
            else -> Unit
        }
    }

    fun stop() {
        cancelActiveJobOnly()
        isContinuousMode = false
        waitForStepCommand = false
        continuousQueue = emptyList()
        continuousIndex = 0
        currentSingleItem = null
        lastExplanationStepIndex = 0
        _isPaused.value = false
        _state.value = QuizState.Idle
    }

    fun skip() {
        cancelActiveJobOnly()
        _isPaused.value = false
        if (isContinuousMode && continuousQueue.isNotEmpty()) {
            val next = continuousIndex + 1
            if (next < continuousQueue.size) {
                continuousIndex = next
                launchContinuousFrom(index = next, autoAdvanceDelayMs = 600L)
            } else {
                stop()
            }
        } else {
            stop()
        }
    }

    fun repeat() {
        cancelActiveJobOnly()
        _isPaused.value = false
        val item = if (isContinuousMode) {
            continuousQueue.getOrNull(continuousIndex)
        } else {
            currentSingleItem
        } ?: return

        lastExplanationStepIndex = 0
        if (isContinuousMode) {
            launchContinuousFrom(index = continuousIndex, autoAdvanceDelayMs = 600L)
        } else {
            startSingleQuiz(item, waitForNextCommand = waitForStepCommand)
        }
    }

    private fun startExplanationSequence(
        item: QuizItem,
        isCorrect: Boolean,
        startStepIdx: Int
    ) {
        cancelActiveJobOnly()
        activeJob = scope.launch {
            try {
                val steps = ExplanationStep.ORDERED
                val completed = steps.take(startStepIdx).toMutableSet()
                for (idx in startStepIdx until steps.size) {
                    if (!isActive || _isPaused.value) return@launch
                    lastExplanationStepIndex = idx
                    val step = steps[idx]
                    val explaining = QuizState.Explaining(
                        item = item,
                        isCorrectSelection = isCorrect,
                        currentStep = step,
                        completedSteps = completed.toSet(),
                        isPaused = false,
                        waitingForNextCommand = false
                    )
                    _state.value = if (isContinuousMode) {
                        QuizState.ContinuousRunning(
                            queue = continuousQueue,
                            currentIndex = continuousIndex,
                            isPaused = false,
                            subState = explaining
                        )
                    } else {
                        explaining
                    }
                    val note = item.noteFor(step)
                    if (note.isNotBlank() && onSpeakSegment != null) {
                        onSpeakSegment.invoke(note, step)
                    } else if (!waitForStepCommand) {
                        delay(stepDurationMs)
                    }
                    if (!isActive || _isPaused.value) return@launch

                    // In step-by-step mode, wait cleanly for next user command ("পরেরটা"/Next)
                    if (!isContinuousMode && waitForStepCommand && idx < steps.lastIndex) {
                        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
                        stepGate = gate
                        _state.value = explaining.copy(waitingForNextCommand = true)
                        gate.await()
                        stepGate = null
                        if (!isActive || _isPaused.value) return@launch
                    }
                    completed += step
                }

                // Mark item completed
                _completedItemIds.value = _completedItemIds.value + item.id

                // Only advance if continuous AND coroutine is still active & unpaused
                if (isContinuousMode && isActive && !_isPaused.value) {
                    val nextIdx = continuousIndex + 1
                    if (nextIdx < continuousQueue.size) {
                        continuousIndex = nextIdx
                        runContinuousItem(index = nextIdx, autoAdvanceDelayMs = 600L)
                    } else {
                        isContinuousMode = false
                        _state.value = QuizState.Idle
                    }
                } else if (!isContinuousMode && waitForStepCommand && isActive && !_isPaused.value) {
                    // Hold final step cleanly until user taps Stop or Next
                    val finalGate = kotlinx.coroutines.CompletableDeferred<Unit>()
                    stepGate = finalGate
                    val curExp = _state.value as? QuizState.Explaining
                    if (curExp != null) {
                        _state.value = curExp.copy(
                            completedSteps = completed.toSet(),
                            waitingForNextCommand = true
                        )
                    }
                    finalGate.await()
                    stepGate = null
                    stop()
                }
            } catch (ce: CancellationException) {
                // Critical rule: on coroutine cancellation, NEVER start the next item.
                throw ce
            }
        }
    }

    private fun launchContinuousFrom(index: Int, autoAdvanceDelayMs: Long) {
        cancelActiveJobOnly()
        activeJob = scope.launch {
            try {
                runContinuousItem(index = index, autoAdvanceDelayMs = autoAdvanceDelayMs)
            } catch (ce: CancellationException) {
                throw ce
            }
        }
    }

    private suspend fun runContinuousItem(index: Int, autoAdvanceDelayMs: Long) {
        var idx = index
        while (idx < continuousQueue.size) {
            if (!kotlinx.coroutines.currentCoroutineContext().isActive || _isPaused.value) return
            continuousIndex = idx
            val item = continuousQueue[idx]
            currentSingleItem = item
            lastExplanationStepIndex = 0

            val showing = QuizState.ShowingOptions(item = item)
            _state.value = QuizState.ContinuousRunning(
                queue = continuousQueue,
                currentIndex = idx,
                isPaused = false,
                subState = showing
            )
            if (item.targetId.isNotBlank()) {
                onFocusTarget?.invoke(item.targetId, HighlightCategory.IMPORTANT)
            }

            delay(autoAdvanceDelayMs)
            if (!kotlinx.coroutines.currentCoroutineContext().isActive || _isPaused.value) return

            // Highlight correct answer before entering EXPLAINING
            val correctOpt = item.options.firstOrNull { it.isCorrect }
            val revealed = showing.copy(
                selectedOptionId = correctOpt?.id,
                isCorrectSelection = true,
                feedbackReason = "সঠিক উত্তর!"
            )
            _state.value = QuizState.ContinuousRunning(
                queue = continuousQueue,
                currentIndex = idx,
                isPaused = false,
                subState = revealed
            )

            val steps = ExplanationStep.ORDERED
            val completed = mutableSetOf<ExplanationStep>()
            for (stepIdx in steps.indices) {
                if (!kotlinx.coroutines.currentCoroutineContext().isActive || _isPaused.value) return
                lastExplanationStepIndex = stepIdx
                val step = steps[stepIdx]
                val explaining = QuizState.Explaining(
                    item = item,
                    isCorrectSelection = true,
                    currentStep = step,
                    completedSteps = completed.toSet(),
                    isPaused = false
                )
                _state.value = QuizState.ContinuousRunning(
                    queue = continuousQueue,
                    currentIndex = idx,
                    isPaused = false,
                    subState = explaining
                )
                val note = item.noteFor(step)
                if (note.isNotBlank() && onSpeakSegment != null) {
                    onSpeakSegment.invoke(note, step)
                } else {
                    delay(stepDurationMs)
                }
                if (!kotlinx.coroutines.currentCoroutineContext().isActive || _isPaused.value) return
                completed += step
            }
            _completedItemIds.value = _completedItemIds.value + item.id
            idx++
        }
        isContinuousMode = false
        _state.value = QuizState.Idle
    }

    private fun cancelActiveJobOnly() {
        stepGate?.cancel()
        stepGate = null
        activeJob?.cancel()
        activeJob = null
    }
}
