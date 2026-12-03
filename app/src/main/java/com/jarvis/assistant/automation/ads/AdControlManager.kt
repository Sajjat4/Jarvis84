package com.jarvis.assistant.automation.ads

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import com.jarvis.assistant.data.preferences.AppPreferences
import java.util.Locale

/**
 * Intelligent YouTube & General Website/App Ad & Overlay Controller.
 * Detects and skips/closes intrusive ads cleanly while strictly avoiding false positives
 * on normal navigation controls or non-skippable countdowns.
 */
object AdControlManager {

    private const val TAG = "AdControlManager"
    private const val AUTO_SCAN_THROTTLE_MS = 350L
    private const val CLICK_COOLDOWN_MS = 1200L

    private val YOUTUBE_PACKAGES = setOf(
        "com.google.android.youtube",
        "app.revanced.android.youtube",
        "com.google.android.apps.youtube.music"
    )

    private val SKIPPED_SYSTEM_PACKAGES = setOf(
        "com.jarvis.assistant",
        "com.android.systemui",
        "com.android.settings",
        "com.google.android.inputmethod.latin"
    )

    private val YT_SKIP_VIEW_IDS = listOf(
        "skip_ad_button_text",
        "skip_ad_button",
        "ad_skip_button",
        "skip_ad"
    )

    private val YT_SKIP_LABELS = listOf(
        "skip ad",
        "skip ads",
        "skip",
        "স্কিপ অ্যাড",
        "এড়িয়ে যান",
        "বিজ্ঞাপন এড়িয়ে যান"
    )

    private val YT_DISMISS_PROMO_LABELS = listOf(
        "skip trial",
        "no thanks",
        "dismiss",
        "not now",
        "no, thanks"
    )

    private val GENERAL_AD_CLOSE_IDS = listOf(
        "ad_close",
        "ia_close_button",
        "mbridge_windown_close",
        "close_ad",
        "ad_dismiss",
        "ad_skip",
        "interstitial_close",
        "tt_video_ad_close"
    )

    private val GENERAL_EXPLICIT_AD_LABELS = listOf(
        "skip ad",
        "skip ads",
        "close ad",
        "dismiss ad",
        "skip video",
        "reward granted",
        "বিজ্ঞাপন বন্ধ",
        "স্কিপ অ্যাড"
    )

    private val AD_CONTEXT_HINTS = listOf(
        "sponsored",
        "advertisement",
        "google ads",
        "ad ·",
        "promoted",
        "reward in",
        "ad choices",
        "why this ad",
        "বিজ্ঞাপন"
    )

    data class AdNodeDescriptor(
        val viewId: String,
        val text: String,
        val contentDesc: String,
        val className: String,
        val isClickable: Boolean,
        val isVisible: Boolean,
        val bounds: Rect? = null,
        val clickableAncestorIndex: Int? = null
    )

    data class AdCandidateMatch(
        val nodeIndex: Int,
        val actionReason: String,
        val isYouTube: Boolean
    )

    data class AdActionResult(
        val acted: Boolean,
        val message: String,
        val isYouTubeAd: Boolean = false
    )

    @Volatile
    private var lastScanAtMs: Long = 0L

    @Volatile
    private var lastClickAtMs: Long = 0L

    fun onAccessibilityEvent(
        service: AccessibilityService,
        root: AccessibilityNodeInfo?,
        packageName: String
    ) {
        if (root == null || packageName.isBlank()) return
        if (packageName in SKIPPED_SYSTEM_PACKAGES || packageName.startsWith("com.android.launcher")) return

        val prefs = AppPreferences(service.applicationContext)
        if (!prefs.isAutoAdSkipEnabled) return

        val now = System.currentTimeMillis()
        if (now - lastScanAtMs < AUTO_SCAN_THROTTLE_MS) return
        if (now - lastClickAtMs < CLICK_COOLDOWN_MS) return
        lastScanAtMs = now

        val result = inspectAndHandleAds(service, root, packageName, forceManual = false)
        if (result.acted) {
            lastClickAtMs = System.currentTimeMillis()
            Log.i(TAG, "Auto ad action executed in $packageName: ${result.message}")
        }
    }

    fun inspectAndHandleAds(
        service: AccessibilityService,
        root: AccessibilityNodeInfo?,
        packageName: String = root?.packageName?.toString().orEmpty(),
        forceManual: Boolean = true
    ): AdActionResult {
        if (root == null) {
            return AdActionResult(false, "স্ক্রিন অ্যাক্সেস পাওয়া যাচ্ছে না।")
        }

        val nodePairs = ArrayList<Pair<AccessibilityNodeInfo, AdNodeDescriptor>>(96)
        collectDescriptors(root, nodePairs, clickableAncestorIdx = null, depth = 0)
        if (nodePairs.isEmpty()) {
            return AdActionResult(false, "বর্তমানে স্ক্রিনে কোনো অ্যাড পাওয়া যায়নি।")
        }

        val descriptors = nodePairs.map { it.second }
        val match = findSkipOrCloseCandidate(descriptors, packageName)
            ?: return if (isYouTubePackage(packageName) && isYouTubeCountdownAdVisible(descriptors)) {
                AdActionResult(
                    acted = false,
                    message = "YouTube অ্যাডের Skip বাটন এখনো আনলক হয়নি (কাউন্টডাউন চলছে)। আনলক হওয়ার সাথে সাথেই আমি স্কিপ করবো।",
                    isYouTubeAd = true
                )
            } else {
                AdActionResult(false, "স্ক্রিনে স্কিপ বা বন্ধ করার মতো কোনো অ্যাড বাটন পাওয়া যায়নি।")
            }

        val targetPair = nodePairs.getOrNull(match.nodeIndex)
            ?: return AdActionResult(false, "অ্যাড বাটনটি আর দৃশ্যমান নেই।")

        val nodeToTap = targetPair.first
        var clicked = nodeToTap.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        if (!clicked) {
            val ancestorIdx = targetPair.second.clickableAncestorIndex
            if (ancestorIdx != null) {
                clicked = nodePairs.getOrNull(ancestorIdx)?.first
                    ?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
            }
        }

        if (!clicked && (forceManual || match.isYouTube)) {
            val rect = targetPair.second.bounds
            if (rect != null && rect.width() > 0 && rect.height() > 0) {
                clicked = dispatchTap(service, rect.centerX().toFloat(), rect.centerY().toFloat())
            }
        }

        if (clicked) {
            lastClickAtMs = System.currentTimeMillis()
        }

        return if (clicked) {
            AdActionResult(
                acted = true,
                message = if (match.isYouTube) "YouTube অ্যাড স্কিপ করা হয়েছে।" else "অ্যাড/পপ-আপ বন্ধ করা হয়েছে।",
                isYouTubeAd = match.isYouTube
            )
        } else {
            AdActionResult(false, "অ্যাড বাটনে ট্যাপ করা যায়নি (${match.actionReason})।")
        }
    }

    /**
     * Pure, deterministic ad-button selector testable in isolation.
     */
    fun findSkipOrCloseCandidate(
        nodes: List<AdNodeDescriptor>,
        packageName: String
    ): AdCandidateMatch? {
        val pkgLower = packageName.lowercase(Locale.ROOT)
        val isYt = isYouTubePackage(pkgLower)

        if (isYt) {
            // 1. View ID match for YouTube Skip Ad button
            for ((index, node) in nodes.withIndex()) {
                if (!node.isVisible) continue
                val id = node.viewId.lowercase(Locale.ROOT)
                val label = combinedLabel(node)
                val isActionable = node.isClickable || node.clickableAncestorIndex != null
                if (!isActionable) continue
                if (isCountdownLockedLabel(label)) continue

                if (YT_SKIP_VIEW_IDS.any { id.contains(it) }) {
                    return AdCandidateMatch(index, "YouTube skip button viewId ($id)", isYouTube = true)
                }
            }

            // 2. Exact / clean prefix label match for YouTube Skip Ad
            for ((index, node) in nodes.withIndex()) {
                if (!node.isVisible) continue
                val isActionable = node.isClickable || node.clickableAncestorIndex != null
                if (!isActionable) continue
                val label = combinedLabel(node)
                if (label.isBlank() || isCountdownLockedLabel(label)) continue

                val exactOrShortSkip = YT_SKIP_LABELS.any { kw ->
                    label == kw || label.startsWith("$kw ") || (kw.length >= 6 && label.contains(kw) && label.length <= 24)
                }
                if (exactOrShortSkip) {
                    return AdCandidateMatch(index, "YouTube skip label ('$label')", isYouTube = true)
                }
            }

            // 3. YouTube Premium / promo / survey overlay dismissal ONLY if ad/promo text is present
            val hasYtPromoContext = nodes.any { node ->
                val l = combinedLabel(node)
                l.contains("youtube premium") || l.contains("ad ·") || l.contains("sponsored") ||
                    node.viewId.contains("ad_overlay", ignoreCase = true) ||
                    node.viewId.contains("mealbar", ignoreCase = true)
            }
            if (hasYtPromoContext) {
                for ((index, node) in nodes.withIndex()) {
                    if (!node.isVisible) continue
                    val isActionable = node.isClickable || node.clickableAncestorIndex != null
                    if (!isActionable) continue
                    val label = combinedLabel(node)
                    if (YT_DISMISS_PROMO_LABELS.any { label == it }) {
                        return AdCandidateMatch(index, "YouTube promo dismiss ('$label')", isYouTube = true)
                    }
                }
            }
            return null
        }

        // General Browser / App Ad Overlay Closing (high-precision guards)
        // 1. Explicit ad SDK close resource IDs
        for ((index, node) in nodes.withIndex()) {
            if (!node.isVisible) continue
            val isActionable = node.isClickable || node.clickableAncestorIndex != null
            if (!isActionable) continue
            val id = node.viewId.lowercase(Locale.ROOT)
            if (GENERAL_AD_CLOSE_IDS.any { id.contains(it) }) {
                return AdCandidateMatch(index, "Ad close viewId ($id)", isYouTube = false)
            }
        }

        // 2. Explicit "Skip Ad" / "Close Ad" labels
        for ((index, node) in nodes.withIndex()) {
            if (!node.isVisible) continue
            val isActionable = node.isClickable || node.clickableAncestorIndex != null
            if (!isActionable) continue
            val label = combinedLabel(node)
            if (label.isBlank() || isCountdownLockedLabel(label)) continue

            if (GENERAL_EXPLICIT_AD_LABELS.any { kw -> label == kw || (label.contains(kw) && label.length <= 28) }) {
                return AdCandidateMatch(index, "Explicit ad action ('$label')", isYouTube = false)
            }
        }

        // 3. Contextual popup close ("close", "skip", "no thanks", "dismiss") ONLY when strong ad context exists on screen
        val hasAdContext = nodes.any { node ->
            if (!node.isVisible) return@any false
            val label = combinedLabel(node)
            val id = node.viewId.lowercase(Locale.ROOT)
            AD_CONTEXT_HINTS.any { label.contains(it) } || id.contains("ad_container") || id.contains("ad_banner")
        }
        if (hasAdContext) {
            for ((index, node) in nodes.withIndex()) {
                if (!node.isVisible) continue
                val isActionable = node.isClickable || node.clickableAncestorIndex != null
                if (!isActionable) continue
                val label = combinedLabel(node)
                if (label in setOf("skip", "close", "dismiss", "no thanks", "not now", "✕", "×")) {
                    // Guard against closing the browser toolbar itself
                    val id = node.viewId.lowercase(Locale.ROOT)
                    if (!id.contains("tab_switcher") && !id.contains("back_button") && !id.contains("close_tab")) {
                        return AdCandidateMatch(index, "Contextual ad dismiss ('$label')", isYouTube = false)
                    }
                }
            }
        }

        return null
    }

    fun isYouTubeCountdownAdVisible(nodes: List<AdNodeDescriptor>): Boolean {
        return nodes.any { node ->
            node.isVisible && isCountdownLockedLabel(combinedLabel(node))
        }
    }

    private fun isYouTubePackage(pkg: String): Boolean =
        pkg.lowercase(Locale.ROOT) in YOUTUBE_PACKAGES

    private fun combinedLabel(node: AdNodeDescriptor): String =
        (node.text.ifBlank { node.contentDesc }).trim().lowercase(Locale.ROOT)

    private fun isCountdownLockedLabel(label: String): Boolean {
        if (label.isBlank()) return false
        return label.contains("skip in ") ||
            label.contains("skip ad in") ||
            label.contains("will be skippable") ||
            label.contains("you can skip") ||
            Regex("""^\d+\s*s(ec)?$""").matches(label)
    }

    private fun collectDescriptors(
        node: AccessibilityNodeInfo,
        out: MutableList<Pair<AccessibilityNodeInfo, AdNodeDescriptor>>,
        clickableAncestorIdx: Int?,
        depth: Int
    ) {
        if (depth > 22 || out.size >= 140) return
        val rect = Rect()
        node.getBoundsInScreen(rect)
        val myIdx = out.size
        val desc = AdNodeDescriptor(
            viewId = node.viewIdResourceName?.toString().orEmpty(),
            text = node.text?.toString().orEmpty(),
            contentDesc = node.contentDescription?.toString().orEmpty(),
            className = node.className?.toString().orEmpty(),
            isClickable = node.isClickable,
            isVisible = node.isVisibleToUser,
            bounds = rect,
            clickableAncestorIndex = if (node.isClickable) myIdx else clickableAncestorIdx
        )
        out.add(node to desc)

        val nextClickableIdx = if (node.isClickable) myIdx else clickableAncestorIdx
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectDescriptors(child, out, nextClickableIdx, depth + 1)
        }
    }

    private fun dispatchTap(service: AccessibilityService, x: Float, y: Float): Boolean {
        return try {
            val path = Path().apply { moveTo(x, y) }
            val stroke = GestureDescription.StrokeDescription(path, 0L, 45L)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            service.dispatchGesture(gesture, null, null)
        } catch (e: Exception) {
            Log.w(TAG, "dispatchTap failed: ${e.message}")
            false
        }
    }
}
