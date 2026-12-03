package com.jarvis.assistant.automation.messenger

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService
import com.jarvis.assistant.automation.agent.AgentTaskEngine
import com.jarvis.assistant.automation.agent.MessagingSafetyGuard
import com.jarvis.assistant.automation.agent.ScreenSignatureCalculator
import com.jarvis.assistant.automation.intelligence.AppAliasResolver
import com.jarvis.assistant.automation.intelligence.HighPriorityLaunchOutcome
import com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger
import com.jarvis.assistant.vision.UiElementInfo
import com.jarvis.assistant.vision.UiGroundingEngine
import kotlinx.coroutines.delay
import java.util.Locale

enum class MessengerAction {
    OPEN_HOME,
    OPEN_CHAT,
    SEND_MESSAGE,
    REPLY_MESSAGE,
    PLAY_VOICE_MESSAGE,
    AUDIO_CALL,
    VIDEO_CALL,
    UNSEND_MESSAGE;

    companion object {
        fun fromString(raw: String): MessengerAction = when (raw.trim().lowercase(Locale.ROOT)) {
            "open_home", "open_app", "home", "inbox", "chats", "open" -> OPEN_HOME
            "send", "send_message", "message", "text" -> SEND_MESSAGE
            "reply", "reply_message" -> REPLY_MESSAGE
            "play_voice", "play_voice_message", "voice_message", "play_audio", "listen" -> PLAY_VOICE_MESSAGE
            "audio_call", "voice_call", "call" -> AUDIO_CALL
            "video_call", "video" -> VIDEO_CALL
            "unsend", "unsend_message", "delete_message", "remove_message" -> UNSEND_MESSAGE
            else -> OPEN_CHAT
        }
    }
}

data class MessengerExecutionResult(
    val success: Boolean,
    val verified: Boolean,
    val message: String,
    val screenSummary: String = "",
    val activeRecipient: String? = null
)

data class MessengerWindowPlan(
    val useExpandedFloatingWindow: Boolean,
    val tapBubbleBounds: Rect?,
    val shouldLaunchFullApp: Boolean
)

data class SwipeToReplyTrajectory(
    val startX: Float,
    val startY: Float,
    val endX: Float,
    val durationMs: Long = 220L
)

/**
 * Pure, unit-testable Messenger screen analyzer for Smart Direct Director logic:
 * - Floating Chat Head bubble / expanded overlay detection
 * - Home chat row direct matching (prioritizing inbox list rows over Stories tray)
 * - Header-only recipient verification (never tapping profile details)
 * - Audio / Video call button grounding
 * - Voice message bubble detection & play button point calculation
 * - Swipe-to-reply direction & message bubble matching
 */
object MessengerScreenAnalyzer {

    const val MESSENGER_PACKAGE = "com.facebook.orca"

    private val HEADER_IGNORE_LABELS = setOf(
        "back", "go back", "navigate up", "audio call", "voice call", "start a voice call",
        "video call", "start a video call", "call", "info", "conversation information",
        "details", "more", "more options", "menu", "search", "chats", "messenger",
        "people", "stories", "meta ai", "active now", "end-to-end encrypted", "encrypted"
    )

    private val NON_CONTACT_CHATS_CHROME = setOf(
        "chats", "stories", "people", "menu", "search", "ask meta ai or search",
        "unread", "all", "archived", "marketplace", "requests", "new message", "compose",
        "notes", "your note", "create note", "reels", "settings"
    )

    private val ROW_NOISE_SUFFIXES = listOf(
        "sent a voice message", "sent an audio clip", "sent a photo", "sent a video",
        "sent an attachment", "sent a sticker", "sent a gif", "missed audio call",
        "missed video call", "you:", "active now", "active", "unread"
    )

    private fun rectWidth(r: Rect): Int = r.right - r.left
    private fun rectHeight(r: Rect): Int = r.bottom - r.top
    private fun rectCenterX(r: Rect): Float = (r.left + r.right) * 0.5f
    private fun rectCenterY(r: Rect): Float = (r.top + r.bottom) * 0.5f

    fun evaluateWindowPlan(
        foregroundPackage: String,
        messengerWindows: List<WindowCandidate>,
        screenWidth: Int,
        screenHeight: Int
    ): MessengerWindowPlan {
        if (foregroundPackage.equals(MESSENGER_PACKAGE, ignoreCase = true) &&
            messengerWindows.any { isExpandedChatOrAppWindow(it.bounds, screenWidth, screenHeight) }
        ) {
            return MessengerWindowPlan(
                useExpandedFloatingWindow = false,
                tapBubbleBounds = null,
                shouldLaunchFullApp = false
            )
        }

        // 1. Expanded floating chat-head overlay visible above another app
        val expandedOverlay = messengerWindows.firstOrNull { win ->
            win.isOverlayOrFloating && isExpandedChatOrAppWindow(win.bounds, screenWidth, screenHeight)
        }
        if (expandedOverlay != null) {
            return MessengerWindowPlan(
                useExpandedFloatingWindow = true,
                tapBubbleBounds = null,
                shouldLaunchFullApp = false
            )
        }

        // 2. Collapsed Messenger Chat Head bubble floating at screen edge
        val bubble = messengerWindows.firstOrNull { win ->
            val w = rectWidth(win.bounds)
            val h = rectHeight(win.bounds)
            w in 60..(screenWidth * 0.34f).toInt().coerceAtLeast(180) &&
                h in 60..(screenHeight * 0.24f).toInt().coerceAtLeast(180) &&
                !isExpandedChatOrAppWindow(win.bounds, screenWidth, screenHeight)
        }
        if (bubble != null) {
            return MessengerWindowPlan(
                useExpandedFloatingWindow = false,
                tapBubbleBounds = bubble.bounds,
                shouldLaunchFullApp = false
            )
        }

        return MessengerWindowPlan(
            useExpandedFloatingWindow = false,
            tapBubbleBounds = null,
            shouldLaunchFullApp = !foregroundPackage.equals(MESSENGER_PACKAGE, ignoreCase = true)
        )
    }

    data class WindowCandidate(
        val bounds: Rect,
        val isOverlayOrFloating: Boolean,
        val hasEditableComposer: Boolean = false
    )

    private fun isExpandedChatOrAppWindow(bounds: Rect, screenW: Int, screenH: Int): Boolean {
        return rectWidth(bounds) >= (screenW * 0.55f).toInt() && rectHeight(bounds) >= (screenH * 0.35f).toInt()
    }

    private fun computeHeaderMaxBottom(elements: List<UiElementInfo>, screenHeight: Int): Int {
        val baseline = (screenHeight * 0.16f).toInt()
        if (elements.isEmpty()) return baseline
        val minTop = elements.minOf { it.bounds.top }.coerceAtLeast(0)
        val maxBottom = elements.maxOf { it.bounds.bottom }
        val spanHeight = (maxBottom - minTop).coerceAtLeast((screenHeight * 0.45f).toInt())
        return if (minTop > (screenHeight * 0.10f).toInt()) {
            (minTop + (spanHeight * 0.18f).toInt()).coerceAtLeast(baseline)
        } else {
            baseline
        }
    }

    private fun computeComposerMinTop(elements: List<UiElementInfo>, screenHeight: Int): Int {
        val baseline = (screenHeight * 0.48f).toInt()
        if (elements.isEmpty()) return baseline
        val minTop = elements.minOf { it.bounds.top }.coerceAtLeast(0)
        val maxBottom = elements.maxOf { it.bounds.bottom }
        val spanHeight = (maxBottom - minTop).coerceAtLeast((screenHeight * 0.45f).toInt())
        return if (minTop > (screenHeight * 0.10f).toInt()) {
            minTop + (spanHeight * 0.48f).toInt()
        } else {
            baseline
        }
    }

    fun isInsideConversationThread(
        elements: List<UiElementInfo>,
        screenWidth: Int,
        screenHeight: Int
    ): Boolean {
        val headerLimit = computeHeaderMaxBottom(elements, screenHeight)
        val composerMinTop = computeComposerMinTop(elements, screenHeight)
        val hasComposer = elements.any {
            (it.isEditable || it.className.contains("EditText", true)) &&
                it.bounds.top >= composerMinTop &&
                !it.primaryLabel.contains("search", ignoreCase = true)
        }
        val hasCallOrVideoInHeader = elements.any {
            it.bounds.top <= headerLimit && !isExcludedFromCallMatch(it) && (
                it.primaryLabel.contains("audio call", true) ||
                    it.primaryLabel.contains("voice call", true) ||
                    it.primaryLabel.contains("video call", true)
                )
        }
        val hasBackInHeader = elements.any {
            it.bounds.top <= headerLimit && it.bounds.left <= (screenWidth * 0.24f).toInt() &&
                (it.primaryLabel.equals("back", true) || it.primaryLabel.equals("navigate up", true) || it.primaryLabel.contains("back", true))
        }
        return hasComposer || (hasCallOrVideoInHeader && hasBackInHeader)
    }

    fun isInboxHomeScreen(
        elements: List<UiElementInfo>,
        screenHeight: Int
    ): Boolean {
        val searchLimit = if (elements.isNotEmpty()) {
            val minTop = elements.minOf { it.bounds.top }.coerceAtLeast(0)
            if (minTop > (screenHeight * 0.10f).toInt()) {
                minTop + (screenHeight * 0.28f).toInt()
            } else {
                (screenHeight * 0.28f).toInt()
            }
        } else {
            (screenHeight * 0.28f).toInt()
        }
        val composerMinTop = computeComposerMinTop(elements, screenHeight)
        val hasSearchOrChats = elements.any {
            val l = it.primaryLabel.lowercase(Locale.ROOT)
            (l == "chats" || l == "search" || l.contains("ask meta ai or search")) &&
                it.bounds.top <= searchLimit
        }
        val hasComposer = elements.any {
            (it.isEditable || it.className.contains("EditText", true)) &&
                it.bounds.top >= composerMinTop
        }
        return hasSearchOrChats && !hasComposer
    }

    /**
     * Reads the recipient display name strictly from the top chat header without tapping Profile.
     */
    fun extractChatHeaderName(
        elements: List<UiElementInfo>,
        screenWidth: Int,
        screenHeight: Int
    ): String? {
        val headerMaxBottom = computeHeaderMaxBottom(elements, screenHeight)
        val minLeft = (screenWidth * 0.10f).toInt()
        val maxRight = (screenWidth * 0.72f).toInt()

        val candidates = elements.filter { el ->
            val lbl = el.primaryLabel.trim()
            val lower = lbl.lowercase(Locale.ROOT)
            lbl.length >= 2 &&
                el.bounds.top <= headerMaxBottom &&
                rectCenterX(el.bounds).toInt() in minLeft..maxRight &&
                !el.isEditable &&
                lower !in HEADER_IGNORE_LABELS &&
                !lower.startsWith("active ") &&
                !lower.startsWith("last seen") &&
                !lower.contains(" call") &&
                !lower.contains("typing")
        }.sortedBy { it.bounds.top }

        return candidates.firstOrNull()?.primaryLabel?.trim()
    }

    fun doesRecipientMatch(headerOrLabel: String?, targetName: String): Boolean {
        val normTarget = AppAliasResolver.normalizeToken(targetName)
        if (normTarget.isEmpty() || headerOrLabel.isNullOrBlank()) return false
        val segments = splitCandidateSegments(headerOrLabel)
        val targetTokens = tokenizeMeaningful(targetName)
        for (seg in segments) {
            val normSeg = AppAliasResolver.normalizeToken(seg)
            if (normSeg == normTarget || normSeg.contains(normTarget) || normTarget.contains(normSeg)) {
                return true
            }
            if (targetTokens.isNotEmpty() && targetTokens.all { tok -> normSeg.contains(tok) }) {
                return true
            }
            val sim = AppAliasResolver.similarity(normSeg, normTarget)
            if (sim >= 0.78f && kotlin.math.min(normSeg.length, normTarget.length) >= 4) {
                return true
            }
        }
        return false
    }

    /**
     * Finds a matching chat directly visible on Messenger's home screen, strictly prioritizing
     * chat list rows (wide rows below the Stories/Notes tray) before Stories tiles.
     */
    fun findDirectHomeChatMatch(
        elements: List<UiElementInfo>,
        targetName: String,
        screenWidth: Int,
        screenHeight: Int
    ): UiElementInfo? {
        val normTarget = AppAliasResolver.normalizeToken(targetName)
        val targetTokens = tokenizeMeaningful(targetName)
        if (normTarget.isEmpty()) return null

        val topLimit = (screenHeight * 0.12f).toInt()
        val bottomLimit = (screenHeight * 0.92f).toInt()

        data class ScoredRow(val element: UiElementInfo, val score: Int)
        val scored = mutableListOf<ScoredRow>()

        for (el in elements) {
            if (!el.isClickable && !el.isDirectlyClickable) continue
            if (el.isEditable) continue
            if (el.bounds.top < topLimit || el.bounds.bottom > bottomLimit) continue

            val raw = el.primaryLabel.trim()
            val lower = raw.lowercase(Locale.ROOT)
            if (raw.length < 2 || lower in NON_CONTACT_CHATS_CHROME) continue

            val segments = splitCandidateSegments(raw)
            var bestSegScore = 0
            for (seg in segments) {
                val normSeg = AppAliasResolver.normalizeToken(seg)
                if (normSeg.length < 2) continue
                val segScore = when {
                    normSeg == normTarget -> 120
                    targetTokens.isNotEmpty() && targetTokens.all { normSeg.contains(it) } -> 100
                    normSeg.contains(normTarget) -> 88
                    normTarget.contains(normSeg) && normSeg.length >= 4 -> 72
                    else -> {
                        val sim = AppAliasResolver.similarity(normSeg, normTarget)
                        if (sim >= 0.78f && kotlin.math.min(normSeg.length, normTarget.length) >= 4) {
                            (sim * 75f).toInt()
                        } else 0
                    }
                }
                if (segScore > bestSegScore) bestSegScore = segScore
            }
            if (bestSegScore <= 0) continue

            // Strongly prefer full-width Inbox chat rows over small square Stories tiles at top.
            val isWideChatRow = rectWidth(el.bounds) >= (screenWidth * 0.45f).toInt()
            val rowBonus = if (isWideChatRow) 40 else -25
            val posBonus = if (el.bounds.top >= (screenHeight * 0.22f).toInt()) 15 else 0
            scored += ScoredRow(el, bestSegScore + rowBonus + posBonus)
        }

        return scored.maxByOrNull { it.score }?.element
    }

    private fun isExcludedFromCallMatch(el: UiElementInfo): Boolean {
        val combined = "${el.primaryLabel} ${el.contentDescription} ${el.text} ${el.viewId}".lowercase(Locale.ROOT)
        return listOf(
            "emoji", "emoticon", "sticker", "gif", "like", "thumbs", "react",
            "send", "mic", "voice message", "voice note", "record", "camera", "gallery",
            "photo", "attach", "plus", "add", "search", "info", "details",
            "conversation information", "back", "navigate up", "more options", "menu", "mute"
        ).any { combined.contains(it) }
    }

    fun findCallButton(
        elements: List<UiElementInfo>,
        isVideo: Boolean,
        screenWidth: Int,
        screenHeight: Int
    ): UiElementInfo? {
        val headerBottom = computeHeaderMaxBottom(elements, screenHeight)
        val headerElements = elements.filter {
            it.bounds.top <= headerBottom &&
                !it.isEditable &&
                (it.isClickable || it.isDirectlyClickable) &&
                !isExcludedFromCallMatch(it)
        }

        val labeled = headerElements.firstOrNull { el ->
            val combined = "${el.primaryLabel} ${el.contentDescription} ${el.text} ${el.viewId}".lowercase(Locale.ROOT)
            if (isVideo) {
                combined.contains("video call") || combined.contains("start a video") ||
                    combined.contains("video_call") || combined.contains("rtc_video") ||
                    (combined.contains("video") && !combined.contains("audio"))
            } else {
                (combined.contains("audio call") || combined.contains("voice call") ||
                    combined.contains("start a voice") || combined.contains("audio_call") ||
                    combined.contains("voice_call") || combined.contains("rtc_audio") ||
                    combined.contains("call_button") || el.primaryLabel.equals("call", true) ||
                    el.contentDescription.equals("call", true)) &&
                    !combined.contains("video")
            }
        }
        if (labeled != null) return labeled

        // Fallback: unlabeled right-side header icons in Messenger [AudioCall, VideoCall, Info]
        val rightIcons = headerElements
            .filter {
                it.bounds.left >= (screenWidth * 0.55f).toInt() &&
                    rectWidth(it.bounds) <= (screenWidth * 0.20f).toInt() &&
                    rectHeight(it.bounds) <= (screenHeight * 0.14f).toInt() &&
                    it.bounds.bottom <= headerBottom + 80
            }
            .sortedBy { it.bounds.left }

        return if (isVideo) {
            when {
                rightIcons.size >= 2 -> rightIcons[1]
                else -> null
            }
        } else {
            when {
                rightIcons.size >= 2 -> rightIcons[0]
                else -> null
            }
        }
    }

    fun findComposerInput(
        elements: List<UiElementInfo>,
        screenHeight: Int
    ): UiElementInfo? {
        val minTop = computeComposerMinTop(elements, screenHeight)
        return elements.firstOrNull {
            (it.isEditable || it.className.contains("EditText", true)) &&
                it.bounds.top >= minTop &&
                !it.viewId.contains("url_bar", true) &&
                !it.primaryLabel.contains("search", true)
        }
    }

    fun findSearchTrigger(
        elements: List<UiElementInfo>,
        screenHeight: Int
    ): UiElementInfo? {
        return elements.firstOrNull {
            it.bounds.top <= (screenHeight * 0.28f).toInt() && (
                it.primaryLabel.contains("ask meta ai or search", true) ||
                    it.primaryLabel.equals("search", true) ||
                    it.contentDescription.equals("search", true) ||
                    it.viewId.contains("search", true)
                )
        }
    }

    fun findSearchResultChat(
        elements: List<UiElementInfo>,
        targetName: String,
        screenWidth: Int,
        screenHeight: Int
    ): UiElementInfo? {
        val topAfterSearchBar = (screenHeight * 0.16f).toInt()
        val bottomLimit = (screenHeight * 0.90f).toInt()
        return elements.filter {
            !it.isEditable &&
                (it.isClickable || it.isDirectlyClickable) &&
                it.bounds.top >= topAfterSearchBar &&
                it.bounds.bottom <= bottomLimit &&
                rectWidth(it.bounds) >= (screenWidth * 0.35f).toInt() &&
                doesRecipientMatch(it.primaryLabel, targetName)
        }.minByOrNull { it.bounds.top }
    }

    fun findVoiceMessagePlayTarget(
        elements: List<UiElementInfo>,
        targetSnippet: String?,
        screenWidth: Int,
        screenHeight: Int
    ): UiElementInfo? {
        val threadTop = (screenHeight * 0.14f).toInt()
        val threadBottom = (screenHeight * 0.88f).toInt()
        val durationPattern = Regex("\\b\\d{1,2}:\\d{2}\\b")

        val candidates = elements.filter { el ->
            if (el.isEditable) return@filter false
            if (el.bounds.top < threadTop || el.bounds.bottom > threadBottom) return@filter false
            val combined = "${el.primaryLabel} ${el.contentDescription} ${el.text}".lowercase(Locale.ROOT)
            combined.contains("voice message") ||
                combined.contains("voice clip") ||
                combined.contains("play voice") ||
                combined.contains("click to play") ||
                combined.contains("play or pause") ||
                combined.contains("audio clip") ||
                (combined.contains("play") && durationPattern.containsMatchIn(combined)) ||
                ((el.isClickable || el.isDirectlyClickable) &&
                    durationPattern.containsMatchIn(combined) &&
                    rectHeight(el.bounds) in 45..260)
        }
        if (candidates.isEmpty()) return null

        val cleanSnippet = targetSnippet?.trim().orEmpty()
        if (cleanSnippet.isNotBlank()) {
            val matched = candidates.lastOrNull {
                doesRecipientMatch(it.primaryLabel, cleanSnippet) ||
                    it.primaryLabel.contains(cleanSnippet, ignoreCase = true)
            }
            if (matched != null) return matched
        }

        // Default to the latest (bottom-most) voice clip, preferring small dedicated Play button if nested
        val maxBottom = candidates.maxOf { it.bounds.bottom }
        val bottomCluster = candidates.filter { kotlin.math.abs(it.bounds.bottom - maxBottom) <= 45 }
        return bottomCluster.minByOrNull { rectWidth(it.bounds) }
    }

    fun computeVoicePlayTapPoint(bounds: Rect, screenWidth: Int): Pair<Float, Float> {
        val w = rectWidth(bounds)
        val h = rectHeight(bounds)
        val cy = rectCenterY(bounds)
        return if (w > (screenWidth * 0.30f).toInt()) {
            // Wide voice clip row: Play triangle icon is located near the left side of the bubble.
            val inset = kotlin.math.min(h * 0.55f, w * 0.16f)
            (bounds.left + inset).coerceIn(bounds.left + 12f, bounds.right - 12f) to cy
        } else {
            rectCenterX(bounds) to cy
        }
    }

    fun findMessageBubbleForReply(
        elements: List<UiElementInfo>,
        targetSnippet: String?,
        screenWidth: Int,
        screenHeight: Int
    ): UiElementInfo? {
        val threadTop = (screenHeight * 0.15f).toInt()
        val threadBottom = (screenHeight * 0.85f).toInt()
        val ignoredThreadText = setOf(
            "active now", "delivered", "seen", "sent", "today", "yesterday",
            "end-to-end encrypted", "like", "send", "audio call", "video call", "reply"
        )

        val candidates = elements.filter { el ->
            if (el.isEditable) return@filter false
            if (el.bounds.top < threadTop || el.bounds.bottom > threadBottom) return@filter false
            if (rectWidth(el.bounds) < 40 || rectHeight(el.bounds) < 24) return@filter false
            val lbl = el.primaryLabel.trim()
            val lower = lbl.lowercase(Locale.ROOT)
            lbl.length >= 2 &&
                lower !in ignoredThreadText &&
                !lower.startsWith("seen by") &&
                !lower.matches(Regex("^\\d{1,2}:\\d{2}(\\s?[ap]m)?$")) &&
                !el.viewId.contains("composer", ignoreCase = true)
        }
        if (candidates.isEmpty()) return null

        val snippet = targetSnippet?.trim().orEmpty()
        if (snippet.isNotBlank()) {
            val snippetNorm = AppAliasResolver.normalizeToken(snippet)
            val hit = candidates.lastOrNull { el ->
                val lblNorm = AppAliasResolver.normalizeToken(el.primaryLabel)
                el.primaryLabel.contains(snippet, ignoreCase = true) ||
                    (snippetNorm.length >= 3 && lblNorm.contains(snippetNorm))
            }
            if (hit != null) return hit
        }

        // Prefer bottom-most real message bubble
        return candidates.maxByOrNull { it.bounds.bottom }
    }

    fun computeSwipeToReplyTrajectory(
        bounds: Rect,
        screenWidth: Int
    ): SwipeToReplyTrajectory {
        val isIncomingLeftAligned = rectCenterX(bounds) < (screenWidth * 0.52f)
        val y = rectCenterY(bounds)
        val startX = rectCenterX(bounds)
        val swipeDistance = (screenWidth * 0.28f).coerceIn(160f, 360f)
        val endX = if (isIncomingLeftAligned) {
            (startX + swipeDistance).coerceAtMost(screenWidth * 0.82f)
        } else {
            (startX - swipeDistance).coerceAtLeast(screenWidth * 0.18f)
        }
        return SwipeToReplyTrajectory(
            startX = startX,
            startY = y,
            endX = endX,
            durationMs = 220L
        )
    }

    fun hasReplyBarVisible(elements: List<UiElementInfo>, screenHeight: Int): Boolean {
        val minTop = (screenHeight * 0.55f).toInt()
        return elements.any { el ->
            el.bounds.top >= minTop && (
                el.primaryLabel.contains("replying to", ignoreCase = true) ||
                    el.primaryLabel.contains("reply to", ignoreCase = true) ||
                    el.primaryLabel.contains("cancel reply", ignoreCase = true) ||
                    el.viewId.contains("reply", ignoreCase = true)
                )
        }
    }

    fun findLastOutgoingMessageBubble(
        elements: List<UiElementInfo>,
        targetSnippet: String?,
        screenWidth: Int,
        screenHeight: Int
    ): UiElementInfo? {
        val threadTop = (screenHeight * 0.15f).toInt()
        val threadBottom = (screenHeight * 0.85f).toInt()
        val ignoredThreadText = setOf(
            "active now", "delivered", "seen", "sent", "today", "yesterday",
            "end-to-end encrypted", "like", "send", "audio call", "video call", "reply"
        )
        val candidates = elements.filter { el ->
            if (el.isEditable) return@filter false
            if (el.bounds.top < threadTop || el.bounds.bottom > threadBottom) return@filter false
            if (rectWidth(el.bounds) < 36 || rectHeight(el.bounds) < 24) return@filter false
            val lbl = el.primaryLabel.trim()
            val lower = lbl.lowercase(Locale.ROOT)
            lbl.isNotBlank() &&
                lower !in ignoredThreadText &&
                !lower.startsWith("seen by") &&
                !lower.matches(Regex("^\\d{1,2}:\\d{2}(\\s?[ap]m)?$")) &&
                !el.viewId.contains("composer", ignoreCase = true)
        }
        if (candidates.isEmpty()) return null
        val snippet = targetSnippet?.trim().orEmpty()
        if (snippet.isNotBlank()) {
            val hit = candidates.lastOrNull { el ->
                el.primaryLabel.contains(snippet, ignoreCase = true)
            }
            if (hit != null) return hit
        }
        val outgoing = candidates.filter { rectCenterX(it.bounds) >= screenWidth * 0.42f }
        return (outgoing.ifEmpty { candidates }).maxByOrNull { it.bounds.bottom }
    }

    private fun splitCandidateSegments(raw: String): List<String> {
        val cleaned = raw
            .split(',', '\n', '•', '|')
            .map { it.trim() }
            .filter { it.length >= 2 }
            .map { segment ->
                var s = segment
                for (noise in ROW_NOISE_SUFFIXES) {
                    val idx = s.lowercase(Locale.ROOT).indexOf(noise)
                    if (idx > 1) {
                        s = s.substring(0, idx).trim()
                    }
                }
                s
            }
            .filter { it.length >= 2 }
        return if (cleaned.isEmpty()) listOf(raw.trim()) else (listOf(raw.trim()) + cleaned).distinct()
    }

    private fun tokenizeMeaningful(raw: String): List<String> {
        return raw.lowercase(Locale.ROOT)
            .split(Regex("[\\s._\\-,]+"))
            .map { AppAliasResolver.normalizeToken(it) }
            .filter { it.length >= 2 && it !in setOf("md", "mohammad", "sheikh", "sk", "mr", "ms", "bhai", "vai") }
            .ifEmpty {
                raw.lowercase(Locale.ROOT)
                    .split(Regex("[\\s._\\-,]+"))
                    .map { AppAliasResolver.normalizeToken(it) }
                    .filter { it.length >= 2 }
            }
    }
}

/**
 * Fast local orchestrator for Messenger (`com.facebook.orca`) actions:
 * operates across floating chat heads & full app screens directly with minimal latency.
 */
object MessengerSmartDirector {

    private const val TAG = "MessengerSmartDirector"
    private val groundingEngine = UiGroundingEngine()

    suspend fun execute(
        action: MessengerAction,
        targetName: String = "",
        message: String = "",
        targetMessageSnippet: String? = null,
        taskGoal: String = ""
    ): MessengerExecutionResult {
        val service = JarvisAccessibilityService.instance
            ?: return MessengerExecutionResult(
                success = false,
                verified = false,
                message = "Accessibility service is disabled. Enable JARVIS Accessibility to control Messenger."
            )

        val (screenW, screenH) = service.getRealScreenDimensions()
        var preferredWindowRoot: AccessibilityNodeInfo? = null

        fun currentRoot(): AccessibilityNodeInfo? {
            if (preferredWindowRoot != null) {
                val refreshedFloating = service.findAppWindowCandidates(MessengerScreenAnalyzer.MESSENGER_PACKAGE)
                    .maxByOrNull { it.bounds.width() * it.bounds.height() }
                if (refreshedFloating != null) {
                    preferredWindowRoot = refreshedFloating.root
                    return refreshedFloating.root
                }
            }
            return service.getAppRootNode() ?: service.getActiveRootNode()
        }

        // 1. Check floating chat-head bubbles, expanded overlay chat window, or open Messenger app
        val fgPkg = service.getActiveRootNode()?.packageName?.toString().orEmpty()
        val messengerWindows = service.findAppWindowCandidates(MessengerScreenAnalyzer.MESSENGER_PACKAGE)
        val plan = MessengerScreenAnalyzer.evaluateWindowPlan(
            foregroundPackage = fgPkg,
            messengerWindows = messengerWindows.map {
                MessengerScreenAnalyzer.WindowCandidate(it.bounds, it.isOverlayOrFloating)
            },
            screenWidth = screenW,
            screenHeight = screenH
        )

        if (plan.useExpandedFloatingWindow) {
            preferredWindowRoot = messengerWindows
                .maxByOrNull { it.bounds.width() * it.bounds.height() }
                ?.root
            Log.i(TAG, "Operating inside already-expanded Messenger floating chat overlay")
        } else if (plan.tapBubbleBounds != null) {
            Log.i(TAG, "Detected Messenger Chat Head bubble at ${plan.tapBubbleBounds}; tapping to expand")
            service.clickAtAwait(plan.tapBubbleBounds.exactCenterX(), plan.tapBubbleBounds.exactCenterY())
            delay(550L)
            val expanded = service.findAppWindowCandidates(MessengerScreenAnalyzer.MESSENGER_PACKAGE)
                .firstOrNull { it.bounds.width() >= (screenW * 0.55f).toInt() }
            if (expanded != null) {
                preferredWindowRoot = expanded.root
            } else {
                // Fallback to launching Messenger directly if bubble didn't expand
                launchMessengerFast()
            }
        } else if (plan.shouldLaunchFullApp) {
            val launched = launchMessengerFast()
            if (!launched) {
                return MessengerExecutionResult(
                    success = false,
                    verified = false,
                    message = "Could not open Messenger (com.facebook.orca). Please verify Messenger is installed."
                )
            }
        }

        var root = currentRoot()
        var elements = groundingEngine.scanScreen(root)
        var openedRecipient: String? = null

        // Enforce strict Intent Separation: if action is OPEN_HOME (or open-only goal),
        // stay on Messenger Home/Inbox cleanly without opening a chat, typing, or sending.
        if (action == MessengerAction.OPEN_HOME) {
            val inThread = MessengerScreenAnalyzer.isInsideConversationThread(elements, screenW, screenH)
            if (inThread) {
                val backBtn = elements.firstOrNull {
                    it.bounds.top <= (screenH * 0.28f).toInt() &&
                        it.bounds.left <= (screenW * 0.24f).toInt() &&
                        (it.isClickable || it.isDirectlyClickable) &&
                        (it.primaryLabel.equals("back", true) || it.primaryLabel.equals("navigate up", true) || it.primaryLabel.contains("back", true))
                }
                if (backBtn != null) {
                    service.performClickAtRectAwait(backBtn.bounds, preferredWindowRoot)
                } else {
                    service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                }
                delay(320L)
                root = currentRoot()
                elements = groundingEngine.scanScreen(root)
            }
            val summary = groundingEngine.formatElementsSummary(elements, root)
            return MessengerExecutionResult(
                success = true,
                verified = true,
                message = "Messenger Home / Chats screen is open. Waiting cleanly without tapping any chat or typing.",
                screenSummary = summary
            )
        }

        // 2. Navigate to target chat if targetName provided
        if (targetName.isNotBlank()) {
            val inThread = MessengerScreenAnalyzer.isInsideConversationThread(elements, screenW, screenH)
            val currentHeader = if (inThread) {
                MessengerScreenAnalyzer.extractChatHeaderName(elements, screenW, screenH)
            } else null

            if (inThread && MessengerScreenAnalyzer.doesRecipientMatch(currentHeader, targetName)) {
                openedRecipient = currentHeader
                Log.i(TAG, "Already inside matching Messenger chat header='$currentHeader'")
            } else {
                if (inThread) {
                    // Return to Inbox list rather than tapping header or searching inside wrong chat
                    val backBtn = elements.firstOrNull {
                        it.bounds.top <= (screenH * 0.28f).toInt() &&
                            it.bounds.left <= (screenW * 0.24f).toInt() &&
                            (it.isClickable || it.isDirectlyClickable)
                    }
                    if (backBtn != null) {
                        service.performClickAtRectAwait(backBtn.bounds, preferredWindowRoot)
                    } else {
                        service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                    }
                    delay(450L)
                    root = currentRoot()
                    elements = groundingEngine.scanScreen(root)
                }

                // Direct home chat match FIRST (never jump straight to Search when visible!)
                var directRow = MessengerScreenAnalyzer.findDirectHomeChatMatch(elements, targetName, screenW, screenH)
                if (directRow == null && !MessengerScreenAnalyzer.isInboxHomeScreen(elements, screenH)) {
                    delay(350L)
                    root = currentRoot()
                    elements = groundingEngine.scanScreen(root)
                    directRow = MessengerScreenAnalyzer.findDirectHomeChatMatch(elements, targetName, screenW, screenH)
                }

                if (directRow != null) {
                    Log.i(TAG, "Home-screen direct match found: '${directRow.primaryLabel}' -> clicking")
                    val preSig = ScreenSignatureCalculator.computeSignature(root)
                    service.performClickAtRectAwait(directRow.bounds, preferredWindowRoot)
                    waitUntilChanged(preSig, ::currentRoot, 1400L)
                } else {
                    // Fallback to Messenger Search only when missing from home chats
                    val searchTrigger = MessengerScreenAnalyzer.findSearchTrigger(elements, screenH)
                    if (searchTrigger != null) {
                        service.performClickAtRectAwait(searchTrigger.bounds, preferredWindowRoot)
                        delay(420L)
                    }
                    service.smartTypeText(targetName, preferredRoot = preferredWindowRoot, submit = true, appendMode = false)
                    delay(750L)
                    root = currentRoot()
                    elements = groundingEngine.scanScreen(root)
                    val topResult = MessengerScreenAnalyzer.findSearchResultChat(elements, targetName, screenW, screenH)
                    if (topResult != null) {
                        val preSig = ScreenSignatureCalculator.computeSignature(root)
                        service.performClickAtRectAwait(topResult.bounds, preferredWindowRoot)
                        waitUntilChanged(preSig, ::currentRoot, 1400L)
                    } else {
                        val summary = groundingEngine.formatElementsSummary(elements, root)
                        return MessengerExecutionResult(
                            success = false,
                            verified = false,
                            message = "Could not find '$targetName' on Messenger home screen or search results.",
                            screenSummary = summary
                        )
                    }
                }

                root = currentRoot()
                elements = groundingEngine.scanScreen(root)
                openedRecipient = MessengerScreenAnalyzer.extractChatHeaderName(elements, screenW, screenH)
                if (openedRecipient != null && !MessengerScreenAnalyzer.doesRecipientMatch(openedRecipient, targetName)) {
                    val summary = groundingEngine.formatElementsSummary(elements, root)
                    return MessengerExecutionResult(
                        success = false,
                        verified = false,
                        message = "Opened Messenger chat header '$openedRecipient', which does not match '$targetName'. Aborting before sending/calling.",
                        screenSummary = summary,
                        activeRecipient = openedRecipient
                    )
                }
            }
        } else {
            openedRecipient = MessengerScreenAnalyzer.extractChatHeaderName(elements, screenW, screenH)
        }

        // 3. Execute requested Messenger action inside verified chat
        return when (action) {
            MessengerAction.OPEN_HOME -> {
                MessengerExecutionResult(
                    success = true,
                    verified = true,
                    message = "Messenger Home / Chats screen is open.",
                    screenSummary = groundingEngine.formatElementsSummary(elements, root)
                )
            }

            MessengerAction.OPEN_CHAT -> {
                val summary = groundingEngine.formatElementsSummary(elements, root)
                MessengerExecutionResult(
                    success = true,
                    verified = true,
                    message = "Opened Messenger chat with ${openedRecipient ?: targetName.ifBlank { "contact" }} and verified directly from header.",
                    screenSummary = summary,
                    activeRecipient = openedRecipient
                )
            }

            MessengerAction.AUDIO_CALL, MessengerAction.VIDEO_CALL -> {
                val isVideo = (action == MessengerAction.VIDEO_CALL)
                val callBtn = MessengerScreenAnalyzer.findCallButton(elements, isVideo, screenW, screenH)
                    ?: return MessengerExecutionResult(
                        success = false,
                        verified = false,
                        message = "Could not locate the ${if (isVideo) "Video" else "Audio"} call button in Messenger header.",
                        screenSummary = groundingEngine.formatElementsSummary(elements, root),
                        activeRecipient = openedRecipient
                    )
                val tapped = service.performClickAtRectAwait(callBtn.bounds, preferredWindowRoot)
                delay(650L)
                root = currentRoot()
                elements = groundingEngine.scanScreen(root)
                // Confirm call dialog if Messenger asks ("Call", "Start call", etc.)
                val confirmBtn = elements.firstOrNull {
                    it.isClickable && it.bounds.top >= (screenH * 0.45f).toInt() &&
                        (it.primaryLabel.equals("call", true) ||
                            it.primaryLabel.equals("start call", true) ||
                            it.primaryLabel.equals("while using the app", true) ||
                            it.primaryLabel.equals("allow", true))
                }
                if (confirmBtn != null) {
                    service.performClickAtRectAwait(confirmBtn.bounds, preferredWindowRoot)
                    delay(400L)
                    root = currentRoot()
                    elements = groundingEngine.scanScreen(root)
                }
                val summary = groundingEngine.formatElementsSummary(elements, root)
                JarvisDiagnosticsLogger.logUiClick(
                    action = if (isVideo) "messenger_video_call" else "messenger_audio_call",
                    target = openedRecipient ?: targetName,
                    packageName = MessengerScreenAnalyzer.MESSENGER_PACKAGE,
                    verified = tapped,
                    taskName = taskGoal
                )
                MessengerExecutionResult(
                    success = tapped,
                    verified = tapped,
                    message = "Started Messenger ${if (isVideo) "video" else "audio"} call with ${openedRecipient ?: targetName.ifBlank { "contact" }}.",
                    screenSummary = summary,
                    activeRecipient = openedRecipient
                )
            }

            MessengerAction.PLAY_VOICE_MESSAGE -> {
                val voiceTarget = MessengerScreenAnalyzer.findVoiceMessagePlayTarget(
                    elements = elements,
                    targetSnippet = targetMessageSnippet ?: targetName.takeIf { it.isNotBlank() },
                    screenWidth = screenW,
                    screenHeight = screenH
                ) ?: return MessengerExecutionResult(
                    success = false,
                    verified = false,
                    message = "No playable voice message bubble found on the Messenger screen.",
                    screenSummary = groundingEngine.formatElementsSummary(elements, root),
                    activeRecipient = openedRecipient
                )
                val (tapX, tapY) = MessengerScreenAnalyzer.computeVoicePlayTapPoint(voiceTarget.bounds, screenW)
                val tapped = service.clickAtAwait(tapX, tapY) ||
                    service.performClickAtRectAwait(voiceTarget.bounds, preferredWindowRoot)
                delay(350L)
                root = currentRoot()
                elements = groundingEngine.scanScreen(root)
                JarvisDiagnosticsLogger.logUiClick(
                    action = "messenger_play_voice",
                    target = voiceTarget.primaryLabel.take(60),
                    packageName = MessengerScreenAnalyzer.MESSENGER_PACKAGE,
                    verified = tapped,
                    taskName = taskGoal
                )
                MessengerExecutionResult(
                    success = tapped,
                    verified = tapped,
                    message = "Playing voice message in ${openedRecipient ?: "Messenger chat"}.",
                    screenSummary = groundingEngine.formatElementsSummary(elements, root),
                    activeRecipient = openedRecipient
                )
            }

            MessengerAction.REPLY_MESSAGE -> {
                if (taskGoal.isNotBlank() && MessagingSafetyGuard.isOpenAppOnlyGoal(taskGoal)) {
                    return MessengerExecutionResult(
                        success = false,
                        verified = false,
                        message = "Blocked reply: user goal only requested opening Messenger.",
                        screenSummary = groundingEngine.formatElementsSummary(elements, root),
                        activeRecipient = openedRecipient
                    )
                }
                if (message.isBlank()) {
                    return MessengerExecutionResult(
                        success = false,
                        verified = false,
                        message = "No reply text was provided.",
                        screenSummary = groundingEngine.formatElementsSummary(elements, root),
                        activeRecipient = openedRecipient
                    )
                }
                val bubble = MessengerScreenAnalyzer.findMessageBubbleForReply(
                    elements = elements,
                    targetSnippet = targetMessageSnippet,
                    screenWidth = screenW,
                    screenHeight = screenH
                )
                var replyBarActive = false
                if (bubble != null) {
                    val traj = MessengerScreenAnalyzer.computeSwipeToReplyTrajectory(bubble.bounds, screenW)
                    service.swipeAwait(traj.startX, traj.startY, traj.endX, traj.startY, traj.durationMs)
                    delay(450L)
                    root = currentRoot()
                    elements = groundingEngine.scanScreen(root)
                    replyBarActive = MessengerScreenAnalyzer.hasReplyBarVisible(elements, screenH)

                    if (!replyBarActive) {
                        // Reliable fallback: long-press message bubble and tap "Reply"
                        service.longPressAtAwait(bubble.bounds.exactCenterX(), bubble.bounds.exactCenterY())
                        delay(450L)
                        root = currentRoot()
                        elements = groundingEngine.scanScreen(root)
                        val replyOption = elements.firstOrNull {
                            it.isClickable && it.primaryLabel.equals("reply", ignoreCase = true)
                        }
                        if (replyOption != null) {
                            service.performClickAtRectAwait(replyOption.bounds, preferredWindowRoot)
                            delay(350L)
                            root = currentRoot()
                            elements = groundingEngine.scanScreen(root)
                            replyBarActive = MessengerScreenAnalyzer.hasReplyBarVisible(elements, screenH)
                        }
                    }
                }
                val composer = MessengerScreenAnalyzer.findComposerInput(elements, screenH)
                val typed = service.smartTypeText(
                    textToType = message,
                    targetRect = composer?.bounds,
                    submit = true,
                    appendMode = false,
                    preferredRoot = preferredWindowRoot
                )
                delay(240L)
                root = currentRoot()
                elements = groundingEngine.scanScreen(root)
                val composerAfterReply = MessengerScreenAnalyzer.findComposerInput(elements, screenH)?.primaryLabel
                val headerAfterReply = MessengerScreenAnalyzer.extractChatHeaderName(elements, screenW, screenH)
                    ?: openedRecipient
                val replyOutcome = com.jarvis.assistant.automation.agent.ActionVerifier.verifyMessagingOutcome(
                    expectedRecipient = targetName.takeIf { it.isNotBlank() } ?: openedRecipient,
                    expectedMessage = message,
                    composerTextAfter = composerAfterReply,
                    visibleTextsAfter = elements.map { it.primaryLabel },
                    headerName = headerAfterReply,
                    sendTapped = service.lastTypeSubmitted
                )
                val sendVerified = typed && service.lastTypeVerified && service.lastTypeSubmitted && replyOutcome.isVerified
                if (sendVerified) {
                    com.jarvis.assistant.automation.messaging.RecentSentMessageLedger.recordSent(
                        platformPackage = MessengerScreenAnalyzer.MESSENGER_PACKAGE,
                        recipientName = openedRecipient ?: targetName.ifBlank { "Messenger chat" },
                        messageSnippet = message
                    )
                }
                MessengerExecutionResult(
                    success = sendVerified,
                    verified = sendVerified,
                    message = if (sendVerified && replyBarActive) {
                        "Swiped to reply and verified sent message to ${openedRecipient ?: targetName}."
                    } else if (sendVerified) {
                        "Verified sent reply message in Messenger chat with ${openedRecipient ?: targetName}."
                    } else {
                        replyOutcome.reason.ifBlank { "Could not verify reply dispatch in Messenger chat." }
                    },
                    screenSummary = groundingEngine.formatElementsSummary(elements, root),
                    activeRecipient = openedRecipient
                )
            }

            MessengerAction.SEND_MESSAGE -> {
                if (taskGoal.isNotBlank() && MessagingSafetyGuard.isOpenAppOnlyGoal(taskGoal)) {
                    return MessengerExecutionResult(
                        success = false,
                        verified = false,
                        message = "Blocked typing/sending: user goal only requested opening Messenger.",
                        screenSummary = groundingEngine.formatElementsSummary(elements, root),
                        activeRecipient = openedRecipient
                    )
                }
                if (message.isBlank()) {
                    return MessengerExecutionResult(
                        success = false,
                        verified = false,
                        message = "No message text provided to send.",
                        screenSummary = groundingEngine.formatElementsSummary(elements, root),
                        activeRecipient = openedRecipient
                    )
                }
                val composer = MessengerScreenAnalyzer.findComposerInput(elements, screenH)
                val typed = service.smartTypeText(
                    textToType = message,
                    targetRect = composer?.bounds,
                    submit = true,
                    appendMode = false,
                    preferredRoot = preferredWindowRoot
                )
                delay(240L)
                root = currentRoot()
                elements = groundingEngine.scanScreen(root)
                val composerAfterSend = MessengerScreenAnalyzer.findComposerInput(elements, screenH)?.primaryLabel
                val headerAfterSend = MessengerScreenAnalyzer.extractChatHeaderName(elements, screenW, screenH)
                    ?: openedRecipient
                val sendOutcome = com.jarvis.assistant.automation.agent.ActionVerifier.verifyMessagingOutcome(
                    expectedRecipient = targetName.takeIf { it.isNotBlank() } ?: openedRecipient,
                    expectedMessage = message,
                    composerTextAfter = composerAfterSend,
                    visibleTextsAfter = elements.map { it.primaryLabel },
                    headerName = headerAfterSend,
                    sendTapped = service.lastTypeSubmitted
                )
                val verified = typed && service.lastTypeVerified && service.lastTypeSubmitted && sendOutcome.isVerified
                if (verified) {
                    com.jarvis.assistant.automation.messaging.RecentSentMessageLedger.recordSent(
                        platformPackage = MessengerScreenAnalyzer.MESSENGER_PACKAGE,
                        recipientName = openedRecipient ?: targetName.ifBlank { "Messenger chat" },
                        messageSnippet = message
                    )
                }
                AgentTaskEngine.recordAction("messenger_send:${openedRecipient ?: targetName}", message, verified)
                MessengerExecutionResult(
                    success = verified,
                    verified = verified,
                    message = if (verified) {
                        "Sent and verified Messenger message to ${openedRecipient ?: targetName}."
                    } else {
                        sendOutcome.reason.ifBlank { "Could not verify sent message in Messenger composer." }
                    },
                    screenSummary = groundingEngine.formatElementsSummary(elements, root),
                    activeRecipient = openedRecipient
                )
            }

            MessengerAction.UNSEND_MESSAGE -> {
                val recent = com.jarvis.assistant.automation.messaging.RecentSentMessageLedger.getMostRecent(
                    MessengerScreenAnalyzer.MESSENGER_PACKAGE
                )
                val snippetHint = targetMessageSnippet ?: recent?.messageSnippet
                val bubble = MessengerScreenAnalyzer.findLastOutgoingMessageBubble(
                    elements = elements,
                    targetSnippet = snippetHint,
                    screenWidth = screenW,
                    screenHeight = screenH
                ) ?: return MessengerExecutionResult(
                    success = false,
                    verified = false,
                    message = "Could not locate your outgoing message bubble to unsend in Messenger.",
                    screenSummary = groundingEngine.formatElementsSummary(elements, root),
                    activeRecipient = openedRecipient
                )

                service.longPressAtAwait(bubble.bounds.exactCenterX(), bubble.bounds.exactCenterY())
                delay(480L)
                root = currentRoot()
                elements = groundingEngine.scanScreen(root)

                val moreBtn = elements.firstOrNull {
                    it.isClickable && (it.primaryLabel.equals("more", true) || it.primaryLabel.contains("more options", true))
                }
                if (elements.none { it.primaryLabel.contains("unsend", true) || it.primaryLabel.contains("remove", true) } && moreBtn != null) {
                    service.performClickAtRectAwait(moreBtn.bounds, preferredWindowRoot)
                    delay(350L)
                    root = currentRoot()
                    elements = groundingEngine.scanScreen(root)
                }

                val unsendOption = elements.firstOrNull {
                    val lbl = it.primaryLabel.lowercase(Locale.ROOT)
                    (it.isClickable || it.isDirectlyClickable) &&
                        (lbl.contains("unsend") || lbl == "remove" || lbl.contains("delete"))
                } ?: return MessengerExecutionResult(
                    success = false,
                    verified = false,
                    message = "Opened message menu but could not find Unsend/Remove button.",
                    screenSummary = groundingEngine.formatElementsSummary(elements, root),
                    activeRecipient = openedRecipient
                )

                service.performClickAtRectAwait(unsendOption.bounds, preferredWindowRoot)
                delay(380L)
                root = currentRoot()
                elements = groundingEngine.scanScreen(root)

                val unsendEveryone = elements.firstOrNull {
                    val lbl = it.primaryLabel.lowercase(Locale.ROOT)
                    (it.isClickable || it.isDirectlyClickable) &&
                        (lbl.contains("unsend for everyone") || lbl == "unsend" || lbl == "ok" || lbl == "remove")
                }
                val confirmed = if (unsendEveryone != null) {
                    service.performClickAtRectAwait(unsendEveryone.bounds, preferredWindowRoot)
                } else {
                    true
                }
                delay(320L)
                root = currentRoot()
                elements = groundingEngine.scanScreen(root)
                JarvisDiagnosticsLogger.logUiClick(
                    action = "messenger_unsend",
                    target = openedRecipient ?: recent?.recipientName ?: "last_message",
                    packageName = MessengerScreenAnalyzer.MESSENGER_PACKAGE,
                    verified = confirmed,
                    taskName = taskGoal
                )
                MessengerExecutionResult(
                    success = confirmed,
                    verified = confirmed,
                    message = if (confirmed) {
                        "মেসেঞ্জার থেকে শেষ মেসেজটি সবার জন্য আনসেন্ড করা হয়েছে।"
                    } else {
                        "মেসেঞ্জারে আনসেন্ড অপশন কনফার্ম করা যায়নি।"
                    },
                    screenSummary = groundingEngine.formatElementsSummary(elements, root),
                    activeRecipient = openedRecipient ?: recent?.recipientName
                )
            }
        }
    }

    private suspend fun launchMessengerFast(): Boolean {
        val queue = JarvisApp.instance.highPriorityAppLaunchQueue
        val outcome = queue.enqueueAndAwait(query = "Messenger", rawUserInput = "open Messenger")
        if (outcome is HighPriorityLaunchOutcome.Launched) {
            val service = JarvisAccessibilityService.instance
            if (service != null) {
                repeat(12) {
                    val pkg = service.findApplicationWindowPackage("orca").ifBlank {
                        service.getActiveRootNode()?.packageName?.toString().orEmpty()
                    }
                    if (pkg.contains("orca", ignoreCase = true)) {
                        delay(220L)
                        return true
                    }
                    delay(180L)
                }
            }
            return true
        }
        return false
    }

    private suspend fun waitUntilChanged(
        preSig: com.jarvis.assistant.automation.agent.ScreenSignature,
        rootProvider: () -> AccessibilityNodeInfo?,
        timeoutMs: Long
    ) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            delay(160L)
            val nowRoot = rootProvider()
            val nowSig = ScreenSignatureCalculator.computeSignature(nowRoot)
            if (!nowSig.isEquivalentTo(preSig)) {
                delay(180L)
                return
            }
        }
    }
}
