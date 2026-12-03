package com.jarvis.assistant.vision

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Rect
import android.os.Build
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.automation.accessibility.AccessibilityPromptCoordinator
import com.jarvis.assistant.automation.accessibility.IntelligentMultiTouchEngine
import com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService
import com.jarvis.assistant.automation.agent.AgentTaskEngine
import com.jarvis.assistant.automation.agent.SerializedActionExecutor
import com.jarvis.assistant.background.JarvisConversationService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.abs

data class TaskActionResult(
    val success: Boolean,
    val message: String,
    val currentStateSummary: String = "",
    val requiresUserConfirmation: Boolean = false,
    val verified: Boolean? = null,
    val submitted: Boolean = false
) {
    fun toJsonObject(): JSONObject {
        return JSONObject().apply {
            put("success", success)
            put("message", message)
            if (currentStateSummary.isNotBlank()) {
                put("current_state", currentStateSummary)
            }
            if (requiresUserConfirmation) {
                put("requires_confirmation", true)
            }
            verified?.let { put("verified", it) }
            if (submitted) {
                put("submitted", true)
            }
        }
    }
}

data class UiWaitResult(
    val ready: Boolean,
    val root: AccessibilityNodeInfo?,
    val elements: List<UiElementInfo>,
    val signature: com.jarvis.assistant.automation.agent.ScreenSignature?,
    val changedFromPrevious: Boolean,
    val reason: String
)

/**
 * Visual Task Orchestrator.
 * Connects Gemini Live's visual tool calls to the Dual-Anchor Grounding Engine
 * and executes precise, closed-loop verified actions on the Android OS.
 */
class VisualTaskOrchestrator(
    private val groundingEngine: UiGroundingEngine = UiGroundingEngine()
) {
    companion object {
        private const val TAG = "VisualTaskOrchestrator"

        @Volatile
        private var instance: VisualTaskOrchestrator? = null

        fun getInstance(): VisualTaskOrchestrator {
            return instance ?: synchronized(this) {
                instance ?: VisualTaskOrchestrator().also { instance = it }
            }
        }
    }

    private val screenCaptureManager = ScreenCaptureManager.getInstance()
    private val visualTapHistory = ArrayDeque<VisualCoordinateMapper.TapAttemptRecord>()
    private var consecutiveScrollCount = 0
    private var consecutiveNoOpScrollCount = 0
    private var lastScreenSignature = ""
    private var duplicateSignatureCount = 0
    private var lastClickTimestamp = 0L
    private var lastClickPhysicalX = -1f
    private var lastClickPhysicalY = -1f
    private var lastUnverifiedClickTarget = ""
    private var lastUnverifiedClickScreen: com.jarvis.assistant.automation.agent.ScreenSignature? = null

    private fun rectToNorm(service: JarvisAccessibilityService?, rect: Rect?): Pair<Int?, Int?> {
        if (service == null || rect == null) return null to null
        val (w, h) = service.getRealScreenDimensions()
        if (w <= 0 || h <= 0) return null to null
        val nx = ((rect.exactCenterX() / w.toFloat()) * 1000f).toInt().coerceIn(0, 1000)
        val ny = ((rect.exactCenterY() / h.toFloat()) * 1000f).toInt().coerceIn(0, 1000)
        return nx to ny
    }

    private suspend fun mutateUi(
        name: String,
        normX: Int? = null,
        normY: Int? = null,
        operation: suspend () -> Boolean
    ): Boolean {
        com.jarvis.assistant.ui.agent.TaskProgressOverlay.beginAutomationPassThroughAwait(normX, normY)
        return try {
            AgentTaskEngine.executeUiMutation(name) { operation() }
        } finally {
            com.jarvis.assistant.ui.agent.TaskProgressOverlay.endAutomationPassThrough()
        }
    }

    fun resetSessionTracking() {
        resetScrollCount()
        lastUnverifiedClickTarget = ""
        lastUnverifiedClickScreen = null
        synchronized(visualTapHistory) {
            visualTapHistory.clear()
        }
        screenCaptureManager.clearLastVisualTap()
    }

    private fun recordObservation(service: JarvisAccessibilityService, summary: String? = null) {
        val root = service.getActiveRootNode()
        AgentTaskEngine.observe(
            com.jarvis.assistant.automation.agent.ScreenSignatureCalculator.computeSignature(root),
            root?.packageName?.toString(), summary
        )
    }

    private fun isGenericContainerClass(className: String): Boolean {
        val lower = className.lowercase(Locale.ROOT)
        return listOf(
            "webview", "framelayout", "linearlayout", "relativelayout",
            "viewgroup", "scrollview", "recyclerview", "surfaceview", "textureview"
        ).any { lower.contains(it) }
    }

    private fun isUnexpectedLongPressContextMenu(elements: List<UiElementInfo>): Boolean {
        val labels = elements.map { it.primaryLabel.trim().lowercase(Locale.ROOT) }.filter { it.isNotEmpty() }
        val hasAppInfo = labels.any { it == "app info" || it.contains("app info") }
        val hasLauncherPopupCompanion = labels.any {
            it == "pause app" || it == "widgets" || it == "split screen" ||
                it.contains("add contact") || it.contains("app shortcuts")
        }
        return hasAppInfo && hasLauncherPopupCompanion
    }

    private fun isTargetInsideContextMenu(targetName: String, description: String?): Boolean {
        val combined = "$targetName ${description.orEmpty()}".lowercase(Locale.ROOT)
        return listOf("app info", "pause app", "widgets", "split screen", "add contact")
            .any { combined.contains(it) }
    }

    /** Runs Spotify's search-and-play path locally so the model need not request each step. */
    suspend fun runSpotifySmartSearch(goal: String): TaskActionResult = withContext(Dispatchers.IO) {
        val service = JarvisAccessibilityService.instance
            ?: return@withContext TaskActionResult(false, "Accessibility Service is not running.", verified = false)
        val root = service.getActiveRootNode()
        if (root?.packageName?.toString()?.contains("spotify", true) != true) {
            return@withContext TaskActionResult(false, "Spotify is not the foreground app.", verified = false)
        }
        val query = goal
            .replace(Regex("(?i)\\b(jarvis|spotify|please|find|search|look for|play|song|track|music|playlist|bajao|chalao|karo|kar do|do|dhundo|dhoondho|dhoondh|talaash|gaana|gana|meri|mera|par|mein|ko|the|a|an|on|in|my)\\b"), " ")
            .replace(Regex("\\s+"), " ").trim(' ', ',', '.', '!', '?', '"', '\'')
        if (query.length < 2) {
            return@withContext TaskActionResult(false, "Could not identify a song title in the request.", verified = false)
        }
        val task = AgentTaskEngine.begin(goal, "spotify-smart-search")
        AgentTaskEngine.replacePlan(listOf("Understand goal", "Open Spotify", "Search for the requested track", "Select one unique match", "Verify playback"))
        AgentTaskEngine.completeStepByTitle("Open Spotify", "Spotify is confirmed in the foreground", verified = true)
        AgentTaskEngine.setState(AgentTaskEngine.State.OBSERVING)

        var elements = groundingEngine.scanScreen(root)
        if (elements.none { it.isEditable }) {
            val search = elements.filter { it.isClickable && !it.isEditable &&
                it.primaryLabel.contains("search", ignoreCase = true) }
            if (search.size != 1) {
                AgentTaskEngine.recordAction("resolve Spotify Search", "Search control is ambiguous or unavailable", false)
                return@withContext TaskActionResult(false, "Spotify Search is not uniquely visible; stopped without guessing.", groundingEngine.formatElementsSummary(elements, root), verified = false)
            }
            val opened = handleClick(search.single().primaryLabel, taskGoal = goal)
            if (!opened.success) return@withContext opened
            delay(500)
            elements = groundingEngine.scanScreen(service.getActiveRootNode())
        }
        val editable = elements.filter { it.isEditable || it.className.contains("EditText", true) }
        if (editable.size != 1) {
            AgentTaskEngine.recordAction("resolve Spotify search field", "Expected one editable search field; found ${editable.size}", false)
            return@withContext TaskActionResult(false, "Spotify search field is ambiguous; no text was entered.", groundingEngine.formatElementsSummary(elements, service.getActiveRootNode()), verified = false)
        }

        AgentTaskEngine.setState(AgentTaskEngine.State.ACTING)
        val typed = handleType(query, editable.single().primaryLabel.takeIf { it.isNotBlank() }, submit = true)
        if (!typed.success) return@withContext typed
        val currentRoot = service.getActiveRootNode()
        recordObservation(service, groundingEngine.formatElementsSummary(groundingEngine.scanScreen(currentRoot), currentRoot))
        AgentTaskEngine.recordAction("search Spotify: $query", "Search text entered and read back", typed.verified == true)
        val afterSearchWait = waitForUiState(
            com.jarvis.assistant.automation.agent.ScreenSignatureCalculator.computeSignature(currentRoot),
            expectedPackage = "spotify",
            timeoutMs = 8_000L
        )
        if (!afterSearchWait.ready) {
            return@withContext TaskActionResult(false, "Spotify search results did not become stable before the wait limit.", groundingEngine.formatElementsSummary(afterSearchWait.elements, afterSearchWait.root), verified = false)
        }

        var selected: UiElementInfo? = null
        var searchFailure: TaskActionResult? = null
        var previous: com.jarvis.assistant.automation.agent.ScreenSignature? = null
        var noProgress = 0
        val searchLoop = AgentTaskEngine.runAutonomousLoop(7) { attempt, _ ->
            if (AgentTaskEngine.isCancelled()) {
                searchFailure = TaskActionResult(false, "Spotify search was cancelled.", verified = false)
                return@runAutonomousLoop false
            }
            val freshRoot = service.getActiveRootNode()
            if (freshRoot?.packageName?.toString()?.contains("spotify", true) != true) {
                searchFailure = TaskActionResult(false, "Spotify left the foreground during search; stopped without selecting a result.", verified = false)
                AgentTaskEngine.failCurrentStep("Spotify is no longer the foreground app.", blocked = true)
                return@runAutonomousLoop false
            }
            val fresh = groundingEngine.scanScreen(freshRoot)
            val tokens = query.lowercase(Locale.ROOT).split(Regex("[^\\p{L}\\p{N}]+"))
                .filter { it.length >= 2 }.toSet()
            val candidates = fresh.filter { it.hasTextOrDesc && !it.isEditable && it.isClickable }
                .filter { candidate ->
                    val label = candidate.primaryLabel.lowercase(Locale.ROOT)
                    tokens.isNotEmpty() && tokens.all(label::contains) &&
                        !label.contains("search results") && !label.contains("see all")
                }
            val ranked = candidates.map { candidate ->
                val label = candidate.primaryLabel.trim().lowercase(Locale.ROOT)
                candidate to when {
                    label == query.lowercase(Locale.ROOT) -> 3
                    label.startsWith(query.lowercase(Locale.ROOT)) -> 2
                    else -> 1
                }
            }
            val bestScore = ranked.maxOfOrNull { it.second } ?: 0
            val best = ranked.filter { it.second == bestScore }.distinctBy { it.first.primaryLabel.lowercase(Locale.ROOT) }
            if (bestScore >= 2 && best.size == 1) {
                selected = best.single().first
                return@runAutonomousLoop false
            }
            if (best.size > 1 && bestScore >= 2) {
                AgentTaskEngine.setState(AgentTaskEngine.State.RECOVERING)
                searchFailure = TaskActionResult(false, "Spotify shows multiple similarly named matches for '$query'; stopped without selecting one.", groundingEngine.formatElementsSummary(fresh, freshRoot), verified = false)
                return@runAutonomousLoop false
            }
            if (attempt == 6) return@runAutonomousLoop false
            val signature = com.jarvis.assistant.automation.agent.ScreenSignatureCalculator.computeSignature(freshRoot)
            if (signature.isEquivalentTo(previous)) noProgress++ else noProgress = 0
            if (noProgress >= 2) return@runAutonomousLoop false
            previous = signature
            if (!handleScroll("down", "medium").success) {
                searchFailure = TaskActionResult(false, "Spotify results could not be scrolled safely.", groundingEngine.formatElementsSummary(fresh, freshRoot), verified = false)
                return@runAutonomousLoop false
            }
            val scrollWait = waitForUiState(signature, expectedPackage = "spotify", timeoutMs = 6_000L)
            if (!scrollWait.ready) {
                searchFailure = TaskActionResult(false, "Spotify results did not settle after scrolling.", groundingEngine.formatElementsSummary(scrollWait.elements, scrollWait.root), verified = false)
                return@runAutonomousLoop false
            }
            true
        }
        if (searchFailure != null) return@withContext searchFailure!!
        val match = selected ?: run {
            AgentTaskEngine.recordCompletionEvidence(AgentTaskEngine.CompletionEvidence.TARGET_NOT_FOUND, "No unique Spotify title match was found after bounded scrolling")
            AgentTaskEngine.failCurrentStep(
                if (searchLoop.reachedLimit) "Spotify search reached its bounded scroll limit without a unique match."
                else "No unique Spotify match was found in the observed search results.",
                blocked = true
            )
            return@withContext TaskActionResult(false, "Could not find a unique matching Spotify result after searching and scrolling.", groundingEngine.formatElementsSummary(groundingEngine.scanScreen(service.getActiveRootNode()), service.getActiveRootNode()), verified = false)
        }
        AgentTaskEngine.completeStepByTitle("Search for the requested track", "Searched '$query' and found one unique title match", verified = true)
        AgentTaskEngine.setState(AgentTaskEngine.State.RESOLVING_TARGET)
        val clicked = handleClick(match.primaryLabel, taskGoal = goal)
        if (!clicked.success) return@withContext clicked
        val playbackWait = waitForUiState(
            com.jarvis.assistant.automation.agent.ScreenSignatureCalculator.computeSignature(service.getActiveRootNode()),
            expectedPackage = "spotify",
            timeoutMs = 8_000L
        )
        val playbackRoot = playbackWait.root ?: service.getActiveRootNode()
        val playbackElements = playbackWait.elements.ifEmpty { groundingEngine.scanScreen(playbackRoot) }
        val requestedTokens = query.lowercase(Locale.ROOT).split(Regex("[^\\p{L}\\p{N}]+"))
            .filter { it.length >= 2 }
        val trackVisible = playbackElements.any { item ->
            !item.isEditable && item.hasTextOrDesc && requestedTokens.all { item.primaryLabel.contains(it, true) }
        }
        val isPlaying = playbackElements.any { item ->
            val label = item.primaryLabel.lowercase(Locale.ROOT)
            label == "pause" || label.contains("pause playback") || label.contains("now playing") || label.contains("currently playing")
        }
        val verified = trackVisible && isPlaying
        AgentTaskEngine.recordCompletionEvidence(
            if (verified) AgentTaskEngine.CompletionEvidence.VERIFIED_GOAL else AgentTaskEngine.CompletionEvidence.AMBIGUOUS,
            if (verified) "Requested song and active playback controls are visible" else "Playback state or requested song title is not visible after selection"
        )
        AgentTaskEngine.recordAction("play ${match.primaryLabel}", "trackVisible=$trackVisible, activePlayback=$isPlaying", verified)
        AgentTaskEngine.completeStepByTitle("Select one unique match", "Selected '${match.primaryLabel}'", clicked.verified == true)
        AgentTaskEngine.completeStepByTitle("Verify playback", "trackVisible=$trackVisible; activePlayback=$isPlaying", verified)
        AgentTaskEngine.setState(if (verified) AgentTaskEngine.State.COMPLETED else AgentTaskEngine.State.RECOVERING)
        TaskActionResult(verified, if (verified) "Verified Spotify is playing '${match.primaryLabel}'." else "Selected '${match.primaryLabel}', but playback could not be verified.", groundingEngine.formatElementsSummary(playbackElements, playbackRoot), verified = verified)
    }

    /** Processes an Instagram liked-items list only when each visible Unlike control can be verified. */
    suspend fun runInstagramBulkUnlike(goal: String): TaskActionResult = withContext(Dispatchers.IO) {
        val service = JarvisAccessibilityService.instance
            ?: return@withContext TaskActionResult(false, "Accessibility Service is not running.", verified = false)
        val task = AgentTaskEngine.begin(goal, "instagram-bulk-unlike")
        if (task.taskScope != AgentTaskEngine.TaskScope.ALL_MATCHING ||
            !goal.contains("instagram", true) || !goal.contains("unlike", true)) {
            return@withContext TaskActionResult(false, "This is not an Instagram bulk unlike task.", verified = false)
        }
        val requestedType = when {
            goal.contains("reel", true) -> "reel"
            goal.contains("post", true) -> "post"
            else -> null
        }
        val initialRoot = service.getActiveRootNode()
        if (initialRoot?.packageName?.toString()?.contains("instagram", true) != true) {
            return@withContext TaskActionResult(false, "Instagram is not the foreground app.", verified = false)
        }
        val initialElements = groundingEngine.scanScreen(initialRoot)
        val onLikedItemsList = initialElements.any { element ->
            val label = element.primaryLabel.lowercase(Locale.ROOT)
            label.contains("posts you've liked") || label.contains("posts you liked") ||
                label.contains("liked posts") || label.contains("liked reels") || label == "likes"
        }
        if (!onLikedItemsList) {
            return@withContext TaskActionResult(false, "Stopped safely: the current Instagram screen is not identifiable as the liked-items list.", groundingEngine.formatElementsSummary(initialElements, initialRoot), verified = false)
        }
        AgentTaskEngine.completeStepByTitle("Open Instagram", "Instagram is confirmed in the foreground", verified = true)
        AgentTaskEngine.completeStepByTitle("Navigate to liked content", "An identifiable liked-items list is visible", verified = true)
        if (initialElements.none { it.isClickable && it.primaryLabel.trim().startsWith("Unlike", true) }) {
            return@withContext TaskActionResult(false, "No explicit accessible Unlike controls are visible yet; continue to the Instagram liked-items list and inspect again.", groundingEngine.formatElementsSummary(initialElements, initialRoot), verified = false)
        }
        var unchangedScrolls = 0
        var processedThisRun = 0
        var terminalResult: TaskActionResult? = null
        AgentTaskEngine.setState(AgentTaskEngine.State.PLANNING)
        AgentTaskEngine.replacePlan(listOf("Understand goal", "Open Instagram", "Navigate to liked content", "Observe and process matching items", "Scroll and wait for more items", "Verify list end and results"))
        val loopOutcome = AgentTaskEngine.runAutonomousLoop(400) { _, _ ->
            if (AgentTaskEngine.isCancelled()) {
                terminalResult = TaskActionResult(false, "Instagram bulk unlike was cancelled after $processedThisRun verified item(s).", verified = false)
                return@runAutonomousLoop false
            }
            val root = service.getActiveRootNode()
            if (root?.packageName?.toString()?.contains("instagram", true) != true) {
                AgentTaskEngine.recordCompletionEvidence(AgentTaskEngine.CompletionEvidence.AMBIGUOUS, "Foreground app changed during bulk processing")
                AgentTaskEngine.failCurrentStep("Instagram is no longer the foreground app.", blocked = true)
                terminalResult = TaskActionResult(false, "Stopped: Instagram is no longer the foreground app.", verified = false)
                return@runAutonomousLoop false
            }
            var elements = groundingEngine.scanScreen(root)
            if (elements.none { element ->
                    val label = element.primaryLabel.lowercase(Locale.ROOT)
                    label.contains("posts you've liked") || label.contains("posts you liked") ||
                        label.contains("liked posts") || label.contains("liked reels") || label == "likes"
                }) {
                AgentTaskEngine.failCurrentStep("Liked-items list is no longer identifiable on a fresh observation.", blocked = true)
                terminalResult = TaskActionResult(false, "Stopped safely: the liked-items list is no longer identifiable on the fresh screen.", groundingEngine.formatElementsSummary(elements, root), verified = false)
                return@runAutonomousLoop false
            }
            val signature = com.jarvis.assistant.automation.agent.ScreenSignatureCalculator.computeSignature(root)
            val summary = groundingEngine.formatElementsSummary(elements, root)
            AgentTaskEngine.observe(signature, root.packageName?.toString(), summary)
            AgentTaskEngine.setState(AgentTaskEngine.State.OBSERVING)
            val controls = elements.filter { element ->
                element.isClickable && Regex("^unlike(?:\\b|\\s)", RegexOption.IGNORE_CASE)
                    .containsMatchIn(element.primaryLabel.trim())
            }.sortedBy { it.bounds.top }

            val target = controls.firstOrNull()
            if (target != null) {
                val nearby = elements.filter { element ->
                    !element.isEditable && element.bounds != target.bounds &&
                        abs(element.bounds.centerY() - target.bounds.centerY()) <= 110 &&
                        element.hasTextOrDesc &&
                        !element.primaryLabel.contains("unlike", true) &&
                        !element.primaryLabel.equals("like", true) &&
                        !element.primaryLabel.contains("comment", true)
                }.map { it.primaryLabel.trim() }.filter { it.length >= 3 }.distinct()
                if (nearby.isEmpty()) {
                    AgentTaskEngine.recordAction("resolve Instagram item", "Unlike control has no accessible item identity", false)
                    AgentTaskEngine.failCurrentStep("Unlike control has no unique accessible item identity.", blocked = true)
                    terminalResult = TaskActionResult(false, "Stopped safely: Instagram exposes an Unlike button but not enough nearby item text to identify which item it belongs to.", summary, verified = false)
                    return@runAutonomousLoop false
                }
                val identity = nearby.joinToString("|").lowercase(Locale.ROOT)
                if (requestedType != null && nearby.none { it.contains(requestedType, true) ||
                        (requestedType == "reel" && it.contains("video", true)) ||
                        (requestedType == "post" && it.contains("photo", true)) }) {
                    AgentTaskEngine.failCurrentStep("Visible item type cannot be verified as $requestedType.", blocked = true)
                    terminalResult = TaskActionResult(false, "Stopped safely: the visible liked item cannot be verified as a requested $requestedType.", summary, verified = false)
                    return@runAutonomousLoop false
                }
                if (identity in task.processedItemSignatures) {
                    AgentTaskEngine.recordAction("resolve Instagram item", "Refusing to toggle previously processed item '$identity'", false)
                    AgentTaskEngine.failCurrentStep("A previously processed item identity is still exposed as Unlike.", blocked = true)
                    terminalResult = TaskActionResult(false, "Stopped safely: the same item identity is still exposed as Unlike after an earlier verified action.", summary, verified = false)
                    return@runAutonomousLoop false
                }
                AgentTaskEngine.setState(AgentTaskEngine.State.RESOLVING_TARGET)
                val preCount = controls.size
                AgentTaskEngine.setState(AgentTaskEngine.State.ACTING)
                val (ux, uy) = rectToNorm(service, target.bounds)
                val dispatched = mutateUi("instagram-unlike:${identity.take(48)}", ux, uy) {
                    service.performClickAtRect(target.bounds)
                }
                if (!dispatched) {
                    AgentTaskEngine.recordAction("unlike:$identity", "UI action was not dispatched", false)
                    AgentTaskEngine.failCurrentStep("Could not dispatch the Unlike action.")
                    terminalResult = TaskActionResult(false, "Could not safely dispatch the Unlike action; stopped.", summary, verified = false)
                    return@runAutonomousLoop false
                }
                val itemWait = waitForUiState(signature, expectedPackage = "instagram", timeoutMs = 6_000L)
                if (!itemWait.ready) {
                    AgentTaskEngine.failCurrentStep("UI did not settle after Unlike action; item result is unverified.", blocked = true)
                    terminalResult = TaskActionResult(false, "Stopped: the Instagram list did not settle after the item action; its result is unverified.", groundingEngine.formatElementsSummary(itemWait.elements, itemWait.root), verified = false)
                    return@runAutonomousLoop false
                }
                val afterRoot = itemWait.root ?: service.getActiveRootNode()
                val afterElements = itemWait.elements
                val afterCount = afterElements.count { it.isClickable &&
                    Regex("^unlike(?:\\b|\\s)", RegexOption.IGNORE_CASE).containsMatchIn(it.primaryLabel.trim()) }
                val sameControlChangedToLike = afterElements.any { element ->
                    element.bounds.centerX().let { abs(it - target.bounds.centerX()) <= 80 } &&
                        abs(element.bounds.centerY() - target.bounds.centerY()) <= 100 &&
                        element.primaryLabel.trim().startsWith("like", true) &&
                        !element.primaryLabel.trim().startsWith("unlike", true)
                }
                val verified = afterCount < preCount || sameControlChangedToLike
                AgentTaskEngine.recordAction("unlike:$identity", "Before=Unlike; afterCount=$afterCount; toggledToLike=$sameControlChangedToLike", verified)
                if (!verified || !AgentTaskEngine.markItemProcessed(identity, true)) {
                    AgentTaskEngine.failCurrentStep("Post-action state could not be verified.", blocked = true)
                    terminalResult = TaskActionResult(false, "Stopped: the item's post-action state could not be verified, so it was not marked processed.", groundingEngine.formatElementsSummary(afterElements, afterRoot), verified = false)
                    return@runAutonomousLoop false
                }
                processedThisRun++
                task.completedSteps.add("Unlike $identity")
                if (task.pendingSteps.isNotEmpty()) task.pendingSteps.removeAt(0)
                AgentTaskEngine.updateActivity("Verified unlike for item $processedThisRun: ${identity.take(90)}", AgentTaskEngine.State.CONTINUING)
                return@runAutonomousLoop true
            }

            // No accessible Unlike action remains on this viewport. Scroll and require
            // fresh, usable observations; repeated unchanged signatures are the only end evidence.
            AgentTaskEngine.setState(AgentTaskEngine.State.ACTING)
            val scrolled = mutateUi("instagram-bulk-scroll") { service.performSmartScroll("down", "large") }
            if (!scrolled) {
                AgentTaskEngine.recordCompletionEvidence(AgentTaskEngine.CompletionEvidence.NO_PROGRESS, "Instagram did not accept a scroll gesture")
                AgentTaskEngine.failCurrentStep("Instagram did not accept a scroll gesture.", blocked = true)
                terminalResult = TaskActionResult(false, "Stopped: Instagram could not scroll the liked-items list; completion is unverified.", summary, verified = false)
                return@runAutonomousLoop false
            }
            val scrollWait = waitForUiState(signature, expectedPackage = "instagram", timeoutMs = 8_000L)
            val afterScrollRoot = scrollWait.root
            elements = scrollWait.elements
            val afterScrollSignature = scrollWait.signature
            if (!scrollWait.ready || afterScrollRoot == null || afterScrollSignature == null || afterScrollSignature.elementCount == 0) {
                AgentTaskEngine.failCurrentStep("Fresh Instagram content did not become ready after scrolling.", blocked = true)
                terminalResult = TaskActionResult(false, "Stopped: the fresh Instagram screen did not become stable after scrolling.", verified = false)
                return@runAutonomousLoop false
            }
            if (signature.isEquivalentTo(afterScrollSignature)) unchangedScrolls++ else unchangedScrolls = 0
            AgentTaskEngine.observe(afterScrollSignature, afterScrollRoot.packageName?.toString(), groundingEngine.formatElementsSummary(elements, afterScrollRoot))
            AgentTaskEngine.current()?.noProgressCount = unchangedScrolls
            if (unchangedScrolls >= 2) {
                if (processedThisRun == 0 && task.processedItemSignatures.isEmpty()) {
                    AgentTaskEngine.recordCompletionEvidence(AgentTaskEngine.CompletionEvidence.AMBIGUOUS, "Reached a stable viewport without verifying any item actions")
                    AgentTaskEngine.failCurrentStep("No item was verifiably unliked before the list stopped progressing.", blocked = true)
                    terminalResult = TaskActionResult(false, "Reached an unchanged viewport, but no item was verifiably unliked; completion is not claimed.", groundingEngine.formatElementsSummary(elements, afterScrollRoot), verified = false)
                    return@runAutonomousLoop false
                }
                val endMarkers = listOf("end of list", "no more posts", "no more reels", "you've seen all", "you have seen all", "you're all caught up", "you are all caught up", "nothing to show")
                val actualEndMarker = elements.any { element -> endMarkers.any(element.primaryLabel.lowercase(Locale.ROOT)::contains) }
                if (!actualEndMarker) {
                    AgentTaskEngine.recordCompletionEvidence(AgentTaskEngine.CompletionEvidence.NO_PROGRESS, "Repeated scroll produced no movement, but the screen exposes no explicit end-of-content marker")
                    AgentTaskEngine.failCurrentStep("Instagram stopped scrolling, but the UI did not prove the end of the liked-items list.", blocked = true)
                    terminalResult = TaskActionResult(false, "Stopped safely after repeated no-progress observations. Instagram did not expose evidence that this is the end of the full liked-items list, so I cannot claim all items were processed.", groundingEngine.formatElementsSummary(elements, afterScrollRoot), verified = false)
                    return@runAutonomousLoop false
                }
                AgentTaskEngine.recordCompletionEvidence(AgentTaskEngine.CompletionEvidence.END_REACHED, "Explicit Instagram end marker visible after two stable post-scroll observations; ${task.processedItemSignatures.size} unique item(s) were individually verified")
                AgentTaskEngine.completeStepByTitle("Observe and process matching items", "${task.processedItemSignatures.size} unique item(s) were verified individually", verified = true)
                AgentTaskEngine.completeStepByTitle("Scroll and wait for more items", "Explicit end marker visible after fresh post-scroll observations", verified = true)
                AgentTaskEngine.completeStepByTitle("Verify list end and results", "End marker and ${task.processedItemSignatures.size} verified item(s)", verified = true)
                AgentTaskEngine.finish(AgentTaskEngine.State.COMPLETED)
                terminalResult = TaskActionResult(true, "Verified Instagram's end-of-list marker after processing ${task.processedItemSignatures.size} item(s).", groundingEngine.formatElementsSummary(elements, afterScrollRoot), verified = true)
                return@runAutonomousLoop false
            }
            true
        }
        terminalResult ?: when {
            loopOutcome.cancelled -> TaskActionResult(false, "Instagram bulk unlike was cancelled after verifying $processedThisRun item(s).", verified = false)
            loopOutcome.reachedLimit -> TaskActionResult(false, "Stopped at the Instagram processing safety limit after verifying $processedThisRun item(s); the list may contain more.", groundingEngine.formatElementsSummary(groundingEngine.scanScreen(service.getActiveRootNode()), service.getActiveRootNode()), verified = false)
            else -> TaskActionResult(false, loopOutcome.error ?: "Instagram processing stopped without verified completion.", groundingEngine.formatElementsSummary(groundingEngine.scanScreen(service.getActiveRootNode()), service.getActiveRootNode()), verified = false)
        }
    }

    private fun resetScrollCount() {
        consecutiveScrollCount = 0
        consecutiveNoOpScrollCount = 0
        lastScreenSignature = ""
        duplicateSignatureCount = 0
    }

    private suspend fun dispatchImmediateScreenFrame(cleanForReading: Boolean = false) {
        try {
            val snapshot = if (cleanForReading) {
                screenCaptureManager.captureCleanSnapshotJpeg(88)
                    ?: JarvisAccessibilityService.captureScreenJpeg(80)
            } else {
                JarvisAccessibilityService.captureScreenJpeg(75)
                    ?: screenCaptureManager.captureSnapshotJpeg(70)
            }
            if (snapshot != null) {
                JarvisConversationService.sendImmediateVideoFrame(snapshot, forceImmediate = true)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed dispatching immediate frame: ${e.message}")
        }
    }

    /** Waits for accessibility changes and a stable, non-loading tree; polling is bounded fallback only. */
    suspend fun waitForUiState(
        previousSignature: com.jarvis.assistant.automation.agent.ScreenSignature? = null,
        expectedPackage: String? = null,
        timeoutMs: Long = 10_000L
    ): UiWaitResult = withContext(Dispatchers.IO) {
        val service = JarvisAccessibilityService.instance
            ?: return@withContext UiWaitResult(false, null, emptyList(), null, false, "Accessibility Service is unavailable")
        var deadline = System.currentTimeMillis() + timeoutMs.coerceIn(1_000L, 20_000L)
        var loadingExtended = false
        var lastSignature: com.jarvis.assistant.automation.agent.ScreenSignature? = null
        var stableSamples = 0
        var latestRoot: AccessibilityNodeInfo? = null
        var latestElements: List<UiElementInfo> = emptyList()
        var latestSignature: com.jarvis.assistant.automation.agent.ScreenSignature? = null
        var lastLoadingAssessment = com.jarvis.assistant.automation.intelligence.LoadingStateDetector.LoadingAssessment(false, "", 0f)
        AgentTaskEngine.updateActivity("Waiting for the app UI to settle", AgentTaskEngine.State.WAITING_FOR_UI)
        while (System.currentTimeMillis() < deadline) {
            if (AgentTaskEngine.isCancelled()) {
                return@withContext UiWaitResult(false, latestRoot, latestElements, latestSignature, false, "Task was cancelled while waiting for UI")
            }
            latestRoot = service.getActiveRootNode()
            latestElements = groundingEngine.scanScreen(latestRoot)
            latestSignature = com.jarvis.assistant.automation.agent.ScreenSignatureCalculator.computeSignature(latestRoot)
            val pkg = latestRoot?.packageName?.toString().orEmpty()
            val packageReady = expectedPackage.isNullOrBlank() || pkg.contains(expectedPackage, ignoreCase = true)
            lastLoadingAssessment = com.jarvis.assistant.automation.intelligence.LoadingStateDetector.assess(latestRoot)
            val loadingFromLabels = latestElements.any { element ->
                val label = element.primaryLabel.lowercase(Locale.ROOT)
                listOf("loading", "buffering", "please wait", "working…", "working...", "লোড হচ্ছে", "অপেক্ষা করুন").any(label::contains)
            }
            val loading = lastLoadingAssessment.isLoading || loadingFromLabels
            if (loading && !loadingExtended && timeoutMs >= 3_000L && deadline - System.currentTimeMillis() < 1_500L) {
                loadingExtended = true
                deadline += 2_000L
                AgentTaskEngine.updateActivity("Page/app is still loading, waiting briefly", AgentTaskEngine.State.WAITING_FOR_UI)
            }
            val changedFromPrev = previousSignature != null && latestSignature != null && !latestSignature.isEquivalentTo(previousSignature)
            AgentTaskEngine.observe(latestSignature, pkg, groundingEngine.formatElementsSummary(latestElements, latestRoot))
            if (packageReady && !loading && latestRoot != null) {
                if (changedFromPrev) {
                    // UI visibly transitioned to target state — return quickly after brief frame settle
                    delay(45L)
                    AgentTaskEngine.setState(AgentTaskEngine.State.VERIFYING)
                    return@withContext UiWaitResult(
                        true, latestRoot, latestElements, latestSignature,
                        true,
                        "UI transitioned and stabilized in real time"
                    )
                }
                if (latestSignature != null && latestSignature.isEquivalentTo(lastSignature)) stableSamples++ else stableSamples = 0
                if (stableSamples >= 1 || (previousSignature == null && latestElements.isNotEmpty() && !expectedPackage.isNullOrBlank())) {
                    if (stableSamples == 0) delay(45L)
                    AgentTaskEngine.setState(AgentTaskEngine.State.VERIFYING)
                    return@withContext UiWaitResult(
                        true, latestRoot, latestElements, latestSignature,
                        changedFromPrev,
                        "UI tree ready in target foreground"
                    )
                }
            } else {
                stableSamples = 0
            }
            lastSignature = latestSignature
            val revision = JarvisAccessibilityService.uiChanges.value.revision
            val waitedForEvent = withTimeoutOrNull(60L) {
                JarvisAccessibilityService.uiChanges.first { it.revision > revision }
                true
            } ?: false
            if (!waitedForEvent) delay(30L)
        }
        val timeoutReason = if (lastLoadingAssessment.isLoading) {
            "Page/app is still loading (${lastLoadingAssessment.reason}); wait a moment or inspect again."
        } else {
            "Timed out waiting for a stable non-loading accessibility tree"
        }
        AgentTaskEngine.updateActivity(timeoutReason, AgentTaskEngine.State.RECOVERING)
        UiWaitResult(
            ready = false,
            root = latestRoot,
            elements = latestElements,
            signature = latestSignature,
            changedFromPrevious = previousSignature != null && latestSignature != null && !latestSignature.isEquivalentTo(previousSignature),
            reason = timeoutReason
        )
    }

    /**
     * Executes a precise visual click on the requested UI element.
     * Snaps to the exact hardware bounding box Rect from the accessibility tree.
     */
    suspend fun handleClick(
        targetName: String,
        elementId: Int? = null,
        description: String? = null,
        isToggle: Boolean = false,
        x: Int? = null,
        y: Int? = null,
        allowChromeMenuForSettings: Boolean = false,
        forbidAddingInstagramLike: Boolean = false,
        taskGoal: String = ""
    ): TaskActionResult = withContext(Dispatchers.IO) {
        if (taskGoal.isNotBlank()) AgentTaskEngine.begin(taskGoal)
        AgentTaskEngine.setState(AgentTaskEngine.State.OBSERVING)
        resetScrollCount()
        val service = JarvisAccessibilityService.instance
        if (service == null) {
            com.jarvis.assistant.automation.accessibility.AccessibilityPromptCoordinator.requestEnableAccessibility(
                context = com.jarvis.assistant.JarvisApp.instance,
                taskDescription = taskGoal.ifBlank { "'$targetName' ট্যাপ করা" }
            )
            return@withContext TaskActionResult(
                success = false,
                message = "Accessibility Service is not enabled. Prompted the user with guided Settings dialog — wait until they enable Accessibility, then continue."
            )
        }

        // Apply the same sensitive-action gate to visual taps as named/accessibility taps.
        if (isSensitiveTarget(targetName, description)) {
            return@withContext TaskActionResult(
                success = false,
                message = "Sensitive action detected ('$targetName'). Please ask the user for explicit confirmation before proceeding.",
                requiresUserConfirmation = true
            )
        }

        // A stale or confused model must not send an email just because it found a
        // button labelled Send. Require the active user task to explicitly request it.
        val initialRoot = service.getActiveRootNode()
        val initialPackage = initialRoot?.packageName?.toString().orEmpty().lowercase(Locale.ROOT)
        val normalizedTarget = targetName.lowercase(Locale.ROOT).trim()
        val isGmailSend = initialPackage.contains("com.google.android.gm") &&
            (normalizedTarget == "send" || normalizedTarget == "send email" || normalizedTarget == "send message")
        if (isGmailSend) {
            val goal = taskGoal.lowercase(Locale.ROOT)
            val explicitEmailRequest = (goal.contains("email") || goal.contains("gmail")) &&
                (goal.contains("send") || goal.contains("email this") || goal.contains("mail this"))
            if (!explicitEmailRequest) {
                return@withContext TaskActionResult(
                    success = false,
                    message = "Blocked Gmail Send: the active user request did not explicitly ask to send an email. No message was sent.",
                    currentStateSummary = captureCurrentStateSummary(service),
                    verified = false
                )
            }
            val gmailElements = groundingEngine.scanScreen(initialRoot)
            if (gmailElements.any { it.primaryLabel.contains("add at least one recipient", ignoreCase = true) }) {
                return@withContext TaskActionResult(
                    success = false,
                    message = "Blocked Gmail Send because Gmail says no recipient is present. Add and verify the intended recipient first.",
                    currentStateSummary = groundingEngine.formatElementsSummary(gmailElements, initialRoot),
                    verified = false
                )
            }
        }

        // Auto-dismiss unintended launcher/app long-press context menu popups (e.g. App info / Pause app / Widgets / Add contact)
        // unless the user explicitly asked to tap one of those menu items.
        val initialElements = groundingEngine.scanScreen(initialRoot)
        if (!isTargetInsideContextMenu(targetName, description) && isUnexpectedLongPressContextMenu(initialElements)) {
            Log.w(TAG, "Detected stray long-press context menu on screen; auto-dismissing via Back before clicking '$targetName'")
            com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logRetryOrFailover(
                action = "dismiss_stray_context_menu",
                detail = "Dismissed unexpected launcher/app context menu before clicking '$targetName'",
                target = targetName,
                packageName = initialPackage,
                taskName = taskGoal
            )
            mutateUi("dismiss-stray-context-menu") { service.performSystemGesture("back") }
            val preDismissSig = com.jarvis.assistant.automation.agent.ScreenSignatureCalculator.computeSignature(initialRoot)
            waitForUiState(preDismissSig, timeoutMs = 450L)
            dispatchImmediateScreenFrame()
        }

        // CLICK DEBOUNCE / RATE LIMITER: Prevent rapid machine-gun tapping
        val now = System.currentTimeMillis()
        val timeSinceLast = now - lastClickTimestamp
        if (timeSinceLast < 180L) {
            delay(180L - timeSinceLast)
        }

        // DIRECT VISUAL COORDINATE TAP (100% Precision Vision Mode):
        // When Screen Share is active, Gemini can pass normalized coordinates (0-1000)
        // to directly tap any visual button, icon, or element with physical precision!
        if (x != null && y != null && x in 0..1000 && y in 0..1000 && screenCaptureManager.isSharing.value) {
            val (realW, realH) = service.getRealScreenDimensions()
            var (physicalX, physicalY) = VisualCoordinateMapper.normalizedToPhysical(x, y, realW, realH)

            val rootBeforeVisualTap = service.getActiveRootNode()
            val elementsBeforeVisualTap = groundingEngine.scanScreen(rootBeforeVisualTap)
            val preTapSignature = com.jarvis.assistant.automation.agent.ScreenSignatureCalculator.computeSignature(rootBeforeVisualTap)
            val prePixelSig = screenCaptureManager.computeRawFrameSignature()
            val preRegionSig = screenCaptureManager.computeTapRegionHash(x, y)

            val hitElement = elementsBeforeVisualTap
                .filter { it.isClickable && it.bounds.contains(physicalX.toInt(), physicalY.toInt()) }
                .minByOrNull { it.bounds.width().toLong() * it.bounds.height().toLong() }

            val hitIsSmallLeaf = hitElement != null && VisualCoordinateMapper.isSmallLeafControl(
                bounds = hitElement.bounds,
                screenWidthPx = realW,
                screenHeightPx = realH,
                isGenericContainer = !hitElement.hasTextOrDesc && isGenericContainerClass(hitElement.className)
            )
            if (hitIsSmallLeaf && hitElement != null && hitElement.hasTextOrDesc) {
                val targetWords = targetName.lowercase(Locale.ROOT)
                    .replace("\\b(icon|button|item|the|on|screen)\\b".toRegex(), " ")
                    .split(Regex("[^a-z0-9]+"))
                    .filter { it.length >= 3 }
                val hitLabel = hitElement.primaryLabel.lowercase(Locale.ROOT)
                val labelAgrees = targetWords.isEmpty() || targetWords.any { hitLabel.contains(it) } ||
                    targetName.lowercase(Locale.ROOT).contains(hitLabel)
                if (!labelAgrees) {
                    com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logRetryOrFailover(
                        action = "visual_click_label_mismatch",
                        detail = "Blocked tap on '${hitElement.primaryLabel}' != '$targetName'",
                        target = targetName,
                        packageName = rootBeforeVisualTap?.packageName?.toString().orEmpty(),
                        taskName = taskGoal
                    )
                    return@withContext TaskActionResult(
                        success = false,
                        message = "The screen point lands on small control '${hitElement.primaryLabel}', which does not match '$targetName'. No tap was made.",
                        currentStateSummary = captureCurrentStateSummary(service),
                        verified = false
                    )
                }
                // Snap ONLY when it is a verified small clickable leaf control (never snap inside WebViews/embedded virtual devices).
                physicalX = hitElement.bounds.exactCenterX()
                physicalY = hitElement.bounds.exactCenterY()
            }

            val rootPkg = rootBeforeVisualTap?.packageName?.toString() ?: ""
            val isBrowser = rootPkg.contains("chrome", ignoreCase = true) || rootPkg.contains("browser", ignoreCase = true)
            val isFlowSurface = isBrowser && groundingEngine.isGoogleFlowSurface(elementsBeforeVisualTap)
            val targetLower = targetName.lowercase(Locale.ROOT)
            val descLower = (description ?: "").lowercase(Locale.ROOT)
            val userExplicitlyAskedToStop = targetLower.contains("stop") || targetLower.contains("cancel generation") ||
                targetLower.contains("abort") || targetLower.contains("উত্তর তৈরি বন্ধ") || targetLower.contains("থামাও") ||
                descLower.contains("stop generating") || descLower.contains("উত্তর তৈরি বন্ধ")
            val isInPlaceControlVisual = com.jarvis.assistant.automation.agent.ActionVerifier.isNonNavigatingInPlaceControl(
                targetName = targetName,
                targetLabel = hitElement?.primaryLabel.orEmpty(),
                description = description,
                packageName = rootPkg
            )

            // Guard running generation/project Stop button in bottom-right corner
            if (!userExplicitlyAskedToStop && service.isStopOrGeneratingControlActive(rootBeforeVisualTap) &&
                ((x >= 780 && y >= 840) || (hitElement != null &&
                    hitElement.primaryLabel.lowercase(Locale.ROOT).let {
                        it.contains("stop") || it.contains("cancel generation") || it.contains("উত্তর তৈরি বন্ধ") || it == "⏹" || it == "■"
                    }))
            ) {
                Log.w(TAG, "Blocked accidental visual click on active Stop/Generating control at ($x, $y)")
                com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logRetryOrFailover(
                    action = "blocked_stop_button",
                    detail = "Guard blocked accidental tap on active Stop/Generating control at ($x,$y)",
                    target = targetName,
                    packageName = rootPkg,
                    taskName = taskGoal
                )
                return@withContext TaskActionResult(
                    success = false,
                    message = "Blocked tap at ($x, $y): an active Stop/Generating button is currently in that slot while the project is running. Wait or choose another control.",
                    currentStateSummary = groundingEngine.formatElementsSummary(elementsBeforeVisualTap, rootBeforeVisualTap),
                    verified = false
                )
            }

            if (isBrowser) {
                val goalLowerVisual = taskGoal.lowercase(Locale.ROOT)
                val allowBrowserMenuVisual = allowChromeMenuForSettings ||
                    targetLower.contains("menu") || targetLower.contains("more options") ||
                    (description ?: "").lowercase(Locale.ROOT).contains("menu") ||
                    listOf("settings", "version", "history", "downloads", "bookmarks", "extensions", "desktop site", "incognito", "ভার্সন", "সেটিংস")
                        .any(goalLowerVisual::contains)
                // Block accidental tap on Chrome 3-dots menu button (top right: x >= 850 && y <= 150)
                if (!allowBrowserMenuVisual && x >= 850 && y <= 150) {
                    Log.w(TAG, "Blocked accidental tap on Chrome 3-dots menu button at ($x, $y)")
                    return@withContext TaskActionResult(
                        success = false,
                        message = "Refusing to click Chrome 3-dots browser menu. Stay on the active page.",
                        verified = false
                    )
                }
                // Block accidental clicks on settings tags in Google Flow (e.g. Video • 720p • 8s • x1)
                val isSubmit = targetLower.contains("generate") || targetLower.contains("submit") ||
                        targetLower.contains("arrow") || targetLower.contains("create") || targetLower.contains("enter") || targetLower.contains("send")
                if (isFlowSurface && !isSubmit && (targetLower.contains("video") || targetLower.contains("720p") || targetLower.contains("8s") || targetLower.contains("x1") || targetLower.contains("frames") || targetLower.contains("omni") || targetLower.contains("ingredients"))) {
                    Log.w(TAG, "Blocked accidental tap on Google Flow settings chip: '$targetName' at ($x, $y)")
                    return@withContext TaskActionResult(
                        success = false,
                        message = "Refusing to click video settings chip. The prompt is ready; click the Generate arrow [→] on the right to start.",
                        verified = false
                    )
                }
            }

            // Duplicate unchanged-screen visual tap block (crosshair feedback self-correction),
            // exempted for valid non-navigating in-place controls (Copy, Send, Unmute, Play).
            val duplicateTap = if (isInPlaceControlVisual) null else synchronized(visualTapHistory) {
                VisualCoordinateMapper.findDuplicateUnchangedTap(
                    history = visualTapHistory.toList(),
                    candidateNormX = x,
                    candidateNormY = y,
                    currentA11yHash = preTapSignature.contentHash,
                    currentPixelSignature = prePixelSig
                )
            }
            if (duplicateTap != null) {
                Log.w(TAG, "Blocked duplicate unchanged visual tap at ($x, $y) — previous attempt on '${duplicateTap.targetName}' produced no change")
                com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logRetryOrFailover(
                    action = "blocked_duplicate_tap",
                    detail = "Blocked repeated unchanged tap at ($x,$y); prev '${duplicateTap.targetName}' at (${duplicateTap.normX},${duplicateTap.normY})",
                    target = targetName,
                    packageName = rootPkg,
                    taskName = taskGoal
                )
                return@withContext TaskActionResult(
                    success = false,
                    message = "BLOCKED duplicate tap at ($x, $y): your previous tap at (${duplicateTap.normX}, ${duplicateTap.normY}) on '${duplicateTap.targetName}' caused no UI or visual change. Look at the red crosshair on the latest screen frame and pick updated coordinates or a named target instead.",
                    currentStateSummary = groundingEngine.formatElementsSummary(elementsBeforeVisualTap, rootBeforeVisualTap),
                    verified = false
                )
            }

            // Suppress rapid duplicate clicks on identical coordinates within 1.5s
            if (Math.abs(physicalX - lastClickPhysicalX) < 28f && Math.abs(physicalY - lastClickPhysicalY) < 28f && (now - lastClickTimestamp) < 1500L) {
                Log.w(TAG, "Suppressed rapid duplicate click at ($physicalX, $physicalY)")
                return@withContext TaskActionResult(true, "Already tapped at this location. Waiting for UI update.")
            }

            val isSubmitIntent = targetLower.contains("generate") || targetLower.contains("submit") ||
                    targetLower.contains("arrow") || targetLower.contains("create") || targetLower.contains("enter") || targetLower.contains("send")

            // Snap to exact Google Flow arrow button ONLY on verified Google Flow pages,
            // NEVER while the keyboard is visible, and NEVER when an active Stop/Generating control occupies that slot.
            if (isFlowSurface &&
                (isSubmitIntent || (x >= 800 && y >= 880)) &&
                !service.isKeyboardVisible() &&
                !service.isStopOrGeneratingControlActive(rootBeforeVisualTap) &&
                !userExplicitlyAskedToStop
            ) {
                val exactArrowX = realW * 0.9333f
                val exactArrowY = realH * 0.9440f
                Log.i(TAG, "Snapping Google Flow Generate/Submit arrow click from ($physicalX, $physicalY) -> ($exactArrowX, $exactArrowY)")
                physicalX = exactArrowX
                physicalY = exactArrowY
            }

            lastClickTimestamp = System.currentTimeMillis()
            lastClickPhysicalX = physicalX
            lastClickPhysicalY = physicalY

            val preClip = com.jarvis.assistant.automation.agent.ActionVerifier
                .captureClipboardSignature(JarvisApp.instance.applicationContext)
            Log.i(TAG, "Direct visual tap at normalized ($x, $y) -> physical ($physicalX, $physicalY)")
            AgentTaskEngine.setState(AgentTaskEngine.State.ACTING)
            val clicked = mutateUi("visual-click:$targetName", x, y) { service.clickAtAwait(physicalX, physicalY) }
            val clickCheck = if (clicked) {
                com.jarvis.assistant.automation.agent.ActionVerifier.verifyClick(
                    preSignature = preTapSignature,
                    service = service,
                    waitMs = when {
                        isInPlaceControlVisual -> 240L
                        isBrowser -> 450L
                        else -> 280L
                    },
                    prePixelSignature = prePixelSig,
                    preTapRegionHash = preRegionSig,
                    tapNormX = x,
                    tapNormY = y,
                    screenCaptureManager = screenCaptureManager
                )
            } else null
            dispatchImmediateScreenFrame()
            var rootAfterVisualTap = service.getActiveRootNode()
            var elementsAfterVisualTap = groundingEngine.scanScreen(rootAfterVisualTap)

            // Guard against accidental long-press context menu opened by the tap
            var dismissedStrayMenu = false
            if (clicked && !isTargetInsideContextMenu(targetName, description) &&
                isUnexpectedLongPressContextMenu(elementsAfterVisualTap)
            ) {
                Log.w(TAG, "Visual tap opened an unexpected long-press context menu; auto-dismissing via Back")
                mutateUi("dismiss-post-tap-menu") { service.performSystemGesture("back") }
                delay(65L)
                dispatchImmediateScreenFrame()
                rootAfterVisualTap = service.getActiveRootNode()
                elementsAfterVisualTap = groundingEngine.scanScreen(rootAfterVisualTap)
                dismissedStrayMenu = true
            }

            val postClip = com.jarvis.assistant.automation.agent.ActionVerifier
                .captureClipboardSignature(JarvisApp.instance.applicationContext)
            val clipboardChanged = com.jarvis.assistant.automation.agent.ActionVerifier
                .hasClipboardChanged(preClip, postClip)
            var extractedClipText: String? = null
            if (!clipboardChanged && clicked && !dismissedStrayMenu &&
                com.jarvis.assistant.automation.agent.ActionVerifier.isCopyIntentControl(
                    targetName = targetName,
                    targetLabel = hitElement?.primaryLabel.orEmpty(),
                    description = description
                )
            ) {
                extractedClipText = com.jarvis.assistant.automation.agent.ActionVerifier
                    .tryExtractLatestAiResponseToClipboard(
                        context = JarvisApp.instance.applicationContext,
                        root = rootAfterVisualTap,
                        userPromptHint = taskGoal
                    )
            }
            val clipboardCopied = clipboardChanged || !extractedClipText.isNullOrBlank()
            val copiedCharCount = (extractedClipText ?: postClip.text).length
            val aiStillGenerating = com.jarvis.assistant.automation.agent.ActionVerifier
                .isSendOrSubmitAiPromptControl(
                    targetName = targetName,
                    targetLabel = hitElement?.primaryLabel.orEmpty(),
                    description = description,
                    packageName = rootPkg
                ) && service.isStopOrGeneratingControlActive(rootAfterVisualTap)

            val postTapSignature = com.jarvis.assistant.automation.agent.ScreenSignatureCalculator.computeSignature(rootAfterVisualTap)
            val postPixelSig = screenCaptureManager.computeRawFrameSignature()
            val postRegionSig = screenCaptureManager.computeTapRegionHash(x, y)
            val signatureChanged = !postTapSignature.isEquivalentTo(preTapSignature)
            val pixelChanged = (prePixelSig != 0L && postPixelSig != 0L && postPixelSig != prePixelSig) ||
                (preRegionSig != 0L && postRegionSig != 0L && postRegionSig != preRegionSig)
            val inPlaceVerified = isInPlaceControlVisual && clicked && !dismissedStrayMenu
            val verified = clicked && !dismissedStrayMenu && (
                (clickCheck?.isVerified == true) || signatureChanged || pixelChanged || clipboardCopied || inPlaceVerified
            )

            synchronized(visualTapHistory) {
                while (visualTapHistory.size >= VisualCoordinateMapper.TAP_HISTORY_MAX) {
                    visualTapHistory.removeFirst()
                }
                visualTapHistory.addLast(
                    VisualCoordinateMapper.TapAttemptRecord(
                        normX = x,
                        normY = y,
                        targetName = targetName,
                        a11ySignatureHash = preTapSignature.contentHash,
                        visualPixelSignature = prePixelSig,
                        timestampMs = System.currentTimeMillis(),
                        verifiedChanged = verified
                    )
                )
            }
            screenCaptureManager.recordLastVisualTap(x, y, targetName, verified)

            val resultMsg = when {
                !clicked -> "FAILED: Tap could not be dispatched for '$targetName'."
                dismissedStrayMenu -> "Tapping ($x, $y) triggered a launcher/context popup instead of opening '$targetName'. I auto-dismissed the popup; re-check the red crosshair in the latest frame and tap the exact target center."
                clipboardCopied -> "Tapped '$targetName' at ($x, $y) and verified response copied to clipboard ($copiedCharCount chars). Continue directly to the next step (e.g., switch app and paste/type it)."
                aiStillGenerating -> "Tapped '$targetName' at ($x, $y): AI response is now generating/streaming. Call inspect_screen(wait_for_content=true) until Stop disappears and Copy appears."
                inPlaceVerified -> "Tapped in-place control '$targetName' at ($x, $y) successfully. Continue immediately."
                verified -> "Tapped '$targetName' at ($x, $y) and verified screen/visual change (${clickCheck?.reason ?: "updated"}). Continue immediately."
                else -> "Tapped '$targetName' at ($x, $y), but no UI or visual pixel change occurred. Check the red crosshair on the latest screen frame and adjust your coordinates."
            }
            val summary = groundingEngine.formatElementsSummary(elementsAfterVisualTap, rootAfterVisualTap)
            recordObservation(service, summary)
            AgentTaskEngine.recordAction("visual-click:$targetName", resultMsg, verified)
            AgentTaskEngine.setState(if (verified) AgentTaskEngine.State.CONTINUING else AgentTaskEngine.State.RECOVERING)
            com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logUiClick(
                action = "visual_click",
                target = targetName,
                packageName = rootPkg,
                normX = x,
                normY = y,
                physX = physicalX.toInt(),
                physY = physicalY.toInt(),
                verified = verified,
                detail = resultMsg,
                taskName = taskGoal
            )
            return@withContext TaskActionResult(
                success = clicked && !dismissedStrayMenu,
                message = resultMsg,
                currentStateSummary = summary,
                verified = verified
            )
        }
        // Anti-Clear-Search Guard: prevent AI from reflexively clicking "Clear search" in the middle of a search task
        if (isClearSearchButton(targetName, description)) {
            return@withContext TaskActionResult(
                success = false,
                message = "Refusing to click '$targetName'. Do not clear or erase the search input! Instead, click a matching result/folder from the list below, or submit.",
                currentStateSummary = captureCurrentStateSummary(service)
            )
        }

        // GOOGLE FLOW / VIDEO SETTINGS PANEL GUARD:
        // Block clicks on video quality, duration, multiplier, and settings-panel elements.
        // These are NEVER valid targets during content creation — the user wants to type a prompt!
        val settingsBlocklistExact = setOf(
            "16:9", "9:16", "360p", "480p", "720p", "1080p",
            "4s", "6s", "8s", "10s", "12s", "15s",
            "x1", "x2", "x3", "x4", "x5",
            "frames", "ingredients", "omni 1.1 flash", "omni", "veo 2"
        )
        val rawTargetLower = targetName.trim().lowercase()
        if (settingsBlocklistExact.contains(rawTargetLower) ||
            // Also block if it's ONLY a number+unit pattern like "8s" "720p" "x2"
            rawTargetLower.matches(Regex("\\d+[sp]|x\\d+|\\d+[sS]ec?"))) {
            return@withContext TaskActionResult(
                success = false,
                message = "BLOCKED: '$targetName' is a Google Flow video settings control (quality/duration/multiplier). Do NOT click these. The ONLY thing you should do is: call type_text(text='<your prompt>', target_input_name='What do you want to create') to type the video description into the prompt box. THEN call inspect_screen() to find the arrow/generate button ID and click it.",
                currentStateSummary = captureCurrentStateSummary(service)
            )
        }


        // Anti-Search-Loop on Web Search Pages: prevent model from re-tapping search bar when results are visible
        if (isBrowserSearchScreen(service) && (targetName.equals("search", ignoreCase = true) || targetName.contains("search bar", ignoreCase = true) || targetName.contains("url_bar", ignoreCase = true))) {
            val root = service.getActiveRootNode()
            val elements = groundingEngine.scanScreen(root)
            val resultLinks = elements.filter { it.isClickable && !it.isEditable && it.bounds.top > 250 && it.text.isNotBlank() }
            if (resultLinks.isNotEmpty()) {
                val bestLink = resultLinks.first()
                Log.i(TAG, "Re-routing search bar click on search results page to top result link: '${bestLink.primaryLabel}'")
                val (lx, ly) = rectToNorm(service, bestLink.bounds)
                val clicked = mutateUi("click-search-result", lx, ly) { service.performClickAtRect(bestLink.bounds) }
                delay(700)
                dispatchImmediateScreenFrame()
                val rootAfter = service.getActiveRootNode()
                val elementsAfter = groundingEngine.scanScreen(rootAfter)
                return@withContext TaskActionResult(
                    success = clicked,
                    message = "Navigating to website: automatically clicked search result link '${bestLink.primaryLabel}'. Wait for page to load and locate generation prompt input.",
                    currentStateSummary = groundingEngine.formatElementsSummary(elementsAfter, rootAfter)
                )
            }
        }

        val rootBefore = service.getActiveRootNode()
        val elementsBefore = groundingEngine.scanScreen(rootBefore)
        val preTapSignature = com.jarvis.assistant.automation.agent.ScreenSignatureCalculator.computeSignature(rootBefore)
        val repeatedTarget = targetName.lowercase(Locale.ROOT).trim()
        val isRepeatedInPlace = com.jarvis.assistant.automation.agent.ActionVerifier.isNonNavigatingInPlaceControl(
            targetName = targetName,
            targetLabel = targetName,
            description = description,
            packageName = rootBefore?.packageName?.toString().orEmpty()
        )
        if (!isRepeatedInPlace && repeatedTarget.isNotBlank() && repeatedTarget == lastUnverifiedClickTarget &&
            lastUnverifiedClickScreen?.isEquivalentTo(preTapSignature) == true) {
            return@withContext TaskActionResult(
                success = false,
                message = "Refusing to repeat '$targetName': the previous tap did not change this screen. No second tap was made; inspect the current screen or choose a different target.",
                currentStateSummary = groundingEngine.formatElementsSummary(elementsBefore, rootBefore),
                verified = false
            )
        }
        val onInstagram = rootBefore?.packageName?.toString()?.contains("instagram", ignoreCase = true) == true
        val asksToLike = Regex("\\blike\\b", RegexOption.IGNORE_CASE).containsMatchIn("$targetName ${description.orEmpty()}") &&
            !"$targetName ${description.orEmpty()}".contains("unlike", ignoreCase = true)
        if (forbidAddingInstagramLike && onInstagram && asksToLike) {
            return@withContext TaskActionResult(
                success = false,
                message = "Blocked a Like action during an Instagram bulk unlike task. Use the Likes screen's Select mode and its Unlike action; do not open a Reel or add likes.",
                currentStateSummary = groundingEngine.formatElementsSummary(elementsBefore, rootBefore),
                verified = false
            )
        }
        val isFlowScreen = groundingEngine.isGoogleFlowSurface(elementsBefore)

        val initialTarget = groundingEngine.findTargetElement(
            elements = elementsBefore,
            targetName = targetName,
            isToggleIntent = isToggle || isTogglePhrase(targetName) || isTogglePhrase(description ?: ""),
            elementId = elementId
        )

        // Search-Result Loop Guard:
        // If on a browser search page and the target resolved was an editable search bar,
        // NEVER re-tap the search bar when search result links are visible below!
        val target = if (isBrowserSearchScreen(service) && (initialTarget?.isEditable == true || initialTarget?.viewId?.contains("search", ignoreCase = true) == true || initialTarget?.viewId?.contains("url_bar", ignoreCase = true) == true) && elementId == null) {
            val resultLinks = elementsBefore.filter { !it.isEditable && it.bounds.top > 250 && (it.isClickable || it.bounds.top > 280) && (it.text.isNotBlank() || it.contentDescription.isNotBlank()) }
            if (resultLinks.isNotEmpty()) {
                val qTokens = targetName.lowercase(Locale.ROOT).split("\\s+".toRegex()).filter { it.length > 2 }
                val bestResult = resultLinks.filter { el ->
                    qTokens.any { t -> el.primaryLabel.lowercase(Locale.ROOT).contains(t) }
                }.firstOrNull() ?: resultLinks.first()
                Log.i(TAG, "Prevented search bar re-tap: re-routing target from search bar to search result '${bestResult.primaryLabel}' (id=${bestResult.id})")
                bestResult
            } else {
                initialTarget
            }
        } else {
            initialTarget
        }

        // Chrome's native Settings page is reached through its overflow menu. Treat
        // that menu tap as a navigation step for an explicit Settings request, then
        // reacquire the tree and resolve Settings afresh before tapping it.
        val isChrome = (rootBefore?.packageName?.toString() ?: "").contains("chrome", ignoreCase = true)
        if ((target == null || isBrowserOverflowMenu(target)) && isChrome && targetName.contains("settings", ignoreCase = true)) {
            val menuTarget = groundingEngine.findTargetElement(elementsBefore, "More options")
                ?: groundingEngine.findTargetElement(elementsBefore, "Customize and control Chrome")
            val (mx, my) = rectToNorm(service, menuTarget?.bounds)
            if (menuTarget == null || !mutateUi("open-chrome-menu", mx, my) { service.performClickAtRect(menuTarget.bounds) }) {
                return@withContext TaskActionResult(
                    success = false,
                    message = "Chrome's Settings menu button was not found; no tap was made.",
                    currentStateSummary = groundingEngine.formatElementsSummary(elementsBefore, rootBefore),
                    verified = false
                )
            }
            delay(350)
            val menuRoot = service.getActiveRootNode()
            val menuElements = groundingEngine.scanScreen(menuRoot)
            val settingsTarget = groundingEngine.findTargetElement(menuElements, "Settings")
            if (settingsTarget == null) {
                return@withContext TaskActionResult(
                    success = false,
                    message = "Opened Chrome's menu, but its Settings item is not visible. Inspect the fresh screen before continuing.",
                    currentStateSummary = groundingEngine.formatElementsSummary(menuElements, menuRoot),
                    verified = false
                )
            }
            val beforeSettings = com.jarvis.assistant.automation.agent.ScreenSignatureCalculator.computeSignature(menuRoot)
            val (sx, sy) = rectToNorm(service, settingsTarget.bounds)
            if (!mutateUi("open-chrome-settings", sx, sy) { service.performClickAtRect(settingsTarget.bounds) }) {
                return@withContext TaskActionResult(false, "Could not tap Chrome Settings.", groundingEngine.formatElementsSummary(menuElements, menuRoot), verified = false)
            }
            delay(700)
            val settingsRoot = service.getActiveRootNode()
            val settingsElements = groundingEngine.scanScreen(settingsRoot)
            val afterSettings = com.jarvis.assistant.automation.agent.ScreenSignatureCalculator.computeSignature(settingsRoot)
            val verified = settingsRoot != null && settingsRoot.packageName?.toString()?.contains("chrome", ignoreCase = true) == true &&
                !afterSettings.isEquivalentTo(beforeSettings) &&
                settingsElements.any { it.primaryLabel.contains("settings", ignoreCase = true) || it.viewId.contains("settings", ignoreCase = true) }
            return@withContext TaskActionResult(
                success = verified,
                message = if (verified) "Chrome Settings opened and screen change verified." else "Tapped Chrome Settings, but could not verify the Settings screen. Inspect the current screen.",
                currentStateSummary = groundingEngine.formatElementsSummary(settingsElements, settingsRoot),
                verified = verified
            )
        }

        if (target == null) {
            if (isFlowScreen) {
                return@withContext TaskActionResult(
                    success = false,
                    message = "Could not find '$targetName' as an actionable control on Google Flow. No tap or scroll was made; inspect the current screen and choose a visible Flow control.",
                    currentStateSummary = captureCurrentStateSummary(service),
                    verified = false
                )
            }
            // Bounded scroll search: stop early if no scrollable view or 2 consecutive unchanged screens.
            Log.d(TAG, "Target '$targetName' not visible on current screen. Running bounded auto-scroll search...")
            val hasScrollable = elementsBefore.any { it.isScrollable }
            var foundTarget: UiElementInfo? = null
            var prevSig: com.jarvis.assistant.automation.agent.ScreenSignature? = preTapSignature
            var noProgressCount = 0

            val maxScrollSearchSteps = if (hasScrollable) 3 else 1
            for (scrollStep in 1..maxScrollSearchSteps) {
                AgentTaskEngine.setState(AgentTaskEngine.State.ACTING)
                val scrolled = mutateUi("auto-scroll-search:$targetName") { service.performSmartScroll("down", "medium") }
                AgentTaskEngine.current()?.scrollCount = (AgentTaskEngine.current()?.scrollCount ?: 0) + 1
                if (AgentTaskEngine.isCancelled() || !scrolled) break
                delay(450)
                val rootAfterScroll = service.getActiveRootNode()
                val currentSig = com.jarvis.assistant.automation.agent.ScreenSignatureCalculator.computeSignature(rootAfterScroll)
                if (prevSig != null && currentSig.isEquivalentTo(prevSig)) {
                    noProgressCount++
                    if (noProgressCount >= 2) {
                        Log.i(TAG, "Stopping target search early after $noProgressCount unchanged scroll frames.")
                        break
                    }
                } else {
                    noProgressCount = 0
                }
                prevSig = currentSig

                val elementsAfterScroll = groundingEngine.scanScreen(rootAfterScroll)
                val targetAfterScroll = groundingEngine.findTargetElement(
                    elements = elementsAfterScroll,
                    targetName = targetName,
                    isToggleIntent = isToggle,
                    elementId = elementId
                )
                if (targetAfterScroll != null) {
                    foundTarget = targetAfterScroll
                    Log.i(TAG, "Found target '$targetName' after $scrollStep scroll(s)!")
                    break
                }
            }

            if (foundTarget != null) {
                val preFoundSig = com.jarvis.assistant.automation.agent.ScreenSignatureCalculator.computeSignature(service.getActiveRootNode())
                AgentTaskEngine.setState(AgentTaskEngine.State.ACTING)
                val (fx, fy) = rectToNorm(service, foundTarget.bounds)
                val clicked = mutateUi("click-after-scroll:$targetName", fx, fy) { service.performClickAtRectAwait(foundTarget.bounds) }
                val verifyCheck = if (clicked) {
                    com.jarvis.assistant.automation.agent.ActionVerifier.verifyClick(
                        preSignature = preFoundSig,
                        service = service,
                        waitMs = 480L
                    )
                } else null
                dispatchImmediateScreenFrame()
                val verifiedAfterScroll = clicked && verifyCheck?.isVerified == true
                return@withContext TaskActionResult(
                    success = clicked,
                    message = if (verifiedAfterScroll) "Found and clicked '${foundTarget.primaryLabel}' after scrolling; UI transition verified."
                        else if (clicked) "Tapped '${foundTarget.primaryLabel}' after scrolling; inspect the updated screen."
                        else "Could not dispatch a tap for '$targetName' after scrolling.",
                    currentStateSummary = captureCurrentStateSummary(service),
                    verified = verifiedAfterScroll
                )
            }

            val (pkg, title) = groundingEngine.extractScreenContext(rootBefore, elementsBefore)
            com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logUiClick(
                action = "named_click_not_found",
                target = targetName,
                packageName = pkg,
                verified = false,
                detail = "Element not found on '$title' ($pkg) even after bounded scroll search",
                taskName = taskGoal
            )
            return@withContext TaskActionResult(
                success = false,
                message = "Could not find element '$targetName' on current screen ('$title' in $pkg). Check screen title or navigate to the correct section.",
                currentStateSummary = captureCurrentStateSummary(service)
            )
        }

        val rootPkg = rootBefore?.packageName?.toString() ?: ""
        val isBrowserApp = rootPkg.contains("chrome", ignoreCase = true) || rootPkg.contains("browser", ignoreCase = true)
        val goalLower = taskGoal.lowercase(Locale.ROOT)
        val isExplicitMenuRequest = targetName.lowercase(Locale.ROOT).contains("menu") ||
            targetName.lowercase(Locale.ROOT).contains("more options") ||
            (description ?: "").lowercase(Locale.ROOT).contains("menu") ||
            (isBrowserApp && (allowChromeMenuForSettings || listOf(
                "settings", "version", "history", "downloads", "bookmarks",
                "extensions", "desktop site", "incognito", "ভার্সন", "সেটিংস"
            ).any(goalLower::contains)))

        if (isBrowserApp && !isExplicitMenuRequest && isBrowserOverflowMenu(target)) {
            Log.w(TAG, "Blocked clicking browser overflow menu ('More options' / 3 dots). Target: ${target.primaryLabel}")
            return@withContext TaskActionResult(
                success = false,
                message = "Refusing to click Chrome's browser menu ('More options' / three dots). Please interact directly with the website content, search results, or prompt input instead of the browser menu.",
                currentStateSummary = captureCurrentStateSummary(service)
            )
        }

        if (service.isMessagingApp(rootPkg)) {
            val targetLowerForSend = targetName.lowercase(Locale.ROOT).trim()
            val resolvedLowerForSend = target.primaryLabel.lowercase(Locale.ROOT).trim()
            val modelRequestedSendButton = targetLowerForSend == "send" ||
                targetLowerForSend == "send button" ||
                targetLowerForSend == "send message"
            val modelAskedForReaction = listOf("star", "⭐️", "like", "thumb", "thumbs", "reaction", "emoji", "sticker")
                .any { targetLowerForSend.contains(it) || (description ?: "").lowercase(Locale.ROOT).contains(it) }
            val resolvedIsQuickReaction = listOf("⭐️", "👍", "send a like", "thumbs up", "reaction")
                .any { resolvedLowerForSend.contains(it) } || resolvedLowerForSend == "like"
            if (modelRequestedSendButton && !modelAskedForReaction && resolvedIsQuickReaction) {
                Log.w(TAG, "Blocked accidental quick-reaction tap on '${target.primaryLabel}' when caller asked for '$targetName'")
                return@withContext TaskActionResult(
                    success = false,
                    message = "Refused to tap quick-reaction '${target.primaryLabel}': the chat composer currently shows no unsent Send button (your previous message was likely already sent). Inspect the chat thread instead of tapping Send again.",
                    currentStateSummary = captureCurrentStateSummary(service),
                    verified = false
                )
            }
            val clickGuard = com.jarvis.assistant.automation.agent.MessagingSafetyGuard.evaluateMessagingClick(
                taskGoal = taskGoal,
                targetLabel = target.primaryLabel,
                description = description
            )
            if (!clickGuard.allowed) {
                Log.w(TAG, "MessagingSafetyGuard blocked tap '${target.primaryLabel}': ${clickGuard.refusalMessage}")
                return@withContext TaskActionResult(
                    success = false,
                    message = clickGuard.refusalMessage,
                    currentStateSummary = captureCurrentStateSummary(service),
                    verified = false
                )
            }

            // Header Anti-Profile-Tap Guard:
            // On Messenger / WhatsApp / Telegram chats, tapping the recipient's name at the top header
            // navigates to the Profile / Info screen and hides the "Message" composer!
            // Verify recipient directly from header text without clicking it unless profile/info was requested.
            val (hdrW, hdrH) = service.getRealScreenDimensions()
            val hasActiveComposer = com.jarvis.assistant.automation.messenger.MessengerScreenAnalyzer
                .findComposerInput(elementsBefore, hdrH) != null
            if (isHeaderProfileTapGuardTriggered(
                    targetName = targetName,
                    targetLabel = target.primaryLabel,
                    targetTop = target.bounds.top,
                    screenHeight = hdrH,
                    hasActiveComposer = hasActiveComposer,
                    taskGoal = taskGoal
                )
            ) {
                Log.i(TAG, "Header Anti-Profile Guard: blocked tapping recipient header '${target.primaryLabel}' while chat composer is open")
                return@withContext TaskActionResult(
                    success = true,
                    message = "Verified active chat recipient '${target.primaryLabel}' directly from the top chat header without tapping into Profile. Continue directly with the Message composer or header call controls.",
                    currentStateSummary = groundingEngine.formatElementsSummary(elementsBefore, rootBefore),
                    verified = true
                )
            }
        }

        val requestedLower = "$targetName ${description.orEmpty()}".lowercase(Locale.ROOT)
        val resolvedLabelLower = target.primaryLabel.lowercase(Locale.ROOT)
        val userAskedToStopGeneration = requestedLower.contains("stop") ||
            requestedLower.contains("cancel generation") ||
            requestedLower.contains("abort") ||
            requestedLower.contains("উত্তর তৈরি বন্ধ") ||
            requestedLower.contains("থামাও")
        val looksLikeStopControl = resolvedLabelLower.contains("stop generating") ||
            resolvedLabelLower.contains("cancel generation") ||
            resolvedLabelLower.contains("উত্তর তৈরি বন্ধ") ||
            resolvedLabelLower == "stop" ||
            resolvedLabelLower == "⏹" ||
            resolvedLabelLower == "■"
        if (!userAskedToStopGeneration && looksLikeStopControl && service.isStopOrGeneratingControlActive(rootBefore)) {
            Log.w(TAG, "Blocked accidental named click on active Stop/Generating control '${target.primaryLabel}'")
            return@withContext TaskActionResult(
                success = false,
                message = "Blocked click on '${target.primaryLabel}': AI response is still generating. Call inspect_screen(wait_for_content=true) and wait until Stop disappears and Copy appears.",
                currentStateSummary = groundingEngine.formatElementsSummary(elementsBefore, rootBefore),
                verified = false
            )
        }

        val isPlaybackControl = isPlaybackOrVoiceControl(
            targetLabel = target.primaryLabel,
            targetName = targetName,
            description = description,
            packageName = rootPkg
        )
        val isInPlaceControl = com.jarvis.assistant.automation.agent.ActionVerifier.isNonNavigatingInPlaceControl(
            targetName = targetName,
            targetLabel = target.primaryLabel,
            description = description,
            packageName = rootPkg
        )

        val preClip = com.jarvis.assistant.automation.agent.ActionVerifier
            .captureClipboardSignature(JarvisApp.instance.applicationContext)
        val initialCheckedState = target.isChecked
        AgentTaskEngine.setState(AgentTaskEngine.State.ACTING)
        val (tx, ty) = rectToNorm(service, target.bounds)
        var clickOk = mutateUi("click:${target.primaryLabel}", tx, ty) { service.performClickAtRectAwait(target.bounds) }

        if (!clickOk) {
            return@withContext TaskActionResult(
                success = false,
                message = "Failed to tap coordinates for '${target.primaryLabel}'.",
                currentStateSummary = captureCurrentStateSummary(service)
            )
        }

        // Closed-loop verification: wait for UI transition (adaptive delay for in-place/browser/network links)
        val isWebOrLink = isBrowserApp || (target.isClickable && (target.primaryLabel.contains("http", ignoreCase = true) ||
                target.primaryLabel.contains(".com", ignoreCase = true) ||
                target.primaryLabel.contains("www.", ignoreCase = true) ||
                target.primaryLabel.contains("search", ignoreCase = true) ||
                target.primaryLabel.contains("flow", ignoreCase = true)))
        val maxWatchMs = when {
            isPlaybackControl || isInPlaceControl -> 700L
            isWebOrLink -> 2_000L
            else -> 1_250L
        }
        dispatchImmediateScreenFrame()
        val preSig = com.jarvis.assistant.automation.agent.ScreenSignatureCalculator.computeSignature(rootBefore)
        val waitStartedAt = System.currentTimeMillis()
        val uiWait = waitForUiState(preSig, expectedPackage = rootPkg, timeoutMs = maxWatchMs)
        var rootAfter = uiWait.root ?: service.getActiveRootNode()
        var elementsAfter = uiWait.elements.ifEmpty { groundingEngine.scanScreen(rootAfter) }
        val postSig = uiWait.signature ?: com.jarvis.assistant.automation.agent.ScreenSignatureCalculator.computeSignature(rootAfter)
        var stateChanged = !postSig.isEquivalentTo(preSig)
        val watchedMs = System.currentTimeMillis() - waitStartedAt

        val (dimsW, dimsH) = service.getRealScreenDimensions()

        // Voice clips on Messenger are wide rows whose Play button icon sits on the left side.
        // If row ACTION_CLICK left the UI unchanged, tap the exact left-side Play triangle coordinate once.
        if (isPlaybackControl && !stateChanged && target.bounds.width() > (dimsW * 0.30f).toInt()) {
            val (playX, playY) = com.jarvis.assistant.automation.messenger.MessengerScreenAnalyzer
                .computeVoicePlayTapPoint(target.bounds, dimsW)
            val playCoordOk = service.clickAtAwait(playX, playY)
            if (playCoordOk) {
                clickOk = true
                delay(420L)
                rootAfter = service.getActiveRootNode()
                elementsAfter = groundingEngine.scanScreen(rootAfter)
                val retrySig = com.jarvis.assistant.automation.agent.ScreenSignatureCalculator.computeSignature(rootAfter)
                stateChanged = !retrySig.isEquivalentTo(preSig)
            }
        }

        val postClip = com.jarvis.assistant.automation.agent.ActionVerifier
            .captureClipboardSignature(JarvisApp.instance.applicationContext)
        val clipboardChanged = com.jarvis.assistant.automation.agent.ActionVerifier
            .hasClipboardChanged(preClip, postClip)
        var extractedClipText: String? = null
        if (!clipboardChanged &&
            com.jarvis.assistant.automation.agent.ActionVerifier.isCopyIntentControl(
                targetName = targetName,
                targetLabel = target.primaryLabel,
                description = description
            )
        ) {
            extractedClipText = com.jarvis.assistant.automation.agent.ActionVerifier
                .tryExtractLatestAiResponseToClipboard(
                    context = JarvisApp.instance.applicationContext,
                    root = rootAfter,
                    userPromptHint = taskGoal
                )
        }
        val clipboardCopied = clipboardChanged || !extractedClipText.isNullOrBlank()
        val copiedCharCount = (extractedClipText ?: postClip.text).length
        val aiStillGenerating = com.jarvis.assistant.automation.agent.ActionVerifier
            .isSendOrSubmitAiPromptControl(
                targetName = targetName,
                targetLabel = target.primaryLabel,
                description = description,
                packageName = rootPkg
            ) && service.isStopOrGeneratingControlActive(rootAfter)

        // Verify if toggle state changed
        var toggleVerified = false
        if (target.isSwitchOrToggle()) {
            val updatedTarget = elementsAfter.firstOrNull { it.bounds == target.bounds || it.id == target.id }
            val nowChecked = updatedTarget?.isChecked
            toggleVerified = (nowChecked != initialCheckedState)
            Log.i(TAG, "Toggle verified: was=$initialCheckedState, now=$nowChecked, changed=$toggleVerified")
        }

        // Never mark playback controls or valid non-navigating in-place controls as blocked unverified clicks
        if (!stateChanged && !target.isSwitchOrToggle() && !isPlaybackControl && !isInPlaceControl && !clipboardCopied) {
            Log.w(TAG, "No UI state transition after ${watchedMs}ms for '${target.primaryLabel}'. NOT re-tapping (a second tap could undo a toggle).")
            lastUnverifiedClickTarget = repeatedTarget
            lastUnverifiedClickScreen = postSig
        } else {
            lastUnverifiedClickTarget = ""
            lastUnverifiedClickScreen = null
        }

        val recentOtp = JarvisAccessibilityService.getRecentOtp()
        val otpNotice = if (recentOtp != null) "\n[SYSTEM NOTICE: Detected incoming SMS/Notification OTP: '$recentOtp' (available for auto-entry)]" else ""
        val clickedLabelLower = target.primaryLabel.lowercase(Locale.ROOT)
        val isInstallOrDownload = clickedLabelLower == "install" || clickedLabelLower.contains("install") || clickedLabelLower == "download" || clickedLabelLower.contains("download")
        val isPlayStore = rootPkg.contains("vending", ignoreCase = true)

        val normalizedGoal = taskGoal.lowercase(Locale.ROOT)
        val targetLabel = target.primaryLabel.lowercase(Locale.ROOT)
        val visibleTargetLabels = elementsAfter.filterNot { it.isEditable }
            .map { it.primaryLabel.lowercase(Locale.ROOT) }
        val playbackExpected = isPlaybackControl || listOf("play", "play it", "play karo", "bajao", "শোনাও", "চালু").any(normalizedGoal::contains)
        val requestedTrackTokens = normalizedGoal.split(Regex("[^\\p{L}\\p{N}]+"))
            .filter { it.length >= 3 }
            .filterNot { it in setOf("please", "spotify", "youtube", "playlist", "meri", "mera", "par", "mein", "song", "track", "find", "search", "play", "karo", "kar", "do", "dhundo", "dhoondh", "aur", "the", "for", "and", "with") }
        val playbackVerified = (isPlaybackControl && clickOk) || (playbackExpected && requestedTrackTokens.isNotEmpty() &&
            requestedTrackTokens.all(targetLabel::contains) &&
            visibleTargetLabels.any { it.contains(targetLabel) } &&
            visibleTargetLabels.any { it.contains("pause") || it.contains("now playing") || it.contains("currently playing") })
        val inPlaceVerified = isInPlaceControl && clickOk
        val clickVerified = toggleVerified || playbackVerified || clipboardCopied || stateChanged || inPlaceVerified
        val returnMessage = if (isPlayStore && isInstallOrDownload) {
            "Tapped Install on Google Play Store. The app is downloading and installing. NEXT ACTION: Wait for installation to complete and inspect screen for the 'Open' button, then tap 'Open' to launch and set up the app. DO NOT stop the task!"
        } else if (clipboardCopied) {
            "Clicked '${target.primaryLabel}' and verified response copied to clipboard ($copiedCharCount chars). Continue immediately to the next step (e.g., open target app and paste/type it)."
        } else if (aiStillGenerating) {
            "Clicked '${target.primaryLabel}': AI response is now generating/streaming. Call inspect_screen(wait_for_content=true) and wait until Stop disappears and Copy appears."
        } else if (toggleVerified) {
            "Clicked '${target.primaryLabel}' and verified its checked state changed."
        } else if (playbackVerified) {
            "Activated audio/voice playback for '${target.primaryLabel}'."
        } else if (stateChanged) {
            "Clicked '${target.primaryLabel}' and verified UI transition in real time. Continue immediately with the next step."
        } else if (inPlaceVerified) {
            "Clicked in-place control '${target.primaryLabel}' cleanly. Continue immediately with the next step."
        } else {
            "Tapped '${target.primaryLabel}' once, but no screen change appeared after ${watchedMs / 1000.0}s. Inspect the refreshed UI tree before choosing the next step."
        }

        val summary = groundingEngine.formatElementsSummary(elementsAfter, rootAfter) + otpNotice
        recordObservation(service, summary)
        AgentTaskEngine.recordAction("click:${target.primaryLabel}", returnMessage, clickVerified)
        AgentTaskEngine.setState(if (clickVerified) AgentTaskEngine.State.CONTINUING else AgentTaskEngine.State.RECOVERING)
        val normTapX = ((target.bounds.centerX().toFloat() / dimsW.coerceAtLeast(1)) * 1000f).toInt().coerceIn(0, 1000)
        val normTapY = ((target.bounds.centerY().toFloat() / dimsH.coerceAtLeast(1)) * 1000f).toInt().coerceIn(0, 1000)
        com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logUiClick(
            action = "named_click",
            target = target.primaryLabel,
            packageName = rootPkg,
            normX = normTapX,
            normY = normTapY,
            physX = target.bounds.centerX(),
            physY = target.bounds.centerY(),
            verified = clickVerified,
            detail = returnMessage,
            durationMs = watchedMs,
            taskName = taskGoal
        )
        return@withContext TaskActionResult(
            success = clickVerified,
            message = returnMessage,
            currentStateSummary = summary,
            verified = clickVerified
        )
    }

    /**
     * Types or edits text inside an input field verbatim (optional appendMode or targeted replaceTarget),
     * never auto-submitting unless explicitly requested.
     */
    suspend fun handleType(
        text: String,
        targetInputName: String? = null,
        submit: Boolean = false,
        x: Int? = null,
        y: Int? = null,
        appendMode: Boolean = false,
        replaceTarget: String? = null,
        taskGoal: String = ""
    ): TaskActionResult = withContext(Dispatchers.IO) {
        resetScrollCount()
        val service = JarvisAccessibilityService.instance
        if (service == null) {
            AccessibilityPromptCoordinator.requestEnableAccessibility(
                context = JarvisApp.instance.applicationContext,
                taskDescription = "স্ক্রিনে '$text' টাইপ করা",
                openSettingsDirectly = true
            )
            return@withContext TaskActionResult(
                false,
                "Accessibility Service is not running. Opened Accessibility Settings — turn on JARVIS to resume automatically."
            )
        }

        // Resolve target input element
        var targetRect: Rect? = null
        var rootForTyping = service.getAppRootNode() ?: service.getActiveRootNode()
        var elementsForTyping = if (rootForTyping != null) groundingEngine.scanScreen(rootForTyping) else emptyList()
        val requestedInputLower = targetInputName?.lowercase(Locale.ROOT)?.trim().orEmpty()
        val browserPackage = (rootForTyping?.packageName?.toString() ?: "").let {
            it.contains("chrome", ignoreCase = true) || it.contains("browser", ignoreCase = true)
        }
        val isExplicitBrowserUrlTarget = browserPackage && listOf(
            "url", "address", "omnibox", "search google", "type url",
            "search your tabs", "search or type"
        ).any { requestedInputLower.contains(it) }

        // If targetInputName points to a non-editable clickable trigger (e.g. "Ask Meta AI or search",
        // "Search settings", "Search apps & games", "Search to download"), tap it first so the real EditText opens.
        if (!targetInputName.isNullOrBlank()) {
            val hasEditableReady = elementsForTyping.any {
                (it.isEditable || it.className.contains("EditText", ignoreCase = true)) &&
                    (isExplicitBrowserUrlTarget ||
                        (!it.viewId.contains("url_bar", ignoreCase = true) && !it.viewId.contains("omnibox", ignoreCase = true)))
            }
            if (!hasEditableReady) {
                val trigger = groundingEngine.findTargetElement(elementsForTyping, targetInputName)
                if (trigger != null && !trigger.isEditable && (trigger.isClickable || trigger.isDirectlyClickable)) {
                    val (tx, ty) = rectToNorm(service, trigger.bounds)
                    val preTriggerSig = com.jarvis.assistant.automation.agent.ScreenSignatureCalculator.computeSignature(rootForTyping)
                    val clickedTrigger = mutateUi("focus-input:$targetInputName", tx, ty) {
                        service.performClickAtRectAwait(trigger.bounds)
                    }
                    if (clickedTrigger) {
                        Log.i(TAG, "Auto-tapped clickable search/input trigger '${trigger.primaryLabel}' before typing")
                        waitForUiState(preTriggerSig, timeoutMs = 950L)
                        rootForTyping = service.getAppRootNode() ?: service.getActiveRootNode()
                        elementsForTyping = if (rootForTyping != null) groundingEngine.scanScreen(rootForTyping) else emptyList()
                    }
                }
            }
        }

        val visibleUiText = elementsForTyping.joinToString(" ") {
            "${it.text} ${it.contentDescription} ${it.viewId}"
        }.lowercase(Locale.ROOT)
        // Strict browser scoping: never misclassify File Explorer, Messenger, or Play Store lists
        // that happen to contain text like "Google AI Studio" as live Google AI Studio / Flow web pages!
        val isGoogleFlowPage = browserPackage && !isExplicitBrowserUrlTarget && (
            groundingEngine.isGoogleFlowSurface(elementsForTyping) ||
                visibleUiText.contains("flow.google") || visibleUiText.contains("labs.google/fx/tools/flow")
            )
        val isGoogleAiStudioPage = isGoogleAiStudioContext(
            browserPackage = browserPackage,
            isExplicitBrowserUrlTarget = isExplicitBrowserUrlTarget,
            requestedInputLower = requestedInputLower,
            visibleUiTextLower = visibleUiText,
            elements = elementsForTyping
        )
        val flowSettingsLabels = listOf("720p", "360p", "ingredients", "frames", "omni 1.1", "4s", "8s", "10s")
        val flowSettingsOverlayVisible = isGoogleFlowPage &&
            flowSettingsLabels.count { visibleUiText.contains(it) } >= 5 &&
            visibleUiText.contains("frames") && visibleUiText.contains("ingredients")

        // Flow's expanded generation settings sheet covers the composer. Dismiss it and
        // force a fresh screen read before typing so stale coordinates cannot hit a setting.
        if (flowSettingsOverlayVisible) {
            mutateUi("dismiss-flow-settings") { service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK) }
            delay(450)
            dispatchImmediateScreenFrame()
            val refreshed = inspectScreen(waitForContent = true)
            return@withContext TaskActionResult(
                success = false,
                message = "Google Flow's settings panel was open, so no text was typed. I closed the panel; inspect the refreshed screen and target the prompt field before retrying.",
                currentStateSummary = refreshed,
                verified = false
            )
        }

        fun isAllowedEditable(element: UiElementInfo): Boolean {
            if (!element.isEditable && !element.className.contains("EditText", ignoreCase = true)) return false
            if (isExplicitBrowserUrlTarget) return true
            return !element.viewId.contains("url_bar", ignoreCase = true) &&
                !element.viewId.contains("omnibox", ignoreCase = true)
        }

        val genericInputHint = requestedInputLower
            .replace("(inputfield)", "")
            .replace(Regex("\\b(inputfield|input field|edittext|text field|text box)\\b"), "")
            .trim()

        // PREFER the input's REAL accessibility bounds over model-estimated coordinates.
        // (The model was copying example numbers like x=500,y=895 instead of reading the screen.)
        val realInputRect: Rect? = try {
            val found = if (isGoogleFlowPage || isGoogleAiStudioPage) {
                elementsForTyping.firstOrNull { element ->
                    val label = element.primaryLabel.lowercase(Locale.ROOT)
                    !element.viewId.contains("url_bar", ignoreCase = true) &&
                        !element.viewId.contains("omnibox", ignoreCase = true) &&
                        (label.contains("what do you want to create") || label.contains("ask gemini") ||
                            label.contains("enter a prompt") || label.contains("write a prompt") ||
                            ((label.contains("prompt") || label.contains("describe")) &&
                                (element.isEditable || element.className.contains("EditText", ignoreCase = true))))
                }
            } else if (!targetInputName.isNullOrBlank()) {
                val editable = elementsForTyping.filter(::isAllowedEditable)
                if (isExplicitBrowserUrlTarget) {
                    editable.firstOrNull {
                        it.viewId.contains("url_bar", ignoreCase = true) ||
                            it.viewId.contains("omnibox", ignoreCase = true) ||
                            it.viewId.contains("search_box_text", ignoreCase = true)
                    } ?: editable.singleOrNull()
                } else if (genericInputHint.isBlank() && editable.size == 1) {
                    editable.single()
                } else {
                    val requested = genericInputHint.ifBlank { requestedInputLower }
                    val requestTokens = requested.split(Regex("[^\\p{L}\\p{N}]+"))
                        .filter { it.length >= 2 }
                    val matchingEditable = editable.filter { element ->
                        val labelTokens = "${element.primaryLabel} ${element.viewId}"
                            .lowercase(Locale.ROOT).split(Regex("[^\\p{L}\\p{N}]+"))
                        (requestTokens.isNotEmpty() && requestTokens.all { it in labelTokens }) ||
                            "${element.primaryLabel} ${element.viewId}".equals(targetInputName, ignoreCase = true)
                    }
                    when {
                        matchingEditable.size == 1 -> matchingEditable.single()
                        matchingEditable.size > 1 -> null
                        editable.size == 1 -> editable.single()
                        else -> {
                            val anchor = groundingEngine.findTargetElement(elementsForTyping, targetInputName)
                            val nearby = anchor?.let { label ->
                                editable.filter { abs(it.bounds.centerY() - label.bounds.centerY()) <= 180 }
                                    .minByOrNull { abs(it.bounds.centerY() - label.bounds.centerY()) }
                            }
                            nearby
                        }
                    }
                }
            } else null
            found?.takeIf(::isAllowedEditable)?.bounds
        } catch (e: Exception) {
            null
        }

        // A fresh frame can take a moment after Android grants MediaProjection; wait briefly
        // before reporting that visual targeting is unavailable.
        if (isGoogleFlowPage && screenCaptureManager.isScreenShareActive() && !screenCaptureManager.hasRecentFrame()) {
            for (attempt in 0 until 20) {
                if (screenCaptureManager.hasRecentFrame()) break
                delay(100L)
            }
        }

        // DIRECT VISUAL COORDINATE FOCUS (fallback only when the real input could not be resolved):
        if (realInputRect != null) {
            targetRect = realInputRect
            Log.i(TAG, "Using real input bounds $realInputRect (ignoring model coordinates x=$x y=$y)")
        } else if (x != null && y != null && x in 0..1000 && y in 0..1000 &&
            (!(isGoogleFlowPage || isGoogleAiStudioPage) || screenCaptureManager.hasRecentFrame())) {
            val dm = service.resources.displayMetrics
            val physicalX = (x / 1000f) * dm.widthPixels
            val physicalY = (y / 1000f) * dm.heightPixels
            targetRect = Rect((physicalX - 40).toInt(), (physicalY - 30).toInt(), (physicalX + 40).toInt(), (physicalY + 30).toInt())
            Log.i(TAG, "Direct visual focus at normalized ($x, $y) -> targetRect $targetRect")
        } else if (isGoogleFlowPage || isGoogleAiStudioPage) {
            val product = if (isGoogleAiStudioPage) "Google AI Studio" else "Google Flow"
            val reason = if (!screenCaptureManager.hasRecentFrame()) {
                if (screenCaptureManager.isScreenShareActive()) {
                    "$product's prompt field is not exposed to accessibility. Screen Share is enabled, but Android has not delivered a fresh frame yet; wait for the preview to update and retry once."
                } else {
                    "$product's prompt field is not exposed to accessibility and no visual frame is available. Enable Screen Share once, then JARVIS can target the visible prompt field."
                }
            } else {
                "$product's prompt field could not be identified from the current frame. Keep the editor/composer visible and inspect the screen before retrying."
            }
            return@withContext TaskActionResult(false, reason, groundingEngine.formatElementsSummary(elementsForTyping, rootForTyping), verified = false)
        } else {
            val elements = elementsForTyping

            if (!targetInputName.isNullOrBlank()) {
                val editable = elements.filter(::isAllowedEditable)
                val requestedTokens = genericInputHint.ifBlank { requestedInputLower }
                    .split(Regex("[^\\p{L}\\p{N}]+"))
                    .filter { it.length >= 2 }
                if (editable.isEmpty()) {
                    return@withContext TaskActionResult(
                        success = false,
                        message = "The named input '$targetInputName' is not exposed as an editable field. No text was entered.",
                        currentStateSummary = groundingEngine.formatElementsSummary(elements, rootForTyping),
                        verified = false
                    )
                }
                if (editable.size > 1 && requestedTokens.isNotEmpty() && editable.none { element ->
                        val label = "${element.primaryLabel} ${element.viewId}".lowercase(Locale.ROOT)
                        label.contains(targetInputName.lowercase(Locale.ROOT))
                    }) {
                    val anchor = groundingEngine.findTargetElement(elements, targetInputName)
                    val nearby = anchor?.let { label ->
                        editable.filter { abs(it.bounds.centerY() - label.bounds.centerY()) <= 180 }
                            .minByOrNull { abs(it.bounds.centerY() - label.bounds.centerY()) }
                    }
                    if (nearby == null) {
                        return@withContext TaskActionResult(
                            success = false,
                            message = "Could not uniquely identify the '$targetInputName' input. No text was entered; inspect the current screen and name the exact field.",
                            currentStateSummary = groundingEngine.formatElementsSummary(elements, rootForTyping),
                            verified = false
                        )
                    }
                    targetRect = nearby.bounds
                } else {
                    val named = editable.filter { element ->
                        val labelTokens = "${element.primaryLabel} ${element.viewId}"
                            .lowercase(Locale.ROOT).split(Regex("[^\\p{L}\\p{N}]+"))
                        requestedTokens.isNotEmpty() && requestedTokens.all { it in labelTokens }
                    }
                    targetRect = (named.firstOrNull() ?: editable.firstOrNull())?.bounds
                    if (targetRect == null) {
                        return@withContext TaskActionResult(
                            success = false,
                            message = "Could not identify the '$targetInputName' input. No text was entered.",
                            currentStateSummary = groundingEngine.formatElementsSummary(elements, rootForTyping),
                            verified = false
                        )
                    }
                }
            } else {
                // Pick the best candidate input field (prefer web prompt placeholders or non-URL-bar inputs)
                val webPromptInput = elements.firstOrNull {
                    val label = it.primaryLabel.lowercase(Locale.ROOT)
                    (label.contains("what do you want to create") || label.contains("describe your") || label.contains("ask gemini") ||
                        (label.contains("prompt") && (it.isEditable || it.className.contains("EditText", ignoreCase = true)))) &&
                    !it.viewId.contains("url_bar", ignoreCase = true)
                }
                val nonUrlInputs = elements.filter(::isAllowedEditable)
                val inputElement = webPromptInput ?: nonUrlInputs.firstOrNull() ?: elements.firstOrNull { isAllowedEditable(it) }
                targetRect = inputElement?.bounds
            }
        }

        val rootPkgLower = (rootForTyping?.packageName?.toString() ?: "").lowercase(Locale.ROOT)
        val browserBeforeTyping = browserPackage || isGoogleFlowPage
        val recipientOnlyField = targetInputName?.lowercase(Locale.ROOT)?.let { name ->
            listOf("recipient", "to", "cc", "bcc", "search").any { name == it || name.contains(it) }
        } == true
        val isMessagingScreen = service.isMessagingApp(rootPkgLower)
        val stopControlActive = service.isStopOrGeneratingControlActive(rootForTyping)
        val headerLabels = if (isMessagingScreen) {
            elementsForTyping
                .filter { !it.isEditable && it.bounds.top in 0..320 && it.primaryLabel.isNotBlank() }
                .map { it.primaryLabel }
        } else {
            emptyList()
        }
        val activeGoal = taskGoal.ifBlank { AgentTaskEngine.current()?.originalGoal.orEmpty() }
        val shouldAutoSubmit = if (isMessagingScreen) {
            val guard = com.jarvis.assistant.automation.agent.MessagingSafetyGuard.evaluateMessagingType(
                taskGoal = activeGoal,
                typedText = text,
                recipientOnlyField = recipientOnlyField,
                submitRequested = submit,
                stopControlActive = stopControlActive,
                headerLabels = headerLabels
            )
            if (!guard.authorized) {
                val refreshed = groundingEngine.formatElementsSummary(elementsForTyping, rootForTyping)
                recordObservation(service, refreshed)
                Log.w(TAG, "MessagingSafetyGuard blocked typing: ${guard.refusalMessage}")
                return@withContext TaskActionResult(
                    success = false,
                    message = guard.refusalMessage,
                    currentStateSummary = refreshed,
                    verified = false
                )
            }
            guard.shouldAutoSubmit
        } else {
            // Strictly NEVER send when Stop/Generating control is visible; honor caller submit flag otherwise
            !stopControlActive &&
                !isGoogleFlowPage &&
                !recipientOnlyField &&
                submit
        }
        // Event-driven readiness check replaces fixed timing assumptions
        com.jarvis.assistant.automation.intelligence.InputFieldReadinessDetector.awaitInputReadiness(
            probe = com.jarvis.assistant.automation.intelligence.AccessibilityInputTreeProbe(service, targetRect),
            timeoutMs = 900L
        )
        AgentTaskEngine.setState(AgentTaskEngine.State.ACTING)
        val normalizedText = com.jarvis.assistant.automation.intelligence.SmartTypingEngine.normalizeTextForTyping(text)
        val preTypePixelSig = screenCaptureManager.computeRawFrameSignature()
        val (typeNormX, typeNormY) = rectToNorm(service, targetRect)
        com.jarvis.assistant.ui.agent.TaskProgressOverlay.beginAutomationPassThroughAwait(typeNormX, typeNormY)
        val success = try {
            SerializedActionExecutor.execute(
                "type:${targetInputName ?: "focused-field"}",
                timeoutMs = 7_500L,
                expectedGeneration = AgentTaskEngine.current()?.actionGeneration
            ) {
                service.smartTypeText(
                    textToType = normalizedText,
                    targetRect = targetRect,
                    submit = shouldAutoSubmit,
                    appendMode = appendMode,
                    targetSnippetToReplace = replaceTarget?.takeIf { it.isNotBlank() }
                )
            } == true
        } finally {
            com.jarvis.assistant.ui.agent.TaskProgressOverlay.endAutomationPassThrough()
        }
        val rootPkg = service.getActiveRootNode()?.packageName?.toString() ?: ""
        val isBrowser = browserBeforeTyping || rootPkg.contains("chrome", ignoreCase = true) || rootPkg.contains("browser", ignoreCase = true)
        val verifiedSuccess: Boolean
        val responseMessage: String
        val stateSummary: String

        if (success && isBrowser) {
            delay(85)
        } else if (success && submit) {
            delay(60)
        } else {
            delay(75)
        }

        dispatchImmediateScreenFrame()
        var rootAfter = service.getAppRootNode() ?: service.getActiveRootNode()
        var elementsAfter = if (rootAfter != null) groundingEngine.scanScreen(rootAfter) else emptyList()
        val postTypePixelSig = screenCaptureManager.computeRawFrameSignature()
        val pixelChangedOnType = preTypePixelSig != 0L && postTypePixelSig != 0L && postTypePixelSig != preTypePixelSig

        // Real-time inline verification + automatic single self-correction retry if field missed focus
        val autoSubmitted = shouldAutoSubmit && service.lastTypeSubmitted
        var isVerified = if (isBrowser) {
            success && (service.lastTypeVerified || pixelChangedOnType)
        } else if (autoSubmitted && service.lastTypeVerified) {
            true
        } else {
            val verification = com.jarvis.assistant.automation.agent.ActionVerifier.verifyTyping(
                service = service,
                targetRect = targetRect,
                expectedText = text,
                appendMode = appendMode,
                replaceTarget = replaceTarget
            )
            verification.isVerified || service.lastTypeVerified || (success && pixelChangedOnType)
        }

        if (!isVerified && targetRect != null && !isBrowser && !autoSubmitted) {
            Log.w(TAG, "Real-time typing check missed; self-correcting with focus tap + immediate retry")
            com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logRetryOrFailover(
                action = "typing_focus_retry",
                detail = "Initial typing verification missed; tapping input bounds and retrying verbatim",
                target = targetInputName ?: "focused-field",
                packageName = rootPkg,
                attempt = 2
            )
            com.jarvis.assistant.ui.agent.TaskProgressOverlay.beginAutomationPassThroughAwait(typeNormX, typeNormY)
            val retrySuccess = try {
                SerializedActionExecutor.execute(
                    "type-retry:${targetInputName ?: "focused-field"}",
                    timeoutMs = 3_500L,
                    expectedGeneration = AgentTaskEngine.current()?.actionGeneration
                ) {
                    service.clickAt(targetRect!!.exactCenterX(), targetRect!!.exactCenterY())
                }
                delay(70)
                SerializedActionExecutor.execute(
                    "type:${targetInputName ?: "focused-field"}",
                    timeoutMs = 7_000L,
                    expectedGeneration = AgentTaskEngine.current()?.actionGeneration
                ) {
                    service.smartTypeText(
                        textToType = normalizedText,
                        targetRect = targetRect,
                        submit = shouldAutoSubmit,
                        appendMode = appendMode,
                        targetSnippetToReplace = replaceTarget?.takeIf { it.isNotBlank() }
                    )
                } == true
            } finally {
                com.jarvis.assistant.ui.agent.TaskProgressOverlay.endAutomationPassThrough()
            }
            if (retrySuccess) {
                delay(75)
                val recheck = com.jarvis.assistant.automation.agent.ActionVerifier.verifyTyping(
                    service = service,
                    targetRect = targetRect,
                    expectedText = text,
                    appendMode = appendMode,
                    replaceTarget = replaceTarget
                )
                isVerified = recheck.isVerified || service.lastTypeVerified
                rootAfter = service.getAppRootNode() ?: service.getActiveRootNode()
                elementsAfter = if (rootAfter != null) groundingEngine.scanScreen(rootAfter) else emptyList()
                dispatchImmediateScreenFrame()
            }
        }

        val finalSubmitted = shouldAutoSubmit && service.lastTypeSubmitted
        verifiedSuccess = (success || isVerified) && (isVerified || service.lastTypeVerified)
        recordObservation(service, groundingEngine.formatElementsSummary(elementsAfter, rootAfter))
        AgentTaskEngine.recordAction("type:${targetInputName ?: "input"}", if (verifiedSuccess) "field typed and verified" else "field typing failed", verifiedSuccess)
        AgentTaskEngine.setState(if (verifiedSuccess) AgentTaskEngine.State.CONTINUING else AgentTaskEngine.State.RECOVERING)
        responseMessage = if (verifiedSuccess) {
            val stopNotice = if (stopControlActive) {
                " Notice: a Stop/Generating button was active on screen, so JARVIS typed only and deliberately skipped Send without touching Stop."
            } else ""
            when {
                !replaceTarget.isNullOrBlank() -> "Edited text in field cleanly and verified update.$stopNotice"
                appendMode -> "Appended new text onto existing field content and verified cleanly.$stopNotice"
                finalSubmitted -> "Text entered AND SUBMITTED (sent) in real time — DO NOT click Send or Submit again unless the message is visibly unsent in the box.$stopNotice"
                else -> "Text entered and verified verbatim in real time.$stopNotice Continue with the next step."
            }
        } else if (success && !isVerified && isBrowser) {
            "NOT CONFIRMED: the text was sent but is NOT visible in the page input. Look at the latest screen frame: if the prompt box still shows its placeholder, tap inside the prompt box ONCE, then call type_text again."
        } else if (success && !isVerified) {
            "FAILED: Text input could NOT be verified even after inline retry. Tap the input box directly, then retry."
        } else if (isBrowser) {
            "FAILED: No page input box was found. Tap the text field or editor first, then call type_text."
        } else {
            "FAILED: Could not type into input field. Tap the text field first, then call type_text."
        }
        stateSummary = groundingEngine.formatElementsSummary(elementsAfter, rootAfter)
        com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logUiType(
            target = targetInputName ?: "focused-field",
            textLength = text.length,
            packageName = rootPkg,
            verified = verifiedSuccess,
            detail = responseMessage
        )

        return@withContext TaskActionResult(
            success = verifiedSuccess,
            message = responseMessage,
            currentStateSummary = stateSummary,
            verified = verifiedSuccess,
            submitted = finalSubmitted
        )
    }

    suspend fun handleLiveDictationSubmit(): TaskActionResult = withContext(Dispatchers.IO) {
        val service = JarvisAccessibilityService.instance
            ?: return@withContext TaskActionResult(false, "Accessibility Service is not running.")
        val sent = SerializedActionExecutor.execute("dictation:submit", timeoutMs = 4_000L) {
            service.submitFocusedInput()
        } == true
        delay(60)
        dispatchImmediateScreenFrame()
        TaskActionResult(
            success = sent,
            message = if (sent) "Submitted active input box cleanly." else "No Send/Submit button found for the active field.",
            verified = sent,
            submitted = sent
        )
    }

    suspend fun handleContextualTextEdit(
        command: String,
        targetRect: Rect? = null
    ): TaskActionResult = withContext(Dispatchers.IO) {
        val service = JarvisAccessibilityService.instance
            ?: return@withContext TaskActionResult(
                success = false,
                message = "টেক্সট এডিট করার জন্য অ্যাক্সেসিবিলিটি সার্ভিস চালু করুন।",
                verified = false
            )

        val snapshot = service.readFocusedInputSnapshot(targetRect = targetRect)
            ?: return@withContext TaskActionResult(
                success = false,
                message = "কোনো সক্রিয় ইনপুট ফিল্ড পাওয়া যায়নি যেখানে লেখা পরিবর্তন করা যাবে।",
                verified = false
            )

        when (val plan = com.jarvis.assistant.automation.intelligence.ContextualTextEditor.planEdit(
            currentText = snapshot.text,
            command = command,
            selectionStart = snapshot.selectionStart,
            selectionEnd = snapshot.selectionEnd
        )) {
            is com.jarvis.assistant.automation.intelligence.EditPlanOutcome.Ambiguous -> {
                return@withContext TaskActionResult(
                    success = false,
                    message = plan.clarificationQuestion,
                    requiresUserConfirmation = true,
                    verified = false
                )
            }
            is com.jarvis.assistant.automation.intelligence.EditPlanOutcome.Failed -> {
                return@withContext TaskActionResult(
                    success = false,
                    message = plan.reasonBn,
                    verified = false
                )
            }
            is com.jarvis.assistant.automation.intelligence.EditPlanOutcome.Ready -> {
                val (normX, normY) = rectToNorm(service, snapshot.bounds)
                com.jarvis.assistant.ui.agent.TaskProgressOverlay.beginAutomationPassThroughAwait(normX, normY)
                val applied = try {
                    SerializedActionExecutor.execute(
                        "contextual-edit",
                        timeoutMs = 6_000L,
                        expectedGeneration = AgentTaskEngine.current()?.actionGeneration
                    ) {
                        service.applySurgicalEdit(
                            newFullText = plan.updatedText,
                            targetRect = snapshot.bounds
                        )
                    } == true
                } finally {
                    com.jarvis.assistant.ui.agent.TaskProgressOverlay.endAutomationPassThrough()
                }
                delay(65L)
                var verification = com.jarvis.assistant.automation.agent.ActionVerifier.verifyEditText(
                    service = service,
                    targetRect = snapshot.bounds,
                    expectedFullText = plan.updatedText,
                    expectedPreservedContext = plan.preservedSnippets,
                    removedSnippet = plan.removedSnippet
                )
                if (!verification.isVerified && snapshot.bounds.width() > 0 && snapshot.bounds.height() > 0) {
                    SerializedActionExecutor.execute("contextual-edit-retry", timeoutMs = 6_000L) {
                        service.clickAt(snapshot.bounds.exactCenterX(), snapshot.bounds.exactCenterY())
                        Thread.sleep(60)
                        service.applySurgicalEdit(plan.updatedText, snapshot.bounds)
                    }
                    delay(65L)
                    verification = com.jarvis.assistant.automation.agent.ActionVerifier.verifyEditText(
                        service = service,
                        targetRect = snapshot.bounds,
                        expectedFullText = plan.updatedText,
                        expectedPreservedContext = plan.preservedSnippets,
                        removedSnippet = plan.removedSnippet
                    )
                }

                val rootAfter = service.getAppRootNode() ?: service.getActiveRootNode()
                val elementsAfter = if (rootAfter != null) groundingEngine.scanScreen(rootAfter) else emptyList()
                val summary = groundingEngine.formatElementsSummary(elementsAfter, rootAfter)
                dispatchImmediateScreenFrame()

                val finalOk = applied && verification.isVerified
                AgentTaskEngine.recordAction("contextual_edit", if (finalOk) plan.summaryBn else verification.reason, finalOk)
                return@withContext TaskActionResult(
                    success = finalOk,
                    message = if (finalOk) plan.summaryBn else "পরিবর্তনটি ইনপুট ফিল্ডে যাচাই করা যায়নি: ${verification.reason}",
                    currentStateSummary = summary,
                    verified = finalOk
                )
            }
        }
    }

    suspend fun handleLiveDictationClear(): TaskActionResult = withContext(Dispatchers.IO) {
        val service = JarvisAccessibilityService.instance
            ?: return@withContext TaskActionResult(false, "Accessibility Service is not running.")
        val cleared = SerializedActionExecutor.execute("dictation:clear", timeoutMs = 3_500L) {
            service.clearFocusedInputText()
        } == true
        delay(50)
        dispatchImmediateScreenFrame()
        TaskActionResult(
            success = cleared,
            message = if (cleared) "Cleared active text box." else "Could not find an editable field to clear.",
            verified = cleared
        )
    }

    private fun verifyTextInTree(service: JarvisAccessibilityService, snippet: String): Boolean {
        val root = service.getAppRootNode() ?: service.getActiveRootNode()
        if (root != null && verifyTextInNode(root, snippet)) return true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            for (window in service.windows) {
                val wRoot = window.root ?: continue
                if (verifyTextInNode(wRoot, snippet)) return true
            }
        }
        return false
    }

    private fun verifyTextInNode(node: AccessibilityNodeInfo, snippet: String): Boolean {
        val text = node.text?.toString()?.lowercase() ?: ""
        val desc = node.contentDescription?.toString()?.lowercase() ?: ""
        if (text.contains(snippet) || desc.contains(snippet)) return true
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            if (verifyTextInNode(child, snippet)) return true
        }
        return false
    }

    /**
     * Performs a directional scroll with loop guard.
     */
    suspend fun handleScroll(direction: String, distance: String = "small"): TaskActionResult = withContext(Dispatchers.IO) {
        AgentTaskEngine.setState(AgentTaskEngine.State.OBSERVING)
        val service = JarvisAccessibilityService.instance
        if (service == null) {
            AccessibilityPromptCoordinator.requestEnableAccessibility(
                context = JarvisApp.instance.applicationContext,
                taskDescription = "স্ক্রিন স্ক্রল করা ($direction)",
                openSettingsDirectly = true
            )
            return@withContext TaskActionResult(
                false,
                "Accessibility Service not running. Opened Accessibility Settings — turn on JARVIS to resume automatically."
            )
        }

        consecutiveScrollCount++
        if (consecutiveScrollCount > 6) {
            resetScrollCount()
            val root = service.getActiveRootNode()
            val elements = groundingEngine.scanScreen(root)
            val (pkg, title) = groundingEngine.extractScreenContext(root, elements)
            return@withContext TaskActionResult(
                success = false,
                message = "Scrolled 6 times in a row without finding target. You are currently in app '$pkg' on screen '$title'. Stopping scroll loop; try opening or navigating to another section.",
                currentStateSummary = groundingEngine.formatElementsSummary(elements, root),
                verified = false
            )
        }

        AgentTaskEngine.setState(AgentTaskEngine.State.ACTING)
        val preSignature = com.jarvis.assistant.automation.agent.ScreenSignatureCalculator.computeSignature(service.getActiveRootNode())
        val preScrollPixelSig = screenCaptureManager.computeRawFrameSignature()
        val success = mutateUi("scroll:$direction") { service.performSmartScroll(direction, distance) }
        AgentTaskEngine.current()?.scrollCount = (AgentTaskEngine.current()?.scrollCount ?: 0) + 1
        dispatchImmediateScreenFrame()
        val uiWait = waitForUiState(preSignature, expectedPackage = service.getActiveRootNode()?.packageName?.toString(), timeoutMs = 2_600L)
        val rootAfter = uiWait.root ?: service.getActiveRootNode()
        val postSignature = uiWait.signature ?: com.jarvis.assistant.automation.agent.ScreenSignatureCalculator.computeSignature(rootAfter)
        val postScrollPixelSig = screenCaptureManager.computeRawFrameSignature()
        val scrollPixelChanged = preScrollPixelSig != 0L && postScrollPixelSig != 0L && postScrollPixelSig != preScrollPixelSig
        val scrollStateChanged = !postSignature.isEquivalentTo(preSignature) || scrollPixelChanged
        if (!scrollStateChanged) {
            consecutiveNoOpScrollCount++
            AgentTaskEngine.current()?.noProgressCount = (AgentTaskEngine.current()?.noProgressCount ?: 0) + 1
        } else {
            consecutiveNoOpScrollCount = 0
            AgentTaskEngine.current()?.noProgressCount = 0
        }
        recordObservation(service)
        AgentTaskEngine.recordAction("scroll:$direction", if (success) "scroll dispatched" else "scroll not dispatched", success && scrollStateChanged)
        AgentTaskEngine.setState(AgentTaskEngine.State.CONTINUING)
        com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logUiNav(
            action = "scroll_$direction",
            target = distance,
            packageName = rootAfter?.packageName?.toString().orEmpty(),
            verified = success && scrollStateChanged,
            detail = "scroll #$consecutiveScrollCount, noOp=$consecutiveNoOpScrollCount, stateChanged=$scrollStateChanged"
        )
        val elementsAfter = groundingEngine.scanScreen(rootAfter)
        if (consecutiveNoOpScrollCount >= 2) {
            resetScrollCount()
            val (pkg, title) = groundingEngine.extractScreenContext(rootAfter, elementsAfter)
            return@withContext TaskActionResult(
                success = false,
                message = "Screen did not change across 2 consecutive scroll attempts in direction '$direction' (app '$pkg', screen '$title'). Stopping scroll loop.",
                currentStateSummary = groundingEngine.formatElementsSummary(elementsAfter, rootAfter),
                verified = false
            )
        }
        val dynamicElements = elementsAfter.filter { it.bounds.top > 350 }
        val currentSignature = if (dynamicElements.isNotEmpty()) {
            dynamicElements.takeLast(6).joinToString("|") { "${it.id}:${it.primaryLabel}@${it.bounds.top}" }
        } else {
            elementsAfter.takeLast(6).joinToString("|") { "${it.id}:${it.primaryLabel}@${it.bounds.top}" }
        }

        if (currentSignature.isNotBlank() && currentSignature == lastScreenSignature && !scrollPixelChanged) {
            duplicateSignatureCount++
            if (duplicateSignatureCount >= 2) {
                resetScrollCount()
                val (pkg, title) = groundingEngine.extractScreenContext(rootAfter, elementsAfter)
                return@withContext TaskActionResult(
                    success = false,
                    message = "Reached end of screen in direction '$direction'. Cannot scroll further in this view. Current screen: '$title' in app '$pkg'. If looking for a photo/document, try opening another folder like 'WhatsApp Images', 'Screenshots', or 'Downloads'.",
                    currentStateSummary = groundingEngine.formatElementsSummary(elementsAfter, rootAfter)
                )
            }
        } else {
            duplicateSignatureCount = 0
        }
        lastScreenSignature = currentSignature

        return@withContext TaskActionResult(
            success = success && (uiWait.ready || scrollPixelChanged),
            message = "Scrolled screen $direction (scroll #$consecutiveScrollCount, distance: $distance).",
            currentStateSummary = groundingEngine.formatElementsSummary(elementsAfter, rootAfter),
            verified = success && scrollStateChanged
        )
    }

    /**
     * Dispatches system navigation keys (back, home, recents).
     */
    suspend fun handleKey(key: String): TaskActionResult = withContext(Dispatchers.IO) {
        resetScrollCount()
        val service = JarvisAccessibilityService.instance
        if (service == null) {
            AccessibilityPromptCoordinator.requestEnableAccessibility(
                context = JarvisApp.instance.applicationContext,
                taskDescription = "সিস্টেম নেভিগেশন কী ($key)",
                openSettingsDirectly = true
            )
            return@withContext TaskActionResult(
                false,
                "Accessibility Service not running. Opened Accessibility Settings — turn on JARVIS to resume automatically."
            )
        }

        val preSig = com.jarvis.assistant.automation.agent.ScreenSignatureCalculator.computeSignature(service.getActiveRootNode())
        val success = mutateUi("navigation:$key") { service.performSystemGesture(key) }
        waitForUiState(preSig, timeoutMs = 600L)
        dispatchImmediateScreenFrame()
        com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logUiNav(
            action = "press_key_$key",
            target = key,
            packageName = service.getActiveRootNode()?.packageName?.toString().orEmpty(),
            verified = success,
            detail = "Pressed system key '$key'"
        )
        return@withContext TaskActionResult(
            success = success,
            message = "Pressed system key '$key'.",
            currentStateSummary = captureCurrentStateSummary(service),
            verified = success
        )
    }

    /**
     * Intelligent Multi-Touch Executor:
     * Mode 1 (`targets`): Inspects Accessibility tree, grounds list/row/permission/toggle targets
     * with zero blind guessing, chooses safe simultaneous/staggered/verified-sequential execution,
     * and returns per-item verification.
     * Mode 2 (`fingers`): Dispatches up to 10 simultaneous/timed normalized (0..1000) strokes
     * for gaming controls, virtual joysticks, sliders, and multi-finger combos.
     */
    suspend fun handleMultiTouch(
        targetsJson: JSONArray? = null,
        fingersJson: JSONArray? = null,
        mode: String = "auto",
        taskGoal: String = ""
    ): TaskActionResult = withContext(Dispatchers.IO) {
        if (taskGoal.isNotBlank()) AgentTaskEngine.begin(taskGoal)
        val service = JarvisAccessibilityService.instance
        if (service == null) {
            AccessibilityPromptCoordinator.requestEnableAccessibility(
                context = JarvisApp.instance.applicationContext,
                taskDescription = taskGoal.ifBlank { "মাল্টি-টাচ অটোমেশন" },
                openSettingsDirectly = true
            )
            return@withContext TaskActionResult(
                false,
                "Accessibility Service is not running. Opened Accessibility Settings — turn on JARVIS to resume automatically.",
                verified = false
            )
        }

        val (realW, realH) = service.getRealScreenDimensions()
        val screenW = realW.coerceAtLeast(1080)
        val screenH = realH.coerceAtLeast(1920)

        // Branch 1: Semantic multi-item / permission / toggle batch
        if (targetsJson != null && targetsJson.length() > 0) {
            val batchRequests = mutableListOf<IntelligentMultiTouchEngine.SemanticBatchTarget>()
            for (i in 0 until targetsJson.length()) {
                val obj = targetsJson.optJSONObject(i) ?: continue
                val tName = obj.optString("target_name", obj.optString("target", "")).trim()
                if (tName.isBlank()) continue
                val act = obj.optString("action_button", obj.optString("action", "")).trim().ifBlank { null }
                val toggle = obj.optBoolean("is_toggle", act?.equals("toggle", true) == true)
                val elId = if (obj.has("element_id")) obj.optInt("element_id") else null
                batchRequests += IntelligentMultiTouchEngine.SemanticBatchTarget(
                    targetName = tName,
                    actionButton = act,
                    isToggle = toggle,
                    elementId = elId
                )
            }
            if (batchRequests.isEmpty()) {
                return@withContext TaskActionResult(false, "No valid semantic targets provided for multi_touch_gesture.", captureCurrentStateSummary(service), verified = false)
            }

            // Guard sensitive targets across entire batch before touching anything
            for (req in batchRequests) {
                if (isSensitiveTarget(req.targetName, req.actionButton)) {
                    return@withContext TaskActionResult(
                        success = false,
                        message = "Sensitive action detected ('${req.targetName}'). Ask user confirmation before proceeding.",
                        currentStateSummary = captureCurrentStateSummary(service),
                        requiresUserConfirmation = true,
                        verified = false
                    )
                }
            }

            val rootBefore = service.getActiveRootNode()
            val elementsBefore = groundingEngine.scanScreen(rootBefore)
            val preSig = com.jarvis.assistant.automation.agent.ScreenSignatureCalculator.computeSignature(rootBefore)
            val plan = IntelligentMultiTouchEngine.planSemanticActions(
                elements = elementsBefore,
                requests = batchRequests,
                screenWidth = screenW,
                screenHeight = screenH,
                groundingEngine = groundingEngine
            )

            if (plan.resolved.isEmpty()) {
                return@withContext TaskActionResult(
                    success = false,
                    message = "Could not ground any requested items safely in current Accessibility UI. Inspect screen and use exact visible labels.",
                    currentStateSummary = groundingEngine.formatElementsSummary(elementsBefore, rootBefore),
                    verified = false
                )
            }

            val effectiveStrategy = when (mode.lowercase(Locale.ROOT)) {
                "simultaneous" -> if (plan.recommendedStrategy == IntelligentMultiTouchEngine.ExecutionStrategy.VERIFIED_SEQUENTIAL) {
                    IntelligentMultiTouchEngine.ExecutionStrategy.VERIFIED_SEQUENTIAL
                } else IntelligentMultiTouchEngine.ExecutionStrategy.SIMULTANEOUS
                "staggered" -> IntelligentMultiTouchEngine.ExecutionStrategy.STAGGERED_GESTURE
                "sequential" -> IntelligentMultiTouchEngine.ExecutionStrategy.VERIFIED_SEQUENTIAL
                else -> plan.recommendedStrategy
            }

            AgentTaskEngine.setState(AgentTaskEngine.State.ACTING)
            val details = mutableListOf<String>()
            var executedCount = 0
            var verifiedCount = 0

            if (effectiveStrategy == IntelligentMultiTouchEngine.ExecutionStrategy.VERIFIED_SEQUENTIAL) {
                // Re-resolve remaining targets after each tap so shifting lists / permission popups NEVER get mis-clicked!
                for (req in batchRequests) {
                    if (AgentTaskEngine.isCancelled()) break
                    val freshRoot = service.getActiveRootNode()
                    val freshElements = groundingEngine.scanScreen(freshRoot)
                    val stepPreSig = com.jarvis.assistant.automation.agent.ScreenSignatureCalculator.computeSignature(freshRoot)
                    val subPlan = IntelligentMultiTouchEngine.planSemanticActions(
                        elements = freshElements,
                        requests = listOf(req),
                        screenWidth = screenW,
                        screenHeight = screenH,
                        groundingEngine = groundingEngine
                    )
                    val item = subPlan.resolved.firstOrNull()
                    if (item == null) {
                        details += "SKIP '${req.targetName}' (${req.actionButton ?: "tap"}): not visible"
                        continue
                    }
                    val initialChecked = item.resolvedElement.isChecked
                    val (ix, iy) = rectToNorm(service, item.resolvedElement.bounds)
                    val ok = mutateUi("multitouch-seq:${item.pixelStroke.label}", ix, iy) {
                        service.performClickAtRectAwait(item.resolvedElement.bounds)
                    }
                    if (ok) {
                        executedCount++
                        val check = com.jarvis.assistant.automation.agent.ActionVerifier.verifyClick(stepPreSig, service, waitMs = 260L)
                        val afterEls = groundingEngine.scanScreen(service.getActiveRootNode())
                        val toggled = item.resolvedElement.isSwitchOrToggle() &&
                            afterEls.firstOrNull { it.bounds == item.resolvedElement.bounds }?.isChecked != initialChecked
                        val isVerified = check.isVerified || toggled
                        if (isVerified) verifiedCount++
                        details += "${if (isVerified) "VERIFIED" else "TAPPED"} '${item.pixelStroke.label}'"
                    } else {
                        details += "FAILED '${item.pixelStroke.label}'"
                    }
                    delay(65L)
                }
            } else {
                val strokes = if (effectiveStrategy == IntelligentMultiTouchEngine.ExecutionStrategy.SIMULTANEOUS) {
                    plan.resolved.map { it.pixelStroke }
                } else {
                    IntelligentMultiTouchEngine.assignStaggeredDelays(plan.resolved.map { it.pixelStroke }, staggerGapMs = 75L)
                }
                val (bx, by) = rectToNorm(service, plan.resolved.firstOrNull()?.resolvedElement?.bounds)
                val ok = mutateUi("multitouch-batch:${strokes.size}", bx, by) {
                    service.executeMultiTouchStrokes(strokes)
                }
                if (ok) {
                    executedCount = strokes.size
                    val check = com.jarvis.assistant.automation.agent.ActionVerifier.verifyClick(preSig, service, waitMs = 420L)
                    val afterEls = groundingEngine.scanScreen(service.getActiveRootNode())
                    for (item in plan.resolved) {
                        val changedToggle = item.resolvedElement.isSwitchOrToggle() &&
                            afterEls.firstOrNull { it.bounds == item.resolvedElement.bounds }?.isChecked != item.resolvedElement.isChecked
                        val itemVerified = changedToggle || check.isVerified
                        if (itemVerified) verifiedCount++
                        details += "${if (itemVerified) "VERIFIED" else "TAPPED"} '${item.pixelStroke.label}'"
                    }
                }
                for (missing in plan.unresolved) {
                    details += "UNRESOLVED '${missing.targetName}'"
                }
            }

            dispatchImmediateScreenFrame()
            val afterRoot = service.getActiveRootNode()
            val afterElements = groundingEngine.scanScreen(afterRoot)
            val summary = groundingEngine.formatElementsSummary(afterElements, afterRoot)
            recordObservation(service, summary)
            val anyVerified = verifiedCount > 0
            AgentTaskEngine.recordAction("multi_touch_semantic", "Executed $executedCount/${batchRequests.size}, verified=$verifiedCount", anyVerified)
            AgentTaskEngine.setState(if (anyVerified || executedCount > 0) AgentTaskEngine.State.CONTINUING else AgentTaskEngine.State.RECOVERING)
            return@withContext TaskActionResult(
                success = executedCount > 0,
                message = "Multi-touch (${effectiveStrategy.name}): executed $executedCount/${batchRequests.size}, verified $verifiedCount [${details.joinToString("; ")}]",
                currentStateSummary = summary,
                verified = anyVerified
            )
        }

        // Branch 2: Multi-finger simultaneous coordinate / gaming gesture (up to 10 fingers)
        if (fingersJson != null && fingersJson.length() > 0) {
            val specs = mutableListOf<IntelligentMultiTouchEngine.FingerStrokeSpec>()
            for (i in 0 until fingersJson.length()) {
                val obj = fingersJson.optJSONObject(i) ?: continue
                specs += IntelligentMultiTouchEngine.FingerStrokeSpec(
                    startX = obj.optInt("start_x", obj.optInt("x", 500)),
                    startY = obj.optInt("start_y", obj.optInt("y", 500)),
                    endX = if (obj.has("end_x")) obj.optInt("end_x") else null,
                    endY = if (obj.has("end_y")) obj.optInt("end_y") else null,
                    durationMs = obj.optLong("duration_ms", 100L),
                    startDelayMs = obj.optLong("start_delay_ms", 0L),
                    label = obj.optString("label", "finger_${i + 1}")
                )
            }
            val rawStrokes = IntelligentMultiTouchEngine.buildNormalizedStrokes(
                strokes = specs,
                screenWidth = screenW,
                screenHeight = screenH
            )
            if (rawStrokes.isEmpty()) {
                return@withContext TaskActionResult(false, "No valid finger coordinates provided for multi_touch_gesture.", captureCurrentStateSummary(service), verified = false)
            }
            val finalStrokes = if (mode.equals("staggered", true)) {
                IntelligentMultiTouchEngine.assignStaggeredDelays(rawStrokes)
            } else {
                rawStrokes
            }
            val preSig = com.jarvis.assistant.automation.agent.ScreenSignatureCalculator.computeSignature(service.getActiveRootNode())
            AgentTaskEngine.setState(AgentTaskEngine.State.ACTING)
            val firstSpec = specs.firstOrNull()
            val dispatched = mutateUi("multitouch-fingers:${finalStrokes.size}", firstSpec?.startX, firstSpec?.startY) {
                service.executeMultiTouchStrokes(finalStrokes)
            }
            val check = if (dispatched) com.jarvis.assistant.automation.agent.ActionVerifier.verifyClick(preSig, service, waitMs = 280L) else null
            dispatchImmediateScreenFrame()
            val afterSummary = captureCurrentStateSummary(service)
            recordObservation(service, afterSummary)
            val verified = dispatched && (check?.isVerified == true)
            AgentTaskEngine.recordAction("multi_touch_fingers", "Dispatched ${finalStrokes.size} finger strokes (ok=$dispatched)", dispatched)
            AgentTaskEngine.setState(if (dispatched) AgentTaskEngine.State.CONTINUING else AgentTaskEngine.State.RECOVERING)
            return@withContext TaskActionResult(
                success = dispatched,
                message = if (dispatched) "Executed ${finalStrokes.size}-finger multi-touch gesture cleanly." else "Multi-touch gesture was cancelled or failed.",
                currentStateSummary = afterSummary,
                verified = verified || dispatched
            )
        }

        return@withContext TaskActionResult(
            success = false,
            message = "Provide either 'targets' (UI list/permission items) or 'fingers' (0-1000 multi-finger strokes) to multi_touch_gesture.",
            currentStateSummary = captureCurrentStateSummary(service),
            verified = false
        )
    }

    /**
     * Inspects the current screen state in real time and returns a detailed summary
     * of the active foreground app, screen title, and visible content/elements.
     */
    suspend fun inspectScreen(
        waitForContent: Boolean = false,
        cleanForReading: Boolean = false
    ): String = withContext(Dispatchers.IO) {
        val service = JarvisAccessibilityService.instance
        val isSharing = screenCaptureManager.isSharing.value
        if (service == null) {
            if (isSharing) {
                dispatchImmediateScreenFrame(cleanForReading = true)
                return@withContext "[Screen Share is ACTIVE — fresh high-clarity visual frame just streamed. " +
                    "Accessibility is OFF, which is NOT needed for reading text, explaining lines, or teaching from the screen. " +
                    "Inspect the shared screen image directly and answer in clear natural reading/teaching style.]"
            }
            return@withContext "Screen context unavailable: Neither Screen Share nor Accessibility Service is active."
        }
        if (isSharing) {
            dispatchImmediateScreenFrame(cleanForReading = cleanForReading)
        }
        var root = service.getActiveRootNode()
        var elements = if (root != null) groundingEngine.scanScreen(root) else emptyList()

        if (waitForContent && elements.none { it.text.isNotBlank() || it.contentDescription.isNotBlank() }) {
            val maxAttempts = if (isSharing) 1 else 4
            val stepDelayMs = if (isSharing) 80L else 250L
            var attempts = 0
            while (attempts < maxAttempts && elements.none { it.text.isNotBlank() || it.contentDescription.isNotBlank() }) {
                delay(stepDelayMs)
                root = service.getActiveRootNode()
                elements = if (root != null) groundingEngine.scanScreen(root) else emptyList()
                attempts++
            }
        }

        if (root == null && elements.isEmpty()) {
            if (isSharing) {
                return@withContext "[Screen Share is ACTIVE — fresh visual frame sent while accessibility tree was empty.]"
            }
            return@withContext "Screen context unavailable: Screen is blank or inaccessible."
        }

        if (!isSharing) {
            dispatchImmediateScreenFrame(cleanForReading = cleanForReading)
        }
        val recentOtp = JarvisAccessibilityService.getRecentOtp()
        val otpNotice = if (recentOtp != null) "\n[SYSTEM NOTICE: Detected incoming SMS/Notification OTP: '$recentOtp' (available for auto-entry)]" else ""
        val screenSource = if (screenCaptureManager.hasRecentFrame() || isSharing) {
            "[Screen share active: fresh visual frame streamed.]\n"
        } else {
            val flowDetected = groundingEngine.isGoogleFlowSurface(elements)
            if (flowDetected) {
                "[Google Flow detected. Current labeled controls can be used from accessibility. Screen coordinates require a fresh Screen Share frame; if the requested control has no accessible label, explain that limitation once.]\n"
            } else {
                "[Current accessibility labels are available. Use a unique labeled target for actions; image-only and unlabeled controls are unavailable.]\n"
            }
        }
        val rawElementsText = groundingEngine.formatElementsSummary(elements, root)
        val cleanedElementsText = com.jarvis.assistant.teaching.StudyModePolicy.cleanBrokenScreenRubySpacing(rawElementsText)
        val kanjiNote = if (com.jarvis.assistant.teaching.StudyModePolicy.hasMissingKanjiOrTrailingFurigana(cleanedElementsText)) {
            "[STUDY KANJI RECONSTRUCTION: Screen text has missing Kanji or scattered trailing furigana — reconstruct the complete grammatical sentence FIRST from trailing furigana/context and speak that full sentence; NEVER read broken text verbatim!]\n"
        } else {
            ""
        }
        val summary = screenSource + kanjiNote + cleanedElementsText + otpNotice
        Log.i(TAG, "Screen inspection generated:\n$summary")
        return@withContext summary
    }

    private fun captureCurrentStateSummary(service: JarvisAccessibilityService): String {
        val root = service.getActiveRootNode() ?: return "Screen empty or not accessible."
        val elements = groundingEngine.scanScreen(root)
        val recentOtp = JarvisAccessibilityService.getRecentOtp()
        val otpNotice = if (recentOtp != null) "\n[SYSTEM NOTICE: Detected incoming SMS/Notification OTP: '$recentOtp' (available for auto-entry)]" else ""
        return groundingEngine.formatElementsSummary(elements, root) + otpNotice
    }

    private fun isTogglePhrase(phrase: String): Boolean {
        val lower = phrase.lowercase(Locale.ROOT)
        return lower.contains("switch") || lower.contains("toggle") ||
                lower.contains("enable") || lower.contains("disable") ||
                lower.contains("turn on") || lower.contains("turn off")
    }

    private fun isSensitiveTarget(target: String, desc: String?): Boolean {
        val combined = "$target ${desc ?: ""}".lowercase(Locale.ROOT)
        return combined.contains("pay") || combined.contains("payment") ||
                combined.contains("delete all") || combined.contains("factory reset") ||
                combined.contains("format") || combined.contains("purchase") ||
                combined.contains("transfer money") || combined.contains("send money")
    }

    private fun isClearSearchButton(target: String, desc: String?): Boolean {
        val combined = "$target ${desc ?: ""}".lowercase(Locale.ROOT)
        return combined.contains("clear search") || combined.contains("clear query") ||
                combined.contains("clear text") || combined.contains("clear input")
    }

    private fun isBrowserSearchScreen(service: JarvisAccessibilityService): Boolean {
        val root = service.getAppRootNode() ?: service.getActiveRootNode() ?: return false
        val pkg = root.packageName?.toString() ?: ""
        if (!pkg.contains("chrome", ignoreCase = true) && !pkg.contains("browser", ignoreCase = true)) {
            return false
        }
        val elements = groundingEngine.scanScreen(root)
        return groundingEngine.isGoogleSearchResults(elements)
    }

    private fun isBrowserOverflowMenu(target: UiElementInfo?): Boolean {
        if (target == null) return false
        val text = target.primaryLabel.lowercase(Locale.ROOT)
        val vid = target.viewId.lowercase(Locale.ROOT)
        val desc = target.contentDescription.lowercase(Locale.ROOT)
        return desc.contains("more options") ||
               desc.contains("customize and control") ||
               text.contains("more options") ||
               vid.contains("menu_button") ||
               vid.contains("more_menu") ||
               vid.contains("overflow")
    }

    internal fun isGoogleAiStudioContext(
        browserPackage: Boolean,
        isExplicitBrowserUrlTarget: Boolean,
        requestedInputLower: String,
        visibleUiTextLower: String,
        elements: List<UiElementInfo>
    ): Boolean {
        if (!browserPackage || isExplicitBrowserUrlTarget) return false
        if (requestedInputLower.contains("search")) return false
        if (!visibleUiTextLower.contains("aistudio.google") && !visibleUiTextLower.contains("google ai studio")) {
            return false
        }
        return elements.none {
            it.viewId.contains("url_bar", ignoreCase = true) &&
                !it.primaryLabel.contains("aistudio", ignoreCase = true)
        }
    }

    internal fun isPlaybackOrVoiceControl(
        targetLabel: String,
        targetName: String,
        description: String?,
        packageName: String
    ): Boolean {
        val combined = "$targetLabel $targetName ${description.orEmpty()}".lowercase(Locale.ROOT)
        if (combined.contains("play voice") ||
            combined.contains("voice message") ||
            combined.contains("voice clip") ||
            combined.contains("click to play") ||
            combined.contains("play or pause") ||
            combined.contains("audio clip") ||
            combined.contains("audio message") ||
            combined.contains("voice note")
        ) {
            return true
        }
        val isMessagingOrAudio = packageName.contains("orca", true) ||
            packageName.contains("whatsapp", true) ||
            packageName.contains("telegram", true) ||
            packageName.contains("spotify", true) ||
            packageName.contains("music", true)
        return isMessagingOrAudio && (combined.contains("play/pause") || combined == "play" || combined == "listen")
    }

    internal fun isHeaderProfileTapGuardTriggered(
        targetName: String,
        targetLabel: String,
        targetTop: Int,
        screenHeight: Int,
        hasActiveComposer: Boolean,
        taskGoal: String
    ): Boolean {
        if (!hasActiveComposer || screenHeight <= 0) return false
        val headerLimit = (screenHeight * 0.16f).toInt()
        if (targetTop > headerLimit) return false
        val goalLower = taskGoal.lowercase(Locale.ROOT)
        if (listOf("profile", "info", "details", "প্রোফাইল", "তথ্য", "ডিটেইলস").any { goalLower.contains(it) }) {
            return false
        }
        val combined = "$targetName $targetLabel".lowercase(Locale.ROOT).trim()
        val nonProfileHeaderActions = listOf(
            "back", "go back", "navigate up", "call", "video", "audio",
            "search", "info", "profile", "details", "menu", "more"
        )
        return nonProfileHeaderActions.none { combined.contains(it) }
    }
}
