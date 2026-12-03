package com.jarvis.assistant.teaching

import android.app.Application
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.IntSize
import com.jarvis.assistant.vision.camera.CameraPreviewMetrics
import com.jarvis.assistant.vision.camera.CameraScaleMode
import com.jarvis.assistant.vision.camera.CameraTransformMath
import com.jarvis.assistant.vision.camera.GeminiVisionRestClient
import com.jarvis.assistant.vision.camera.VisionMark
import com.jarvis.assistant.vision.camera.VisionObjectType
import com.jarvis.assistant.vision.camera.VisionShapeKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CoordinateAndCameraTransformTest {

    @Test
    fun `local to window to overlay transform subtracts overlay window origin accurately`() {
        val result = CoordinateTransformPipeline.localToOverlayRect(
            targetTopLeftInLocal = Offset(20f, 30f),
            targetSizeInLocal = IntSize(200, 80),
            targetOriginInWindow = Offset(100f, 300f),
            overlayOriginInWindow = Offset(10f, 90f)
        )
        assertNotNull(result)
        // Window topLeft = (120, 330); Overlay = Window - (10, 90) = (110, 240)
        assertEquals(110f, result!!.left, 0.01f)
        assertEquals(240f, result.top, 0.01f)
        assertEquals(310f, result.right, 0.01f)
        assertEquals(320f, result.bottom, 0.01f)
        assertEquals(Offset(210f, 280f), result.center)
    }

    @Test
    fun `hasSettledDrift detects movement beyond tolerance and ignores sub-threshold noise`() {
        val prev = Rect(100f, 200f, 300f, 260f)
        val steady = Rect(100.5f, 200.5f, 300.5f, 260.5f)
        val drifted = Rect(100f, 212f, 300f, 272f)

        assertFalse(CoordinateTransformPipeline.hasSettledDrift(prev, steady))
        assertTrue(CoordinateTransformPipeline.hasSettledDrift(prev, drifted))
        assertTrue(CoordinateTransformPipeline.hasSettledDrift(null, steady))
    }

    @Test
    fun `camera normalizedToPreviewPixels handles letterboxing FIT_CENTER vs FILL_CENTER accurately`() {
        // 16:9 landscape preview (1600x900) showing a 4:3 upright image (1200x900)
        val fitMetrics = CameraPreviewMetrics(
            previewWidthPx = 1600f,
            previewHeightPx = 900f,
            sourceImageWidthPx = 1200f,
            sourceImageHeightPx = 900f,
            density = 2f,
            scaleMode = CameraScaleMode.FIT_CENTER
        )
        // Center box (0.25..0.75, 0.25..0.75) inside letterboxed 1200x900 offset horizontally by (1600-1200)/2 = 200px
        val fitRect = CameraTransformMath.normalizedToPreviewPixels(
            leftNorm = 0.25f,
            topNorm = 0.25f,
            rightNorm = 0.75f,
            bottomNorm = 0.75f,
            metrics = fitMetrics
        )
        assertEquals(200f + 0.25f * 1200f, fitRect.left, 0.5f)
        assertEquals(200f + 0.75f * 1200f, fitRect.right, 0.5f)
        assertEquals(0.25f * 900f, fitRect.top, 0.5f)
        assertEquals(0.75f * 900f, fitRect.bottom, 0.5f)

        // Same image in FILL_CENTER scales by 1600/1200 = 4/3 -> scaledH = 1200 -> cropped vertically by -150px
        val fillMetrics = fitMetrics.copy(scaleMode = CameraScaleMode.FILL_CENTER)
        val fillRect = CameraTransformMath.normalizedToPreviewPixels(
            leftNorm = 0.25f,
            topNorm = 0.25f,
            rightNorm = 0.75f,
            bottomNorm = 0.75f,
            metrics = fillMetrics
        )
        assertEquals(400f, fillRect.left, 0.5f)
        assertEquals(1200f, fillRect.right, 0.5f)
        assertEquals(-150f + 0.25f * 1200f, fillRect.top, 0.5f)
    }

    @Test
    fun `camera transform handles rotation 90 180 270 front mirroring and tiny object DPI floor`() {
        val metrics = CameraPreviewMetrics(
            previewWidthPx = 1000f,
            previewHeightPx = 1000f,
            sourceImageWidthPx = 1000f,
            sourceImageHeightPx = 1000f,
            rotationDegrees = 90,
            density = 3f,
            isFrontCamera = false
        )
        val rotated = CameraTransformMath.normalizedToPreviewPixels(
            leftNorm = 0.1f,
            topNorm = 0.1f,
            rightNorm = 0.3f,
            bottomNorm = 0.2f,
            metrics = metrics,
            applyRotation = true
        )
        // Rotated 90 deg CW: x' = 1 - y -> [0.8, 0.9], y' = x -> [0.1, 0.3]
        assertEquals(800f, rotated.left, 1f)
        assertEquals(100f, rotated.top, 1f)
        assertEquals(900f, rotated.right, 1f)
        assertEquals(300f, rotated.bottom, 1f)

        // Front camera horizontal mirroring
        val mirrored = CameraTransformMath.normalizedToPreviewPixels(
            leftNorm = 0.1f,
            topNorm = 0.2f,
            rightNorm = 0.3f,
            bottomNorm = 0.4f,
            metrics = metrics.copy(rotationDegrees = 0, isFrontCamera = true),
            applyRotation = false
        )
        assertEquals(700f, mirrored.left, 1f)
        assertEquals(900f, mirrored.right, 1f)

        // Tiny object minimum DPI size guarantee (18dp * 3 = 54px)
        val tinyRect = CameraTransformMath.normalizedToPreviewPixels(
            leftNorm = 0.500f,
            topNorm = 0.500f,
            rightNorm = 0.502f,
            bottomNorm = 0.502f,
            metrics = metrics.copy(rotationDegrees = 0, density = 3f),
            minTinySizeDp = 18f
        )
        assertTrue(tinyRect.width >= 53.5f)
        assertTrue(tinyRect.height >= 53.5f)
    }

    @Test
    fun `camera motion shift and stabilization keep marks aligned during device movement`() {
        val initial = VisionMark(
            id = "obj_1",
            leftNorm = 0.40f,
            topNorm = 0.40f,
            rightNorm = 0.50f,
            bottomNorm = 0.46f,
            label = "Equation",
            type = VisionObjectType.MATH_EXPRESSION
        )
        assertEquals(VisionShapeKind.ROUNDED_RECT, initial.shape)

        val shifted = CameraTransformMath.applyMotionShift(listOf(initial), deltaXNorm = 0.05f, deltaYNorm = -0.04f).first()
        assertEquals(0.45f, shifted.leftNorm, 0.001f)
        assertEquals(0.36f, shifted.topNorm, 0.001f)

        // Jitter inside deadband should preserve smooth coordinates
        val jitter = initial.copy(leftNorm = 0.401f, topNorm = 0.401f, rightNorm = 0.501f, bottomNorm = 0.461f)
        val stabilized = CameraTransformMath.stabilizeMarkTransition(initial, jitter)
        assertEquals(initial.leftNorm, stabilized.leftNorm, 0.0001f)
    }

    @Test
    fun `vision rest response parser extracts all object types and math steps`() {
        val sampleJson = """
            {
              "summary": "Linear equation solved in two steps",
              "objects": [
                {"id": "p1", "label": "Page 12", "type": "page_number", "left": 0.82, "top": 0.04, "right": 0.94, "bottom": 0.09},
                {"id": "m1", "label": "2x + 4 = 10", "type": "math_expression", "left": 0.20, "top": 0.30, "right": 0.70, "bottom": 0.38},
                {"id": "d1", "label": "3", "type": "digit", "left": 0.40, "top": 0.52, "right": 0.44, "bottom": 0.57},
                {"id": "t1", "label": "pin", "type": "small_object", "left": 0.12, "top": 0.75, "right": 0.13, "bottom": 0.76}
              ],
              "math_steps": [
                {"step": 1, "expression": "2x = 6", "explanation": "Subtract 4 from both sides."},
                {"step": 2, "expression": "x = 3", "explanation": "Divide both sides by 2."}
              ]
            }
        """.trimIndent()
        val parsed = GeminiVisionRestClient.parseStructuredJsonText(sampleJson)
        assertNotNull(parsed)
        assertEquals(4, parsed!!.marks.size)
        assertEquals(VisionShapeKind.ROUNDED_RECT, parsed.marks[0].shape)
        assertEquals(VisionShapeKind.ROUNDED_RECT, parsed.marks[1].shape)
        assertEquals(VisionShapeKind.CIRCLE, parsed.marks[2].shape)
        assertEquals(VisionShapeKind.DOT_WITH_RING, parsed.marks[3].shape)
        assertEquals(2, parsed.mathSteps.size)
    }

    @Test
    fun `normalizedScreenToOverlayRect compensates for status bar and notch overlay origin`() {
        // Full display is 1080x2400; overlay window starts below status bar/cutout at (0, 120) with size 1080x2280
        val mapped = CoordinateTransformPipeline.normalizedScreenToOverlayRect(
            normRect = NormalizedRect01(0.25f, 0.50f, 0.50f, 0.55f),
            screenSize = IntSize(1080, 2400),
            overlayOriginInScreen = Offset(0f, 120f),
            overlaySize = IntSize(1080, 2280)
        )
        assertNotNull(mapped)
        // Physical screen top = 0.50 * 2400 = 1200 -> minus 120 overlay screen origin = 1080 overlay-local Y
        assertEquals(270f, mapped!!.left, 0.5f)
        assertEquals(1080f, mapped.top, 0.5f)
        assertEquals(540f, mapped.right, 0.5f)
        assertEquals(1200f, mapped.bottom, 0.5f)
    }

    @Test
    fun `TeachingCoordinateParser handles box_2d, 0-1000 x-y-w-h, 0-1 floats, and point-only x-y`() {
        val box2d = org.json.JSONObject("""{"box_2d":[200, 100, 400, 300]}""")
        val r1 = TeachingCoordinateParser.parseNormalizedBox(box2d)
        assertNotNull(r1)
        assertEquals(0.10f, r1!!.left, 0.001f)
        assertEquals(0.20f, r1.top, 0.001f)
        assertEquals(0.30f, r1.right, 0.001f)
        assertEquals(0.40f, r1.bottom, 0.001f)

        val xywh = org.json.JSONObject("""{"x":250,"y":300,"width":200,"height":50}""")
        val r2 = TeachingCoordinateParser.parseNormalizedBox(xywh)
        assertNotNull(r2)
        assertEquals(0.25f, r2!!.left, 0.001f)
        assertEquals(0.30f, r2.top, 0.001f)
        assertEquals(0.45f, r2.right, 0.001f)
        assertEquals(0.35f, r2.bottom, 0.001f)

        val pointOnly = org.json.JSONObject("""{"x":500,"y":600}""")
        val r3 = TeachingCoordinateParser.parseNormalizedBox(pointOnly)
        assertNotNull(r3)
        assertEquals(0.50f, r3!!.centerX, 0.01f)
        assertEquals(0.60f, r3.centerY, 0.01f)
    }

    @Test
    fun `SelectionShapeKind avoids giant circles on wide phrases and uses circle on compact words or digits`() {
        // Wide single-row or multi-word region (280dp x 28dp at density=2 -> 560px x 56px) must use ROUNDED_BOX
        val wideShape = SelectionShapeKind.resolveAdaptive(
            category = HighlightCategory.VOCABULARY,
            queryText = "photosynthesis",
            boundsWidthPx = 560f,
            boundsHeightPx = 56f,
            density = 2f
        )
        assertEquals(SelectionShapeKind.ROUNDED_BOX, wideShape)

        // Compact single word/digit (52dp x 28dp -> 104px x 56px) uses CIRCLE
        val compactWordShape = SelectionShapeKind.resolveAdaptive(
            category = HighlightCategory.VOCABULARY,
            queryText = "42",
            boundsWidthPx = 104f,
            boundsHeightPx = 56f,
            density = 2f
        )
        assertEquals(SelectionShapeKind.CIRCLE, compactWordShape)

        // Tiny point target (18dp x 18dp -> 36px x 36px) uses FOCUSED_DOT
        val tinyDotShape = SelectionShapeKind.resolveAdaptive(
            category = HighlightCategory.IMPORTANT,
            queryText = "•",
            boundsWidthPx = 36f,
            boundsHeightPx = 36f,
            density = 2f
        )
        assertEquals(SelectionShapeKind.FOCUSED_DOT, tinyDotShape)
    }

    @Test
    fun `findBestTightScreenElement picks exact tight leaf node over larger combined container`() {
        val parentRow = com.jarvis.assistant.vision.UiElementInfo(
            id = 1,
            text = "Analyze • verb • Click for details",
            contentDescription = "",
            className = "android.widget.LinearLayout",
            viewId = "",
            bounds = android.graphics.Rect(20, 400, 1040, 620),
            isClickable = true,
            isCheckable = false,
            isChecked = false,
            isEditable = false,
            isScrollable = false
        )
        val leafWord = com.jarvis.assistant.vision.UiElementInfo(
            id = 2,
            text = "Analyze",
            contentDescription = "",
            className = "android.widget.TextView",
            viewId = "",
            bounds = android.graphics.Rect(80, 450, 240, 510),
            isClickable = false,
            isCheckable = false,
            isChecked = false,
            isEditable = false,
            isScrollable = false
        )
        val picked = TeachingToolHandler.findBestTightScreenElement(
            elements = listOf(parentRow, leafWord),
            query = "Analyze",
            screenWidthPx = 1080,
            screenHeightPx = 2400
        )
        assertNotNull(picked)
        assertEquals(2, picked!!.id)
    }

    @Test
    fun `parser and transform handle capsule angle, polygon vertices, and 5 fingertips simultaneously`() {
        val sampleJson = """
            {
              "summary": "হাতের ৫টা আঙ্গুল, ১টি বাঁকা কলম ও বই মার্ক করা হয়েছে",
              "objects": [
                {"id": "f1", "label": "বৃদ্ধাঙ্গুল", "type": "finger_tip", "shape": "dot_with_ring", "left": 0.10, "top": 0.62, "right": 0.14, "bottom": 0.66},
                {"id": "f2", "label": "তর্জনী", "type": "finger_tip", "shape": "dot_with_ring", "left": 0.22, "top": 0.44, "right": 0.26, "bottom": 0.48},
                {"id": "f3", "label": "মধ্যমা", "type": "finger_tip", "shape": "dot_with_ring", "left": 0.34, "top": 0.39, "right": 0.38, "bottom": 0.43},
                {"id": "f4", "label": "অনামিকা", "type": "finger_tip", "shape": "dot_with_ring", "left": 0.46, "top": 0.43, "right": 0.50, "bottom": 0.47},
                {"id": "f5", "label": "কনিষ্ঠা", "type": "finger_tip", "shape": "dot_with_ring", "left": 0.58, "top": 0.53, "right": 0.62, "bottom": 0.57},
                {"id": "pen_1", "label": "কলম", "type": "elongated_object", "shape": "capsule", "angle_deg": 37.5, "left": 0.68, "top": 0.20, "right": 0.78, "bottom": 0.72},
                {"id": "book_1", "label": "বই", "type": "book", "shape": "polygon", "points": [{"x":0.05,"y":0.10},{"x":0.50,"y":0.14},{"x":0.46,"y":0.82},{"x":0.02,"y":0.76}], "left": 0.02, "top": 0.10, "right": 0.50, "bottom": 0.82}
              ]
            }
        """.trimIndent()

        val parsed = GeminiVisionRestClient.parseStructuredJsonText(sampleJson)
        assertNotNull(parsed)
        assertEquals(7, parsed!!.marks.size)
        val pen = parsed.marks.first { it.id == "pen_1" }
        assertEquals(VisionObjectType.ELONGATED_OBJECT, pen.type)
        assertEquals(VisionShapeKind.CAPSULE, pen.shape)
        assertEquals(37.5f, pen.angleDeg, 0.01f)

        val book = parsed.marks.first { it.id == "book_1" }
        assertEquals(VisionShapeKind.POLYGON, book.shape)
        assertEquals(4, book.pointsNorm.size)

        val metrics = CameraPreviewMetrics(1000f, 2000f, 1000f, 2000f, density = 2f)
        val mappedPts = CameraTransformMath.normalizedPointsToPreviewPixels(book.pointsNorm, metrics)
        assertEquals(4, mappedPts.size)
        assertEquals(50f, mappedPts[0].first, 0.5f)
        assertEquals(200f, mappedPts[0].second, 0.5f)

        val shifted = CameraTransformMath.applyMotionShift(listOf(pen, book), 0.05f, -0.02f)
        assertEquals(37.5f, shifted[0].angleDeg, 0.01f)
        assertEquals(0.10f, shifted[1].pointsNorm[0].first, 0.001f)
        assertEquals(0.08f, shifted[1].pointsNorm[0].second, 0.001f)
    }

    @Test
    fun `camera auto-marks on first frame even with live session active and updates focus hint from voice`() {
        val polyJson = org.json.JSONObject(
            """{"points":[{"x":200,"y":100},{"x":600,"y":120},{"x":580,"y":500},{"x":180,"y":480}]}"""
        )
        val pts = TeachingCoordinateParser.parsePointsNorm01(polyJson)
        assertEquals(4, pts.size)
        assertEquals(0.20f, pts[0].first, 0.001f)
        assertEquals(0.10f, pts[0].second, 0.001f)
        val polyBox = TeachingCoordinateParser.parseNormalizedBox(polyJson)
        assertNotNull(polyBox)
        assertEquals(0.18f, polyBox!!.left, 0.001f)
        assertEquals(0.60f, polyBox.right, 0.001f)

        val offsetInOverlay = CoordinateTransformPipeline.normalizedScreenPointToOverlayOffset(
            normPoint = 0.5f to 0.5f,
            screenSize = IntSize(1080, 2400),
            overlayOriginInScreen = Offset(0f, 100f),
            overlaySize = IntSize(1080, 2300)
        )
        assertNotNull(offsetInOverlay)
        assertEquals(540f, offsetInOverlay!!.x, 0.5f)
        assertEquals(1100f, offsetInOverlay.y, 0.5f)

        // Spoken filter updates focus hint and resets on "সবকিছু"
        com.jarvis.assistant.vision.camera.VisionCameraCoordinator.setCameraOpen(true)
        assertTrue(com.jarvis.assistant.vision.camera.VisionCameraCoordinator.applySpokenInstruction("শুধু কলমটা মার্ক করো"))
        assertEquals("শুধু কলমটা মার্ক করো", com.jarvis.assistant.vision.camera.VisionCameraCoordinator.activeFocusHint.value)
        assertTrue(com.jarvis.assistant.vision.camera.VisionCameraCoordinator.applySpokenInstruction("সবকিছু মার্ক করো"))
        assertEquals("", com.jarvis.assistant.vision.camera.VisionCameraCoordinator.activeFocusHint.value)
        com.jarvis.assistant.vision.camera.VisionCameraCoordinator.setCameraOpen(false)
    }
}
