package com.jarvis.assistant.teaching

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.material3.Text
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import com.jarvis.assistant.ui.teaching.StudySectionItem
import com.jarvis.assistant.ui.teaching.StudyTeachingScreen
import com.jarvis.assistant.ui.theme.LocalReduceMotion
import com.jarvis.assistant.vision.camera.CameraPreviewMetrics
import com.jarvis.assistant.vision.camera.MathStep
import com.jarvis.assistant.vision.camera.VisionCameraCoordinator
import com.jarvis.assistant.vision.camera.VisionCameraOverlayCompose
import com.jarvis.assistant.vision.camera.VisionMark
import com.jarvis.assistant.vision.camera.VisionObjectType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TeachingAndVisionComposeUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `study screen auto-scrolls to offscreen target and settles pointer inside bounds`() {
        val focusEngine = SmartFocusEngine()
        val highlightEngine = HighlightEngine()
        val sections = (0..9).map { idx ->
            StudySectionItem(
                id = "section_$idx",
                title = "Lesson Section $idx",
                body = "Grammar and vocabulary concepts explained clearly for section $idx with enough content to fill vertical viewport height cleanly."
            )
        }
        highlightEngine.setHighlights(
            listOf(
                HighlightRangeSpec("v0", TextRange(0, 7), HighlightCategory.GRAMMAR, targetId = "section_0"),
                HighlightRangeSpec("v1", TextRange(12, 22), HighlightCategory.VOCABULARY, targetId = "section_0")
            )
        )

        lateinit var quizEngine: QuizEngine
        composeRule.setContent {
            val scope = rememberCoroutineScope()
            quizEngine = QuizEngine(scope)
            val syncEngine = AudioSyncEngine(scope, highlightEngine)
            CompositionLocalProvider(LocalReduceMotion provides true) {
                Box(modifier = Modifier.size(360.dp, 460.dp)) {
                    StudyTeachingScreen(
                        title = "Study",
                        sections = sections,
                        focusEngine = focusEngine,
                        highlightEngine = highlightEngine,
                        quizEngine = quizEngine,
                        audioSyncEngine = syncEngine,
                        onBack = {},
                        onOpenCamera = {},
                        onStartAudioSync = {},
                        onStartSampleQuiz = {}
                    )
                }
            }
        }

        composeRule.waitForIdle()
        // Focus deep offscreen target section_8 -> must trigger auto-scroll and single-settle pointer inside bounds
        composeRule.runOnUiThread {
            focusEngine.requestFocus(
                FocusTargetRequest(
                    targetId = "section_8",
                    queryText = "section 8",
                    autoScroll = true,
                    category = HighlightCategory.VOCABULARY
                )
            )
        }
        composeRule.mainClock.advanceTimeBy(1_500L)
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("study_item_section_8").assertIsDisplayed()
        val resolved = focusEngine.resolvedTarget.value
        assertNotNull(resolved)
        assertEquals("section_8", resolved!!.targetId)
        assertTrue(resolved.verifiedInsideBounds)
        assertTrue(
            ValidationRecoveryEngine.isPointerInsideBounds(
                resolved.centerInOverlay,
                resolved.boundsInOverlay
            )
        )
    }

    @Test
    fun `pointer re-measures and stays inside target bounds across container resize and rotation`() {
        val focusEngine = SmartFocusEngine()
        val highlightEngine = HighlightEngine()
        var containerSize by mutableStateOf(380.dp to 720.dp)
        var mutationVersion by mutableIntStateOf(0)

        composeRule.setContent {
            val scope = rememberCoroutineScope()
            val quizEngine = QuizEngine(scope)
            CompositionLocalProvider(LocalReduceMotion provides true) {
                Box(modifier = Modifier.size(containerSize.first, containerSize.second)) {
                    Box(
                        modifier = Modifier
                            .size(width = 180.dp, height = 72.dp)
                            .onGloballyPositioned { coords ->
                                focusEngine.registerTarget(
                                    id = "rot_target",
                                    textContent = "Target Block",
                                    coordinates = coords
                                )
                                mutationVersion++
                            }
                            .testTag("rot_target_box")
                    )
                    PointerAndHighlightOverlay(
                        focusEngine = focusEngine,
                        highlightEngine = highlightEngine,
                        quizEngine = quizEngine,
                        surfaceMode = TeachingSurfaceMode.TEACHING_IN_APP,
                        layoutMutationVersion = mutationVersion
                    )
                }
            }
        }

        composeRule.runOnUiThread {
            focusEngine.requestFocus(FocusTargetRequest(targetId = "rot_target"))
        }
        composeRule.mainClock.advanceTimeBy(250L)
        composeRule.waitForIdle()
        val portraitTarget = focusEngine.resolvedTarget.value
        assertNotNull(portraitTarget)
        assertTrue(portraitTarget!!.verifiedInsideBounds)

        // Simulate landscape rotation & resize
        composeRule.runOnUiThread {
            containerSize = 720.dp to 360.dp
            mutationVersion++
        }
        composeRule.mainClock.advanceTimeBy(250L)
        composeRule.waitForIdle()
        val landscapeTarget = focusEngine.resolvedTarget.value
        assertNotNull(landscapeTarget)
        assertTrue(landscapeTarget!!.verifiedInsideBounds)
        assertTrue(landscapeTarget.boundsInOverlay.right <= 720f * composeRule.density.density + 2f)
    }

    @Test
    fun `quiz panel pause and stop cancel continuous execution cleanly`() {
        val focusEngine = SmartFocusEngine()
        val highlightEngine = HighlightEngine()
        lateinit var quizEngine: QuizEngine

        val item1 = QuizItem(
            id = "q1",
            prompt = "Pick the verb",
            options = listOf(
                QuizOption("a", "analyze", true),
                QuizOption("b", "blue", false, "Adjective, not a verb")
            ),
            vocabularyNote = "Analyze vocab",
            meaningNote = "Break into parts",
            grammarNote = "Transitive verb",
            exampleNote = "Analyze the chart."
        )
        val item2 = item1.copy(id = "q2", prompt = "Pick the noun")

        composeRule.setContent {
            val scope = rememberCoroutineScope()
            quizEngine = QuizEngine(scope, stepDurationMs = 400L)
            CompositionLocalProvider(LocalReduceMotion provides true) {
                PointerAndHighlightOverlay(
                    focusEngine = focusEngine,
                    highlightEngine = highlightEngine,
                    quizEngine = quizEngine,
                    surfaceMode = TeachingSurfaceMode.TEACHING_OVERLAY
                )
            }
        }

        composeRule.runOnUiThread {
            quizEngine.startContinuous(listOf(item1, item2), autoAdvanceFromOptionDelayMs = 200L)
        }
        composeRule.mainClock.advanceTimeBy(120L)
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("quiz_glass_panel").assertIsDisplayed()
        composeRule.onNodeWithTag("quiz_pause_resume_btn").performClick()
        composeRule.waitForIdle()
        assertTrue(quizEngine.isPaused.value)

        // Resume then stop cancels all continuous quiz work cleanly
        composeRule.onNodeWithTag("quiz_pause_resume_btn").performClick()
        composeRule.waitForIdle()
        assertFalse(quizEngine.isPaused.value)

        composeRule.onNodeWithTag("quiz_stop_btn").performClick()
        composeRule.waitForIdle()
        assertEquals(QuizState.Idle, quizEngine.state.value)
        assertFalse(quizEngine.isPaused.value)
    }

    @Test
    fun `multi highlight renders vocabulary grammar and audio sync ranges on wrapped text with zero overlap`() {
        val line1 = "Quantum entanglement links particles."
        val line2 = "Grammar clauses connect ideas clearly."
        val line3 = "Audio sync follows every spoken phrase."
        val sampleText = "$line1\n$line2\n$line3"
        val line2Start = line1.length + 1
        val line3Start = line2Start + line2.length + 1
        val specs = listOf(
            HighlightRangeSpec("vocab_1", TextRange(0, 20), HighlightCategory.VOCABULARY, alpha = 0.24f),
            HighlightRangeSpec("overlap_sync", TextRange(8, 26), HighlightCategory.AUDIO_SYNC, alpha = 0.28f),
            HighlightRangeSpec(
                "grammar_1",
                TextRange(line2Start, line3Start + 10),
                HighlightCategory.GRAMMAR,
                alpha = 0.20f
            )
        )
        var capturedLayout: TextLayoutResult? = null

        composeRule.setContent {
            Box(modifier = Modifier.size(width = 320.dp, height = 300.dp)) {
                Text(
                    text = sampleText,
                    onTextLayout = { capturedLayout = it }
                )
            }
        }
        composeRule.waitForIdle()

        val layout = capturedLayout
        assertNotNull(layout)
        val resolvedBoxes = HighlightEngine.computeLayoutHighlightBoxes(
            textLayoutResult = layout!!,
            specs = specs,
            textLength = sampleText.length
        )
        assertTrue(
            "Expected >= 3 highlight boxes (actual=${resolvedBoxes.size}, lines=${layout!!.lineCount}, boxes=${resolvedBoxes.map { it.id to it.rect }})",
            resolvedBoxes.size >= 3
        )
        resolvedBoxes.forEach { box ->
            assertTrue("Alpha must stay in 15-30% readable range", box.alpha in 0.15f..0.30f)
        }
        for (i in resolvedBoxes.indices) {
            for (j in i + 1 until resolvedBoxes.size) {
                assertFalse(
                    "Resolved highlight boxes $i and $j overlapped",
                    ValidationRecoveryEngine.rectsCollide(resolvedBoxes[i].rect, resolvedBoxes[j].rect, tolerancePx = 0.1f)
                )
            }
        }
    }

    @Test
    fun `vision camera marks render adaptive shapes select targets and track device movement without orb tether`() {
        val sampleMarks = listOf(
            VisionMark("word_1", 0.20f, 0.25f, 0.35f, 0.31f, "Force", VisionObjectType.WORD),
            VisionMark("eq_1", 0.20f, 0.40f, 0.65f, 0.48f, "F = ma", VisionObjectType.MATH_EXPRESSION),
            VisionMark("dot_1", 0.70f, 0.60f, 0.71f, 0.61f, "decimal", VisionObjectType.SMALL_OBJECT)
        )
        VisionCameraCoordinator.clearMarks()
        VisionCameraCoordinator.setCameraOpen(true)
        VisionCameraCoordinator.updateMarksFromModel(
            incoming = sampleMarks,
            mathSteps = listOf(MathStep(1, "F = 5 * 2", "Multiply mass and acceleration")),
            summary = "Solved Newton's Second Law"
        )
        var metricsState by mutableStateOf(
            CameraPreviewMetrics(
                previewWidthPx = 1080f,
                previewHeightPx = 1920f,
                sourceImageWidthPx = 1080f,
                sourceImageHeightPx = 1920f,
                density = 2f
            )
        )
        val marksState = mutableStateOf(VisionCameraCoordinator.marks.value)
        val selectedState = mutableStateOf(setOf<String>())

        composeRule.setContent {
            CompositionLocalProvider(LocalReduceMotion provides true) {
                Box(modifier = Modifier.size(360.dp, 640.dp)) {
                    VisionCameraOverlayCompose(
                        marks = marksState.value,
                        selectedMarkIds = selectedState.value,
                        mathSteps = VisionCameraCoordinator.mathSteps.value,
                        analysisSummary = VisionCameraCoordinator.analysisSummary.value,
                        previewMetrics = metricsState,
                        isPaused = false,
                        isAnalyzing = false,
                        flashEnabled = false,
                        onSelectMark = { id ->
                            VisionCameraCoordinator.toggleMarkSelection(id, multiSelect = true)
                            selectedState.value = VisionCameraCoordinator.selectedMarkIds.value
                        },
                        onCapture = {},
                        onFlipCamera = {},
                        onToggleFlash = {},
                        onTogglePause = {},
                        onClearMarks = {},
                        onClose = {}
                    )
                }
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("vision_camera_overlay_root").assertIsDisplayed()
        composeRule.onNodeWithTag("vision_mark_word_1").assertIsDisplayed()
        composeRule.onNodeWithTag("vision_mark_eq_1").assertIsDisplayed()
        composeRule.onNodeWithTag("vision_mark_dot_1").assertIsDisplayed()
        composeRule.onNodeWithTag("vision_math_steps_panel").assertIsDisplayed()

        // Simulate device movement + rotation and confirm marks shift predictably on target
        composeRule.runOnUiThread {
            VisionCameraCoordinator.compensateDeviceMotion(deltaXNorm = 0.08f, deltaYNorm = 0.05f)
            marksState.value = VisionCameraCoordinator.marks.value
            metricsState = metricsState.copy(previewWidthPx = 1920f, previewHeightPx = 1080f, rotationDegrees = 90)
        }
        composeRule.waitForIdle()

        val movedEq = VisionCameraCoordinator.marks.value.first { it.id == "eq_1" }
        assertEquals(0.28f, movedEq.leftNorm, 0.005f)
        assertEquals(0.45f, movedEq.topNorm, 0.005f)

        // Teaching coordinator surface mode in VISION_CAMERA never attaches orb tether focus
        assertEquals(TeachingSurfaceMode.VISION_CAMERA, TeachingOverlayCoordinator.surfaceMode.value)
        assertEquals(null, TeachingOverlayCoordinator.focusEngine.resolvedTarget.value)
        VisionCameraCoordinator.setCameraOpen(false)
    }

    @Test
    fun `bengali voice command router handles continuous next step and vision errors gracefully`() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        TeachingOverlayCoordinator.stopAllWork()
        TeachingOverlayCoordinator.setStudyContent(
            title = "বাংলা পাঠ",
            bodyText = "প্রথম বাক্যে আলো ও শক্তির সম্পর্ক বোঝানো হয়েছে। দ্বিতীয় বাক্যে ব্যাকরণগত গঠন দেখানো হয়েছে।"
        )

        // Saying "Continuous" starts continuous teaching immediately with 0 latency
        val replyContinuous = TeachingVoiceCommandRouter.tryHandleLocalCommand(context, "Continuous")
        assertNotNull(replyContinuous)
        assertTrue(TeachingOverlayCoordinator.quizEngine.state.value is QuizState.ContinuousRunning)

        // Saying "থামাও" stops continuous loop cleanly
        val replyStop = TeachingVoiceCommandRouter.tryHandleLocalCommand(context, "থামাও")
        assertNotNull(replyStop)
        assertEquals(QuizState.Idle, TeachingOverlayCoordinator.quizEngine.state.value)

        // Vision Camera Bengali error banner renders and Retry/Dismiss actions work
        var retried = false
        var dismissed = false
        composeRule.setContent {
            CompositionLocalProvider(LocalReduceMotion provides true) {
                Box(modifier = Modifier.size(360.dp, 640.dp)) {
                    VisionCameraOverlayCompose(
                        marks = emptyList(),
                        selectedMarkIds = emptySet(),
                        mathSteps = emptyList(),
                        analysisSummary = "",
                        previewMetrics = CameraPreviewMetrics(1080f, 1920f, 1080f, 1920f, density = 2f),
                        isPaused = false,
                        isAnalyzing = false,
                        flashEnabled = false,
                        onSelectMark = {},
                        onCapture = {},
                        onFlipCamera = {},
                        onToggleFlash = {},
                        onTogglePause = {},
                        onClearMarks = {},
                        onClose = {},
                        errorMessageBn = "ছবি বিশ্লেষণ করা যায়নি। পরিষ্কার আলোতে আবার চেষ্টা করুন।",
                        onRetryError = { retried = true },
                        onDismissError = { dismissed = true }
                    )
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("vision_error_banner").assertIsDisplayed()
        composeRule.onNodeWithTag("vision_error_retry_btn").performClick()
        composeRule.onNodeWithTag("vision_error_dismiss_btn").performClick()
        assertTrue(retried)
        assertTrue(dismissed)
    }

    @Test
    fun `vision overlay exposes book reading glass controls and screen overlay renders capsule and polygon marks`() {
        val marks = listOf(
            VisionMark(
                id = "pen_cap",
                leftNorm = 0.60f,
                topNorm = 0.25f,
                rightNorm = 0.72f,
                bottomNorm = 0.70f,
                label = "কলম",
                type = VisionObjectType.ELONGATED_OBJECT,
                shape = com.jarvis.assistant.vision.camera.VisionShapeKind.CAPSULE,
                angleDeg = 32f
            ),
            VisionMark(
                id = "line_1",
                leftNorm = 0.10f,
                topNorm = 0.30f,
                rightNorm = 0.55f,
                bottomNorm = 0.36f,
                label = "প্রথম লাইন",
                type = VisionObjectType.LINE
            )
        )
        var bookContinuousTapped = false
        var bookNextTapped = false

        composeRule.setContent {
            CompositionLocalProvider(LocalReduceMotion provides true) {
                Box(modifier = Modifier.size(360.dp, 640.dp)) {
                    VisionCameraOverlayCompose(
                        marks = marks,
                        selectedMarkIds = emptySet(),
                        mathSteps = emptyList(),
                        analysisSummary = "বই ও কলম পাওয়া গেছে",
                        previewMetrics = CameraPreviewMetrics(1080f, 1920f, 1080f, 1920f, density = 2f),
                        isPaused = false,
                        isAnalyzing = false,
                        flashEnabled = false,
                        isBookContinuous = false,
                        onSelectMark = {},
                        onCapture = {},
                        onFlipCamera = {},
                        onToggleFlash = {},
                        onTogglePause = {},
                        onClearMarks = {},
                        onToggleBookContinuous = { bookContinuousTapped = true },
                        onNextBookLine = { bookNextTapped = true },
                        onClose = {}
                    )
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("vision_mark_pen_cap").assertIsDisplayed()
        composeRule.onNodeWithTag("vision_book_continuous_btn").assertIsDisplayed().performClick()
        composeRule.onNodeWithTag("vision_book_next_line_btn").assertIsDisplayed().performClick()
        assertTrue(bookContinuousTapped)
        assertTrue(bookNextTapped)
    }

    @Test
    fun `screen overlay renders external capsule and polygon highlights cleanly`() {
        val focusEngine = SmartFocusEngine()
        val highlightEngine = HighlightEngine()
        highlightEngine.mergeExternalBoxes(
            listOf(
                ExternalHighlightBox(
                    id = "ext_poly",
                    normBounds = NormalizedRect01(0.10f, 0.20f, 0.50f, 0.50f),
                    category = HighlightCategory.IMPORTANT,
                    preferredShape = SelectionShapeKind.POLYGON,
                    pointsNorm = listOf(0.10f to 0.20f, 0.50f to 0.22f, 0.48f to 0.50f, 0.12f to 0.48f)
                ),
                ExternalHighlightBox(
                    id = "ext_cap",
                    normBounds = NormalizedRect01(0.60f, 0.30f, 0.72f, 0.70f),
                    category = HighlightCategory.VOCABULARY,
                    preferredShape = SelectionShapeKind.CAPSULE,
                    angleDeg = 25f
                )
            )
        )
        composeRule.setContent {
            val scope = rememberCoroutineScope()
            val quizEngine = QuizEngine(scope)
            CompositionLocalProvider(LocalReduceMotion provides true) {
                Box(modifier = Modifier.size(360.dp, 640.dp)) {
                    PointerAndHighlightOverlay(
                        focusEngine = focusEngine,
                        highlightEngine = highlightEngine,
                        quizEngine = quizEngine,
                        surfaceMode = TeachingSurfaceMode.TEACHING_OVERLAY
                    )
                }
            }
        }
        composeRule.waitForIdle()
        assertEquals(2, highlightEngine.externalBoxes.value.size)
    }

    @Test
    fun `camera optical luma shift recovers directional pan and rejects static zero frame`() {
        val gridW = 16
        val gridH = 12
        val prev = FloatArray(gridW * gridH) { idx ->
            val x = idx % gridW
            val y = idx / gridW
            if (x in 5..8 && y in 4..7) 0.9f else 0.1f
        }

        // Static frame must return zero shift
        val staticShift = com.jarvis.assistant.vision.camera.CameraTransformMath.estimateLumaShiftNorm(
            prev,
            prev.copyOf(),
            gridW,
            gridH
        )
        assertEquals(0f, staticShift.first, 0.001f)
        assertEquals(0f, staticShift.second, 0.001f)

        // Scene shifted right by 1 cell and down by 1 cell
        val shifted = FloatArray(gridW * gridH) { idx ->
            val x = idx % gridW
            val y = idx / gridW
            if (x in 6..9 && y in 5..8) 0.9f else 0.1f
        }
        val panShift = com.jarvis.assistant.vision.camera.CameraTransformMath.estimateLumaShiftNorm(
            prev,
            shifted,
            gridW,
            gridH
        )
        assertTrue("Expected positive X shift (~1/16), got ${panShift.first}", panShift.first > 0.03f)
        assertTrue("Expected positive Y shift (~1/12), got ${panShift.second}", panShift.second > 0.04f)
    }
}
