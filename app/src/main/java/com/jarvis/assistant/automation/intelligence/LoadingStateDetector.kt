package com.jarvis.assistant.automation.intelligence

import android.view.accessibility.AccessibilityNodeInfo
import java.util.Locale

/**
 * Detects whether a screen, browser tab, or WebView is currently loading/buffering
 * so Jarvis waits patiently instead of reporting premature click/page failures.
 */
object LoadingStateDetector {

    data class UiNodeSnapshot(
        val className: String = "",
        val viewId: String = "",
        val text: String = "",
        val contentDesc: String = "",
        val isVisible: Boolean = true,
        val isProgressIndeterminate: Boolean = false,
        val progressPercent: Float? = null
    )

    data class LoadingAssessment(
        val isLoading: Boolean,
        val reason: String,
        val confidence: Float
    )

    private val LOADING_KEYWORDS = listOf(
        "loading", "buffering", "please wait", "working…", "working...",
        "connecting", "opening", "fetching", "initializing", "reloading",
        "লোড হচ্ছে", "অপেক্ষা করুন", "অপেক্ষা", "খুলছে"
    )

    private val PROGRESS_VIEW_ID_HINTS = listOf(
        "progress_bar", "progressbar", "loading_indicator", "loading_spinner",
        "swipe_refresh", "line_progress", "toolbar_progress", "page_load_progress",
        "spinner", "shimmer"
    )

    fun assess(root: AccessibilityNodeInfo?): LoadingAssessment {
        if (root == null) {
            return LoadingAssessment(
                isLoading = true,
                reason = "Active window root is temporarily null while transitioning",
                confidence = 0.65f
            )
        }
        val snapshots = ArrayList<UiNodeSnapshot>(64)
        collectSnapshots(root, snapshots, depth = 0)
        return assessSnapshots(snapshots, root.packageName?.toString().orEmpty())
    }

    fun assessSnapshots(
        nodes: List<UiNodeSnapshot>,
        packageName: String = ""
    ): LoadingAssessment {
        if (nodes.isEmpty()) {
            return LoadingAssessment(
                isLoading = true,
                reason = "Screen tree is currently empty while window hydrates",
                confidence = 0.70f
            )
        }

        val visibleNodes = nodes.filter { it.isVisible }
        if (visibleNodes.isEmpty()) {
            return LoadingAssessment(false, "", 0f)
        }

        // 1. Active ProgressBar (excluding media SeekBars)
        for (node in visibleNodes) {
            val cls = node.className.lowercase(Locale.ROOT)
            val id = node.viewId.lowercase(Locale.ROOT)
            val isSeekBar = cls.contains("seekbar")
            val isProgressClass = !isSeekBar && (cls.contains("progressbar") || cls.contains("swiperefresh"))
            val isProgressId = !isSeekBar && PROGRESS_VIEW_ID_HINTS.any { id.contains(it) }

            if (isProgressClass || isProgressId) {
                val pct = node.progressPercent
                // If RangeInfo reports >= 99% completion, loading is essentially finished
                if (pct == null || node.isProgressIndeterminate || pct < 0.98f) {
                    return LoadingAssessment(
                        isLoading = true,
                        reason = "Active progress indicator detected (${id.ifBlank { cls }})",
                        confidence = 0.90f
                    )
                }
            }
        }

        // 2. Explicit Loading / Buffering Copy
        for (node in visibleNodes) {
            val combined = "${node.text} ${node.contentDesc}".trim().lowercase(Locale.ROOT)
            if (combined.isBlank()) continue
            val hit = LOADING_KEYWORDS.firstOrNull { kw ->
                combined == kw || (combined.length <= 64 && combined.contains(kw))
            }
            if (hit != null) {
                return LoadingAssessment(
                    isLoading = true,
                    reason = "Loading text detected ('$hit')",
                    confidence = 0.85f
                )
            }
        }

        // 3. Sparse / Hydrating WebView (e.g., Chrome opened a page whose DOM isn't painted yet)
        val hasWebView = visibleNodes.any {
            it.className.contains("WebView", ignoreCase = true)
        }
        if (hasWebView) {
            val meaningfulTextNodes = visibleNodes.count { node ->
                val cls = node.className.lowercase(Locale.ROOT)
                val id = node.viewId.lowercase(Locale.ROOT)
                val isBrowserChrome = id.contains("url_bar") || id.contains("toolbar") || id.contains("tab_switcher")
                !isBrowserChrome && !cls.contains("webview") &&
                    (node.text.trim().length >= 3 || node.contentDesc.trim().length >= 3)
            }
            if (meaningfulTextNodes <= 2) {
                return LoadingAssessment(
                    isLoading = true,
                    reason = "WebView is still hydrating page content ($packageName)",
                    confidence = 0.78f
                )
            }
        }

        return LoadingAssessment(false, "UI appears settled", 0.0f)
    }

    private fun collectSnapshots(
        node: AccessibilityNodeInfo,
        out: MutableList<UiNodeSnapshot>,
        depth: Int
    ) {
        if (depth > 22 || out.size >= 160) return
        val range = node.rangeInfo
        val progressPercent = if (range != null && range.max > range.min) {
            ((range.current - range.min) / (range.max - range.min)).coerceIn(0f, 1f)
        } else {
            null
        }
        val isIndeterminate = range != null && range.max <= range.min
        out.add(
            UiNodeSnapshot(
                className = node.className?.toString().orEmpty(),
                viewId = node.viewIdResourceName?.toString().orEmpty(),
                text = node.text?.toString().orEmpty(),
                contentDesc = node.contentDescription?.toString().orEmpty(),
                isVisible = node.isVisibleToUser,
                isProgressIndeterminate = isIndeterminate,
                progressPercent = progressPercent
            )
        )
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectSnapshots(child, out, depth + 1)
        }
    }
}
