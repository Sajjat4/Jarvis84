package com.jarvis.assistant.vision

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HighlightGeometryPolicyTest {

    @Test
    fun `lines are sorted top-to-bottom left-to-right, snapped flat on micro-tilt, and sequenced cleanly`() {
        val plan = HighlightGeometryPolicy.buildHighlightPlan(
            rawLines = listOf(
                HighlightGeometryPolicy.RawLineInput(x1 = 780, y1 = 460, x2 = 120, y2 = 466, thicknessNorm = 24, label = "Formula"),
                HighlightGeometryPolicy.RawLineInput(x1 = 100, y1 = 220, x2 = 820, y2 = 224, thicknessNorm = 20, label = "Heading")
            ),
            requestedDurationMs = 3500L
        )
        assertNotNull(plan)
        val nonNull = plan!!
        assertEquals(2, nonNull.lines.size)

        // Heading (y~222) should animate first, left-to-right
        val first = nonNull.lines[0]
        assertEquals(100f, first.startXNorm, 0.01f)
        assertEquals(820f, first.endXNorm, 0.01f)
        assertEquals(first.startYNorm, first.endYNorm, 0.01f)
        assertEquals(0L, first.startDelayMs)

        // Second line reversed by caller (780 -> 120) must still sweep left-to-right (120 -> 780) after first finishes
        val second = nonNull.lines[1]
        assertEquals(120f, second.startXNorm, 0.01f)
        assertEquals(780f, second.endXNorm, 0.01f)
        assertEquals(second.startYNorm, second.endYNorm, 0.01f)
        assertTrue(second.startDelayMs > first.sweepDurationMs)
    }

    @Test
    fun `rejects oversized full-screen smudge boxes and tiny degenerate strokes`() {
        val badPlan = HighlightGeometryPolicy.buildHighlightPlan(
            rawLines = listOf(
                HighlightGeometryPolicy.RawLineInput(x1 = 500, y1 = 500, x2 = 505, y2 = 502)
            ),
            rawBox = HighlightGeometryPolicy.RawBoxInput(x = 10, y = 10, width = 940, height = 900)
        )
        assertNull(badPlan)
    }

    @Test
    fun `clamps hold duration and stroke thickness within safe bounds`() {
        val plan = HighlightGeometryPolicy.buildHighlightPlan(
            rawLines = listOf(
                HighlightGeometryPolicy.RawLineInput(x1 = 150, y1 = 300, x2 = 850, y2 = 300, thicknessNorm = 200)
            ),
            caption = "Important theorem",
            requestedDurationMs = 15_000L
        )!!
        assertEquals(HighlightGeometryPolicy.MAX_HOLD_DURATION_MS, plan.holdDurationMs)
        assertEquals(52f, plan.lines[0].strokeThicknessNorm, 0.01f)
        assertEquals("Important theorem", plan.caption)
    }

    @Test
    fun `parses mark status and preserves MCQ green blue tick and red cross semantics`() {
        assertEquals(HighlightGeometryPolicy.MarkStatus.IMPORTANT_YELLOW, HighlightGeometryPolicy.MarkStatus.parse(null))
        assertEquals(HighlightGeometryPolicy.MarkStatus.IMPORTANT_YELLOW, HighlightGeometryPolicy.MarkStatus.parse("important"))
        assertEquals(HighlightGeometryPolicy.MarkStatus.MCQ_WRONG_RED_CROSS, HighlightGeometryPolicy.MarkStatus.parse("wrong"))
        assertEquals(HighlightGeometryPolicy.MarkStatus.MCQ_WRONG_RED_CROSS, HighlightGeometryPolicy.MarkStatus.parse("incorrect"))
        assertEquals(HighlightGeometryPolicy.MarkStatus.MCQ_CORRECT_GREEN_BLUE_TICK, HighlightGeometryPolicy.MarkStatus.parse("correct"))
        assertEquals(HighlightGeometryPolicy.MarkStatus.MCQ_CORRECT_GREEN_BLUE_TICK, HighlightGeometryPolicy.MarkStatus.parse("tick"))

        val mcqPlan = HighlightGeometryPolicy.buildHighlightPlan(
            rawLines = listOf(
                HighlightGeometryPolicy.RawLineInput(
                    x1 = 120, y1 = 300, x2 = 760, y2 = 300,
                    label = "Option A", status = "wrong", targetText = "Option A"
                ),
                HighlightGeometryPolicy.RawLineInput(
                    x1 = 120, y1 = 380, x2 = 760, y2 = 380,
                    label = "Option B - Correct", status = "correct", targetText = "Option B"
                )
            ),
            orbOriginXNorm = 240f,
            orbOriginYNorm = 62f
        )!!

        assertEquals(2, mcqPlan.lines.size)
        assertEquals(HighlightGeometryPolicy.MarkStatus.MCQ_WRONG_RED_CROSS, mcqPlan.lines[0].markStatus)
        assertEquals("Option A", mcqPlan.lines[0].targetText)
        assertEquals(HighlightGeometryPolicy.MarkStatus.MCQ_CORRECT_GREEN_BLUE_TICK, mcqPlan.lines[1].markStatus)
        assertEquals("Option B", mcqPlan.lines[1].targetText)
        assertEquals("Option B - Correct", mcqPlan.caption)
        assertEquals(240f, mcqPlan.orbOriginXNorm, 0.01f)
        assertEquals(62f, mcqPlan.orbOriginYNorm, 0.01f)
    }
}
