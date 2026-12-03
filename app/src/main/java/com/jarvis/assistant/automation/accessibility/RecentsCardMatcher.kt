package com.jarvis.assistant.automation.accessibility

import java.util.Locale
import kotlin.math.roundToInt

/**
 * Pure-Kotlin representation of an accessibility node candidate inside Android's Recents screen,
 * plus matching & swipe trajectory calculation so Recents closing logic is unit-testable on JVM.
 */
data class RecentsNodeCandidate(
    val index: Int,
    val label: String,
    val contentDescription: String,
    val viewId: String,
    val packageName: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val isClickable: Boolean,
    val supportsDismissAction: Boolean
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2
}

data class RecentsSwipeTrajectory(
    val startX: Float,
    val startY: Float,
    val endX: Float,
    val endY: Float,
    val durationMs: Long
)

enum class RecentsLayoutKind {
    HORIZONTAL_CAROUSEL,
    GRID_2_COLUMN,
    VERTICAL_LIST
}

object RecentsCardMatcher {

    private val clearAllKeywords = listOf(
        "clear all", "clear all recents", "close all", "dismiss all", "clear everything",
        "সব ক্লিয়ার", "সব ক্লিয়ার", "সব বন্ধ", "clear"
    )

    private val systemLauncherIds = listOf(
        "com.android.systemui",
        "com.miui.home",
        "nexuslauncher",
        "launcher",
        "recents"
    )

    fun normalizeToken(raw: String): String =
        raw.lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9\\u0980-\\u09FF]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

    /**
     * Finds the best matching app card node inside Recents for [targetQuery] / [resolvedPackage] / [resolvedLabel].
     */
    fun findMatchingCard(
        nodes: List<RecentsNodeCandidate>,
        targetQuery: String,
        resolvedPackage: String? = null,
        resolvedLabel: String? = null,
        screenWidth: Int,
        screenHeight: Int
    ): RecentsNodeCandidate? {
        val searchTerms = buildList {
            if (!resolvedLabel.isNullOrBlank()) add(normalizeToken(resolvedLabel))
            if (targetQuery.isNotBlank()) add(normalizeToken(targetQuery))
            if (!resolvedPackage.isNullOrBlank()) {
                val tail = resolvedPackage.substringAfterLast('.')
                if (tail.length >= 3 && tail != "android" && tail != "google") {
                    add(normalizeToken(tail))
                }
            }
        }.filter { it.isNotBlank() }.distinct()

        if (searchTerms.isEmpty()) return null

        val minCardW = (screenWidth * 0.22f).roundToInt()
        val minCardH = (screenHeight * 0.14f).roundToInt()

        // 1. Direct label/contentDescription match on a large Recents task card or its close-by header
        val labelMatches = nodes.filter { node ->
            val combined = normalizeToken("${node.label} ${node.contentDescription}")
            if (combined.isBlank()) return@filter false
            if (clearAllKeywords.any { combined == it }) return@filter false
            searchTerms.any { term ->
                combined == term ||
                    combined.contains(term) ||
                    (term.contains(combined) && combined.length >= 4)
            }
        }

        if (labelMatches.isEmpty()) return null

        // Prefer a large card whose dimensions resemble a task snapshot card
        val largeCardMatch = labelMatches
            .filter { it.width >= minCardW && it.height >= minCardH }
            .maxByOrNull { it.width.toLong() * it.height.toLong() }
        if (largeCardMatch != null) return largeCardMatch

        // Otherwise, the matched node is probably the app title / icon above a snapshot card.
        // Pick the large task/snapshot card whose horizontal span overlaps this header and sits below/near it.
        val anchor = labelMatches.first()
        val associatedCard = nodes
            .filter { candidate ->
                candidate.width >= minCardW &&
                    candidate.height >= minCardH &&
                    candidate.right >= anchor.left - screenWidth / 6 &&
                    candidate.left <= anchor.right + screenWidth / 6 &&
                    candidate.bottom >= anchor.centerY &&
                    (candidate.top - anchor.bottom) <= screenHeight / 3
            }
            .maxByOrNull { candidate ->
                val isSnapshotView = candidate.viewId.contains("snapshot", true) ||
                    candidate.viewId.contains("task", true) ||
                    candidate.supportsDismissAction
                val bonus = if (isSnapshotView) 10_000_000L else 0L
                bonus + (candidate.width.toLong() * candidate.height.toLong())
            }

        return associatedCard ?: anchor
    }

    /**
     * Finds a "Clear all" / "Close all" button inside Recents when the user asked to close all apps.
     */
    fun findClearAllButton(nodes: List<RecentsNodeCandidate>): RecentsNodeCandidate? {
        return nodes.firstOrNull { node ->
            val combined = normalizeToken("${node.label} ${node.contentDescription}")
            val vid = node.viewId.lowercase(Locale.ROOT)
            val isExplicitClearView = vid.contains("clear_all") ||
                vid.contains("dismiss_all") ||
                vid.contains("clearall") ||
                vid.contains("clearanimview") ||
                vid.contains("btn_clear") ||
                vid.contains("clear_btn") ||
                vid.contains("clear_button")
            (node.isClickable || isExplicitClearView) && (
                isExplicitClearView ||
                    clearAllKeywords.any { kw -> combined == kw || (kw.length >= 7 && combined.contains(kw)) }
                )
        }
    }

    /**
     * Checks whether the screen looks like Android Recents / Task Overview rather than an ordinary app.
     */
    fun isLikelyRecentsScreen(nodes: List<RecentsNodeCandidate>): Boolean {
        if (nodes.any { it.viewId.contains("recents", true) || it.viewId.contains("task_view", true) || it.viewId.contains("snapshot", true) }) {
            return true
        }
        return nodes.any { n ->
            systemLauncherIds.any { n.packageName.contains(it, true) }
        }
    }

    /**
     * Detects whether the Recents screen uses a 2-column vertical grid (e.g. Xiaomi MIUI / HyperOS),
     * a stacked wide list, or a standard horizontal card carousel.
     */
    fun detectRecentsLayout(
        nodes: List<RecentsNodeCandidate>,
        screenWidth: Int,
        screenHeight: Int
    ): RecentsLayoutKind {
        if (nodes.isEmpty() || screenWidth <= 0 || screenHeight <= 0) {
            return RecentsLayoutKind.HORIZONTAL_CAROUSEL
        }
        val minTaskW = (screenWidth * 0.24f).roundToInt()
        val minTaskH = (screenHeight * 0.14f).roundToInt()
        val taskCards = nodes.filter { it.width >= minTaskW && it.height >= minTaskH }

        val narrowCards = taskCards.filter { it.width <= (screenWidth * 0.56f).roundToInt() }
        val hasLeftCol = narrowCards.any { it.centerX < screenWidth / 2 }
        val hasRightCol = narrowCards.any { it.centerX > screenWidth / 2 }
        val isMiuiHomeRecents = nodes.any {
            it.packageName.contains("com.miui.home", true) &&
                (it.viewId.contains("task", true) || it.viewId.contains("recents", true) || it.viewId.contains("snapshot", true))
        }
        if ((hasLeftCol && hasRightCol) || (isMiuiHomeRecents && narrowCards.isNotEmpty())) {
            return RecentsLayoutKind.GRID_2_COLUMN
        }
        val hasWideFlatRows = taskCards.any { it.width > screenWidth * 0.68f && it.height < screenHeight * 0.30f }
        return if (hasWideFlatRows) RecentsLayoutKind.VERTICAL_LIST else RecentsLayoutKind.HORIZONTAL_CAROUSEL
    }

    /**
     * Computes swipe-to-dismiss trajectory for a Recents card.
     * Supports standard vertical swipe-up carousel (Pixel/Samsung/OnePlus),
     * 2-column vertical grid outward horizontal swipe (Xiaomi MIUI/HyperOS),
     * and horizontal swipe fallback for stacked list Recents or retry passes.
     */
    fun computeSwipeToDismiss(
        card: RecentsNodeCandidate,
        screenWidth: Int,
        screenHeight: Int,
        attemptIndex: Int = 0,
        layoutKind: RecentsLayoutKind = RecentsLayoutKind.HORIZONTAL_CAROUSEL
    ): RecentsSwipeTrajectory {
        val isWideFlatRow = card.width > screenWidth * 0.68f && card.height < screenHeight * 0.30f
        if (layoutKind == RecentsLayoutKind.GRID_2_COLUMN) {
            // MIUI/HyperOS 2-column grid dismisses horizontally toward the outer screen edge on attempt 0
            if (attemptIndex == 0) {
                val sy = card.centerY.coerceIn((screenHeight * 0.15f).toInt(), (screenHeight * 0.85f).toInt()).toFloat()
                val sx = card.centerX.coerceIn((screenWidth * 0.12f).toInt(), (screenWidth * 0.88f).toInt()).toFloat()
                val ex = if (card.centerX < screenWidth / 2) screenWidth * 0.04f else screenWidth * 0.96f
                return RecentsSwipeTrajectory(sx, sy, ex, sy, durationMs = 240L)
            }
            // Retry fallback: try opposite side or brisk vertical swipe
            val sy = card.centerY.coerceIn((screenHeight * 0.15f).toInt(), (screenHeight * 0.85f).toInt()).toFloat()
            val sx = card.centerX.coerceIn((screenWidth * 0.12f).toInt(), (screenWidth * 0.88f).toInt()).toFloat()
            val ex = if (card.centerX < screenWidth / 2) screenWidth * 0.96f else screenWidth * 0.04f
            return RecentsSwipeTrajectory(sx, sy, ex, sy, durationMs = 250L)
        }

        val swipeHorizontal = isWideFlatRow || layoutKind == RecentsLayoutKind.VERTICAL_LIST || attemptIndex >= 1

        return if (!swipeHorizontal) {
            val sx = card.centerX.coerceIn((screenWidth * 0.15f).toInt(), (screenWidth * 0.85f).toInt()).toFloat()
            val sy = (card.top + card.height * 0.58f).coerceIn(screenHeight * 0.25f, screenHeight * 0.85f)
            val ey = (screenHeight * 0.04f).coerceAtMost(sy - screenHeight * 0.45f).coerceAtLeast(10f)
            RecentsSwipeTrajectory(sx, sy, sx, ey, durationMs = 260L)
        } else {
            val sy = card.centerY.coerceIn((screenHeight * 0.15f).toInt(), (screenHeight * 0.85f).toInt()).toFloat()
            val sx = card.centerX.coerceIn((screenWidth * 0.25f).toInt(), (screenWidth * 0.75f).toInt()).toFloat()
            val ex = if (attemptIndex % 2 == 1) (screenWidth * 0.94f) else (screenWidth * 0.06f)
            RecentsSwipeTrajectory(sx, sy, ex, sy, durationMs = 250L)
        }
    }
}
