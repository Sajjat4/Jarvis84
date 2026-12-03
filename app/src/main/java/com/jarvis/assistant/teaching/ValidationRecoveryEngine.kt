package com.jarvis.assistant.teaching

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import kotlin.math.abs

/**
 * Module 7: Validation & Recovery Engine.
 * - Verifies pointer sits strictly inside target bounds after layout, rotation, resize, and scroll.
 * - Detects mark/tick/text collisions and nudges badges into clear non-overlapping positions.
 * - Supports target re-acquisition and graceful no-mark fallback.
 */
object ValidationRecoveryEngine {

    private const val BOUNDS_EPSILON_PX = 0.5f

    fun isPointerInsideBounds(pointer: Offset, targetBounds: Rect): Boolean {
        if (targetBounds.width <= 0f || targetBounds.height <= 0f) return false
        return pointer.x >= targetBounds.left - BOUNDS_EPSILON_PX &&
            pointer.x <= targetBounds.right + BOUNDS_EPSILON_PX &&
            pointer.y >= targetBounds.top - BOUNDS_EPSILON_PX &&
            pointer.y <= targetBounds.bottom + BOUNDS_EPSILON_PX
    }

    fun ensurePointerInsideBounds(pointer: Offset, targetBounds: Rect): Offset {
        if (targetBounds.width <= 0f || targetBounds.height <= 0f) return pointer
        return Offset(
            x = pointer.x.coerceIn(targetBounds.left, targetBounds.right),
            y = pointer.y.coerceIn(targetBounds.top, targetBounds.bottom)
        )
    }

    fun clampBoundsToViewport(bounds: Rect, viewport: Rect): Rect {
        val l = bounds.left.coerceIn(viewport.left, viewport.right)
        val t = bounds.top.coerceIn(viewport.top, viewport.bottom)
        val r = bounds.right.coerceIn(l, viewport.right)
        val b = bounds.bottom.coerceIn(t, viewport.bottom)
        return Rect(l, t, r, b)
    }

    /**
     * Resolves a collision-free badge/tick/label rectangle near [anchorBounds] that avoids
     * overlapping any [occupiedRects] (such as text boxes, highlights, or other ticks/marks)
     * while remaining inside [viewport].
     */
    fun nudgeBadgeAvoidingCollisions(
        desiredBadgeSize: Pair<Float, Float>,
        anchorBounds: Rect,
        occupiedRects: List<Rect>,
        viewport: Rect,
        paddingPx: Float = 8f
    ): Rect {
        val w = desiredBadgeSize.first.coerceAtLeast(16f)
        val h = desiredBadgeSize.second.coerceAtLeast(16f)

        val candidates = listOf(
            // 1. Right of anchor, vertically centered
            Rect(
                anchorBounds.right + paddingPx,
                anchorBounds.center.y - h * 0.5f,
                anchorBounds.right + paddingPx + w,
                anchorBounds.center.y + h * 0.5f
            ),
            // 2. Above anchor, centered
            Rect(
                anchorBounds.center.x - w * 0.5f,
                anchorBounds.top - paddingPx - h,
                anchorBounds.center.x + w * 0.5f,
                anchorBounds.top - paddingPx
            ),
            // 3. Below anchor, centered
            Rect(
                anchorBounds.center.x - w * 0.5f,
                anchorBounds.bottom + paddingPx,
                anchorBounds.center.x + w * 0.5f,
                anchorBounds.bottom + paddingPx + h
            ),
            // 4. Left of anchor, vertically centered
            Rect(
                anchorBounds.left - paddingPx - w,
                anchorBounds.center.y - h * 0.5f,
                anchorBounds.left - paddingPx,
                anchorBounds.center.y + h * 0.5f
            )
        ).map { shiftInsideViewport(it, viewport) }

        val clearCandidate = candidates.firstOrNull { candidate ->
            occupiedRects.none { occ -> rectsCollide(candidate, occ) }
        }
        if (clearCandidate != null) return clearCandidate

        // Progressive vertical nudge if all cardinal slots touch an occupied rect
        val base = candidates[1]
        for (step in 1..6) {
            val offset = step * (h + paddingPx)
            val up = shiftInsideViewport(base.translate(0f, -offset), viewport)
            if (occupiedRects.none { rectsCollide(up, it) }) return up
            val down = shiftInsideViewport(candidates[2].translate(0f, offset), viewport)
            if (occupiedRects.none { rectsCollide(down, it) }) return down
        }

        // Least-overlap candidate fallback
        return candidates.minByOrNull { candidate ->
            occupiedRects.sumOf { occ -> overlapArea(candidate, occ).toDouble() }
        } ?: shiftInsideViewport(base, viewport)
    }

    fun rectsCollide(a: Rect, b: Rect, tolerancePx: Float = 1f): Boolean {
        return a.left < b.right - tolerancePx &&
            a.right > b.left + tolerancePx &&
            a.top < b.bottom - tolerancePx &&
            a.bottom > b.top + tolerancePx
    }

    private fun overlapArea(a: Rect, b: Rect): Float {
        val ox = (minOf(a.right, b.right) - maxOf(a.left, b.left)).coerceAtLeast(0f)
        val oy = (minOf(a.bottom, b.bottom) - maxOf(a.top, b.top)).coerceAtLeast(0f)
        return ox * oy
    }

    private fun shiftInsideViewport(rect: Rect, viewport: Rect): Rect {
        var dx = 0f
        var dy = 0f
        if (rect.left < viewport.left + 4f) {
            dx = (viewport.left + 4f) - rect.left
        } else if (rect.right > viewport.right - 4f) {
            dx = (viewport.right - 4f) - rect.right
        }
        if (rect.top < viewport.top + 4f) {
            dy = (viewport.top + 4f) - rect.top
        } else if (rect.bottom > viewport.bottom - 4f) {
            dy = (viewport.bottom - 4f) - rect.bottom
        }
        return if (abs(dx) > 0.01f || abs(dy) > 0.01f) rect.translate(dx, dy) else rect
    }
}
