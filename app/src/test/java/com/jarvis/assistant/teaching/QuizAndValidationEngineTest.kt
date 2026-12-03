package com.jarvis.assistant.teaching

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.IntSize
import com.jarvis.assistant.audio.ElevenLabsAlignmentResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class QuizAndValidationEngineTest {

    private fun sampleItem(id: String): QuizItem = QuizItem(
        id = id,
        prompt = "Question $id",
        options = listOf(
            QuizOption("a", "Correct Choice", isCorrect = true),
            QuizOption("b", "Wrong Choice", isCorrect = false, wrongReason = "Incorrect part of speech")
        ),
        vocabularyNote = "vocab-$id",
        meaningNote = "meaning-$id",
        grammarNote = "grammar-$id",
        exampleNote = "example-$id",
        targetId = "sec_$id"
    )

    @Test
    fun `wrong option shows reason and explanation follows vocabulary meaning grammar example order`() = runTest {
        val spokenOrder = mutableListOf<ExplanationStep>()
        val engine = QuizEngine(
            scope = this,
            stepDurationMs = 50L,
            onSpeakSegment = { _, step ->
                if (step != null) spokenOrder += step
                delay(20L)
            }
        )
        val item = sampleItem("q1")
        engine.startSingleQuiz(item)
        assertTrue(engine.state.value is QuizState.ShowingOptions)

        engine.selectOption("b")
        runCurrent()
        val afterWrong = engine.state.value
        assertTrue(
            afterWrong is QuizState.ShowingOptions || afterWrong is QuizState.Explaining
        )
        if (afterWrong is QuizState.Explaining) {
            assertFalse(afterWrong.isCorrectSelection)
        }

        advanceUntilIdle()
        assertEquals(
            listOf(
                ExplanationStep.VOCABULARY,
                ExplanationStep.MEANING,
                ExplanationStep.GRAMMAR,
                ExplanationStep.EXAMPLE
            ),
            spokenOrder
        )
    }

    @Test
    fun `continuous mode skips zero items and cancellation never starts next item`() = runTest {
        val startedItems = mutableListOf<String>()
        val childScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val engine = QuizEngine(
            scope = childScope,
            stepDurationMs = 100L,
            onFocusTarget = { targetId, _ -> startedItems += targetId }
        )

        val q1 = sampleItem("1")
        val q2 = sampleItem("2")
        val q3 = sampleItem("3")
        engine.startContinuous(listOf(q1, q2, q3), autoAdvanceFromOptionDelayMs = 50L)
        advanceUntilIdle()

        assertEquals(listOf("1", "2", "3"), engine.completedItemIds.value)
        assertEquals(listOf("sec_1", "sec_2", "sec_3"), startedItems)
        assertEquals(QuizState.Idle, engine.state.value)

        // Now verify cancellation during an active explanation NEVER starts the next item
        val focusedAfterCancelTest = mutableListOf<String>()
        val cancelScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val cancelEngine = QuizEngine(
            scope = cancelScope,
            stepDurationMs = 100L,
            onSpeakSegment = { _, _ ->
                try {
                    delay(1_000L)
                } catch (ce: CancellationException) {
                    throw ce
                }
            },
            onFocusTarget = { targetId, _ -> focusedAfterCancelTest += targetId }
        )
        cancelEngine.startContinuous(listOf(q1, q2, q3), autoAdvanceFromOptionDelayMs = 50L)
        advanceTimeBy(120L)
        runCurrent()
        assertEquals(listOf("sec_1"), focusedAfterCancelTest)

        // Cancel coroutine work and stop -> q2 & q3 must never start
        cancelScope.cancel()
        cancelEngine.stop()
        advanceTimeBy(5_000L)
        assertEquals(listOf("sec_1"), focusedAfterCancelTest)
        assertTrue(cancelEngine.completedItemIds.value.isEmpty())
    }

    @Test
    fun `pause resume skip repeat controls behave deterministically`() = runTest {
        val engine = QuizEngine(scope = this, stepDurationMs = 100L)
        val q1 = sampleItem("1")
        val q2 = sampleItem("2")
        engine.startContinuous(listOf(q1, q2), autoAdvanceFromOptionDelayMs = 40L)
        advanceTimeBy(60L)
        runCurrent()

        engine.pause()
        assertTrue(engine.isPaused.value)
        val pausedState = engine.state.value as QuizState.ContinuousRunning
        assertTrue(pausedState.isPaused)

        engine.resume()
        assertFalse(engine.isPaused.value)

        engine.skip()
        runCurrent()
        val skippedState = engine.state.value as QuizState.ContinuousRunning
        assertEquals(1, skippedState.currentIndex)

        engine.repeat()
        runCurrent()
        val repeatedState = engine.state.value as QuizState.ContinuousRunning
        assertEquals(1, repeatedState.currentIndex)

        engine.stop()
        assertEquals(QuizState.Idle, engine.state.value)
    }

    @Test
    fun `validation engine enforces pointer inside bounds nudges collisions and falls back when unfound`() {
        val target = Rect(100f, 200f, 300f, 260f)
        val outside = Offset(50f, 350f)
        assertFalse(ValidationRecoveryEngine.isPointerInsideBounds(outside, target))
        val clamped = ValidationRecoveryEngine.ensurePointerInsideBounds(outside, target)
        assertTrue(ValidationRecoveryEngine.isPointerInsideBounds(clamped, target))

        // Occupied collision on right & top -> should nudge clear
        val viewport = Rect(0f, 0f, 1000f, 1000f)
        val blockingRight = Rect(300f, 200f, 360f, 260f)
        val blockingTop = Rect(170f, 150f, 230f, 196f)
        val nudged = ValidationRecoveryEngine.nudgeBadgeAvoidingCollisions(
            desiredBadgeSize = 28f to 28f,
            anchorBounds = target,
            occupiedRects = listOf(target, blockingRight, blockingTop),
            viewport = viewport
        )
        assertFalse(ValidationRecoveryEngine.rectsCollide(nudged, target))
        assertFalse(ValidationRecoveryEngine.rectsCollide(nudged, blockingRight))
        assertFalse(ValidationRecoveryEngine.rectsCollide(nudged, blockingTop))

        // No-mark fallback when target cannot be found
        val focusEngine = SmartFocusEngine()
        focusEngine.requestFocus(FocusTargetRequest(targetId = "non_existent", queryText = "missing"))
        val (resolved, needsScroll) = focusEngine.resolveCurrentTarget(IntSize(1080, 1920))
        assertNull(resolved)
        assertFalse(needsScroll)
    }

    @Test
    fun `highlight deconfliction removes overlaps and clamps alpha between 15 and 30 percent`() {
        val spec = HighlightRangeSpec(
            id = "vocab1",
            range = TextRange(0, 5),
            category = HighlightCategory.VOCABULARY,
            alpha = 0.85f
        )
        assertEquals(0.30f, spec.clampedAlpha, 0.001f)

        val b1 = ResolvedHighlightBox(
            id = "b1",
            rect = Rect(20f, 10f, 140f, 40f),
            category = HighlightCategory.AUDIO_SYNC,
            alpha = 0.28f
        )
        val b2 = ResolvedHighlightBox(
            id = "b2",
            rect = Rect(100f, 10f, 240f, 40f),
            category = HighlightCategory.GRAMMAR,
            alpha = 0.20f
        )
        val deconflicted = HighlightEngine.deconflictHighlightBoxes(listOf(b1, b2))
        assertEquals(2, deconflicted.size)
        assertFalse(ValidationRecoveryEngine.rectsCollide(deconflicted[0].rect, deconflicted[1].rect, tolerancePx = 0.1f))
    }

    @Test
    fun `audio sync engine supports ElevenLabs exact alignment and Gemini estimated timing fallback`() = runTest {
        val highlightEngine = HighlightEngine()
        val syncEngine = AudioSyncEngine(this, highlightEngine)
        val text = "Hello world. Grammar shines."

        // ElevenLabs alignment test
        val chars = text.map { it.toString() }
        val starts = List(chars.size) { i -> i * 0.10 }
        val ends = List(chars.size) { i -> (i + 1) * 0.10 }
        val (words, sentences) = AudioSyncEngine.buildTimelinesFromElevenLabs(
            text = text,
            alignment = ElevenLabsAlignmentResult(
                audioBytes = byteArrayOf(1, 2),
                characters = chars,
                startTimesSec = starts,
                endTimesSec = ends
            )
        )
        assertEquals(4, words.size)
        assertEquals(2, sentences.size)
        assertEquals("Hello", words[0].word)
        assertEquals(0L, words[0].startMs)

        // Estimated Gemini cadence fallback test
        syncEngine.startEstimatedTiming(text, wordsPerMinute = 150f)
        runCurrent()
        assertTrue(syncEngine.syncState.value.isPlaying)
        assertEquals("gemini_audio_estimate", syncEngine.syncState.value.sourceLabel)
        assertNotNull(syncEngine.syncState.value.activeWordRange)
        assertTrue(highlightEngine.highlights.value.any { it.id == AudioSyncEngine.SYNC_WORD_HIGHLIGHT_ID })

        syncEngine.stop()
        assertFalse(syncEngine.syncState.value.isPlaying)
    }

    @Test
    fun `step by step quiz waits for nextStep and switches smoothly to continuous mode`() = runTest {
        val childScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val spoken = mutableListOf<ExplanationStep>()
        val engine = QuizEngine(
            scope = childScope,
            stepDurationMs = 50L,
            onSpeakSegment = { _, step -> if (step != null) spoken += step }
        )
        val q1 = sampleItem("step_q1")

        engine.startSingleQuiz(q1, waitForNextCommand = true)
        runCurrent()
        assertTrue(engine.state.value is QuizState.ShowingOptions)

        engine.selectOption("a")
        advanceTimeBy(120L)
        runCurrent()
        val explaining1 = engine.state.value as? QuizState.Explaining
        assertNotNull(explaining1)
        assertEquals(ExplanationStep.VOCABULARY, explaining1!!.currentStep)
        assertTrue(explaining1.waitingForNextCommand)

        // Advance time without calling nextStep() -> must still wait at VOCABULARY
        advanceTimeBy(2_000L)
        runCurrent()
        assertEquals(listOf(ExplanationStep.VOCABULARY), spoken)

        // Advance one step manually
        engine.nextStep()
        advanceTimeBy(120L)
        runCurrent()
        assertEquals(listOf(ExplanationStep.VOCABULARY, ExplanationStep.MEANING), spoken)

        // Switch to Continuous mid-lesson -> auto-advances remaining steps to completion
        engine.switchToContinuous()
        advanceUntilIdle()
        assertEquals(
            listOf(
                ExplanationStep.VOCABULARY,
                ExplanationStep.MEANING,
                ExplanationStep.GRAMMAR,
                ExplanationStep.EXAMPLE
            ),
            spoken
        )
        assertEquals(QuizState.Idle, engine.state.value)
    }

    @Test
    fun `adaptive shape resolver pixel delta calculation and default 25 percent yellow highlight`() {
        val importantSpec = HighlightRangeSpec(
            id = "imp_1",
            range = TextRange(0, 6),
            category = HighlightCategory.IMPORTANT
        )
        assertEquals(0.25f, importantSpec.clampedAlpha, 0.001f)

        assertEquals(
            SelectionShapeKind.FOCUSED_DOT,
            SelectionShapeKind.resolveAdaptive(
                category = HighlightCategory.AUDIO_SYNC,
                queryText = "9",
                boundsWidthPx = 28f,
                boundsHeightPx = 28f,
                density = 2f
            )
        )
        assertEquals(
            SelectionShapeKind.CIRCLE,
            SelectionShapeKind.resolveAdaptive(
                category = HighlightCategory.VOCABULARY,
                queryText = "word",
                boundsWidthPx = 96f,
                boundsHeightPx = 52f,
                density = 2f
            )
        )
        assertEquals(
            SelectionShapeKind.ROUNDED_BOX,
            SelectionShapeKind.resolveAdaptive(
                category = HighlightCategory.GRAMMAR,
                queryText = "This is a complete grammar sentence.",
                boundsWidthPx = 420f,
                boundsHeightPx = 90f,
                density = 2f
            )
        )

        val delta = CoordinateTransformPipeline.computeCenterDeltaPx(
            markerCenter = Offset(105f, 198f),
            targetBounds = Rect(90f, 180f, 130f, 220f) // center = (110, 200)
        )
        assertEquals(5f, delta.x, 0.01f)
        assertEquals(2f, delta.y, 0.01f)
    }

    @Test
    fun `highlight engine merges unlimited screen boxes supports correctionOfId and keeps adaptive capsule or polygon`() {
        val engine = HighlightEngine()
        val initial = (1..14).map { idx ->
            ExternalHighlightBox(
                id = "m_$idx",
                normBounds = NormalizedRect01(
                    left = ((idx - 1) % 5) * 0.18f + 0.02f,
                    top = ((idx - 1) / 5) * 0.25f + 0.05f,
                    right = ((idx - 1) % 5) * 0.18f + 0.16f,
                    bottom = ((idx - 1) / 5) * 0.25f + 0.15f
                ),
                category = HighlightCategory.IMPORTANT,
                label = "Item $idx"
            )
        }
        engine.mergeExternalBoxes(initial, replaceExisting = true)
        assertEquals(14, engine.externalBoxes.value.size)

        // Correction replaces only the target ID in-place without dropping other 13 marks
        val correction = ExternalHighlightBox(
            id = "m_5_fix",
            normBounds = NormalizedRect01(0.75f, 0.10f, 0.89f, 0.20f),
            category = HighlightCategory.QUIZ_CORRECT,
            label = "Corrected",
            correctionOfId = "m_5"
        )
        engine.mergeExternalBoxes(listOf(correction), replaceExisting = false)
        assertEquals(14, engine.externalBoxes.value.size)
        assertFalse(engine.externalBoxes.value.any { it.id == "m_5" })
        assertTrue(engine.externalBoxes.value.any { it.id == "m_5_fix" })

        // Deconfliction drops near-duplicate >78% overlap while preserving distinct adjacent boxes
        val r1 = ResolvedHighlightBox("a", Rect(10f, 10f, 110f, 110f), HighlightCategory.VOCABULARY, alpha = 0.25f)
        val rDup = ResolvedHighlightBox("b", Rect(12f, 12f, 108f, 108f), HighlightCategory.IMPORTANT, alpha = 0.22f)
        val rOther = ResolvedHighlightBox("c", Rect(130f, 10f, 230f, 110f), HighlightCategory.GRAMMAR, alpha = 0.20f)
        val clean = HighlightEngine.deconflictExternalScreenBoxes(listOf(r1, rDup, rOther))
        assertEquals(2, clean.size)
        assertEquals(listOf("a", "c"), clean.map { it.id })

        // Shape adaptation for elongated capsule vs polygon vertices
        assertEquals(
            SelectionShapeKind.CAPSULE,
            SelectionShapeKind.resolveAdaptive(
                category = HighlightCategory.IMPORTANT,
                queryText = "কলম",
                boundsWidthPx = 300f,
                boundsHeightPx = 60f,
                density = 2f,
                angleDeg = 28f
            )
        )
        assertEquals(
            SelectionShapeKind.POLYGON,
            SelectionShapeKind.resolveAdaptive(
                category = HighlightCategory.IMPORTANT,
                queryText = "বই",
                boundsWidthPx = 200f,
                boundsHeightPx = 180f,
                density = 2f,
                pointsNorm = listOf(0.1f to 0.1f, 0.9f to 0.1f, 0.8f to 0.9f, 0.2f to 0.8f)
            )
        )
    }
}
