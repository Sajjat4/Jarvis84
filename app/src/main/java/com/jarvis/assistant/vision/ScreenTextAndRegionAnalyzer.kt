package com.jarvis.assistant.vision

import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import com.jarvis.assistant.teaching.NormalizedRect01
import com.jarvis.assistant.teaching.TargetGranularity
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class TextMatchSpan(
    val start: Int,
    val endExclusive: Int,
    val matchedText: String
)

data class RegionInkMetrics(
    val pixelCount: Int,
    val foregroundFraction: Float,
    val activeRowCount: Int,
    val estimatedTextLineCount: Int,
    val horizontalWordGapCount: Int,
    val tightenedBoundsNorm: NormalizedRect01?
)

/**
 * Combines Accessibility character-level geometry (API 26+ EXTRA_DATA_TEXT_CHARACTER_LOCATION_KEY),
 * Unicode/Bangla wrapped-line glyph estimation, and clean-screen Bitmap ink projection
 * to localize exact words, sentences, paragraphs, UI controls, and detect oversized/shifted marks.
 */
object ScreenTextAndRegionAnalyzer {

    /**
     * Finds all exact occurrences of [query] inside [fullText], preferring word-boundary matches
     * when [granularity] is [TargetGranularity.WORD].
     */
    fun findMatchingSpans(
        fullText: String,
        query: String,
        granularity: TargetGranularity? = null
    ): List<TextMatchSpan> {
        val cleanQuery = query.trim()
        if (fullText.isBlank() || cleanQuery.isBlank()) return emptyList()

        val spans = mutableListOf<TextMatchSpan>()
        val boundaryMatches = mutableListOf<TextMatchSpan>()
        var searchFrom = 0
        while (searchFrom < fullText.length) {
            val idx = fullText.indexOf(cleanQuery, startIndex = searchFrom, ignoreCase = true)
            if (idx < 0) break
            val end = (idx + cleanQuery.length).coerceAtMost(fullText.length)
            val span = TextMatchSpan(idx, end, fullText.substring(idx, end))
            spans += span
            if (isWordBoundaryMatch(fullText, idx, end)) {
                boundaryMatches += span
            }
            searchFrom = max(idx + 1, end)
        }

        val baseMatches = if (granularity == TargetGranularity.WORD && boundaryMatches.isNotEmpty()) {
            boundaryMatches
        } else {
            spans
        }

        return when (granularity) {
            TargetGranularity.SENTENCE -> baseMatches.map { expandToSentence(fullText, it) }.distinctBy { it.start to it.endExclusive }
            TargetGranularity.PARAGRAPH -> baseMatches.map { expandToParagraph(fullText, it) }.distinctBy { it.start to it.endExclusive }
            else -> baseMatches
        }
    }

    fun isWordBoundaryMatch(text: String, start: Int, endExclusive: Int): Boolean {
        val prevIsWord = start > 0 && isWordChar(text[start - 1])
        val nextIsWord = endExclusive < text.length && isWordChar(text[endExclusive])
        return !prevIsWord && !nextIsWord
    }

    private fun isWordChar(ch: Char): Boolean {
        val type = Character.getType(ch)
        return ch.isLetterOrDigit() ||
            type == Character.NON_SPACING_MARK.toInt() ||
            type == Character.COMBINING_SPACING_MARK.toInt()
    }

    fun expandToSentence(fullText: String, core: TextMatchSpan): TextMatchSpan {
        val sentenceTerminators = charArrayOf('.', '।', '?', '!', '\n')
        var s = core.start
        while (s > 0) {
            if (fullText[s - 1] in sentenceTerminators) break
            s--
        }
        while (s < core.start && fullText[s].isWhitespace()) s++

        var e = core.endExclusive
        while (e < fullText.length) {
            val ch = fullText[e]
            if (ch == '\n') break
            e++
            if (ch == '.' || ch == '।' || ch == '?' || ch == '!') break
        }
        while (e > s && fullText[e - 1].isWhitespace()) e--
        return TextMatchSpan(s, max(e, s + 1), fullText.substring(s, max(e, s + 1)))
    }

    fun expandToParagraph(fullText: String, core: TextMatchSpan): TextMatchSpan {
        var s = core.start
        while (s > 0) {
            if (s >= 2 && fullText[s - 1] == '\n' && fullText[s - 2] == '\n') break
            s--
        }
        while (s < core.start && fullText[s].isWhitespace()) s++

        var e = core.endExclusive
        while (e < fullText.length - 1) {
            if (fullText[e] == '\n' && fullText[e + 1] == '\n') break
            e++
        }
        if (e == fullText.length - 1 && fullText[e] != '\n') e = fullText.length
        while (e > s && fullText[e - 1].isWhitespace()) e--
        return TextMatchSpan(s, max(e, s + 1), fullText.substring(s, max(e, s + 1)))
    }

    /**
     * Resolves exact screen-pixel [RectF] for a character slice `[startIdx, endExclusive)` inside [node].
     * First tries Android API 26+ EXTRA_DATA_TEXT_CHARACTER_LOCATION_KEY for pixel-exact glyph bounds;
     * falls back to wrapped multi-line glyph-weighted bounds estimation when the host view omits extra data.
     */
    fun resolveNodeSubrangeBoundsPx(
        node: AccessibilityNodeInfo?,
        nodeBoundsPx: Rect,
        fullText: String,
        startIdx: Int,
        endExclusive: Int,
        screenWidthPx: Int,
        screenHeightPx: Int,
        density: Float = 2.5f
    ): RectF? {
        if (nodeBoundsPx.width() <= 0 || nodeBoundsPx.height() <= 0 || fullText.isEmpty()) return null
        val safeStart = startIdx.coerceIn(0, fullText.length - 1)
        val safeEnd = endExclusive.coerceIn(safeStart + 1, fullText.length)

        if (node != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            queryAccessibilityCharacterBounds(node, safeStart, safeEnd)?.let { exactRect ->
                val clipped = RectF(
                    exactRect.left.coerceIn(0f, screenWidthPx.toFloat()),
                    exactRect.top.coerceIn(0f, screenHeightPx.toFloat()),
                    exactRect.right.coerceIn(0f, screenWidthPx.toFloat()),
                    exactRect.bottom.coerceIn(0f, screenHeightPx.toFloat())
                )
                if (clipped.width() >= 2f && clipped.height() >= 2f) {
                    return clipped
                }
            }
        }

        return estimateWrappedSubstringBoundsPx(
            nodeBounds = nodeBoundsPx,
            fullText = fullText,
            startIdx = safeStart,
            endExclusive = safeEnd,
            density = density
        )
    }

    private fun queryAccessibilityCharacterBounds(
        node: AccessibilityNodeInfo,
        startIdx: Int,
        endExclusive: Int
    ): RectF? {
        val length = (endExclusive - startIdx).coerceAtLeast(1)
        return runCatching {
            val args = Bundle().apply {
                putInt(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_START_INDEX, startIdx)
                putInt(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_LENGTH, length)
            }
            if (!node.refreshWithExtraData(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_KEY, args)) {
                return null
            }
            @Suppress("DEPRECATION")
            val locs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                node.extras?.getParcelableArray(
                    AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_KEY,
                    RectF::class.java
                )
            } else {
                node.extras?.getParcelableArray(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_KEY)
                    ?.mapNotNull { it as? RectF }
                    ?.toTypedArray()
            } ?: return null

            val union = RectF()
            var hasAny = false
            for (r in locs) {
                if (r != null && !r.isEmpty && r.width() > 0f && r.height() > 0f) {
                    if (!hasAny) {
                        union.set(r)
                        hasAny = true
                    } else {
                        union.union(r)
                    }
                }
            }
            if (hasAny) union else null
        }.getOrNull()
    }

    /**
     * Pure-Kotlin wrapped-line bounds estimator supporting multi-line paragraphs, Bangla/Indic
     * combining marks, ASCII, and CJK widths when Accessibility character coordinates are unavailable.
     */
    fun estimateWrappedSubstringBoundsPx(
        nodeBounds: Rect,
        fullText: String,
        startIdx: Int,
        endExclusive: Int,
        density: Float = 2.5f
    ): RectF {
        val safeStart = startIdx.coerceIn(0, (fullText.length - 1).coerceAtLeast(0))
        val safeEnd = endExclusive.coerceIn(safeStart + 1, fullText.length)
        val w = nodeBounds.width().toFloat().coerceAtLeast(8f)
        val h = nodeBounds.height().toFloat().coerceAtLeast(8f)

        val avgGlyphPx = (8.2f * density.coerceIn(1f, 4f)).coerceIn(10f, 34f)
        val maxWeightPerLine = max(8f, w / avgGlyphPx)
        val visualLines = wrapTextIntoVisualLines(fullText, maxWeightPerLine)
        if (visualLines.isEmpty()) {
            return RectF(nodeBounds)
        }

        val lineHeightPx = h / visualLines.size.toFloat()
        var union: RectF? = null

        visualLines.forEachIndexed { lineIdx, line ->
            val ovStart = max(safeStart, line.startIndex)
            val ovEnd = min(safeEnd, line.endExclusive)
            if (ovEnd > ovStart) {
                val lineWeight = max(1f, visualWeight(fullText, line.startIndex, line.endExclusive))
                val fullLineFill = min(1f, lineWeight / maxWeightPerLine)
                val usedLineW = if (visualLines.size == 1 && fullLineFill < 0.85f) {
                    w
                } else {
                    w * max(fullLineFill, 0.25f)
                }
                val startFrac = (visualWeight(fullText, line.startIndex, ovStart) / lineWeight).coerceIn(0f, 0.96f)
                val endFrac = (visualWeight(fullText, line.startIndex, ovEnd) / lineWeight).coerceIn(startFrac + 0.02f, 1f)

                val padX = min(4f * density, w * 0.02f)
                val padY = min(2f * density, lineHeightPx * 0.06f)
                val left = (nodeBounds.left + usedLineW * startFrac - padX).coerceAtLeast(nodeBounds.left.toFloat())
                val right = (nodeBounds.left + usedLineW * endFrac + padX)
                    .coerceAtLeast(left + 12f)
                    .coerceAtMost(nodeBounds.right.toFloat())
                val top = (nodeBounds.top + lineIdx * lineHeightPx + padY).coerceAtLeast(nodeBounds.top.toFloat())
                val bottom = (nodeBounds.top + (lineIdx + 1) * lineHeightPx - padY)
                    .coerceAtLeast(top + 10f)
                    .coerceAtMost(nodeBounds.bottom.toFloat())
                val rect = RectF(left, top, right, bottom)
                if (union == null) {
                    union = rect
                } else {
                    union!!.union(rect)
                }
            }
        }

        return union ?: RectF(nodeBounds)
    }

    private data class VisualLineSlice(val startIndex: Int, val endExclusive: Int)

    private fun wrapTextIntoVisualLines(text: String, maxWeightPerLine: Float): List<VisualLineSlice> {
        val lines = mutableListOf<VisualLineSlice>()
        var lineStart = 0
        var i = 0
        var lastSpaceBreak = -1
        var weight = 0f

        while (i < text.length) {
            val ch = text[i]
            if (ch == '\n') {
                lines += VisualLineSlice(lineStart, i)
                lineStart = i + 1
                lastSpaceBreak = -1
                weight = 0f
                i++
                continue
            }
            if (ch.isWhitespace()) {
                lastSpaceBreak = i
            }
            weight += charVisualWeight(ch)
            if (weight > maxWeightPerLine && i > lineStart) {
                val breakAt = if (lastSpaceBreak > lineStart) lastSpaceBreak else i
                lines += VisualLineSlice(lineStart, breakAt)
                lineStart = if (breakAt < text.length && text[breakAt].isWhitespace()) breakAt + 1 else breakAt
                lastSpaceBreak = -1
                weight = visualWeight(text, lineStart, i + 1)
            }
            i++
        }
        if (lineStart <= text.length) {
            lines += VisualLineSlice(lineStart, text.length)
        }
        return lines.filter { it.endExclusive > it.startIndex || text.isEmpty() }
    }

    private fun visualWeight(text: String, start: Int, endExclusive: Int): Float {
        var total = 0f
        val s = start.coerceIn(0, text.length)
        val e = endExclusive.coerceIn(s, text.length)
        for (i in s until e) {
            total += charVisualWeight(text[i])
        }
        return total
    }

    private fun charVisualWeight(ch: Char): Float {
        val type = Character.getType(ch)
        return when {
            type == Character.NON_SPACING_MARK.toInt() -> 0.15f
            ch in '\u0980'..'\u09FF' -> 1.15f // Bengali base glyphs slightly wider
            ch in '\u3040'..'\u9FFF' -> 1.65f // Japanese/CJK
            ch == ' ' -> 0.55f
            ch in "ilI1|.,:;'!" -> 0.55f
            ch in "mwMW@" -> 1.35f
            else -> 1.0f
        }
    }

    /**
     * Converts pixel [RectF] into 0..1 [NormalizedRect01] against full screen dimensions.
     */
    fun toNormalized01(rectPx: RectF, screenWidthPx: Int, screenHeightPx: Int): NormalizedRect01? {
        if (screenWidthPx <= 0 || screenHeightPx <= 0 || rectPx.width() <= 1f || rectPx.height() <= 1f) {
            return null
        }
        val l = (rectPx.left / screenWidthPx.toFloat()).coerceIn(0f, 0.99f)
        val t = (rectPx.top / screenHeightPx.toFloat()).coerceIn(0f, 0.99f)
        val r = (rectPx.right / screenWidthPx.toFloat()).coerceIn((l + 0.006f).coerceAtMost(1f), 1f)
        val b = (rectPx.bottom / screenHeightPx.toFloat()).coerceIn((t + 0.006f).coerceAtMost(1f), 1f)
        return NormalizedRect01(l, t, r, b)
    }

    /**
     * Analyzes foreground ink distribution inside a clean Screen Share [bitmap] for [normBounds].
     * Detects empty/blank regions, counts active ink text rows and word gaps, and proposes
     * a tightened ink-hugging bounding box.
     */
    fun inspectRegionInkMetrics(
        bitmap: Bitmap,
        normBounds: NormalizedRect01
    ): RegionInkMetrics {
        if (bitmap.isRecycled || bitmap.width <= 4 || bitmap.height <= 4) {
            return RegionInkMetrics(0, 0f, 0, 0, 0, null)
        }
        val bw = bitmap.width
        val bh = bitmap.height
        val x0 = (normBounds.left * bw).roundToInt().coerceIn(0, bw - 2)
        val y0 = (normBounds.top * bh).roundToInt().coerceIn(0, bh - 2)
        val x1 = (normBounds.right * bw).roundToInt().coerceIn(x0 + 1, bw)
        val y1 = (normBounds.bottom * bh).roundToInt().coerceIn(y0 + 1, bh)
        val rw = (x1 - x0).coerceAtLeast(1)
        val rh = (y1 - y0).coerceAtLeast(1)

        // Sub-sample border pixels to estimate local background luma
        val borderLumas = ArrayList<Int>(64)
        val stepX = max(1, rw / 16)
        val stepY = max(1, rh / 12)
        for (x in x0 until x1 step stepX) {
            borderLumas += lumaAt(bitmap, x, y0)
            borderLumas += lumaAt(bitmap, x, y1 - 1)
        }
        for (y in y0 until y1 step stepY) {
            borderLumas += lumaAt(bitmap, x0, y)
            borderLumas += lumaAt(bitmap, x1 - 1, y)
        }
        borderLumas.sort()
        val bgLuma = borderLumas.getOrElse(borderLumas.size / 2) { 255 }

        val sampleStepX = max(1, rw / 160)
        val sampleStepY = max(1, rh / 80)
        val colCount = ((rw + sampleStepX - 1) / sampleStepX).coerceAtLeast(1)
        val rowCount = ((rh + sampleStepY - 1) / sampleStepY).coerceAtLeast(1)
        val rowHits = IntArray(rowCount)
        val colHits = IntArray(colCount)
        var fgPixels = 0
        var totalSamples = 0
        var minInkCol = Int.MAX_VALUE
        var maxInkCol = -1
        var minInkRow = Int.MAX_VALUE
        var maxInkRow = -1

        var rIdx = 0
        var y = y0
        while (y < y1 && rIdx < rowCount) {
            var cIdx = 0
            var x = x0
            while (x < x1 && cIdx < colCount) {
                val luma = lumaAt(bitmap, x, y)
                totalSamples++
                if (abs(luma - bgLuma) >= 24) {
                    fgPixels++
                    rowHits[rIdx]++
                    colHits[cIdx]++
                    if (cIdx < minInkCol) minInkCol = cIdx
                    if (cIdx > maxInkCol) maxInkCol = cIdx
                    if (rIdx < minInkRow) minInkRow = rIdx
                    if (rIdx > maxInkRow) maxInkRow = rIdx
                }
                x += sampleStepX
                cIdx++
            }
            y += sampleStepY
            rIdx++
        }

        if (totalSamples == 0 || fgPixels == 0 || maxInkCol < minInkCol || maxInkRow < minInkRow) {
            return RegionInkMetrics(totalSamples, 0f, 0, 0, 0, null)
        }

        val activeThresholdRow = max(1, (colCount * 0.025f).toInt())
        val activeThresholdCol = max(1, (rowCount * 0.05f).toInt())

        var textLines = 0
        var inLineBand = false
        var activeRows = 0
        for (r in rowHits) {
            val active = r >= activeThresholdRow
            if (active) activeRows++
            if (active && !inLineBand) {
                textLines++
                inLineBand = true
            } else if (!active && inLineBand) {
                inLineBand = false
            }
        }

        // Count noticeable empty column gaps separating words inside single/short bands
        val gapMinCols = max(2, (3f / sampleStepX.toFloat()).roundToInt())
        var zeroRun = 0
        var seenInk = false
        var wordGaps = 0
        for (c in minInkCol..maxInkCol) {
            if (colHits[c] >= activeThresholdCol) {
                if (seenInk && zeroRun >= gapMinCols) {
                    wordGaps++
                }
                seenInk = true
                zeroRun = 0
            } else if (seenInk) {
                zeroRun++
            }
        }

        val tightenedLeft = ((x0 + minInkCol * sampleStepX - 2) / bw.toFloat()).coerceIn(0f, 0.99f)
        val tightenedTop = ((y0 + minInkRow * sampleStepY - 2) / bh.toFloat()).coerceIn(0f, 0.99f)
        val tightenedRight = ((x0 + (maxInkCol + 1) * sampleStepX + 2) / bw.toFloat()).coerceIn(tightenedLeft + 0.005f, 1f)
        val tightenedBottom = ((y0 + (maxInkRow + 1) * sampleStepY + 2) / bh.toFloat()).coerceIn(tightenedTop + 0.005f, 1f)

        return RegionInkMetrics(
            pixelCount = totalSamples,
            foregroundFraction = fgPixels.toFloat() / totalSamples.toFloat(),
            activeRowCount = activeRows,
            estimatedTextLineCount = textLines,
            horizontalWordGapCount = wordGaps,
            tightenedBoundsNorm = NormalizedRect01(tightenedLeft, tightenedTop, tightenedRight, tightenedBottom)
        )
    }

    private fun lumaAt(bmp: Bitmap, x: Int, y: Int): Int {
        val c = bmp.getPixel(x, y)
        val r = (c ushr 16) and 0xFF
        val g = (c ushr 8) and 0xFF
        val b = c and 0xFF
        return (r * 3 + g * 6 + b) / 10
    }
}
