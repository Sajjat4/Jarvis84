package com.jarvis.assistant.automation.intelligence

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService
import kotlinx.coroutines.delay

data class InputReadinessSnapshot(
    val hasActiveWindow: Boolean,
    val activePackageName: String?,
    val hasEditableField: Boolean,
    val isFieldFocused: Boolean,
    val isUrlBar: Boolean,
    val isImeVisible: Boolean,
    val currentFieldText: String? = null,
    val directTextInjectionReady: Boolean = false
) {
    val isReadyForTyping: Boolean
        get() = hasActiveWindow &&
            hasEditableField &&
            !isUrlBar &&
            (isFieldFocused || isImeVisible || directTextInjectionReady)
}

interface InputTreeProbe {
    fun inspectReadiness(): InputReadinessSnapshot
    fun focusEditableField(targetHintX: Float? = null, targetHintY: Float? = null): Boolean
    fun injectText(text: String, appendMode: Boolean): Boolean
    fun readBackFieldText(): String?
    fun clickSubmitControl(): Boolean
}

class AccessibilityInputTreeProbe(
    private val service: JarvisAccessibilityService,
    private val targetRect: Rect? = null
) : InputTreeProbe {

    override fun inspectReadiness(): InputReadinessSnapshot {
        val appRoot = service.getAppRootNode() ?: service.getActiveRootNode() ?: service.rootInActiveWindow
        val pkg = appRoot?.packageName?.toString()
        val focused = appRoot?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        val editable = focused?.takeIf { (it.isEditable || it.className?.toString()?.contains("EditText", true) == true) && !service.isUrlBarNode(it) }
            ?: appRoot?.let { service.findFirstEditableNode(it) }

        val isIme = try {
            service.windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        } catch (_: Throwable) {
            false
        }

        val isUrl = service.isUrlBarNode(focused) || (editable == null && service.isUrlBarNode(appRoot))
        val canInjectDirectly = editable != null && !service.isUrlBarNode(editable)
        return InputReadinessSnapshot(
            hasActiveWindow = appRoot != null,
            activePackageName = pkg,
            hasEditableField = editable != null,
            isFieldFocused = editable?.isFocused == true || (focused != null && !service.isUrlBarNode(focused)),
            isUrlBar = isUrl && editable == null,
            isImeVisible = isIme,
            currentFieldText = editable?.text?.toString(),
            directTextInjectionReady = canInjectDirectly
        )
    }

    override fun focusEditableField(targetHintX: Float?, targetHintY: Float?): Boolean {
        val rect = targetRect
        if (rect != null && rect.width() > 0 && rect.height() > 0) {
            return service.performClickAtRect(rect)
        }
        val appRoot = service.getAppRootNode() ?: service.getActiveRootNode() ?: return false
        val editable = service.findFirstEditableNode(appRoot) ?: return false
        val focused = editable.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val clicked = editable.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        return focused || clicked
    }

    override fun injectText(text: String, appendMode: Boolean): Boolean {
        return service.smartTypeText(
            textToType = text,
            targetRect = targetRect,
            submit = false, // Send MUST be strictly explicit and gated by SmartTypingEngine
            appendMode = appendMode
        )
    }

    override fun readBackFieldText(): String? {
        val appRoot = service.getAppRootNode() ?: service.getActiveRootNode() ?: service.rootInActiveWindow ?: return null
        val focused = appRoot.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null && !service.isUrlBarNode(focused)) {
            return focused.text?.toString()
        }
        val editable = service.findFirstEditableNode(appRoot) ?: return null
        return editable.text?.toString()
    }

    override fun clickSubmitControl(): Boolean {
        return service.clickSendOrSubmitControl()
    }
}

/**
 * Event-driven bounded readiness detector for text injection.
 * Replaces blind fixed delays with short polling against window/focus/IME readiness
 * and actively focuses the target editable input (never Chrome's URL bar) if needed.
 */
object InputFieldReadinessDetector {

    suspend fun awaitInputReadiness(
        probe: InputTreeProbe,
        expectedPackage: String? = null,
        timeoutMs: Long = 1200L,
        pollIntervalMs: Long = 35L
    ): InputReadinessSnapshot {
        val start = System.currentTimeMillis()
        var focusAttempted = false
        var latest = probe.inspectReadiness()

        while (System.currentTimeMillis() - start < timeoutMs) {
            latest = probe.inspectReadiness()
            val pkgMatches = expectedPackage.isNullOrBlank() ||
                (latest.activePackageName?.contains(expectedPackage, ignoreCase = true) == true)

            if (latest.isReadyForTyping && pkgMatches) {
                return latest
            }

            if (latest.hasActiveWindow && pkgMatches && latest.hasEditableField && !latest.isFieldFocused && !focusAttempted) {
                focusAttempted = true
                probe.focusEditableField()
            } else if (latest.hasActiveWindow && !latest.hasEditableField && !focusAttempted) {
                focusAttempted = true
                probe.focusEditableField()
            }

            delay(pollIntervalMs)
        }
        return probe.inspectReadiness()
    }
}
