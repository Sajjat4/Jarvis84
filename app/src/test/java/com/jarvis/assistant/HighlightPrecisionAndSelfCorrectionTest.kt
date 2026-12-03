package com.jarvis.assistant

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import com.jarvis.assistant.automation.agent.ActionVerifier
import com.jarvis.assistant.automation.agent.HighlightDefectKind
import com.jarvis.assistant.automation.agent.SelfCorrectionEngine
import com.jarvis.assistant.teaching.ExternalHighlightBox
import com.jarvis.assistant.teaching.HighlightCategory
import com.jarvis.assistant.teaching.HighlightTargetResolver
import com.jarvis.assistant.teaching.MarkerDecisionEngine
import com.jarvis.assistant.teaching.NormalizedRect01
import com.jarvis.assistant.teaching.SelectionShapeKind
import com.jarvis.assistant.teaching.TargetGranularity
import com.jarvis.assistant.teaching.TargetResolutionOutcome
import com.jarvis.assistant.teaching.TeachingOverlayCoordinator
import com.jarvis.assistant.vision.ScreenTextAndRegionAnalyzer
import com.jarvis.assistant.vision.UiElementInfo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HighlightPrecisionAndSelfCorrectionTest {

    private fun element(
        id: Int,
        text: String,
        rect: Rect,
        clickable: Boolean = false,
        cls: String = "android.widget.TextView"
    ) = UiElementInfo(
        id = id,
        text = text,
        contentDescription = "",
        className = cls,
        viewId = "",
        bounds = rect,
        isClickable = clickable,
        isCheckable = false,
        isChecked = false,
        isEditable = false,
        isScrollable = false
    )

    @Before
    fun setUp() {
        TeachingOverlayCoordinator.highlightEngine.clearAll()
        TeachingOverlayCoordinator.focusEngine.clearFocus()
    }

    @After
    fun tearDown() {
        TeachingOverlayCoordinator.highlightEngine.clearAll()
        TeachingOverlayCoordinator.focusEngine.clearFocus()
    }

    @Test
    fun `word highlight resolves exact tight word sub-bounds inside multi-line sentence without swallowing whole sentence`() {
        val paragraph = "Modern neural networks show ubiquitous adoption across edge devices today. " +
            "However, careful evaluation ensures reliable precision on every screen frame."
        val blockBounds = Rect(60, 400, 1020, 720) // ~960x320 paragraph on 1080x2400 screen
        val el = element(1, paragraph, blockBounds)

        val outcome = HighlightTargetResolver.resolveScreenTargets(
            queryText = "ubiquitous",
            elements = listOf(el),
            screenWidthPx = 1080,
            screenHeightPx = 2400,
            density = 2.5f,
            bitmapSnapshot = null,
            explicitGranularity = TargetGranularity.WORD,
            category = HighlightCategory.VOCABULARY,
            label = "ubiquitous"
        )

        assertTrue("Expected Resolved outcome, got $outcome", outcome is TargetResolutionOutcome.Resolved)
        val wordBox = (outcome as TargetResolutionOutcome.Resolved).targets.single()
        assertEquals(TargetGranularity.WORD, wordBox.granularity)
        assertEquals("ubiquitous", wordBox.matchedText)
        // Must be strictly narrower than half the paragraph width and single-line height
        assertTrue("Word width ${wordBox.normBounds.width} should be tight (<0.42)", wordBox.normBounds.width < 0.42f)
        assertTrue("Word height ${wordBox.normBounds.height} should be single-line (<0.08)", wordBox.normBounds.height < 0.08f)
    }

    @Test
    fun `sentence vs paragraph granularity resolves distinct spans from same block`() {
        val text = "First sentence covers architecture. Second sentence explains ubiquitous verification cleanly.\n\nThird sentence starts a new paragraph."
        val el = element(1, text, Rect(40, 200, 1040, 760))

        val sentenceOutcome = HighlightTargetResolver.resolveScreenTargets(
            queryText = "verification",
            elements = listOf(el),
            screenWidthPx = 1080,
            screenHeightPx = 2400,
            density = 2.5f,
            bitmapSnapshot = null,
            explicitGranularity = TargetGranularity.SENTENCE
        ) as TargetResolutionOutcome.Resolved

        val paragraphOutcome = HighlightTargetResolver.resolveScreenTargets(
            queryText = "verification",
            elements = listOf(el),
            screenWidthPx = 1080,
            screenHeightPx = 2400,
            density = 2.5f,
            bitmapSnapshot = null,
            explicitGranularity = TargetGranularity.PARAGRAPH
        ) as TargetResolutionOutcome.Resolved

        val sentenceTarget = sentenceOutcome.targets.single()
        val paragraphTarget = paragraphOutcome.targets.single()
        assertTrue(sentenceTarget.matchedText.contains("Second sentence"))
        assertFalse(sentenceTarget.matchedText.contains("Third sentence"))
        assertTrue(paragraphTarget.matchedText.contains("First sentence"))
        assertTrue(paragraphTarget.matchedText.contains("Second sentence"))
        assertTrue(paragraphTarget.normBounds.height > sentenceTarget.normBounds.height * 0.9f)
    }

    @Test
    fun `marker decision engine adapts shape and geometry across ui control, polygon, point, underline, and arrow`() {
        val buttonDecision = MarkerDecisionEngine.decideStyle(
            granularity = MarkerDecisionEngine.inferGranularity("Submit", isUiControl = true),
            category = HighlightCategory.IMPORTANT,
            queryText = "Submit",
            boundsWidthPx = 320f,
            boundsHeightPx = 120f,
            density = 2.5f
        )
        assertEquals(SelectionShapeKind.RECTANGLE, buttonDecision.shape)

        val polygonDecision = MarkerDecisionEngine.decideStyle(
            granularity = TargetGranularity.OBJECT_SHAPE,
            category = HighlightCategory.IMPORTANT,
            queryText = "mug",
            boundsWidthPx = 280f,
            boundsHeightPx = 300f,
            density = 2.5f,
            pointsNorm = listOf(0.2f to 0.2f, 0.4f to 0.22f, 0.38f to 0.5f, 0.22f to 0.48f)
        )
        assertEquals(SelectionShapeKind.POLYGON, polygonDecision.shape)

        val pointDecision = MarkerDecisionEngine.decideStyle(
            granularity = TargetGranularity.POINT,
            category = HighlightCategory.IMPORTANT,
            queryText = "dot",
            boundsWidthPx = 40f,
            boundsHeightPx = 40f,
            density = 2.5f
        )
        assertEquals(SelectionShapeKind.FOCUSED_DOT, pointDecision.shape)

        val underlineDecision = MarkerDecisionEngine.decideStyle(
            granularity = MarkerDecisionEngine.inferGranularity("important", userInstruction = "underline this word"),
            category = HighlightCategory.IMPORTANT,
            queryText = "important",
            boundsWidthPx = 180f,
            boundsHeightPx = 48f,
            density = 2.5f
        )
        assertEquals(SelectionShapeKind.UNDERLINE, underlineDecision.shape)
        assertEquals(0f, underlineDecision.fillAlpha, 0.001f)

        val arrowDecision = MarkerDecisionEngine.decideStyle(
            granularity = MarkerDecisionEngine.inferGranularity("Settings", userInstruction = "arrow point to Settings"),
            category = HighlightCategory.IMPORTANT,
            queryText = "Settings",
            boundsWidthPx = 220f,
            boundsHeightPx = 80f,
            density = 2.5f,
            targetNormBounds = NormalizedRect01(0.60f, 0.50f, 0.80f, 0.56f)
        )
        assertEquals(SelectionShapeKind.ARROW, arrowDecision.shape)
        assertNotNull(arrowDecision.arrowTailNorm)
    }

    @Test
    fun `multiple matching targets emit separate boxes and ambiguity triggers clarification when single choice requested`() {
        val el1 = element(1, "The model learns quickly.", Rect(60, 300, 900, 380))
        val el2 = element(2, "Each model produces scores.", Rect(60, 900, 920, 980))

        val multi = HighlightTargetResolver.resolveScreenTargets(
            queryText = "model",
            elements = listOf(el1, el2),
            screenWidthPx = 1080,
            screenHeightPx = 2400,
            bitmapSnapshot = null,
            explicitGranularity = TargetGranularity.WORD,
            allowMultipleMatches = true
        )
        assertTrue(multi is TargetResolutionOutcome.Resolved)
        val targets = (multi as TargetResolutionOutcome.Resolved).targets
        assertEquals(2, targets.size)
        assertTrue(targets[0].normBounds.top < targets[1].normBounds.top)
        assertTrue(targets.all { it.normBounds.height < 0.06f })

        val ambiguous = HighlightTargetResolver.resolveScreenTargets(
            queryText = "model",
            elements = listOf(el1, el2),
            screenWidthPx = 1080,
            screenHeightPx = 2400,
            bitmapSnapshot = null,
            explicitGranularity = TargetGranularity.WORD,
            allowMultipleMatches = false
        )
        assertTrue(ambiguous is TargetResolutionOutcome.Ambiguous)

        val disambiguated = HighlightTargetResolver.resolveScreenTargets(
            queryText = "model",
            elements = listOf(el1, el2),
            screenWidthPx = 1080,
            screenHeightPx = 2400,
            bitmapSnapshot = null,
            explicitGranularity = TargetGranularity.WORD,
            contextHint = "produces scores নিচেরটা",
            allowMultipleMatches = false
        ) as TargetResolutionOutcome.Resolved
        assertTrue(disambiguated.targets.single().normBounds.top > 0.30f)
    }

    @Test
    fun `missing target never invents coordinates`() {
        val el = element(1, "Regular menu screen text only", Rect(60, 300, 900, 380))
        val missing = HighlightTargetResolver.resolveScreenTargets(
            queryText = "nonexistent_word_xyz",
            elements = listOf(el),
            screenWidthPx = 1080,
            screenHeightPx = 2400,
            bitmapSnapshot = null
        )
        assertTrue(missing is TargetResolutionOutcome.NotFound)
    }

    @Test
    fun `self correction engine detects oversized sentence box for vocabulary word, shrinks to exact word, and removes blank fake marks`() {
        val sentence = "A bright butterfly hovered above fresh flowers in spring."
        val sentenceEl = element(1, sentence, Rect(40, 500, 1020, 620))

        // Oversized highlight falsely covering nearly the whole screen/sentence for 1 word
        val oversizedBox = ExternalHighlightBox(
            id = "bad_word_box",
            normBounds = NormalizedRect01(0.04f, 0.20f, 0.94f, 0.26f),
            category = HighlightCategory.VOCABULARY,
            label = "butterfly",
            preferredShape = SelectionShapeKind.ROUNDED_BOX,
            targetGranularity = TargetGranularity.WORD,
            targetText = "butterfly"
        )

        TeachingOverlayCoordinator.highlightEngine.setExternalBoxes(listOf(oversizedBox))
        val report = SelfCorrectionEngine.verifyAndCorrectHighlights(
            boxes = listOf(oversizedBox),
            elements = listOf(sentenceEl),
            screenWidthPx = 1080,
            screenHeightPx = 2400,
            density = 2.5f,
            bitmap = null,
            applyToCoordinator = true
        )

        assertTrue(report.verified)
        assertEquals(1, report.correctedCount)
        assertEquals(0, report.removedCount)
        assertEquals(HighlightDefectKind.OVERSIZED_FOR_GRANULARITY, report.issues.single().defect)
        val fixed = TeachingOverlayCoordinator.highlightEngine.externalBoxes.value.single()
        assertTrue("Corrected width ${fixed.normBounds.width} should be much narrower than ${oversizedBox.normBounds.width}",
            fixed.normBounds.width < oversizedBox.normBounds.width * 0.45f)

        // Blank frame + ungroundable ghost highlight must be removed rather than reported verified
        val blankBmp = Bitmap.createBitmap(200, 200, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        val fakeBox = ExternalHighlightBox(
            id = "ghost_box",
            normBounds = NormalizedRect01(0.10f, 0.10f, 0.40f, 0.25f),
            category = HighlightCategory.IMPORTANT,
            label = "ghostword",
            targetGranularity = TargetGranularity.WORD,
            targetText = "ghostword"
        )
        TeachingOverlayCoordinator.highlightEngine.setExternalBoxes(listOf(fakeBox))
        val ghostReport = SelfCorrectionEngine.verifyAndCorrectHighlights(
            boxes = listOf(fakeBox),
            elements = emptyList(),
            screenWidthPx = 1080,
            screenHeightPx = 2400,
            bitmap = blankBmp,
            applyToCoordinator = true
        )
        assertFalse(ghostReport.verified)
        assertEquals(1, ghostReport.removedCount)
        assertTrue(TeachingOverlayCoordinator.highlightEngine.externalBoxes.value.isEmpty())
    }

    @Test
    fun `bitmap ink metrics tighten padded box tightly around foreground ink`() {
        val bmp = Bitmap.createBitmap(400, 200, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.WHITE)
        // Paint dark foreground ink directly in center strip (x: 150..230, y: 80..115)
        for (y in 80..115) {
            for (x in 150..230) {
                bmp.setPixel(x, y, Color.BLACK)
            }
        }

        val looseNorm = NormalizedRect01(0.05f, 0.10f, 0.95f, 0.90f)
        val metrics = ScreenTextAndRegionAnalyzer.inspectRegionInkMetrics(bmp, looseNorm)
        assertTrue(metrics.foregroundFraction > 0.01f)
        val tight = metrics.tightenedBoundsNorm!!
        assertTrue("Tightened width ${tight.width} must shrink significantly", tight.width < 0.35f)
        assertTrue("Tightened height ${tight.height} must shrink significantly", tight.height < 0.35f)
        bmp.recycle()
    }

    @Test
    fun `action verifier messaging check requires matching header and cleared composer`() {
        val mismatch = ActionVerifier.verifyMessagingOutcome(
            expectedRecipient = "রহিম",
            expectedMessage = "তুমি কি কাল আসবে?",
            composerTextAfter = "",
            visibleTextsAfter = listOf("তুমি কি কাল আসবে?"),
            headerName = "করিম",
            sendTapped = true
        )
        assertFalse(mismatch.isVerified)

        val stillInBox = ActionVerifier.verifyMessagingOutcome(
            expectedRecipient = "রহিম",
            expectedMessage = "তুমি কি কাল আসবে?",
            composerTextAfter = "তুমি কি কাল আসবে?",
            visibleTextsAfter = emptyList(),
            headerName = "রহিম",
            sendTapped = true
        )
        assertFalse(stillInBox.isVerified)

        val sentConfirmed = ActionVerifier.verifyMessagingOutcome(
            expectedRecipient = "রহিম",
            expectedMessage = "তুমি কি কাল আসবে?",
            composerTextAfter = "",
            visibleTextsAfter = listOf("তুমি কি কাল আসবে?"),
            headerName = "রহিম",
            sendTapped = true
        )
        assertTrue(sentConfirmed.isVerified)
    }
}
