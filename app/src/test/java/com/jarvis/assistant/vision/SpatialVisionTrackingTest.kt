package com.jarvis.assistant.vision

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.jarvis.assistant.teaching.TeachingVoiceCommandRouter
import com.jarvis.assistant.ui.theme.LocalReduceMotion
import com.jarvis.assistant.vision.camera.CameraMotionEstimator
import com.jarvis.assistant.vision.camera.CameraPreviewMetrics
import com.jarvis.assistant.vision.camera.CameraScaleMode
import com.jarvis.assistant.vision.camera.CameraTransformMath
import com.jarvis.assistant.vision.camera.FrameSyncMetadata
import com.jarvis.assistant.vision.camera.GeminiVisionRestClient
import com.jarvis.assistant.vision.camera.ObjectIdentityManager
import com.jarvis.assistant.vision.camera.SpatialObjectTracker
import com.jarvis.assistant.vision.camera.TrackingLifecycleState
import com.jarvis.assistant.vision.camera.VerificationStatus
import com.jarvis.assistant.vision.camera.VisionCameraCoordinator
import com.jarvis.assistant.vision.camera.VisionCameraOverlayCompose
import com.jarvis.assistant.vision.camera.VisionFilterCategory
import com.jarvis.assistant.vision.camera.VisionLandmark
import com.jarvis.assistant.vision.camera.VisionLandmarkEdge
import com.jarvis.assistant.vision.camera.VisionMark
import com.jarvis.assistant.vision.camera.VisionObjectType
import com.jarvis.assistant.vision.camera.VisionShapeKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SpatialVisionTrackingTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `camera motion estimator separates global pan while rejecting moving foreground outlier`() {
        val w = 32
        val h = 24
        val prev = FloatArray(w * h) { idx ->
            val x = idx % w
            val y = idx / w
            // Rich textured background grid pattern
            if ((x % 4 == 0) || (y % 4 == 0)) 0.8f else 0.2f
        }
        // Shift entire background right by 1 cell AND move only center foreground block left
        val curr = FloatArray(w * h) { idx ->
            val x = idx % w
            val y = idx / w
            val bgX = (x - 1).coerceAtLeast(0)
            val bg = if ((bgX % 4 == 0) || (y % 4 == 0)) 0.8f else 0.2f
            if (x in 11..19 && y in 8..15) {
                if ((x + y) % 2 == 0) 0.95f else 0.05f
            } else {
                bg
            }
        }

        val est = CameraMotionEstimator.estimateGlobalMotion(prev, curr, w, h)
        assertTrue("Expected positive global X pan ~1/32, got ${est.camDxNorm}", est.camDxNorm > 0.015f)
        assertTrue("Expected >= 4 consensus background blocks, got ${est.inlierBlocks}", est.inlierBlocks >= 4)
        assertFalse(est.isSceneCut)
    }

    @Test
    fun `spatial tracker locks on independently moving patch when camera is stationary`() {
        val tracker = SpatialObjectTracker()
        val w = 32
        val h = 24
        val staticBg = { x: Int, y: Int -> if ((x + y) % 5 == 0) 0.3f else 0.1f }

        // Textured target centered around norm (0.35..0.55, 0.30..0.55)
        fun renderFrame(shiftXCells: Int): FloatArray {
            return FloatArray(w * h) { idx ->
                val x = idx % w
                val y = idx / w
                val x0 = 11 + shiftXCells
                val x1 = 17 + shiftXCells
                if (x in x0..x1 && y in 7..13) {
                    if (x == (x0 + x1) / 2 || y == 10) 0.95f else 0.15f
                } else {
                    staticBg(x, y)
                }
            }
        }

        val f1 = renderFrame(0)
        val initialDet = listOf(
            VisionMark(
                id = "obj_a",
                leftNorm = 11f / w,
                topNorm = 7f / h,
                rightNorm = 18f / w,
                bottomNorm = 14f / h,
                label = "Keys",
                type = VisionObjectType.OBJECT_BOX,
                shape = VisionShapeKind.POLYGON
            )
        )
        tracker.reconcileDetections(
            incoming = initialDet,
            frameMeta = FrameSyncMetadata(1L, 1_000_000L, 1L),
            replaceExisting = true,
            yGrid = f1,
            gridW = w,
            gridH = h,
            nowMs = 1_000L
        )

        // Move object right by 1 cell while camera stays stationary (camDx=0)
        val f2 = renderFrame(1)
        val step1 = tracker.trackFrame(
            yGrid = f2,
            gridW = w,
            gridH = h,
            frameMeta = FrameSyncMetadata(2L, 35_000_000L, 1L),
            motionEstimate = CameraMotionEstimator.CameraMotionEstimate(camDxNorm = 0f, camDyNorm = 0f, confidence = 0.9f),
            nowMs = 1_050L
        )
        val tracked = step1.marks.first()
        assertTrue(
            "Expected tracked centerX to follow independent object move right (orig=${initialDet.first().centerXNorm}, now=${tracked.centerXNorm})",
            tracked.centerXNorm > initialDet.first().centerXNorm + 0.008f
        )
        assertTrue("Expected positive local velocity vx, got ${tracked.velocityXNorm}", tracked.velocityXNorm > 0f)
    }

    @Test
    fun `identity manager prevents ID swap between two nearby similar pens`() {
        val prevTracks = listOf(
            ObjectIdentityManager.TrackSignature(
                stableId = "pen_1",
                type = VisionObjectType.ELONGATED_OBJECT,
                label = "Blue Pen",
                categoryTag = "pen",
                leftNorm = 0.15f, topNorm = 0.25f, rightNorm = 0.45f, bottomNorm = 0.31f,
                predictedCxNorm = 0.30f, predictedCyNorm = 0.28f
            ),
            ObjectIdentityManager.TrackSignature(
                stableId = "pen_2",
                type = VisionObjectType.ELONGATED_OBJECT,
                label = "Black Pen",
                categoryTag = "pen",
                leftNorm = 0.55f, topNorm = 0.60f, rightNorm = 0.85f, bottomNorm = 0.66f,
                predictedCxNorm = 0.70f, predictedCyNorm = 0.63f
            )
        )

        // Incoming detections in reversed list order with slight motion
        val incomingReversed = listOf(
            VisionMark("vision_0", 0.56f, 0.61f, 0.86f, 0.67f, "Black Pen", VisionObjectType.ELONGATED_OBJECT, VisionShapeKind.CAPSULE),
            VisionMark("vision_1", 0.16f, 0.26f, 0.46f, 0.32f, "Blue Pen", VisionObjectType.ELONGATED_OBJECT, VisionShapeKind.CAPSULE)
        )

        val assigned = ObjectIdentityManager.assignIdentities(incomingReversed, prevTracks)
        assertEquals(2, assigned.size)
        assertEquals("pen_2", assigned[0].stableId)
        assertEquals("pen_1", assigned[1].stableId)
        assertNotEquals(assigned[0].stableId, assigned[1].stableId)
    }

    @Test
    fun `occlusion recovery preserves ID when target returns and reports LOST honestly after timeout`() {
        val tracker = SpatialObjectTracker()
        val mark = VisionMark("pen_1", 0.20f, 0.30f, 0.50f, 0.36f, "Pen", VisionObjectType.ELONGATED_OBJECT, VisionShapeKind.CAPSULE)

        tracker.reconcileDetections(
            incoming = listOf(mark),
            frameMeta = FrameSyncMetadata(1L, 1_000L, 1L),
            replaceExisting = true,
            nowMs = 1_000L
        )

        // Disappears for 400ms -> TEMPORARILY_OCCLUDED -> REACQUIRING (keeps pen_1 alive)
        val duringOcc = tracker.reconcileDetections(
            incoming = emptyList(),
            frameMeta = FrameSyncMetadata(2L, 400_000_000L, 1L),
            replaceExisting = true,
            nowMs = 1_450L
        )
        assertEquals(1, duringOcc.marks.size)
        assertEquals("pen_1", duringOcc.marks.first().stableId)
        assertTrue(
            duringOcc.marks.first().trackingState in setOf(
                TrackingLifecycleState.TEMPORARILY_OCCLUDED,
                TrackingLifecycleState.REACQUIRING
            )
        )
        assertEquals(VerificationStatus.UNCERTAIN, duringOcc.marks.first().verificationStatus)

        // Reappears -> TRACKING_RESTORED with original ID
        val restored = tracker.reconcileDetections(
            incoming = listOf(mark.copy(id = "vision_99", leftNorm = 0.22f, rightNorm = 0.52f)),
            frameMeta = FrameSyncMetadata(3L, 800_000_000L, 1L),
            replaceExisting = true,
            nowMs = 1_650L
        )
        assertEquals("pen_1", restored.marks.first().stableId)
        assertEquals(TrackingLifecycleState.TRACKING_RESTORED, restored.marks.first().trackingState)
        assertTrue(restored.restoredIds.contains("pen_1"))

        // Now disappear past OCCLUSION_LOST_TIMEOUT_MS (>1650ms) -> honest LOST, then purged after grace window
        tracker.reconcileDetections(emptyList(), FrameSyncMetadata(4L, 1_000_000_000L, 1L), true, nowMs = 2_000L)
        val lostStep = tracker.reconcileDetections(emptyList(), FrameSyncMetadata(5L, 3_000_000_000L, 1L), true, nowMs = 3_900L)
        assertEquals(TrackingLifecycleState.LOST, lostStep.marks.first().trackingState)
        assertEquals(VerificationStatus.LOST, lostStep.marks.first().verificationStatus)
        assertTrue(lostStep.lostLabels.contains("Pen"))

        val purged = tracker.reconcileDetections(emptyList(), FrameSyncMetadata(6L, 4_000_000_000L, 1L), true, nowMs = 4_600L)
        assertTrue("Stale LOST mark must be removed after grace period", purged.marks.isEmpty())
    }

    @Test
    fun `coordinator rejects stale frameId and previous cameraSessionEpoch after flip`() {
        VisionCameraCoordinator.clearMarks()
        VisionCameraCoordinator.setCameraOpen(true)
        val epoch1 = VisionCameraCoordinator.currentSessionEpoch()
        val f1 = VisionCameraCoordinator.nextFrameSyncMetadata()
        val f2 = VisionCameraCoordinator.nextFrameSyncMetadata()

        VisionCameraCoordinator.updateMarksFromModel(
            incoming = listOf(VisionMark("new_book", 0.1f, 0.2f, 0.5f, 0.6f, "Book", VisionObjectType.BOOK)),
            frameId = f2.frameId,
            sessionEpoch = epoch1
        )
        assertEquals(1, VisionCameraCoordinator.marks.value.size)

        // Older frame f1 must be rejected cleanly
        VisionCameraCoordinator.updateMarksFromModel(
            incoming = listOf(VisionMark("stale_obj", 0.6f, 0.6f, 0.8f, 0.8f, "Old", VisionObjectType.OBJECT_BOX)),
            frameId = f1.frameId,
            sessionEpoch = epoch1
        )
        assertEquals("Book", VisionCameraCoordinator.marks.value.first().label)

        // Flip camera -> old epoch1 results must be rejected
        VisionCameraCoordinator.onCameraSessionFlip()
        assertTrue(VisionCameraCoordinator.marks.value.isEmpty())
        VisionCameraCoordinator.updateMarksFromModel(
            incoming = listOf(VisionMark("old_cam_obj", 0.1f, 0.1f, 0.3f, 0.3f, "BackCamOnly", VisionObjectType.OBJECT_BOX)),
            frameId = f2.frameId + 5,
            sessionEpoch = epoch1
        )
        assertTrue("Old session epoch updates must not bleed onto flipped camera", VisionCameraCoordinator.marks.value.isEmpty())
        VisionCameraCoordinator.setCameraOpen(false)
    }

    @Test
    fun `gemini rest parser extracts hand polygon and skeleton joint edges`() {
        val json = """
            {
              "summary": "একটি হাত শনাক্ত হয়েছে",
              "objects": [
                {
                  "id": "hand_main",
                  "label": "Hand",
                  "category": "hand",
                  "type": "hand",
                  "shape": "polygon",
                  "confidence": 0.95,
                  "left": 0.2, "top": 0.2, "right": 0.7, "bottom": 0.85,
                  "points": [[0.25,0.8],[0.2,0.5],[0.45,0.2],[0.7,0.5]],
                  "landmarks": [
                    {"name": "wrist", "x": 0.45, "y": 0.82},
                    {"name": "index_mcp", "x": 0.42, "y": 0.52},
                    {"name": "index_pip", "x": 0.41, "y": 0.38},
                    {"name": "index_tip", "x": 0.40, "y": 0.22},
                    {"name": "thumb_tip", "x": 0.22, "y": 0.48}
                  ]
                }
              ]
            }
        """.trimIndent()

        val parsed = GeminiVisionRestClient.parseStructuredJsonText(json)
        assertNotNull(parsed)
        val hand = parsed!!.marks.first()
        assertEquals(VisionObjectType.HAND, hand.type)
        assertEquals(VisionShapeKind.POLYGON, hand.shape)
        assertEquals(5, hand.landmarks.size)
        assertTrue("Expected inferred finger skeleton edges", hand.landmarkEdges.isNotEmpty())
        assertTrue(VisionFilterCategory.HAND.matches(hand))
    }

    @Test
    fun `front camera mirroring and FILL_CENTER scale transform landmarks cleanly`() {
        val metrics = CameraPreviewMetrics(
            previewWidthPx = 1000f,
            previewHeightPx = 1000f,
            sourceImageWidthPx = 1000f,
            sourceImageHeightPx = 1000f,
            isFrontCamera = true,
            scaleMode = CameraScaleMode.FILL_CENTER
        )
        val mapped = CameraTransformMath.normalizedLandmarksToPreviewPixels(
            landmarks = listOf(VisionLandmark("index_tip", 0.20f, 0.30f)),
            metrics = metrics,
            applyRotation = false
        )
        assertEquals(1, mapped.size)
        assertEquals(800f, mapped.first().first, 1.5f)
        assertEquals(300f, mapped.first().second, 1.5f)
    }

    @Test
    fun `glassmorphic spatial vision overlay renders filter rail status pill skeleton and pill labels`() {
        val marks = listOf(
            VisionMark(
                id = "pen_1",
                leftNorm = 0.30f, topNorm = 0.45f, rightNorm = 0.62f, bottomNorm = 0.54f,
                label = "Pen",
                type = VisionObjectType.ELONGATED_OBJECT,
                shape = VisionShapeKind.CAPSULE,
                angleDeg = -22f,
                trackingState = TrackingLifecycleState.TRACKING_CONFIRMED,
                verificationStatus = VerificationStatus.VERIFIED
            ),
            VisionMark(
                id = "hand_1",
                leftNorm = 0.65f, topNorm = 0.55f, rightNorm = 0.90f, bottomNorm = 0.90f,
                label = "Hand",
                type = VisionObjectType.HAND,
                shape = VisionShapeKind.POLYGON,
                pointsNorm = listOf(0.65f to 0.88f, 0.68f to 0.56f, 0.88f to 0.58f, 0.89f to 0.89f),
                landmarks = listOf(
                    VisionLandmark("wrist", 0.77f, 0.88f),
                    VisionLandmark("index_tip", 0.72f, 0.58f)
                ),
                landmarkEdges = listOf(VisionLandmarkEdge(0, 1))
            )
        )

        var selectedFilter: VisionFilterCategory? = null
        var trackToggled = false
        composeRule.setContent {
            CompositionLocalProvider(LocalReduceMotion provides true) {
                Box(modifier = Modifier.size(390.dp, 844.dp)) {
                    VisionCameraOverlayCompose(
                        marks = marks,
                        selectedMarkIds = setOf("pen_1"),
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
                        activeFilter = VisionFilterCategory.ALL,
                        onSelectFilter = { selectedFilter = it },
                        isContinuousTrackingEnabled = true,
                        onToggleContinuousTracking = { trackToggled = true }
                    )
                }
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("vision_status_pill").assertIsDisplayed()
        composeRule.onNodeWithTag("vision_filter_rail").assertIsDisplayed()
        composeRule.onNodeWithTag("vision_filter_pen").performClick()
        assertEquals(VisionFilterCategory.PEN, selectedFilter)

        composeRule.onNodeWithTag("vision_track_toggle_btn").performClick()
        assertTrue(trackToggled)

        composeRule.onNodeWithTag("vision_mark_pen_1").assertIsDisplayed()
        composeRule.onNodeWithTag("vision_mark_label_pen_1").assertIsDisplayed()
        composeRule.onNodeWithTag("vision_mark_hand_1").assertIsDisplayed()
    }

    @Test
    fun `bangla spatial voice commands cycle similar objects toggle tracking and unmark targets`() {
        val context = RuntimeEnvironment.getApplication()
        VisionCameraCoordinator.clearMarks()
        VisionCameraCoordinator.setCameraOpen(true)
        VisionCameraCoordinator.updateMarksFromModel(
            incoming = listOf(
                VisionMark("pen_1", 0.1f, 0.3f, 0.35f, 0.36f, "Blue Pen", VisionObjectType.ELONGATED_OBJECT, VisionShapeKind.CAPSULE),
                VisionMark("pen_2", 0.55f, 0.3f, 0.80f, 0.36f, "Red Pen", VisionObjectType.ELONGATED_OBJECT, VisionShapeKind.CAPSULE),
                VisionMark("person_1", 0.35f, 0.5f, 0.65f, 0.9f, "Person", VisionObjectType.PERSON, VisionShapeKind.ROUNDED_RECT)
            ),
            summary = "দুটি কলম এবং একজন মানুষ"
        )
        VisionCameraCoordinator.toggleMarkSelection("pen_1", multiSelect = false)

        // Cycle to the other pen
        val cycleReply = TeachingVoiceCommandRouter.tryHandleLocalCommand(context, "অন্য পেনটা সিলেক্ট করো")
        assertNotNull(cycleReply)
        assertTrue(VisionCameraCoordinator.selectedMarkIds.value.contains("pen_2"))

        // Ask what it is -> describes selected Red Pen cleanly
        val whatReply = TeachingVoiceCommandRouter.tryHandleLocalCommand(context, "এটা কী?")
        assertNotNull(whatReply)
        assertTrue(whatReply!!.contains("Red Pen"))

        // Stop tracking / Start tracking
        assertNotNull(TeachingVoiceCommandRouter.tryHandleLocalCommand(context, "ট্র্যাকিং বন্ধ করো"))
        assertFalse(VisionCameraCoordinator.isContinuousTrackingEnabled.value)
        assertNotNull(TeachingVoiceCommandRouter.tryHandleLocalCommand(context, "ট্র্যাকিং চালু রাখো"))
        assertTrue(VisionCameraCoordinator.isContinuousTrackingEnabled.value)

        // Unmark current
        assertNotNull(TeachingVoiceCommandRouter.tryHandleLocalCommand(context, "এটার উপর মার্ক সরাও"))
        assertFalse(VisionCameraCoordinator.marks.value.any { it.id == "pen_2" })

        // Filter only people
        assertNotNull(TeachingVoiceCommandRouter.tryHandleLocalCommand(context, "শুধু মানুষগুলো মার্ক করো"))
        assertEquals(VisionFilterCategory.PERSON, VisionCameraCoordinator.activeFilterCategory.value)
        assertEquals(1, VisionCameraCoordinator.marks.value.size)
        assertEquals("person_1", VisionCameraCoordinator.marks.value.first().id)

        // Clear all marks
        assertNotNull(TeachingVoiceCommandRouter.tryHandleLocalCommand(context, "এই মার্কটা ক্লিয়ার করো"))
        assertTrue(VisionCameraCoordinator.marks.value.isEmpty())
        VisionCameraCoordinator.setCameraOpen(false)
    }

    @Test
    fun `on-device vision engine rejects uniform wall or blank frames with zero hallucinated proposals`() {
        val engine = com.jarvis.assistant.vision.camera.OnDeviceVisionEngine()
        val blankWall = android.graphics.Bitmap.createBitmap(64, 64, android.graphics.Bitmap.Config.ARGB_8888)
        blankWall.eraseColor(android.graphics.Color.rgb(225, 224, 220))

        assertFalse(
            "Flat wall bitmap must be rejected by visual texture check",
            engine.hasSufficientVisualTexture(blankWall, 0.05f, 0.05f, 0.95f, 0.95f)
        )
        assertTrue(
            "Uniform blank wall must produce zero phantom marks",
            engine.processUprightBitmap(blankWall).isEmpty()
        )

        val textured = android.graphics.Bitmap.createBitmap(64, 64, android.graphics.Bitmap.Config.ARGB_8888)
        textured.eraseColor(android.graphics.Color.rgb(220, 220, 220))
        for (y in 20..44) {
            for (x in 20..44) {
                textured.setPixel(x, y, android.graphics.Color.rgb(25, 45, 90))
            }
        }
        assertTrue(
            "High-contrast real object patch must pass visual texture check",
            engine.hasSufficientVisualTexture(textured, 0.1f, 0.1f, 0.9f, 0.9f)
        )
        engine.close()
        blankWall.recycle()
        textured.recycle()
    }

    @Test
    fun `tracker prunes unconfirmed proposals quickly while keeping verified tracks until real disappearance`() {
        val tracker = SpatialObjectTracker()
        val proposal = VisionMark(
            id = "ml_obj_1",
            stableId = "ml_obj_1",
            leftNorm = 0.2f, topNorm = 0.2f, rightNorm = 0.4f, bottomNorm = 0.4f,
            label = "Object",
            type = VisionObjectType.OBJECT_BOX,
            isOnDeviceProposal = true
        )
        val verifiedGemini = VisionMark(
            id = "gemini_mug",
            stableId = "gemini_mug",
            leftNorm = 0.55f, topNorm = 0.5f, rightNorm = 0.75f, bottomNorm = 0.72f,
            label = "Cup",
            type = VisionObjectType.OBJECT_BOX,
            isOnDeviceProposal = false
        )

        tracker.reconcileDetections(
            incoming = listOf(verifiedGemini),
            frameMeta = FrameSyncMetadata(1L, 1_000_000L, 1L),
            replaceExisting = true,
            nowMs = 1_000L
        )
        tracker.mergeOnDeviceProposals(listOf(proposal), FrameSyncMetadata(2L, 2_000_000L, 1L), nowMs = 1_050L)
        assertEquals(2, tracker.currentMarks().size)

        // When unconfirmed proposal vanishes past PROPOSAL_STALE_EXPIRE_MS, prune removes ONLY unconfirmed proposal
        val changed = tracker.pruneStaleUnconfirmedProposals(emptySet(), nowMs = 1_650L)
        assertTrue(changed)
        val remaining = tracker.currentMarks()
        assertEquals(1, remaining.size)
        assertEquals("gemini_mug", remaining.first().stableId)

        // Adding another unconfirmed proposal and calling clearUnconfirmedProposals clears it immediately
        tracker.mergeOnDeviceProposals(listOf(proposal), FrameSyncMetadata(3L, 3_000_000L, 1L), nowMs = 1_700L)
        assertEquals(2, tracker.currentMarks().size)
        assertTrue(tracker.clearUnconfirmedProposals())
        assertEquals(1, tracker.currentMarks().size)
    }

    @Test
    fun `gemini rest parser treats empty objects array honestly without hallucinating targets`() {
        val emptyJson = """{"summary":"","objects":[]}"""
        val parsed = GeminiVisionRestClient.parseStructuredJsonText(emptyJson)
        assertNotNull(parsed)
        assertTrue("Empty wall/desk JSON must yield 0 marks", parsed!!.marks.isEmpty())
    }
}
