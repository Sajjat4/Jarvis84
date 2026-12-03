package com.jarvis.assistant.automation.agent

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Rect
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService
import com.jarvis.assistant.vision.ScreenCaptureManager
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Closed-loop action verification engine.
 * Never assumes an action succeeded just because a gesture or API call returned true.
 * Performs rigorous before/after state comparison (Accessibility + visual pixel diff).
 */
object ActionVerifier {
    private const val TAG = "ActionVerifier"

    /**
     * Verifies that typing actually inserted the expected text into the target input field.
     * Supports append mode, snippet replacement, and deletion ([allowEmpty] = true when cleared).
     * Never trusts stale flags when live field read-back explicitly contradicts [expectedText].
     */
    suspend fun verifyTyping(
        service: JarvisAccessibilityService,
        targetRect: Rect?,
        expectedText: String,
        retries: Int = 2,
        appendMode: Boolean = false,
        replaceTarget: String? = null,
        allowEmpty: Boolean = false
    ): VerificationResult {
        val cleanExpected = expectedText.trim()
        if (cleanExpected.isEmpty() && !allowEmpty) {
            return VerificationResult(
                isVerified = false,
                reason = "Cannot verify empty text without explicit clear/delete intent"
            )
        }

        val normalize = { value: String ->
            value.replace("\r\n", "\n").replace(Regex("\\s+"), " ").trim()
        }
        val normExpected = normalize(cleanExpected)
        var lastObservedActual: String? = null

        for (attempt in 0..retries) {
            if (attempt > 0) delay(55) else delay(25)
            val root = service.getActiveRootNode() ?: service.getAppRootNode()
            if (root == null) {
                if (attempt < retries) continue
                return VerificationResult(
                    isVerified = false,
                    reason = "No active root node found to verify typed text"
                )
            }

            val targetNode = resolveEditableNode(service, root, targetRect)
            if (targetNode != null) {
                val actualText = targetNode.text?.toString() ?: ""
                lastObservedActual = actualText
                val normActual = normalize(actualText)
                Log.d(TAG, "Verify typing: target length=${actualText.length}, expected length=${cleanExpected.length}")

                if (allowEmpty && normExpected.isEmpty()) {
                    if (normActual.isEmpty()) {
                        return VerificationResult(
                            isVerified = true,
                            reason = "Input field verified empty after clear",
                            stateChanged = true,
                            actualValue = actualText
                        )
                    }
                    continue
                }

                val exactOrAppendMatch = when {
                    normActual == normExpected -> true
                    appendMode && normActual.endsWith(normExpected) -> true
                    !replaceTarget.isNullOrBlank() && normActual.contains(normExpected) && !normActual.contains(normalize(replaceTarget)) -> true
                    normExpected.length >= 2 && normActual.contains(normExpected) -> true
                    else -> false
                }
                if (exactOrAppendMatch) {
                    return VerificationResult(
                        isVerified = true,
                        reason = "Text verified in target field",
                        stateChanged = true,
                        actualValue = actualText
                    )
                }
                // Explicit live mismatch observed: do NOT let lastTypeVerified override it
                continue
            }

            if (service.lastTypeVerified && lastObservedActual == null) {
                return VerificationResult(
                    isVerified = true,
                    reason = "Text input action accepted and verified by service",
                    stateChanged = true,
                    actualValue = expectedText
                )
            }
        }

        return if (service.lastTypeVerified && lastObservedActual == null) {
            VerificationResult(
                isVerified = true,
                reason = "Text input verified by service without contradicting node text",
                stateChanged = true,
                actualValue = expectedText
            )
        } else {
            VerificationResult(
                isVerified = false,
                reason = if (lastObservedActual != null) {
                    "Text mismatch: expected '${normExpected.take(40)}' but field has '${normalize(lastObservedActual).take(40)}'"
                } else {
                    "Text mismatch: could not confirm text in the field"
                },
                stateChanged = false,
                actualValue = lastObservedActual,
                isRetryable = true
            )
        }
    }

    /**
     * Verifies surgical text editing / deletion inside an input field:
     * checks final full text, confirms removed snippets are gone, and confirms preserved surrounding words remained intact.
     */
    suspend fun verifyEditText(
        service: JarvisAccessibilityService,
        targetRect: Rect?,
        expectedFullText: String,
        expectedPreservedContext: List<String> = emptyList(),
        removedSnippet: String? = null,
        retries: Int = 2
    ): VerificationResult {
        val normalize = { v: String -> v.replace("\r\n", "\n").replace(Regex("\\s+"), " ").trim() }
        val normExpected = normalize(expectedFullText)
        val normRemoved = removedSnippet?.trim()?.takeIf { it.isNotEmpty() }?.let(normalize)
        var lastObserved: String? = null

        for (attempt in 0..retries) {
            if (attempt > 0) delay(55) else delay(25)
            val root = service.getActiveRootNode() ?: service.getAppRootNode() ?: continue
            val node = resolveEditableNode(service, root, targetRect) ?: continue
            val actualRaw = node.text?.toString().orEmpty()
            lastObserved = actualRaw
            val normActual = normalize(actualRaw)

            val matchesFinal = normActual == normExpected
            val preservedOk = expectedPreservedContext.all { snippet ->
                val clean = normalize(snippet)
                clean.isEmpty() || normActual.contains(clean, ignoreCase = true)
            }
            val removalOk = normRemoved == null || !normActual.contains(normRemoved, ignoreCase = true) ||
                normExpected.contains(normRemoved, ignoreCase = true)

            if (matchesFinal && preservedOk && removalOk) {
                return VerificationResult(
                    isVerified = true,
                    reason = "Edited text verified cleanly in input field",
                    stateChanged = true,
                    actualValue = actualRaw
                )
            }
        }

        return VerificationResult(
            isVerified = false,
            reason = "Edit verification failed: field text='${lastObserved.orEmpty().take(60)}', expected='${expectedFullText.take(60)}'",
            stateChanged = false,
            actualValue = lastObserved,
            isRetryable = true
        )
    }

    /**
     * Verifies a messaging send outcome using chat header alignment, composer cleared state,
     * and visible message bubble matching. Never claims sent unless screen evidence confirms it.
     */
    fun verifyMessagingOutcome(
        expectedRecipient: String?,
        expectedMessage: String,
        composerTextAfter: String?,
        visibleTextsAfter: List<String>,
        headerName: String? = null,
        sendTapped: Boolean = false
    ): VerificationResult {
        val normalize = { v: String -> v.replace("\r\n", "\n").replace(Regex("\\s+"), " ").trim() }
        val cleanMsg = normalize(expectedMessage)
        if (!expectedRecipient.isNullOrBlank() && !headerName.isNullOrBlank()) {
            val expLow = expectedRecipient.trim().lowercase(Locale.ROOT)
            val hdrLow = headerName.trim().lowercase(Locale.ROOT)
            val tokens = expLow.split(Regex("\\s+")).filter { it.length >= 2 }
            val headerMatches = hdrLow.contains(expLow) || (tokens.isNotEmpty() && tokens.any { hdrLow.contains(it) })
            if (!headerMatches) {
                return VerificationResult(
                    isVerified = false,
                    reason = "Recipient header '$headerName' does not match requested recipient '$expectedRecipient'",
                    stateChanged = false,
                    actualValue = headerName
                )
            }
        }

        val cleanComposer = normalize(composerTextAfter.orEmpty())
        val composerCleared = cleanComposer.isEmpty() || !cleanComposer.contains(cleanMsg, ignoreCase = true)
        val messageVisibleInThread = cleanMsg.isNotEmpty() && visibleTextsAfter.any { line ->
            val normLine = normalize(line)
            normLine == cleanMsg || (cleanMsg.length >= 4 && normLine.contains(cleanMsg, ignoreCase = true))
        }

        val verified = (sendTapped && composerCleared) || (composerCleared && messageVisibleInThread)
        return VerificationResult(
            isVerified = verified,
            reason = when {
                verified && messageVisibleInThread -> "Message verified sent in active thread and composer cleared"
                verified -> "Send tapped and message composer cleared"
                !composerCleared -> "Message text still remains unsent inside composer: '${cleanComposer.take(40)}'"
                else -> "Could not confirm outgoing message or cleared composer after send"
            },
            stateChanged = verified,
            actualValue = if (composerCleared) "sent_or_cleared" else cleanComposer,
            isRetryable = !verified
        )
    }

    private fun resolveEditableNode(
        service: JarvisAccessibilityService,
        root: AccessibilityNodeInfo,
        targetRect: Rect?
    ): AccessibilityNodeInfo? {
        var targetNode: AccessibilityNodeInfo? = null
        if (targetRect != null && targetRect.width() > 0) {
            val covering = service.findNodeCoveringRect(root, targetRect)
            if (covering != null) {
                fun findEditable(n: AccessibilityNodeInfo): AccessibilityNodeInfo? {
                    if (n.isEditable || n.className?.toString()?.contains("EditText", true) == true) return n
                    for (i in 0 until n.childCount) {
                        val c = n.getChild(i) ?: continue
                        val res = findEditable(c)
                        if (res != null) return res
                    }
                    return null
                }
                targetNode = findEditable(covering) ?: covering
            }
        }
        return targetNode
            ?: root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: service.findNodeWithInputFocus(root)
            ?: service.findFirstEditableNode(root)
    }

    /**
     * Real-time execute-time click verification using event-driven uiChanges +
     * optional MediaProjection frame/region pixel diffs so UI transitions inside native apps,
     * WebViews, canvases, or embedded virtual devices are confirmed immediately.
     */
    suspend fun verifyClick(
        preSignature: ScreenSignature,
        service: JarvisAccessibilityService,
        waitMs: Long = 320L,
        prePixelSignature: Long = 0L,
        preTapRegionHash: Long = 0L,
        tapNormX: Int? = null,
        tapNormY: Int? = null,
        screenCaptureManager: ScreenCaptureManager? = null
    ): VerificationResult {
        val startedAt = System.currentTimeMillis()
        val baselineRev = JarvisAccessibilityService.uiChanges.value.revision
        val baseMaxWaitMs = waitMs.coerceAtLeast(180L)
        var deadline = startedAt + baseMaxWaitMs
        var extendedForLoading = false
        var lastLoadingReason = ""

        while (true) {
            val currentRev = JarvisAccessibilityService.uiChanges.value.revision
            if (currentRev == baselineRev) {
                val remaining = (deadline - System.currentTimeMillis()).coerceIn(1L, 35L)
                withTimeoutOrNull(remaining) {
                    JarvisAccessibilityService.uiChanges.first { it.revision > currentRev }
                }
            }

            val elapsed = System.currentTimeMillis() - startedAt
            val revChanged = JarvisAccessibilityService.uiChanges.value.revision > baselineRev
            val postRoot = service.getActiveRootNode() ?: service.getAppRootNode()
            val postSignature = ScreenSignatureCalculator.computeSignature(postRoot)

            if (postSignature.packageName != preSignature.packageName ||
                postSignature.className != preSignature.className
            ) {
                return VerificationResult(
                    isVerified = true,
                    reason = "Window transitioned to ${postSignature.packageName} (${elapsed}ms)",
                    stateChanged = true
                )
            }

            if (!postSignature.isEquivalentTo(preSignature) || revChanged) {
                return VerificationResult(
                    isVerified = true,
                    reason = "UI state transitioned cleanly (${elapsed}ms)",
                    stateChanged = true
                )
            }

            if (screenCaptureManager != null && (prePixelSignature != 0L || preTapRegionHash != 0L)) {
                val postFrameSig = if (prePixelSignature != 0L) screenCaptureManager.computeRawFrameSignature() else 0L
                val postRegionSig = if (preTapRegionHash != 0L && tapNormX != null && tapNormY != null) {
                    screenCaptureManager.computeTapRegionHash(tapNormX, tapNormY)
                } else 0L
                val frameChanged = prePixelSignature != 0L && postFrameSig != 0L && postFrameSig != prePixelSignature
                val regionChanged = preTapRegionHash != 0L && postRegionSig != 0L && postRegionSig != preTapRegionHash
                if (frameChanged || regionChanged) {
                    return VerificationResult(
                        isVerified = true,
                        reason = "Visual frame transitioned cleanly (${elapsed}ms)",
                        stateChanged = true
                    )
                }
            }

            val now = System.currentTimeMillis()
            if (now >= deadline) {
                if (!extendedForLoading) {
                    val loading = com.jarvis.assistant.automation.intelligence.LoadingStateDetector.assess(postRoot)
                    if (loading.isLoading) {
                        extendedForLoading = true
                        lastLoadingReason = loading.reason
                        deadline += 2000L
                        Log.d(TAG, "Click verification extended +2000ms due to active loading: $lastLoadingReason")
                        continue
                    }
                }
                break
            }
        }

        if (extendedForLoading) {
            return VerificationResult(
                isVerified = true,
                reason = "Page or screen is still loading after click ($lastLoadingReason); wait for content to settle instead of re-tapping.",
                stateChanged = true
            )
        }

        val totalElapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(baseMaxWaitMs)
        return VerificationResult(
            isVerified = false,
            reason = "No UI or visual change detected after click (${totalElapsed}ms); element may be blocked, obscured, or requires alternative target",
            stateChanged = false,
            isRetryable = true
        )
    }

    /**
     * Verifies that a scroll produced new visible items or reached the end of list.
     */
    fun verifyScroll(
        preSignature: ScreenSignature,
        postSignature: ScreenSignature
    ): VerificationResult {
        if (postSignature.isEquivalentTo(preSignature)) {
            return VerificationResult(
                isVerified = false,
                reason = "No visible scroll progress detected; the list end is unproven",
                stateChanged = false
            )
        }
        return VerificationResult(
            isVerified = true,
            reason = "Scroll revealed new content",
            stateChanged = true
        )
    }

    data class ClipboardSnapshot(
        val text: String,
        val timestamp: Long
    )

    fun captureClipboardSignature(context: Context?): ClipboardSnapshot {
        if (context == null) return ClipboardSnapshot("", 0L)
        return try {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                ?: return ClipboardSnapshot("", 0L)
            val clip = cm.primaryClip
            val text = if (clip != null && clip.itemCount > 0) {
                clip.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
            } else ""
            val ts = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                clip?.description?.timestamp ?: 0L
            } else 0L
            ClipboardSnapshot(text = text, timestamp = ts)
        } catch (_: Exception) {
            ClipboardSnapshot("", 0L)
        }
    }

    fun hasClipboardChanged(before: ClipboardSnapshot, after: ClipboardSnapshot): Boolean {
        if (after.text.isNotBlank() && after.text != before.text) return true
        if (after.timestamp > 0L && before.timestamp > 0L && after.timestamp != before.timestamp && after.text.isNotBlank()) return true
        return false
    }

    fun isNonNavigatingInPlaceControl(
        targetName: String,
        targetLabel: String,
        description: String? = null,
        packageName: String = ""
    ): Boolean {
        val combined = "$targetName $targetLabel ${description.orEmpty()}".lowercase(Locale.ROOT).trim()
        if (combined.isBlank()) return false
        val inPlaceTokens = listOf(
            "copy", "কপি", "clipboard",
            "download", "ডাউনলোড", "save image", "save",
            "send", "পাঠান", "submit", "ask",
            "unmute", "আনমিউট", "mute", "মিউট",
            "play", "pause", "replay", "regenerate", "retry",
            "like", "unlike", "thumbs up", "thumbs down",
            "follow", "following", "subscribe", "subscribed",
            "bookmark", "favorite", "share", "volume"
        )
        if (inPlaceTokens.any { token ->
                Regex("(?<![\\p{L}\\p{N}])" + Regex.escape(token) + "(?![\\p{L}\\p{N}])").containsMatchIn(combined) ||
                    combined.contains(token)
            }) {
            return true
        }
        val isAiOrMediaPkg = packageName.contains("chatgpt", true) ||
            packageName.contains("bard", true) ||
            packageName.contains("gemini", true) ||
            packageName.contains("claude", true) ||
            packageName.contains("perplexity", true) ||
            packageName.contains("youtube", true)
        return isAiOrMediaPkg && listOf("read aloud", "listen", "edit", "voice").any(combined::contains)
    }

    fun isCopyIntentControl(targetName: String, targetLabel: String, description: String? = null): Boolean {
        val combined = "$targetName $targetLabel ${description.orEmpty()}".lowercase(Locale.ROOT)
        return combined.contains("copy") || combined.contains("কপি") || combined.contains("clipboard")
    }

    fun isSendOrSubmitAiPromptControl(
        targetName: String,
        targetLabel: String,
        description: String? = null,
        packageName: String = ""
    ): Boolean {
        val isAiApp = packageName.contains("chatgpt", true) ||
            packageName.contains("bard", true) ||
            packageName.contains("claude", true) ||
            packageName.contains("perplexity", true) ||
            packageName.contains("copilot", true)
        if (!isAiApp) return false
        val combined = "$targetName $targetLabel ${description.orEmpty()}".lowercase(Locale.ROOT)
        return combined.contains("send") || combined.contains("submit") || combined.contains("পাঠান") || combined.contains("ask")
    }

    /**
     * Fallback extractor for AI chat screens (ChatGPT / Gemini / Claude) when clicking "Copy"
     * produces no accessible clipboard change (e.g., OEM clipboard restrictions or icon-row mismatch).
     */
    fun tryExtractLatestAiResponseToClipboard(
        context: Context?,
        root: AccessibilityNodeInfo?,
        userPromptHint: String = ""
    ): String? {
        if (context == null || root == null) return null
        val candidates = mutableListOf<String>()
        val ignoredExact = setOf(
            "chatgpt", "gemini", "claude", "perplexity", "new chat", "ask anything",
            "ask gemini", "message chatgpt", "copy", "কপি করুন", "কপি", "stop",
            "stop generating", "উত্তর তৈরি বন্ধ করুন", "send", "পাঠান", "good response", "bad response"
        )
        val promptLower = userPromptHint.trim().lowercase(Locale.ROOT)

        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 28) return
            if (!node.isEditable && node.isVisibleToUser) {
                val txt = node.text?.toString()?.trim().orEmpty()
                val lower = txt.lowercase(Locale.ROOT)
                if (txt.length >= 24 &&
                    lower !in ignoredExact &&
                    (promptLower.length < 12 || lower != promptLower)
                ) {
                    candidates.add(txt)
                }
            }
            for (i in 0 until node.childCount) {
                walk(node.getChild(i), depth + 1)
            }
        }
        walk(root, 0)

        val best = candidates.distinct().maxByOrNull { it.length } ?: return null
        return try {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return null
            cm.setPrimaryClip(ClipData.newPlainText("JARVIS Copied Response", best))
            best
        } catch (_: Exception) {
            null
        }
    }
}
