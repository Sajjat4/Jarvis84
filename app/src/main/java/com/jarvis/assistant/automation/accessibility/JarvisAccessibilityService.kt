package com.jarvis.assistant.automation.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.graphics.Bitmap
import android.view.Display
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import android.os.Environment
import android.content.ContentValues
import android.provider.MediaStore
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class JarvisAccessibilityService : AccessibilityService() {

    data class UiChange(val revision: Long, val packageName: String, val eventType: Int, val timestamp: Long)

    companion object {
        private const val TAG = "JarvisAccessibility"
        private val _uiChanges = MutableStateFlow(UiChange(0L, "", 0, 0L))
        val uiChanges: StateFlow<UiChange> = _uiChanges.asStateFlow()

        @Volatile
        var instance: JarvisAccessibilityService? = null
            private set

        fun isRunning(): Boolean = instance != null
        fun isEnabled(): Boolean = instance != null

        fun triggerWhatsAppSend(targetText: String? = null) {
            instance?.armWhatsAppSend(targetText)
        }

        fun triggerWhatsAppCall(isVideo: Boolean) {
            instance?.armWhatsAppCall(isVideo)
        }

        fun triggerYouTubeAutoPlay() {
            instance?.armYouTubePlay()
        }

        fun triggerYouTubeSubscribe() {
            instance?.armYouTubeSubscribe()
        }

        fun triggerYouTubeFullscreen() {
            instance?.armYouTubeFullscreen()
        }

        fun triggerWhatsAppDelete(forEveryone: Boolean) {
            instance?.armWhatsAppDelete(forEveryone)
        }

        data class ExtractedOtp(val code: String, val timestamp: Long, val senderPkg: String)
        @Volatile
        var latestExtractedOtp: ExtractedOtp? = null

        fun getRecentOtp(): String? {
            val otp = latestExtractedOtp ?: return null
            if (System.currentTimeMillis() - otp.timestamp < 120_000L) { // valid for 2 minutes
                return otp.code
            }
            return null
        }

        suspend fun captureScreenBitmap(): Bitmap? {
            val s = instance ?: return null
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
            return try {
                withTimeoutOrNull(1500L) {
                    suspendCancellableCoroutine { cont ->
                        s.takeScreenCapture { bmp ->
                            if (cont.isActive) {
                                cont.resume(bmp, null)
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "captureScreenBitmap timed out or failed: ${e.message}")
                null
            }
        }

        suspend fun captureScreenJpeg(quality: Int = 75): ByteArray? {
            // FAST PATH: If ScreenCaptureManager VirtualDisplay is running, grab immediate hardware frame (0ms latency)
            val scm = com.jarvis.assistant.vision.ScreenCaptureManager.getInstance()
            if (scm.isScreenShareActive()) {
                val fastSnap = scm.captureSnapshotJpeg(quality)
                if (fastSnap != null) return fastSnap
            }

            val bmp = captureScreenBitmap()
            if (bmp != null) {
                try {
                    val maxDim = 640f
                    val scale = (maxDim / maxOf(bmp.width, bmp.height)).coerceAtMost(1.0f)
                    val targetW = (bmp.width * scale).toInt() and 1.inv()
                    val targetH = (bmp.height * scale).toInt() and 1.inv()
                    val scaledBmp = if (scale < 1.0f && targetW > 0 && targetH > 0) {
                        Bitmap.createScaledBitmap(bmp, targetW, targetH, true)
                    } else {
                        bmp
                    }
                    val stream = ByteArrayOutputStream()
                    scaledBmp.compress(Bitmap.CompressFormat.JPEG, quality, stream)
                    if (scaledBmp != bmp) scaledBmp.recycle()
                    bmp.recycle()
                    val bytes = stream.toByteArray()
                    Log.d(TAG, "Captured native accessibility screenshot: ${bytes.size / 1024} KB (${targetW}x${targetH})")
                    return bytes
                } catch (e: Exception) {
                    Log.e(TAG, "Failed encoding accessibility screenshot to JPEG: ${e.message}")
                }
            }
            // Fallback to ScreenCaptureManager if active
            return com.jarvis.assistant.vision.ScreenCaptureManager.getInstance().captureSnapshotJpeg(quality)
        }
    }

    /**
     * Native Android 11+ (API 30+) AccessibilityService screen capture.
     * Takes a hardware buffer screenshot with ZERO user prompts or system dialogs.
     */
    fun takeScreenCapture(callback: (Bitmap?) -> Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    Executors.newSingleThreadExecutor(),
                    object : AccessibilityService.TakeScreenshotCallback {
                        override fun onSuccess(screenshotResult: AccessibilityService.ScreenshotResult) {
                            try {
                                val buffer = screenshotResult.hardwareBuffer
                                val colorSpace = screenshotResult.colorSpace
                                val hwBitmap = Bitmap.wrapHardwareBuffer(buffer, colorSpace)
                                val softBitmap = hwBitmap?.copy(Bitmap.Config.ARGB_8888, false)
                                buffer.close()
                                hwBitmap?.recycle()
                                callback(softBitmap)
                            } catch (e: Exception) {
                                Log.e(TAG, "Error wrapping hardware buffer screenshot: ${e.message}")
                                callback(null)
                            }
                        }

                        override fun onFailure(errorCode: Int) {
                            Log.w(TAG, "takeScreenshot failed with errorCode: $errorCode")
                            callback(null)
                        }
                    }
                )
            } catch (e: Exception) {
                Log.e(TAG, "takeScreenshot exception: ${e.message}")
                callback(null)
            }
        } else {
            callback(null)
        }
    }

    private val handler = Handler(Looper.getMainLooper())

    private var isWaitingForWhatsAppSend = false
    private var pendingWhatsAppMessage: String? = null
    private var whatsAppArmTime = 0L
    private var whatsAppSendTaps = 0

    private var isWaitingForWhatsAppCall = false
    private var isVideoCall = false
    private var whatsAppCallArmTime = 0L
    private var whatsAppCallTaps = 0

    private var isWaitingForYouTubePlay = false
    private var youTubeArmTime = 0L

    private var isWaitingForYouTubeSubscribe = false
    private var youTubeSubscribeArmTime = 0L

    private var isWaitingForYouTubeFullscreen = false
    private var youTubeFullscreenArmTime = 0L

    private var isWaitingForWhatsAppDelete = false
    private var deleteForEveryone = false
    private var whatsAppDeleteArmTime = 0L
    private var deleteStage = 0

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "JarvisAccessibilityService connected and active")
        startAccessibilityForegroundKeepAlive()
        ensureJarvisServiceActive()
        AccessibilityPromptCoordinator.consumeAndResumePendingTask(applicationContext)
    }

    private fun startAccessibilityForegroundKeepAlive() {
        try {
            val channelId = "jarvis_accessibility_keepalive"
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                val nm = getSystemService(android.app.NotificationManager::class.java)
                if (nm != null && nm.getNotificationChannel(channelId) == null) {
                    val channel = android.app.NotificationChannel(
                        channelId,
                        "JARVIS Accessibility Keep-Alive",
                        android.app.NotificationManager.IMPORTANCE_LOW
                    ).apply {
                        description = "Keeps JARVIS Accessibility active so Android does not suspend automation in background."
                        setShowBadge(false)
                        setSound(null, null)
                        enableVibration(false)
                    }
                    nm.createNotificationChannel(channel)
                }
            }
            val openIntent = Intent(this, com.jarvis.assistant.ui.home.MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            val pendingFlags = android.app.PendingIntent.FLAG_UPDATE_CURRENT or
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) android.app.PendingIntent.FLAG_IMMUTABLE else 0
            val openPi = android.app.PendingIntent.getActivity(this, 4301, openIntent, pendingFlags)

            val notification = androidx.core.app.NotificationCompat.Builder(this, channelId)
                .setSmallIcon(com.jarvis.assistant.R.drawable.ic_settings_shield)
                .setContentTitle("JARVIS Accessibility Active")
                .setContentText("Background automation & screen control ready")
                .setOngoing(true)
                .setSilent(true)
                .setPriority(androidx.core.app.NotificationCompat.PRIORITY_LOW)
                .setCategory(androidx.core.app.NotificationCompat.CATEGORY_SERVICE)
                .setForegroundServiceBehavior(androidx.core.app.NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                .setContentIntent(openPi)
                .build()

            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    4301,
                    notification,
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(4301, notification)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unable to start accessibility foreground keep-alive: ${e.message}")
        }
    }

    private fun ensureJarvisServiceActive() {
        try {
            if (!com.jarvis.assistant.background.JarvisConversationService.isSessionOn.value &&
                !com.jarvis.assistant.background.JarvisConversationService.isStandby.value) {
                val intent = Intent(this, com.jarvis.assistant.background.JarvisConversationService::class.java).apply {
                    action = com.jarvis.assistant.background.JarvisConversationService.ACTION_ENTER_STANDBY
                }
                androidx.core.content.ContextCompat.startForegroundService(this, intent)
                Log.i(TAG, "JarvisAccessibilityService ensured JarvisConversationService is running in standby")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start JarvisConversationService from accessibility service: ${e.message}")
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event ?: return
        val pkg = event.packageName?.toString().orEmpty()
        val ownPkg = applicationContext.packageName
        val activePkg = rootInActiveWindow?.packageName?.toString().orEmpty()
        val isOwnOverlayTick = pkg == ownPkg &&
            event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            activePkg.isNotBlank() && activePkg != ownPkg
        val isSystemUiTick = pkg == "com.android.systemui" &&
            event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            activePkg.isNotBlank() && activePkg != "com.android.systemui"

        if (!isOwnOverlayTick && !isSystemUiTick && event.eventType in setOf(
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
                AccessibilityEvent.TYPE_WINDOWS_CHANGED,
                AccessibilityEvent.TYPE_VIEW_SCROLLED
            )) {
            val previous = _uiChanges.value
            _uiChanges.value = UiChange(previous.revision + 1, pkg, event.eventType, System.currentTimeMillis())
        }

        // Auto-extract incoming OTP / verification codes from notifications (SMS, WhatsApp, banking)
        if (event.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) {
            try {
                val texts = event.text
                val fullText = texts.joinToString(" ")
                if (fullText.isNotBlank()) {
                    val otpRegex = Regex("""\b(?:OTP|code|verification|passcode|is|pin|password)[^\d]*(\d{4,8})\b""", RegexOption.IGNORE_CASE)
                    val match = otpRegex.find(fullText) ?: Regex("""\b(\d{4,6})\b""").find(fullText)
                    if (match != null) {
                        val code = match.groupValues.lastOrNull { it.isNotBlank() && it.all { c -> c.isDigit() } }
                        if (code != null && code.length in 4..8) {
                            Log.i(TAG, "Auto-detected incoming OTP/code from notification ($pkg): $code")
                            latestExtractedOtp = ExtractedOtp(code, System.currentTimeMillis(), pkg)
                        }
                    }
                }
            } catch (e: Exception) {
                Log.d(TAG, "Error inspecting notification for OTP: ${e.message}")
            }
        }

        if (isWaitingForWhatsAppSend && (pkg == "com.whatsapp" || pkg == "com.whatsapp.w4b")) {
            if (System.currentTimeMillis() - whatsAppArmTime < 14000) {
                attemptWhatsAppSendAction(0)
            } else {
                isWaitingForWhatsAppSend = false
            }
        }

        if (isWaitingForWhatsAppCall && (pkg == "com.whatsapp" || pkg == "com.whatsapp.w4b")) {
            if (System.currentTimeMillis() - whatsAppCallArmTime < 14000) {
                attemptWhatsAppCallAction(0)
            } else {
                isWaitingForWhatsAppCall = false
            }
        }

        if (isWaitingForYouTubePlay && (pkg == "com.google.android.youtube" || pkg == "app.revanced.android.youtube")) {
            if (System.currentTimeMillis() - youTubeArmTime < 10000) {
                attemptClickFirstYouTubeVideo(0)
            } else {
                isWaitingForYouTubePlay = false
            }
        }

        if (isWaitingForYouTubeSubscribe && (pkg == "com.google.android.youtube" || pkg == "app.revanced.android.youtube")) {
            if (System.currentTimeMillis() - youTubeSubscribeArmTime < 10000) {
                attemptYouTubeSubscribe()
            } else {
                isWaitingForYouTubeSubscribe = false
            }
        }

        if (isWaitingForYouTubeFullscreen && (pkg == "com.google.android.youtube" || pkg == "app.revanced.android.youtube")) {
            if (System.currentTimeMillis() - youTubeFullscreenArmTime < 8000) {
                attemptYouTubeFullscreen(1)
            } else {
                isWaitingForYouTubeFullscreen = false
            }
        }

        if (isWaitingForWhatsAppDelete && (pkg == "com.whatsapp" || pkg == "com.whatsapp.w4b")) {
            if (System.currentTimeMillis() - whatsAppDeleteArmTime < 15000) {
                attemptWhatsAppDeleteAction()
            } else {
                isWaitingForWhatsAppDelete = false
            }
        }

        // Throttled intelligent YouTube & app/browser ad detection & auto-skip
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ||
            event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED
        ) {
            try {
                com.jarvis.assistant.automation.ads.AdControlManager.onAccessibilityEvent(
                    service = this,
                    root = getActiveRootNode() ?: rootInActiveWindow,
                    packageName = pkg
                )
            } catch (e: Exception) {
                Log.w(TAG, "AdControlManager event hook error: ${e.message}")
            }
        }
    }

    override fun onInterrupt() {
        Log.w(TAG, "JarvisAccessibilityService interrupted")
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        Log.i(TAG, "JarvisAccessibilityService onTaskRemoved: keeping accessibility service running in background")
        instance = this
        startAccessibilityForegroundKeepAlive()
        ensureJarvisServiceActive()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        if (instance === this) instance = null
        super.onDestroy()
    }

    // -------------------------------------------------------------
    // WhatsApp Send & Text Injection
    // -------------------------------------------------------------

    fun armWhatsAppSend(targetText: String?) {
        isWaitingForWhatsAppSend = true
        pendingWhatsAppMessage = targetText
        whatsAppArmTime = System.currentTimeMillis()
        whatsAppSendTaps = 0
        Log.i(TAG, "Armed for WhatsApp auto-send (has text=${!targetText.isNullOrBlank()})")

        // Rapid polling to catch WhatsApp UI as soon as it renders
        handler.postDelayed({ pollWhatsAppSend(1) }, 600)
    }

    private fun pollWhatsAppSend(attempt: Int) {
        if (!isWaitingForWhatsAppSend || attempt > 12) {
            isWaitingForWhatsAppSend = false
            pendingWhatsAppMessage = null
            return
        }

        val success = attemptWhatsAppSendAction(attempt)
        if (success && whatsAppSendTaps >= 1) {
            // Check if message sent and entry is cleared
            val root = getActiveRootNode()
            val entryText = root?.let { getWhatsAppEntryText(it) }
            if (entryText.isNullOrBlank()) {
                Log.i(TAG, "WhatsApp message sent! Entry field cleared. Ending auto-send polling.")
                isWaitingForWhatsAppSend = false
                pendingWhatsAppMessage = null
                return
            }
        }

        val delay = if (attempt < 3) 400L else 600L
        handler.postDelayed({ pollWhatsAppSend(attempt + 1) }, delay)
    }

    private fun attemptWhatsAppSendAction(attempt: Int): Boolean {
        val rootNode = getActiveRootNode() ?: return false

        val currentEntryText = getWhatsAppEntryText(rootNode)

        // If we already tapped send once:
        if (whatsAppSendTaps >= 1) {
            if (currentEntryText.isNullOrBlank()) {
                Log.i(TAG, "WhatsApp message sent successfully (entry is empty). Disarming.")
                isWaitingForWhatsAppSend = false
                pendingWhatsAppMessage = null
                return true
            }
            // If entry is not empty yet, wait for WhatsApp to process. DO NOT tap mic.
            Log.d(TAG, "Send already tapped once, waiting for entry to clear (attempt $attempt)")
            return false
        }

        // 1. Text injection check: if text field is empty and we have a message, inject it
        if (currentEntryText.isNullOrBlank()) {
            injectTextIfEmpty(rootNode)
        }

        // Ensure entry actually has text before attempting to click send!
        // When entry is empty, the button is guaranteed to be a microphone/voice note button.
        val textAfterInject = getWhatsAppEntryText(rootNode)
        if (textAfterInject.isNullOrBlank()) {
            Log.d(TAG, "Entry field is empty; skipping send click to prevent clicking mic (attempt $attempt)")
            return false
        }

        // 2. Find and click ONLY the actual Send button (never send_container which holds the mic)
        var clicked = false
        val sendButtonIds = listOf(
            "com.whatsapp:id/send",
            "com.whatsapp.w4b:id/send",
            "com.whatsapp:id/send_btn",
            "com.whatsapp:id/send_media_button",
            "com.whatsapp.w4b:id/send_btn"
        )
        for (id in sendButtonIds) {
            val nodes = rootNode.findAccessibilityNodeInfosByViewId(id)
            for (node in nodes) {
                if (isVoiceOrMicNode(node)) {
                    Log.d(TAG, "Ignoring voice/mic node with ID $id")
                    continue
                }
                if (clickNodeAndTap(node)) {
                    Log.i(TAG, "Successfully clicked WhatsApp send button by ID: $id (attempt $attempt)")
                    clicked = true
                    whatsAppSendTaps++
                    break
                }
            }
            if (clicked) break
        }

        if (!clicked) {
            clicked = findAndClickSendInTree(rootNode)
            if (clicked) whatsAppSendTaps++
        }

        if (clicked) {
            // Schedule an immediate verification check
            handler.postDelayed({
                val checkRoot = getActiveRootNode()
                if (checkRoot != null && getWhatsAppEntryText(checkRoot).isNullOrBlank()) {
                    Log.i(TAG, "Verified: WhatsApp entry field is clear. Disarming send.")
                    isWaitingForWhatsAppSend = false
                    pendingWhatsAppMessage = null
                }
            }, 300)
        }

        return clicked
    }

    private fun isVoiceOrMicNode(node: AccessibilityNodeInfo): Boolean {
        val desc = node.contentDescription?.toString()?.lowercase() ?: ""
        val viewId = node.viewIdResourceName?.lowercase() ?: ""
        val className = node.className?.toString()?.lowercase() ?: ""

        if (desc.contains("voice") || desc.contains("record") || desc.contains("audio") ||
            desc.contains("mic") || desc.contains("microphone") || desc.contains("ptt") ||
            desc.contains("hold to") || desc.contains("ध्वनि") || desc.contains("बोलकर")) {
            return true
        }
        if (viewId.contains("voice") || viewId.contains("record") || viewId.contains("mic") || viewId.contains("ptt")) {
            return true
        }
        // Inspect child elements
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val cDesc = child.contentDescription?.toString()?.lowercase() ?: ""
            val cId = child.viewIdResourceName?.lowercase() ?: ""
            if (cDesc.contains("voice") || cDesc.contains("record") || cDesc.contains("audio") ||
                cDesc.contains("mic") || cDesc.contains("ptt") || cId.contains("mic") || cId.contains("voice")) {
                return true
            }
        }
        return false
    }

    private fun getWhatsAppEntryText(root: AccessibilityNodeInfo): String? {
        val entryIds = listOf("com.whatsapp:id/entry", "com.whatsapp.w4b:id/entry")
        for (id in entryIds) {
            val nodes = root.findAccessibilityNodeInfosByViewId(id)
            for (node in nodes) {
                val text = node.text?.toString()
                if (text != null) return text.trim()
            }
        }
        // Fallback: search EditText
        return findFirstEditTextContent(root)
    }

    private fun findFirstEditTextContent(node: AccessibilityNodeInfo): String? {
        if (node.className?.toString()?.contains("EditText") == true) {
            return node.text?.toString()?.trim()
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val result = findFirstEditTextContent(child)
            if (result != null) return result
        }
        return null
    }

    private fun injectTextIfEmpty(root: AccessibilityNodeInfo) {
        val targetText = pendingWhatsAppMessage
        if (targetText.isNullOrBlank()) return

        val entryIds = listOf(
            "com.whatsapp:id/entry",
            "com.whatsapp.w4b:id/entry"
        )
        for (id in entryIds) {
            val nodes = root.findAccessibilityNodeInfosByViewId(id)
            for (node in nodes) {
                val currentText = node.text?.toString()?.trim() ?: ""
                if (currentText.isBlank()) {
                    val args = Bundle().apply {
                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, targetText)
                    }
                    val set = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                    Log.i(TAG, "Injected text into WhatsApp entry field: success=$set")
                    return
                }
            }
        }

        // Fallback: check all EditTexts in the active tree
        findAndInjectEditText(root, targetText)
    }

    private fun findAndInjectEditText(node: AccessibilityNodeInfo, text: String): Boolean {
        if (node.className?.toString()?.contains("EditText") == true) {
            val currentText = node.text?.toString()?.trim() ?: ""
            if (currentText.isBlank()) {
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                }
                val set = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                Log.i(TAG, "Injected text into generic EditText: success=$set")
                return true
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            if (findAndInjectEditText(child, text)) return true
        }
        return false
    }

    private fun findAndClickSendInTree(node: AccessibilityNodeInfo): Boolean {
        if (isVoiceOrMicNode(node)) return false

        val contentDesc = node.contentDescription?.toString()?.lowercase() ?: ""
        val viewId = node.viewIdResourceName?.lowercase() ?: ""

        // If content description is send
        if (contentDesc == "send" || contentDesc == "send message" || contentDesc == "enviar" || contentDesc == "भेजें") {
            if (clickNodeAndTap(node)) return true
        }

        // Strictly match send button IDs (never containers)
        if (viewId.endsWith("/send") || viewId.endsWith("/send_btn") || viewId.endsWith("/send_button") || viewId.endsWith("/send_media_button")) {
            if (clickNodeAndTap(node)) return true
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            if (findAndClickSendInTree(child)) return true
        }

        return false
    }

    // -------------------------------------------------------------
    // WhatsApp Voice & Video Calling
    // -------------------------------------------------------------

    fun armWhatsAppCall(video: Boolean) {
        isWaitingForWhatsAppCall = true
        isVideoCall = video
        whatsAppCallArmTime = System.currentTimeMillis()
        whatsAppCallTaps = 0
        Log.i(TAG, "Armed for WhatsApp auto-call (video=$video)")
        handler.postDelayed({ pollWhatsAppCall(1) }, 700)
    }

    private fun pollWhatsAppCall(attempt: Int) {
        if (!isWaitingForWhatsAppCall || attempt > 16) {
            isWaitingForWhatsAppCall = false
            return
        }

        val clicked = attemptWhatsAppCallAction(attempt)
        if (clicked && whatsAppCallTaps >= 2) {
            isWaitingForWhatsAppCall = false
            return
        }

        val delay = if (attempt < 4) 400L else 700L
        handler.postDelayed({ pollWhatsAppCall(attempt + 1) }, delay)
    }

    private fun attemptWhatsAppCallAction(attempt: Int): Boolean {
        val rootNode = getActiveRootNode() ?: return false

        var clicked = false

        // 1. Check for system/app confirmation dialog ("Start voice call?", "Call", etc.)
        val dialogButtons = listOf("android:id/button1", "com.whatsapp:id/ok", "com.whatsapp:id/call_button")
        for (btnId in dialogButtons) {
            val nodes = rootNode.findAccessibilityNodeInfosByViewId(btnId)
            for (node in nodes) {
                if (clickNodeAndTap(node)) {
                    Log.i(TAG, "Clicked call confirmation dialog button: $btnId")
                    whatsAppCallTaps++
                    clicked = true
                    break
                }
            }
            if (clicked) break
        }

        // Also check confirmation dialog text
        if (!clicked) {
            val callConfirmNodes = rootNode.findAccessibilityNodeInfosByText("Call")
            for (node in callConfirmNodes) {
                if (node.isClickable || node.parent?.isClickable == true) {
                    if (clickNodeAndTap(node)) {
                        Log.i(TAG, "Clicked confirmation dialog button by text 'Call'")
                        whatsAppCallTaps++
                        clicked = true
                        break
                    }
                }
            }
        }

        // 2. Click Top Action Bar Call Button (Video or Voice)
        val targetIds = if (isVideoCall) {
            listOf(
                "com.whatsapp:id/video_call",
                "com.whatsapp.w4b:id/video_call",
                "com.whatsapp:id/menuitem_conversations_call_video"
            )
        } else {
            listOf(
                "com.whatsapp:id/voice_call",
                "com.whatsapp.w4b:id/voice_call",
                "com.whatsapp:id/menuitem_conversations_call_voice"
            )
        }

        for (id in targetIds) {
            val nodes = rootNode.findAccessibilityNodeInfosByViewId(id)
            for (node in nodes) {
                if (clickNodeAndTap(node)) {
                    Log.i(TAG, "Clicked WhatsApp call button by ID: $id (video=$isVideoCall)")
                    whatsAppCallTaps++
                    clicked = true
                    break
                }
            }
            if (clicked) break
        }

        // Fallback by content description in tree
        if (!clicked) {
            clicked = findAndClickCallButtonInTree(rootNode, isVideoCall)
            if (clicked) whatsAppCallTaps++
        }

        return clicked
    }

    private fun findAndClickCallButtonInTree(node: AccessibilityNodeInfo, isVideo: Boolean): Boolean {
        val desc = node.contentDescription?.toString()?.lowercase() ?: ""
        val targetPhrase = if (isVideo) "video call" else "voice call"

        if (desc.contains(targetPhrase) || (!isVideo && (desc == "call" || desc.contains("audio call")))) {
            if (clickNodeAndTap(node)) {
                Log.i(TAG, "Clicked call button by content description: $desc")
                return true
            }
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            if (findAndClickCallButtonInTree(child, isVideo)) return true
        }

        return false
    }

    // -------------------------------------------------------------
    // YouTube Auto Play
    // -------------------------------------------------------------

    fun armYouTubePlay() {
        isWaitingForYouTubePlay = true
        youTubeArmTime = System.currentTimeMillis()
        Log.i(TAG, "Armed for YouTube auto-play")
        handler.postDelayed({ pollYouTubePlay(1) }, 1000)
    }

    private fun pollYouTubePlay(attempt: Int) {
        if (!isWaitingForYouTubePlay || attempt > 10) {
            isWaitingForYouTubePlay = false
            return
        }
        val clicked = attemptClickFirstYouTubeVideo(attempt)
        if (!clicked) {
            handler.postDelayed({ pollYouTubePlay(attempt + 1) }, 600)
        }
    }

    private fun attemptClickFirstYouTubeVideo(attempt: Int): Boolean {
        val rootNode = rootInActiveWindow ?: return false

        val videoViewIds = listOf(
            "com.google.android.youtube:id/thumbnail",
            "com.google.android.youtube:id/video_info",
            "com.google.android.youtube:id/title",
            "com.google.android.youtube:id/compact_renderer",
            "app.revanced.android.youtube:id/thumbnail",
            "app.revanced.android.youtube:id/title"
        )

        for (id in videoViewIds) {
            val nodes = rootNode.findAccessibilityNodeInfosByViewId(id)
            for (node in nodes) {
                if (clickNodeAndTap(node)) {
                    Log.i(TAG, "Clicked first YouTube video item by ID: $id (attempt $attempt)")
                    isWaitingForYouTubePlay = false
                    return true
                }
            }
        }

        return false
    }

    // -------------------------------------------------------------
    // YouTube Subscribe
    // -------------------------------------------------------------

    fun armYouTubeSubscribe() {
        isWaitingForYouTubeSubscribe = true
        youTubeSubscribeArmTime = System.currentTimeMillis()
        Log.i(TAG, "Armed for YouTube subscribe")
        handler.postDelayed({ pollYouTubeSubscribe(1) }, 500)
    }

    private fun pollYouTubeSubscribe(attempt: Int) {
        if (!isWaitingForYouTubeSubscribe || attempt > 12) {
            isWaitingForYouTubeSubscribe = false
            return
        }
        if (!attemptYouTubeSubscribe()) {
            handler.postDelayed({ pollYouTubeSubscribe(attempt + 1) }, 500)
        }
    }

    private fun attemptYouTubeSubscribe(): Boolean {
        val rootNode = rootInActiveWindow ?: return false

        val subIds = listOf(
            "com.google.android.youtube:id/subscribe_button",
            "app.revanced.android.youtube:id/subscribe_button"
        )
        for (id in subIds) {
            val nodes = rootNode.findAccessibilityNodeInfosByViewId(id)
            for (node in nodes) {
                val text = node.text?.toString()?.lowercase() ?: ""
                val desc = node.contentDescription?.toString()?.lowercase() ?: ""
                if (text.contains("subscribed") || desc.contains("subscribed")) {
                    Log.i(TAG, "Already subscribed to this channel; nothing to do.")
                    isWaitingForYouTubeSubscribe = false
                    return true
                }
                if (clickNodeAndTap(node)) {
                    Log.i(TAG, "Clicked YouTube subscribe button by ID: $id")
                    isWaitingForYouTubeSubscribe = false
                    return true
                }
            }
        }

        // Fallback: find any clickable node whose text/description says "Subscribe"
        // (but never one that already reads "Subscribed", to avoid accidentally unsubscribing).
        val fallback = findSubscribeNodeInTree(rootNode)
        if (fallback != null && clickNodeAndTap(fallback)) {
            Log.i(TAG, "Clicked YouTube subscribe button via tree fallback")
            isWaitingForYouTubeSubscribe = false
            return true
        }

        return false
    }

    private fun findSubscribeNodeInTree(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val text = node.text?.toString()?.lowercase() ?: ""
        val desc = node.contentDescription?.toString()?.lowercase() ?: ""
        val looksSubscribed = text.contains("subscribed") || desc.contains("subscribed")
        val looksLikeSubscribeButton = (text == "subscribe" || desc == "subscribe") && !looksSubscribed
        if (looksLikeSubscribeButton && (node.isClickable || node.parent?.isClickable == true)) {
            return node
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val result = findSubscribeNodeInTree(child)
            if (result != null) return result
        }
        return null
    }

    // -------------------------------------------------------------
    // YouTube Fullscreen Toggle
    // -------------------------------------------------------------

    fun armYouTubeFullscreen() {
        isWaitingForYouTubeFullscreen = true
        youTubeFullscreenArmTime = System.currentTimeMillis()
        Log.i(TAG, "Armed for YouTube fullscreen toggle")
        handler.postDelayed({ pollYouTubeFullscreen(1) }, 400)
    }

    private fun pollYouTubeFullscreen(attempt: Int) {
        if (!isWaitingForYouTubeFullscreen || attempt > 8) {
            isWaitingForYouTubeFullscreen = false
            return
        }
        if (!attemptYouTubeFullscreen(attempt)) {
            handler.postDelayed({ pollYouTubeFullscreen(attempt + 1) }, 450)
        }
    }

    private fun attemptYouTubeFullscreen(attempt: Int): Boolean {
        val rootNode = rootInActiveWindow ?: return false

        val fsIds = listOf(
            "com.google.android.youtube:id/fullscreen_button",
            "app.revanced.android.youtube:id/fullscreen_button"
        )
        for (id in fsIds) {
            val nodes = rootNode.findAccessibilityNodeInfosByViewId(id)
            for (node in nodes) {
                if (clickNodeAndTap(node)) {
                    Log.i(TAG, "Clicked YouTube fullscreen button by ID: $id")
                    isWaitingForYouTubeFullscreen = false
                    return true
                }
            }
        }

        val descMatch = findByContentDescriptionContains(
            rootNode,
            listOf("enter full screen", "full screen", "fullscreen")
        )
        if (descMatch != null && clickNodeAndTap(descMatch)) {
            Log.i(TAG, "Clicked YouTube fullscreen via content description fallback")
            isWaitingForYouTubeFullscreen = false
            return true
        }

        // The fullscreen control is usually hidden until the player controls are revealed.
        // Tap the center of the screen on the first couple attempts to reveal them, then retry.
        if (attempt <= 3) {
            val rect = Rect()
            rootNode.getBoundsInScreen(rect)
            if (rect.width() > 0 && rect.height() > 0) {
                clickAt(rect.centerX().toFloat(), rect.centerY().toFloat())
            }
        }

        return false
    }

    private fun findByContentDescriptionContains(node: AccessibilityNodeInfo, phrases: List<String>): AccessibilityNodeInfo? {
        val desc = node.contentDescription?.toString()?.lowercase() ?: ""
        if (desc.isNotBlank() && phrases.any { desc.contains(it) }) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val result = findByContentDescriptionContains(child, phrases)
            if (result != null) return result
        }
        return null
    }

    // -------------------------------------------------------------
    // WhatsApp Delete Message (Delete for Everyone / Delete for Me)
    // -------------------------------------------------------------

    fun armWhatsAppDelete(forEveryone: Boolean) {
        isWaitingForWhatsAppDelete = true
        deleteForEveryone = forEveryone
        whatsAppDeleteArmTime = System.currentTimeMillis()
        deleteStage = 0
        Log.i(TAG, "Armed for WhatsApp delete message (forEveryone=$forEveryone)")
        handler.postDelayed({ pollWhatsAppDelete(1) }, 900)
    }

    private fun pollWhatsAppDelete(attempt: Int) {
        if (!isWaitingForWhatsAppDelete || attempt > 20) {
            isWaitingForWhatsAppDelete = false
            return
        }
        val done = attemptWhatsAppDeleteAction()
        if (!done) {
            handler.postDelayed({ pollWhatsAppDelete(attempt + 1) }, 550)
        }
    }

    private fun attemptWhatsAppDeleteAction(): Boolean {
        val rootNode = getActiveRootNode() ?: return false

        return when (deleteStage) {
            0 -> {
                // Stage 0: long-press the most recent message bubble to open the selection menu.
                val messageIds = listOf(
                    "com.whatsapp:id/message_text",
                    "com.whatsapp.w4b:id/message_text",
                    "com.whatsapp:id/conversation_text_row",
                    "com.whatsapp.w4b:id/conversation_text_row"
                )
                var target: AccessibilityNodeInfo? = null
                for (id in messageIds) {
                    val nodes = rootNode.findAccessibilityNodeInfosByViewId(id)
                    if (nodes.isNotEmpty()) target = nodes.last()
                }
                if (target == null) {
                    target = findLastMessageBubble(rootNode)
                }
                if (target != null) {
                    var longPressed = target.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)
                    if (!longPressed) {
                        val rect = Rect()
                        target.getBoundsInScreen(rect)
                        if (rect.width() > 0 && rect.height() > 0) {
                            longPressAt(rect.centerX().toFloat(), rect.centerY().toFloat())
                            longPressed = true
                        }
                    }
                    if (longPressed) {
                        Log.i(TAG, "Long-pressed last WhatsApp message bubble")
                        deleteStage = 1
                    }
                }
                false
            }
            1 -> {
                // Stage 1: tap the delete (trash) icon in the selection action bar.
                val deleteIds = listOf(
                    "com.whatsapp:id/menuitem_delete",
                    "com.whatsapp.w4b:id/menuitem_delete"
                )
                var clicked = false
                for (id in deleteIds) {
                    val nodes = rootNode.findAccessibilityNodeInfosByViewId(id)
                    for (node in nodes) {
                        if (clickNodeAndTap(node)) {
                            Log.i(TAG, "Clicked WhatsApp delete icon")
                            clicked = true
                            break
                        }
                    }
                    if (clicked) break
                }
                if (!clicked) {
                    val descNode = findByContentDescriptionContains(rootNode, listOf("delete"))
                    if (descNode != null && clickNodeAndTap(descNode)) {
                        Log.i(TAG, "Clicked WhatsApp delete icon via content description")
                        clicked = true
                    }
                }
                if (clicked) deleteStage = 2
                false
            }
            2 -> {
                // Stage 2: choose "Delete for everyone" or "Delete for me" in the dialog.
                val optionText = if (deleteForEveryone) "Delete for everyone" else "Delete for me"
                var clicked = clickFirstMatchingText(rootNode, optionText)
                if (!clicked && deleteForEveryone) {
                    // Some WhatsApp versions phrase it slightly differently.
                    clicked = clickFirstMatchingText(rootNode, "everyone")
                }
                if (!clicked && !deleteForEveryone) {
                    clicked = clickFirstMatchingText(rootNode, "delete for me")
                }
                if (clicked) {
                    Log.i(TAG, "Selected WhatsApp delete option: $optionText")
                    deleteStage = 3
                }
                false
            }
            3 -> {
                // Stage 3: some versions show one more confirmation ("Delete") button.
                val confirmed = clickFirstMatchingText(rootNode, "delete") ||
                    rootNode.findAccessibilityNodeInfosByViewId("android:id/button1").any { clickNodeAndTap(it) }
                if (confirmed) {
                    Log.i(TAG, "Confirmed WhatsApp message deletion")
                }
                isWaitingForWhatsAppDelete = false
                true
            }
            else -> {
                isWaitingForWhatsAppDelete = false
                true
            }
        }
    }

    private fun findLastMessageBubble(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var result: AccessibilityNodeInfo? = null
        val viewId = node.viewIdResourceName ?: ""
        if (viewId.contains("message_text") || viewId.contains("conversation_text_row")) {
            result = node
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val childResult = findLastMessageBubble(child)
            if (childResult != null) result = childResult
        }
        return result
    }

    private fun clickFirstMatchingText(root: AccessibilityNodeInfo, text: String): Boolean {
        val nodes = root.findAccessibilityNodeInfosByText(text)
        for (node in nodes) {
            if (node.isClickable || node.parent?.isClickable == true) {
                if (clickNodeAndTap(node)) return true
            }
        }
        return false
    }

    private fun longPressAt(x: Float, y: Float) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try {
                val path = Path().apply { moveTo(x, y) }
                val gesture = GestureDescription.Builder()
                    .addStroke(GestureDescription.StrokeDescription(path, 0, 700))
                    .build()
                dispatchGesture(gesture, null, null)
            } catch (e: Exception) {
                Log.d(TAG, "Long-press gesture failed: ${e.message}")
            }
        }
    }

    suspend fun longPressAtAwait(x: Float, y: Float, durationMs: Long = 650L): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        return try {
            val (realW, realH) = getRealScreenDimensions()
            val sx = x.coerceIn(2f, (realW - 2).coerceAtLeast(2).toFloat())
            val sy = y.coerceIn(2f, (realH - 2).coerceAtLeast(2).toFloat())
            val path = Path().apply { moveTo(sx, sy) }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs.coerceIn(450L, 1200L)))
                .build()
            dispatchGestureAwait(gesture, 1_800L)
        } catch (e: Exception) {
            Log.d(TAG, "Awaited long-press failed: ${e.message}")
            false
        }
    }

    // -------------------------------------------------------------
    // Click & Touch Helpers
    // -------------------------------------------------------------

    fun clickNodeAndTap(node: AccessibilityNodeInfo): Boolean {
        // Step 1: Attempt programmatic accessibility click on the node directly
        if (node.isClickable && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            Log.d(TAG, "Programmatic ACTION_CLICK succeeded on node")
            return true
        }

        // Step 2: Attempt programmatic accessibility click on clickable parent hierarchy
        var parent = node.parent
        var depth = 0
        while (parent != null && depth < 3) {
            if (parent.isClickable && parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                Log.d(TAG, "Programmatic ACTION_CLICK succeeded on parent at depth $depth")
                return true
            }
            parent = parent.parent
            depth++
        }

        // Step 3: ONLY fallback to coordinate gesture tap if programmatic clicks failed or were not clickable
        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (rect.width() > 0 && rect.height() > 0) {
            Log.d(TAG, "Falling back to coordinate gesture tap at center: (${rect.centerX()}, ${rect.centerY()})")
            return clickAt(rect.centerX().toFloat(), rect.centerY().toFloat())
        }

        return false
    }

    fun getRealScreenDimensions(): Pair<Int, Int> {
        try {
            val wm = getSystemService(Context.WINDOW_SERVICE) as? android.view.WindowManager
            if (wm != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val b = wm.currentWindowMetrics.bounds
                    if (b.width() > 0 && b.height() > 0) {
                        return b.width() to b.height()
                    }
                }
                val dm = android.util.DisplayMetrics()
                @Suppress("DEPRECATION")
                wm.defaultDisplay.getRealMetrics(dm)
                if (dm.widthPixels > 0 && dm.heightPixels > 0) {
                    return dm.widthPixels to dm.heightPixels
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "getRealScreenDimensions fallback: ${e.message}")
        }
        val dm = resources.displayMetrics
        return dm.widthPixels.coerceAtLeast(100) to dm.heightPixels.coerceAtLeast(100)
    }

    fun clickAt(x: Float, y: Float): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try {
                val (realW, realH) = getRealScreenDimensions()
                val maxW = (realW - 2).coerceAtLeast(100).toFloat()
                val maxH = (realH - 2).coerceAtLeast(100).toFloat()
                val cx = x.coerceIn(2f, maxW)
                val cy = y.coerceIn(2f, maxH)
                val path = Path().apply {
                    moveTo(cx, cy)
                    // 1px micro-move over short 50ms duration triggers crisp tap DOWN+UP without long-press
                    lineTo((cx + 1f).coerceAtMost(maxW), (cy + 1f).coerceAtMost(maxH))
                }
                val gesture = GestureDescription.Builder()
                    .addStroke(GestureDescription.StrokeDescription(path, 0, 50))
                    .build()
                return dispatchGesture(gesture, null, null)
            } catch (e: Exception) {
                Log.d(TAG, "Gesture click at ($x, $y) failed: ${e.message}")
            }
        }
        return false
    }

    /**
     * Dispatches any single or multi-stroke GestureDescription and suspends until Android
     * confirms completion or cancellation (with bounded timeout so automation never hangs).
     */
    suspend fun dispatchGestureAwait(
        gesture: GestureDescription,
        timeoutMs: Long = 3_500L
    ): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        return try {
            withTimeoutOrNull(timeoutMs) {
                suspendCancellableCoroutine { cont ->
                    val dispatched = dispatchGesture(
                        gesture,
                        object : GestureResultCallback() {
                            override fun onCompleted(gestureDescription: GestureDescription?) {
                                if (cont.isActive) cont.resume(true, null)
                            }

                            override fun onCancelled(gestureDescription: GestureDescription?) {
                                if (cont.isActive) cont.resume(false, null)
                            }
                        },
                        handler
                    )
                    if (!dispatched && cont.isActive) {
                        cont.resume(false, null)
                    }
                }
            } ?: false
        } catch (e: Exception) {
            Log.w(TAG, "dispatchGestureAwait exception: ${e.message}")
            false
        }
    }

    suspend fun clickAtAwait(x: Float, y: Float): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        val (realW, realH) = getRealScreenDimensions()
        val maxW = (realW - 2).coerceAtLeast(100).toFloat()
        val maxH = (realH - 2).coerceAtLeast(100).toFloat()
        val cx = x.coerceIn(2f, maxW)
        val cy = y.coerceIn(2f, maxH)
        val path = Path().apply {
            moveTo(cx, cy)
            lineTo((cx + 1f).coerceAtMost(maxW), (cy + 1f).coerceAtMost(maxH))
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 50))
            .build()
        return dispatchGestureAwait(gesture, 1_800L)
    }

    suspend fun executeMultiTouchStrokes(
        strokes: List<IntelligentMultiTouchEngine.PixelStroke>
    ): Boolean {
        val gesture = IntelligentMultiTouchEngine.buildGestureDescription(strokes) ?: return false
        val maxEndMs = strokes.maxOfOrNull { it.startDelayMs + it.durationMs } ?: 300L
        return dispatchGestureAwait(gesture, timeoutMs = (maxEndMs + 2_200L).coerceIn(2_000L, 20_000L))
    }

    // ---------------------------------------------------------------
    // Reference YouTube & Accessibility Actions
    // ---------------------------------------------------------------

    /** Taps the "Skip Ad" / "Skip Ads" or general ad close button if currently visible. Returns true if found and tapped. */
    fun skipAd(): Boolean {
        val root = getActiveRootNode() ?: rootInActiveWindow
        val handled = com.jarvis.assistant.automation.ads.AdControlManager
            .inspectAndHandleAds(this, root, forceManual = true)
        if (handled.acted) return true
        return clickNodeMatching("skip ad", "close ad", "skip")
    }

    /** Taps the Like button on the currently open video. */
    fun likeVideo(): Boolean = clickNodeMatching("like", exclude = "dislike")

    /** Taps the Subscribe button on the current channel/video. */
    fun subscribeChannel(): Boolean = clickNodeMatching("subscribe")

    /**
     * Opens the channel page by tapping the channel avatar/name row under the
     * video (NOT the "Subscribe" button).
     */
    fun openChannel(): Boolean {
        val root = rootInActiveWindow ?: return false
        val candidates = mutableListOf<AccessibilityNodeInfo>()
        collectByResourceId(root, "channel", candidates)
        val target = candidates
            .filter { it.isClickable }
            .minByOrNull { nodeLabel(it).length }
        if (target != null) return target.performAction(AccessibilityNodeInfo.ACTION_CLICK)

        return clickNodeMatching("channel", exclude = "subscribe")
    }

    /**
     * Taps the fullscreen toggle button (works for both entering and exiting fullscreen).
     */
    fun toggleFullscreen(): Boolean {
        if (clickNodeMatching("full screen", "fullscreen")) return true

        val root = rootInActiveWindow ?: return false
        val candidates = mutableListOf<AccessibilityNodeInfo>()
        collectByResourceId(root, "fullscreen", candidates)
        val target = candidates.firstOrNull { it.isClickable } ?: return false
        return target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    /** Auto-clicks first video result when YouTube search opens. */
    fun clickFirstVideoResult(): Boolean {
        val root = rootInActiveWindow ?: return false
        val candidates = mutableListOf<AccessibilityNodeInfo>()
        collectClickableVideoNodes(root, candidates)
        if (candidates.isNotEmpty()) {
            return candidates.first().performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
        return tapAtPercentage(50f, 30f)
    }

    private fun collectClickableVideoNodes(
        node: AccessibilityNodeInfo,
        out: MutableList<AccessibilityNodeInfo>
    ) {
        if (node.isClickable && (node.className?.contains("ViewGroup") == true || node.className?.contains("RelativeLayout") == true || node.className?.contains("FrameLayout") == true)) {
            val label = nodeLabel(node)
            if (label.length > 20) out.add(node)
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectClickableVideoNodes(child, out)
        }
    }

    private fun clickNodeMatching(vararg keywords: String, exclude: String? = null): Boolean {
        return try {
            val root = rootInActiveWindow ?: return false
            val lowerKeywords = keywords.map { it.lowercase() }
            val lowerExclude = exclude?.lowercase()

            val candidates = mutableListOf<AccessibilityNodeInfo>()
            collectMatches(root, lowerKeywords, lowerExclude, candidates)
            if (candidates.isEmpty()) return false

            val target = candidates.minByOrNull { nodeLabel(it).length } ?: return false
            target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        } catch (e: Exception) {
            Log.w(TAG, "clickNodeMatching exception", e)
            false
        }
    }

    private fun nodeLabel(node: AccessibilityNodeInfo): String =
        node.text?.toString() ?: node.contentDescription?.toString() ?: ""

    private fun collectMatches(
        node: AccessibilityNodeInfo,
        keywords: List<String>,
        exclude: String?,
        out: MutableList<AccessibilityNodeInfo>
    ) {
        try {
            val label = nodeLabel(node).lowercase()
            if (label.isNotBlank()) {
                val matches = keywords.any { label.contains(it) } && (exclude == null || !label.contains(exclude))
                if (matches && (node.isClickable || node.isCheckable)) {
                    out.add(node)
                }
            }

            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                collectMatches(child, keywords, exclude, out)
            }
        } catch (e: Exception) {
            Log.w(TAG, "collectMatches exception", e)
        }
    }

    private fun collectByResourceId(
        node: AccessibilityNodeInfo,
        needle: String,
        out: MutableList<AccessibilityNodeInfo>
    ) {
        try {
            val id = node.viewIdResourceName?.lowercase() ?: ""
            if (id.contains(needle)) out.add(node)
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                collectByResourceId(child, needle, out)
            }
        } catch (e: Exception) {
            Log.w(TAG, "collectByResourceId exception", e)
        }
    }

    // ---------------------------------------------------------------
    // WhatsApp Clean Automation (Fixed: Immediately stops, never clicks mic)
    // ---------------------------------------------------------------

    /**
     * Monitors the screen after a WhatsApp deep-link is launched and automatically taps the Send button
     * (content-desc="Send" or id="send" or send icon) for hands-free message delivery.
     * Stops polling immediately after clicking to avoid clicking the microphone icon.
     */
    fun scheduleWhatsAppAutoSend() {
        val mainHandler = Handler(Looper.getMainLooper())
        mainHandler.postDelayed(object : Runnable {
            var attempts = 0
            override fun run() {
                val root = rootInActiveWindow
                if (root != null) {
                    val sendNode = findWhatsAppSendButton(root)
                    if (sendNode != null) {
                        tapNodeOrParent(sendNode)
                        Log.d(TAG, "Successfully tapped WhatsApp send button on attempt $attempts. Disarming.")
                        return
                    }
                }

                attempts++
                if (attempts < 14) {
                    mainHandler.postDelayed(this, 300)
                }
            }
        }, 500)
    }

    private fun findWhatsAppSendButton(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val desc = node.contentDescription?.toString()?.lowercase() ?: ""
        val text = node.text?.toString()?.lowercase() ?: ""
        val viewId = node.viewIdResourceName?.lowercase() ?: ""

        if (desc == "send" || desc == "send message" || text == "send" || viewId.endsWith(":id/send")) {
            return node
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val result = findWhatsAppSendButton(child)
            if (result != null) return result
        }
        return null
    }

    fun scheduleWhatsAppCallAutoTap(callType: String) {
        val isVideo = callType.lowercase().contains("video")
        val mainHandler = Handler(Looper.getMainLooper())
        mainHandler.postDelayed(object : Runnable {
            var attempts = 0
            var callButtonTapped = false

            override fun run() {
                val root = rootInActiveWindow
                if (root != null) {
                    if (!callButtonTapped) {
                        val callNode = findWhatsAppCallButton(root, isVideo)
                        if (callNode != null) {
                            val success = tapDirectOrImmediateClickable(callNode)
                            if (success) {
                                callButtonTapped = true
                                Log.d(TAG, "Tapped WhatsApp call button, watching for confirmation dialog...")
                            }
                        }
                    } else {
                        val confirmNode = findWhatsAppCallConfirmButton(root)
                        if (confirmNode != null) {
                            tapNodeOrParent(confirmNode)
                            Log.d(TAG, "Tapped WhatsApp Call confirmation dialog button!")
                            return
                        }
                    }
                }

                attempts++
                if (attempts < 16) {
                    mainHandler.postDelayed(this, 350)
                }
            }
        }, 500)
    }

    private fun tapDirectOrImmediateClickable(node: AccessibilityNodeInfo): Boolean {
        if (node.isClickable) {
            val ok = node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            if (ok) return true
        }
        val parent = node.parent
        if (parent != null && parent.isClickable) {
            val parentId = parent.viewIdResourceName?.lowercase() ?: ""
            if (!parentId.contains("header") && !parentId.contains("action_bar") && !parentId.contains("toolbar")) {
                val ok = parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                if (ok) return true
            }
        }
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        if (bounds.width() > 0 && bounds.height() > 0) {
            return tapAtAbsoluteCoordinates(bounds.centerX().toFloat(), bounds.centerY().toFloat())
        }
        return false
    }

    private fun findWhatsAppCallConfirmButton(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val text = node.text?.toString()?.trim()?.lowercase() ?: ""
        val desc = node.contentDescription?.toString()?.trim()?.lowercase() ?: ""
        val viewId = node.viewIdResourceName?.lowercase() ?: ""

        if (viewId.endsWith(":id/button1") ||
            text == "call" || text == "video call" || text == "start call" || text == "कॉल करें" || text == "कॉल" ||
            desc == "call" || desc == "video call" || desc == "start call") {
            if (node.isClickable || node.parent?.isClickable == true) {
                return node
            }
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val res = findWhatsAppCallConfirmButton(child)
            if (res != null) return res
        }
        return null
    }

    private fun findWhatsAppCallButton(node: AccessibilityNodeInfo, isVideo: Boolean): AccessibilityNodeInfo? {
        val desc = node.contentDescription?.toString()?.lowercase() ?: ""
        val viewId = node.viewIdResourceName?.lowercase() ?: ""

        if (desc.contains("profile") || desc.contains("photo") || desc.contains("picture") ||
            desc.contains("avatar") || desc.contains("header") || desc.contains("navigate up") ||
            desc.contains("back") || viewId.contains("picture") || viewId.contains("avatar")) {
            return null
        }

        val isTarget = if (isVideo) {
            (desc.contains("video call") || viewId.endsWith(":id/video_call") || viewId.endsWith(":id/menuitem_video_call")) &&
                    !desc.contains("voice")
        } else {
            (desc == "voice call" || desc == "call" || desc.startsWith("voice call") ||
                    viewId.endsWith(":id/voice_call") || viewId.endsWith(":id/menuitem_call")) &&
                    !desc.contains("video")
        }

        if (isTarget && (node.isClickable || node.parent?.isClickable == true)) {
            return node
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val result = findWhatsAppCallButton(child, isVideo)
            if (result != null) return result
        }
        return null
    }

    private fun tapNodeOrParent(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = node
        while (current != null) {
            if (current.isClickable) {
                val ok = current.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                if (ok) return true
            }
            current = current.parent
        }
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        if (bounds.width() > 0 && bounds.height() > 0) {
            return tapAtAbsoluteCoordinates(bounds.centerX().toFloat(), bounds.centerY().toFloat())
        }
        return false
    }

    fun tapAtPercentage(xPercent: Float, yPercent: Float): Boolean {
        val (realW, realH) = getRealScreenDimensions()
        val x = (xPercent / 100f) * realW
        val y = (yPercent / 100f) * realH
        clickAt(x, y)
        return true
    }

    fun tapAtAbsoluteCoordinates(x: Float, y: Float): Boolean {
        clickAt(x, y)
        return true
    }

    fun clickNodeWithText(text: String): Boolean {
        val root = rootInActiveWindow ?: return false
        return clickFirstMatchingText(root, text)
    }

    fun typeText(textToType: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null && focused.isEditable) {
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, textToType)
            }
            return focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        }
        return false
    }

    fun getActiveRootNode(): AccessibilityNodeInfo? {
        // Prefer Android's active-window root. If unavailable, only accept a window
        // that Android explicitly marks focused/active; never guess with an arbitrary
        // application window because dialogs, keyboards, and split-screen can reorder it.
        val active = rootInActiveWindow
        if (active != null) return active

        // 2. Fallback to focused application window
        try {
            val focusedAppWin = windows.firstOrNull {
                it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isFocused
            }
            if (focusedAppWin?.root != null) return focusedAppWin.root

            // 3. Fallback to active application window
            val activeAppWin = windows.firstOrNull {
                it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isActive
            }
            if (activeAppWin?.root != null) return activeAppWin.root

            return null
        } catch (e: Exception) {
            Log.w(TAG, "Error resolving active root node across windows: ${e.message}")
            return null
        }
    }

    fun getAppRootNode(): AccessibilityNodeInfo? {
        return getActiveRootNode()
    }

    /**
     * Inspects active application windows directly to confirm whether [targetPackageHint]
     * is visibly open even if [rootInActiveWindow] is transiently null during app launch transitions.
     */
    data class AppWindowCandidate(
        val root: AccessibilityNodeInfo,
        val bounds: Rect,
        val isOverlayOrFloating: Boolean
    )

    fun findAppWindowCandidates(targetPackage: String): List<AppWindowCandidate> {
        val result = mutableListOf<AppWindowCandidate>()
        try {
            for (win in windows) {
                val r = win.root ?: continue
                val pkg = r.packageName?.toString()?.trim().orEmpty()
                if (!pkg.equals(targetPackage, ignoreCase = true)) continue
                val rect = Rect()
                win.getBoundsInScreen(rect)
                val isFloating = win.type != AccessibilityWindowInfo.TYPE_APPLICATION ||
                    !win.isFocused
                if (rect.width() > 0 && rect.height() > 0) {
                    result += AppWindowCandidate(r, rect, isFloating)
                }
            }
        } catch (e: Exception) {
            Log.d(TAG, "findAppWindowCandidates error: ${e.message}")
        }
        return result
    }

    fun findApplicationWindowPackage(targetPackageHint: String = ""): String {
        val activePkg = getActiveRootNode()?.packageName?.toString()?.trim().orEmpty()
        if (activePkg.isNotBlank() &&
            (targetPackageHint.isBlank() || activePkg.contains(targetPackageHint, ignoreCase = true))
        ) {
            return activePkg
        }
        return try {
            val ownPkg = applicationContext.packageName
            val appPackages = windows
                ?.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                ?.mapNotNull { it.root?.packageName?.toString()?.trim()?.takeIf(String::isNotBlank) }
                .orEmpty()
            if (targetPackageHint.isNotBlank()) {
                appPackages.firstOrNull { it.contains(targetPackageHint, ignoreCase = true) }
                    ?: activePkg
            } else {
                appPackages.firstOrNull { it != ownPkg && it != "com.android.systemui" }
                    ?: activePkg
            }
        } catch (_: Exception) {
            activePkg
        }
    }

    fun performClickAtRect(rect: Rect): Boolean {
        if (rect.width() <= 0 || rect.height() <= 0) return false
        val cx = rect.exactCenterX()
        val cy = rect.exactCenterY()
        val root = getActiveRootNode()
        val pkgLower = root?.packageName?.toString()?.lowercase(Locale.ROOT).orEmpty()
        // Browser and WebView surfaces often return true for ACTION_CLICK on wrappers without
        // activating page buttons; prefer direct hardware coordinate tap there.
        val isBrowserOrWebView = pkgLower.contains("chrome") || pkgLower.contains("browser") ||
            pkgLower.contains("webview") || pkgLower.contains("edge") ||
            pkgLower.contains("brave") || pkgLower.contains("firefox") || pkgLower.contains("opera")
        if (isBrowserOrWebView && clickAt(cx, cy)) return true

        var node = root?.let { findNodeCoveringRect(it, rect) }
        while (node != null) {
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            if (node.isVisibleToUser && (node.isClickable || node.isCheckable) && bounds.contains(cx.toInt(), cy.toInt())) {
                if (node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                break
            }
            node = node.parent
        }
        Log.i(TAG, "Using coordinate gesture click at ($cx, $cy) [bounds: $rect]")
        return clickAt(cx, cy)
    }

    suspend fun performClickAtRectAwait(
        rect: Rect,
        targetRoot: AccessibilityNodeInfo? = null
    ): Boolean {
        if (rect.width() <= 0 || rect.height() <= 0) return false
        val cx = rect.exactCenterX()
        val cy = rect.exactCenterY()
        val root = targetRoot ?: getActiveRootNode()
        val pkgLower = root?.packageName?.toString()?.lowercase(Locale.ROOT).orEmpty()
        val isBrowserOrWebView = pkgLower.contains("chrome") || pkgLower.contains("browser") ||
            pkgLower.contains("webview") || pkgLower.contains("edge") ||
            pkgLower.contains("brave") || pkgLower.contains("firefox") || pkgLower.contains("opera")
        if (isBrowserOrWebView) return clickAtAwait(cx, cy)

        var node = root?.let { findNodeCoveringRect(it, rect) }
        while (node != null) {
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            if (node.isVisibleToUser && (node.isClickable || node.isCheckable) && bounds.contains(cx.toInt(), cy.toInt())) {
                if (node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                break
            }
            node = node.parent
        }
        Log.i(TAG, "Using awaited coordinate gesture click at ($cx, $cy) [bounds: $rect]")
        return clickAtAwait(cx, cy)
    }

    fun performSmartScroll(direction: String, distance: String = "small"): Boolean {
        val (realW, realH) = getRealScreenDimensions()
        val width = realW.toFloat()
        val height = realH.toFloat()

        // Calculate delta based on distance:
        // "small" = gentle line-by-line scroll (~18% of screen height, moving 1-2 rows at a time with 0 fling)
        // "medium" = ~30% of screen height
        // "large" = ~45% of screen height
        val deltaY = when (distance.lowercase()) {
            "small" -> height * 0.18f
            "large" -> height * 0.45f
            else -> height * 0.28f
        }
        val durationMs = when (distance.lowercase()) {
            "small" -> 600L  // Slow, controlled drag with ZERO fling momentum
            "large" -> 400L
            else -> 550L
        }

        val (startX, startY, endX, endY) = when (direction.lowercase()) {
            "down" -> listOf(width * 0.5f, height * 0.58f, width * 0.5f, height * 0.58f - deltaY)
            "up" -> listOf(width * 0.5f, height * 0.42f, width * 0.5f, height * 0.42f + deltaY)
            "left" -> listOf(width * 0.75f, height * 0.5f, width * 0.25f, height * 0.5f)
            "right" -> listOf(width * 0.25f, height * 0.5f, width * 0.75f, height * 0.5f)
            else -> listOf(width * 0.5f, height * 0.58f, width * 0.5f, height * 0.58f - deltaY)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try {
                val path = Path().apply {
                    moveTo(startX, startY)
                    lineTo(endX, endY)
                }
                val gesture = GestureDescription.Builder()
                    .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
                    .build()
                val offMainThread = android.os.Looper.myLooper() != android.os.Looper.getMainLooper()
                if (offMainThread) {
                    val latch = java.util.concurrent.CountDownLatch(1)
                    val completed = java.util.concurrent.atomic.AtomicBoolean(false)
                    val callback = object : GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            completed.set(true)
                            latch.countDown()
                        }

                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            completed.set(false)
                            latch.countDown()
                        }
                    }
                    val dispatched = dispatchGesture(
                        gesture,
                        callback,
                        android.os.Handler(android.os.Looper.getMainLooper())
                    )
                    if (dispatched) {
                        latch.await(durationMs + 350L, java.util.concurrent.TimeUnit.MILLISECONDS)
                        try { Thread.sleep(85) } catch (_: Exception) {}
                        Log.i(TAG, "Awaited scroll $direction gesture (distance=$distance, completed=${completed.get()})")
                        if (completed.get()) return true
                    }
                } else {
                    val dispatched = dispatchGesture(gesture, null, null)
                    Log.i(TAG, "Dispatched scroll $direction gesture (distance=$distance, deltaY=$deltaY, duration=${durationMs}ms): $dispatched")
                    if (dispatched) return true
                }
            } catch (e: Exception) {
                Log.e(TAG, "Scroll gesture failed: ${e.message}")
            }
        }
        // Fallback to native AccessibilityNodeInfo scroll action when gesture dispatch cannot run or was cancelled
        val dirLower = direction.lowercase()
        if (dirLower == "down" || dirLower == "up") {
            val root = getActiveRootNode()
            val forward = dirLower == "down"
            if (root != null) {
                fun findScrollable(node: AccessibilityNodeInfo?, depth: Int = 0): AccessibilityNodeInfo? {
                    if (node == null || depth > 20) return null
                    if (node.isScrollable && !isUrlBarNode(node)) return node
                    for (i in 0 until node.childCount) {
                        val found = findScrollable(node.getChild(i), depth + 1)
                        if (found != null) return found
                    }
                    return null
                }
                val scrollable = findScrollable(root)
                if (scrollable != null) {
                    val action = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                    val ok = scrollable.performAction(action)
                    if (ok) return true
                }
            }
        }
        return false
    }

    fun findNodeCoveringRect(root: AccessibilityNodeInfo, targetRect: Rect): AccessibilityNodeInfo? {
        val temp = Rect()
        fun search(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            node.getBoundsInScreen(temp)
            if (Rect.intersects(temp, targetRect)) {
                for (i in (node.childCount - 1) downTo 0) {
                    val child = node.getChild(i) ?: continue
                    val deep = search(child)
                    if (deep != null) return deep
                }
                return node
            }
            return null
        }
        return search(root)
    }

    fun findNodeWithInputFocus(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isFocused) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val res = findNodeWithInputFocus(child)
            if (res != null) return res
        }
        return null
    }

    fun verifyNodeText(node: AccessibilityNodeInfo?, expectedText: String): Boolean {
        if (node == null) return false
        val current = node.text?.toString()?.trim() ?: ""
        val exp = expectedText.trim()
        if (exp.isEmpty()) return true
        return current.contains(exp, ignoreCase = true) ||
               (current.isNotEmpty() && exp.contains(current, ignoreCase = true) && current.length >= 3)
    }

    private fun isListContinuation(existing: String, incoming: String): Boolean {
        val trimmedEx = existing.trim()
        val trimmedIn = incoming.trim()
        val hasListPattern = Regex("(?m)^(\\d+|[•\\-*]|\\([a-zA-Z0-9]+\\)|[১-৯]+)[.)\\s]").containsMatchIn(trimmedEx)
        val incomingHasList = Regex("^(\\d+|[•\\-*]|\\([a-zA-Z0-9]+\\)|[১-৯]+)[.)\\s]").containsMatchIn(trimmedIn)
        return hasListPattern || incomingHasList
    }

    data class FocusedInputSnapshot(
        val text: String,
        val selectionStart: Int,
        val selectionEnd: Int,
        val bounds: Rect
    )

    fun readFocusedInputSnapshot(
        targetRect: Rect? = null,
        preferredRoot: AccessibilityNodeInfo? = null
    ): FocusedInputSnapshot? {
        val root = preferredRoot ?: getAppRootNode() ?: getActiveRootNode() ?: rootInActiveWindow ?: return null
        val target = resolveEditableFieldNode(root, targetRect) ?: return null
        val bounds = Rect()
        target.getBoundsInScreen(bounds)
        val text = target.text?.toString() ?: ""
        val selStart = target.textSelectionStart
        val selEnd = target.textSelectionEnd
        return FocusedInputSnapshot(
            text = text,
            selectionStart = selStart,
            selectionEnd = selEnd,
            bounds = bounds
        )
    }

    /**
     * Applies a surgical full-text update produced by ContextualTextEditor.
     * Supports setting empty string "" when deleting the last remaining word/sentence.
     */
    fun applySurgicalEdit(
        newFullText: String,
        targetRect: Rect? = null,
        preferredRoot: AccessibilityNodeInfo? = null
    ): Boolean {
        lastTypeVerified = false
        val root = preferredRoot ?: getAppRootNode() ?: getActiveRootNode() ?: rootInActiveWindow ?: return false
        var target = resolveEditableFieldNode(root, targetRect)
        if (target == null && targetRect != null && targetRect.width() > 0 && targetRect.height() > 0) {
            performClickAtRect(targetRect)
            try { Thread.sleep(60) } catch (_: Exception) {}
            val freshRoot = preferredRoot ?: getAppRootNode() ?: getActiveRootNode() ?: rootInActiveWindow
            if (freshRoot != null) {
                target = resolveEditableFieldNode(freshRoot, targetRect)
            }
        }
        target ?: return false

        val normalizedValue = if (newFullText.isEmpty()) {
            ""
        } else {
            com.jarvis.assistant.automation.intelligence.SmartTypingEngine.normalizeTextForTyping(newFullText)
        }

        fun matchesAfterEdit(): Boolean {
            val freshRoot = preferredRoot ?: getAppRootNode() ?: getActiveRootNode() ?: rootInActiveWindow
            val liveNode = freshRoot?.let { resolveEditableFieldNode(it, targetRect) } ?: target
            val actual = liveNode.text?.toString() ?: ""
            return if (normalizedValue.isEmpty()) {
                actual.trim().isEmpty()
            } else {
                com.jarvis.assistant.automation.intelligence.SmartTypingEngine.verifyInjectedText(normalizedValue, actual)
            }
        }

        try {
            target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, normalizedValue)
            }
            val accepted = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            if (accepted) {
                if (matchesAfterEdit()) {
                    lastTypeVerified = true
                    return true
                }
                repeat(3) {
                    try { Thread.sleep(50) } catch (_: Exception) {}
                    if (matchesAfterEdit()) {
                        lastTypeVerified = true
                        return true
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "applySurgicalEdit ACTION_SET_TEXT failed: ${e.message}")
        }

        // Clipboard fallback when non-empty and ACTION_SET_TEXT was ignored
        if (normalizedValue.isNotEmpty()) {
            try {
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                clipboard?.setPrimaryClip(ClipData.newPlainText("JarvisEdit", normalizedValue))
                val existingLen = target.text?.length ?: 0
                if (existingLen > 0) {
                    val selArgs = Bundle().apply {
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, existingLen)
                    }
                    target.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs)
                }
                val pasted = target.performAction(AccessibilityNodeInfo.ACTION_PASTE) ||
                    target.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_PASTE.id)
                if (pasted && matchesAfterEdit()) {
                    lastTypeVerified = true
                    return true
                }
            } catch (e: Exception) {
                Log.w(TAG, "applySurgicalEdit clipboard fallback failed: ${e.message}")
            }
        }
        return false
    }

    private fun resolveEditableFieldNode(
        root: AccessibilityNodeInfo,
        targetRect: Rect?
    ): AccessibilityNodeInfo? {
        fun findEditableSubtree(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            node ?: return null
            if ((node.isEditable || node.className?.toString()?.contains("EditText", true) == true) && !isUrlBarNode(node)) {
                return node
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                val res = findEditableSubtree(child)
                if (res != null) return res
            }
            return null
        }

        if (targetRect != null && targetRect.width() > 0) {
            val node = findNodeCoveringRect(root, targetRect)
            if (node != null) {
                findEditableSubtree(node)?.let { return it }
                var p: AccessibilityNodeInfo? = node
                while (p != null) {
                    if ((p.isEditable || p.className?.toString()?.contains("EditText", true) == true) && !isUrlBarNode(p)) {
                        return p
                    }
                    findEditableSubtree(p)?.let { return it }
                    p = p.parent
                }
            }
        }

        root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { !isUrlBarNode(it) }?.let { return it }
        findNodeWithInputFocus(root)?.takeIf { !isUrlBarNode(it) }?.let { return it }
        findFirstEditableNode(root)?.let { return it }
        try {
            for (w in windows) {
                val r = w.root ?: continue
                val ed = r.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { !isUrlBarNode(it) }
                    ?: findFirstEditableNode(r)
                if (ed != null) return ed
            }
        } catch (_: Exception) {}
        return null
    }

    fun smartEditText(
        newContent: String,
        appendMode: Boolean = true,
        targetSnippetToReplace: String? = null,
        submit: Boolean = false
    ): Boolean {
        return smartTypeText(
            textToType = newContent,
            targetRect = null,
            submit = submit,
            appendMode = appendMode,
            targetSnippetToReplace = targetSnippetToReplace
        )
    }

    fun smartTypeText(
        textToType: String,
        targetRect: Rect? = null,
        submit: Boolean = false,
        appendMode: Boolean = false,
        targetSnippetToReplace: String? = null,
        preferredRoot: AccessibilityNodeInfo? = null
    ): Boolean {
        lastTypeVerified = false
        lastTypeSubmitted = false
        if (textToType.isBlank()) {
            Log.w(TAG, "smartTypeText refused blank input")
            return false
        }
        Log.i(TAG, "smartTypeText starting zero-wait injection (length=${textToType.length}, targeted=${targetRect != null}, submit=$submit, append=$appendMode)")

        val appRoot = preferredRoot ?: getAppRootNode() ?: getActiveRootNode() ?: rootInActiveWindow ?: return false

        fun findEditableSubtree(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            node ?: return null
            if (node.isEditable || node.className?.toString()?.contains("EditText", true) == true) return node
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                val res = findEditableSubtree(child)
                if (res != null) return res
            }
            return null
        }

        fun editableAt(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            if (targetRect != null && targetRect.width() > 0) {
                val node = findNodeCoveringRect(root, targetRect)
                if (node != null) {
                    val childEditable = findEditableSubtree(node)
                    if (childEditable != null) return childEditable
                    var p: AccessibilityNodeInfo? = node
                    while (p != null) {
                        if (p.isEditable || p.className?.toString()?.contains("EditText", true) == true) return p
                        val sibEditable = findEditableSubtree(p)
                        if (sibEditable != null) return sibEditable
                        p = p.parent
                    }
                }
            }
            // Fallback: currently focused input
            val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (focused != null) return focused

            // Next: node with input focus or any editable node
            val withFocus = findNodeWithInputFocus(root)
            if (withFocus != null) return withFocus

            val firstEditable = findFirstEditableNode(root)
            if (firstEditable != null) return firstEditable

            // Across all interactive windows
            try {
                for (w in windows) {
                    val r = w.root ?: continue
                    val ed = r.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: findFirstEditableNode(r)
                    if (ed != null) return ed
                }
            } catch (_: Exception) {}

            return null
        }

        var target = editableAt(appRoot)
        if (target == null) {
            // Only click targetRect to reveal/focus an input field when no editable node is exposed yet
            if (targetRect != null && targetRect.width() > 0 && targetRect.height() > 0) {
                performClickAtRect(targetRect)
                try { Thread.sleep(80) } catch (_: Exception) {}
                val freshRoot = preferredRoot ?: getAppRootNode() ?: getActiveRootNode() ?: rootInActiveWindow
                if (freshRoot != null) {
                    target = editableAt(freshRoot)
                }
            }
        }

        // Normalize Unicode NFC / Bengali characters cleanly before injection
        val normalizedNewText = com.jarvis.assistant.automation.intelligence.SmartTypingEngine.normalizeTextForTyping(textToType)

        // Intelligently compute final text based on existing text in the target node (Point 11)
        val existingText = target?.text?.toString() ?: ""
        val finalTextToInject = when {
            targetSnippetToReplace != null && existingText.contains(targetSnippetToReplace) -> {
                Log.i(TAG, "Non-destructive replacement: replacing '$targetSnippetToReplace' inside existing content")
                existingText.replace(targetSnippetToReplace, normalizedNewText)
            }
            (appendMode || isListContinuation(existingText, normalizedNewText)) && existingText.isNotBlank() -> {
                val trimmedNew = normalizedNewText.trimStart()
                val separator = when {
                    existingText.endsWith("\n") || existingText.endsWith("\t") || existingText.endsWith(" ") -> ""
                    isListContinuation(existingText, normalizedNewText) || existingText.contains("\n") || normalizedNewText.contains("\n") -> "\n"
                    else -> " "
                }
                Log.i(TAG, "Non-destructive append: preserving previous ${existingText.length} chars (sep='${separator.replace("\n", "\\n")}')")
                existingText + separator + trimmedNew
            }
            else -> normalizedNewText
        }

        fun verifyReadBackNow(expected: String): Boolean {
            val freshRoot = preferredRoot ?: getAppRootNode() ?: getActiveRootNode() ?: rootInActiveWindow
            val focusedNow = freshRoot?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            val editableNow = focusedNow?.takeIf { !isUrlBarNode(it) } ?: freshRoot?.let { findFirstEditableNode(it) }
            val actualText = editableNow?.text?.toString()
            if (com.jarvis.assistant.automation.intelligence.SmartTypingEngine.verifyInjectedText(expected, actualText)) {
                return true
            }
            return verifyTextVisibleAnywhere(expected)
        }

        if (target == null) {
            Log.w(TAG, "smartTypeText: No editable node found directly, attempting keyboard/clipboard injection")
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            clipboard?.setPrimaryClip(ClipData.newPlainText("JarvisInput", finalTextToInject))
            // Try focused node in active window
            val focusedNode = rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (focusedNode != null && !isUrlBarNode(focusedNode)) {
                val pasted = focusedNode.performAction(AccessibilityNodeInfo.ACTION_PASTE) ||
                        focusedNode.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_PASTE.id)
                if (pasted) {
                    lastTypeVerified = verifyReadBackNow(finalTextToInject)
                    Log.i(TAG, "smartTypeText fallback paste read-back verified=$lastTypeVerified")
                    return lastTypeVerified
                }
            }
            return false
        }

        fun currentTarget(): AccessibilityNodeInfo? {
            val freshRoot = getActiveRootNode() ?: getAppRootNode() ?: rootInActiveWindow ?: return null
            return editableAt(freshRoot)
        }

        fun setValue(node: AccessibilityNodeInfo, value: String): Boolean {
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
            }
            return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        }

        // Reset submit tracking at entry; only true when submit tap is actually dispatched below.
        lastTypeSubmitted = false

        // 1. Attempt ACTION_SET_TEXT
        var setAccepted = false
        try {
            target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            setAccepted = setValue(target, finalTextToInject)
        } catch (e: Exception) {
            Log.w(TAG, "ACTION_SET_TEXT exception: ${e.message}")
        }

        if (setAccepted) {
            lastTypeVerified = verifyReadBackNow(finalTextToInject)
            if (!lastTypeVerified) {
                repeat(4) {
                    if (lastTypeVerified) return@repeat
                    try { Thread.sleep(55) } catch (_: Exception) {}
                    lastTypeVerified = verifyReadBackNow(finalTextToInject)
                }
            }
            Log.i(TAG, "smartTypeText: ACTION_SET_TEXT accepted, verified=$lastTypeVerified (length=${finalTextToInject.length})")
        }
        if (!setAccepted || !lastTypeVerified) {
            // 2. Fallback: Paste via Clipboard (universal for custom views, WebViews, chat inputs, or silent ACTION_SET_TEXT drop)
            Log.i(TAG, "ACTION_SET_TEXT not verified (accepted=$setAccepted); attempting clipboard paste fallback")
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            try {
                clipboard?.setPrimaryClip(ClipData.newPlainText("JarvisInput", finalTextToInject))
                val pasteTarget = currentTarget() ?: target
                pasteTarget.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                pasteTarget.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                Thread.sleep(70)

                val pasted = pasteTarget.performAction(AccessibilityNodeInfo.ACTION_PASTE) ||
                        pasteTarget.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_PASTE.id)
                if (pasted) {
                    lastTypeVerified = verifyReadBackNow(finalTextToInject)
                    Log.i(TAG, "smartTypeText ACTION_PASTE verified=$lastTypeVerified")
                } else {
                    // Try paste button from selection menu if visible
                    val pasteBtn = findPasteButtonAcrossWindows()
                    if (pasteBtn != null && tapNodeOrParent(pasteBtn)) {
                        lastTypeVerified = verifyReadBackNow(finalTextToInject)
                        Log.i(TAG, "smartTypeText floating paste verified=$lastTypeVerified")
                    } else {
                        // Last ditch: if targetRect was given, try long-press paste
                        if (targetRect != null && targetRect.width() > 0) {
                            if (performLongPressAndPaste(targetRect)) {
                                lastTypeVerified = verifyReadBackNow(finalTextToInject)
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Clipboard paste fallback error: ${e.message}")
            }
        }

        if (submit && lastTypeVerified) {
            var freshSubmitRoot = preferredRoot ?: getAppRootNode() ?: getActiveRootNode() ?: appRoot
            if (isStopOrGeneratingControlActive(freshSubmitRoot)) {
                Log.w(TAG, "smartTypeText submit ABORTED: active Stop/Generating control detected — typing only")
                return lastTypeVerified
            }
            Log.i(TAG, "Submit requested after verified typing — grounding Send/Submit control")
            var submitBtn = findSearchOrSubmitButton(freshSubmitRoot)
            if (submitBtn == null) {
                // Bounded settle poll (up to 120ms) for Messenger Like/Mic icon to swap into Send
                repeat(4) {
                    try { Thread.sleep(30) } catch (_: Exception) {}
                    freshSubmitRoot = preferredRoot ?: getAppRootNode() ?: getActiveRootNode() ?: appRoot
                    if (isStopOrGeneratingControlActive(freshSubmitRoot)) {
                        Log.w(TAG, "smartTypeText submit ABORTED during settle: Stop/Generating active")
                        return lastTypeVerified
                    }
                    submitBtn = findSearchOrSubmitButton(freshSubmitRoot)
                    if (submitBtn != null) return@repeat
                }
            }
            val resolvedSubmitBtn = submitBtn
            if (resolvedSubmitBtn != null && !isStopGeneratingNode(resolvedSubmitBtn)) {
                val submitBounds = Rect()
                resolvedSubmitBtn.getBoundsInScreen(submitBounds)
                val tapped = SendClickGuard.withSingleClick("send_submit") {
                    if (submitBounds.width() > 0 && submitBounds.height() > 0) {
                        performClickAtRect(submitBounds) || tapNodeOrParent(resolvedSubmitBtn)
                    } else {
                        tapNodeOrParent(resolvedSubmitBtn)
                    }
                }
                lastTypeSubmitted = tapped
            }
        }

        return lastTypeVerified
    }

    fun clearFocusedInputText(): Boolean {
        val appRoot = getAppRootNode() ?: getActiveRootNode() ?: rootInActiveWindow ?: return false
        val target = appRoot.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?.takeIf { !isUrlBarNode(it) && (it.isEditable || it.className?.toString()?.contains("EditText", true) == true) }
            ?: findNodeWithInputFocus(appRoot)?.takeIf { !isUrlBarNode(it) }
            ?: findFirstEditableNode(appRoot)?.takeIf { !isUrlBarNode(it) }
            ?: return false
        return try {
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
            }
            target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        } catch (_: Exception) {
            false
        }
    }

    fun submitFocusedInput(): Boolean {
        val freshSubmitRoot = getAppRootNode() ?: getActiveRootNode() ?: rootInActiveWindow ?: return false
        if (isStopOrGeneratingControlActive(freshSubmitRoot)) {
            Log.w(TAG, "submitFocusedInput aborted: active Stop/Generating control visible")
            return false
        }
        val submitBtn = findSearchOrSubmitButton(freshSubmitRoot) ?: return false
        if (isStopGeneratingNode(submitBtn)) return false
        val submitBounds = Rect()
        submitBtn.getBoundsInScreen(submitBounds)
        return SendClickGuard.withSingleClick("dictation_send_submit") {
            if (submitBounds.width() > 0 && submitBounds.height() > 0) {
                performClickAtRect(submitBounds) || tapNodeOrParent(submitBtn)
            } else {
                tapNodeOrParent(submitBtn)
            }
        }
    }

    private fun performLongPressAndPaste(targetRect: Rect): Boolean {
        val clickX = targetRect.centerX().toFloat()
        val clickY = targetRect.centerY().toFloat()
        val path = Path().apply { moveTo(clickX, clickY) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 450))
            .build()
        try {
            dispatchGesture(gesture, null, null)
        } catch (e: Exception) {
            Log.e(TAG, "Long-press gesture dispatch failed: ${e.message}")
            return false
        }

        // Active polling: wait for Android floating text selection toolbar to appear (up to 450ms)
        val startTime = System.currentTimeMillis()
        var pasteNode: AccessibilityNodeInfo? = null
        while (System.currentTimeMillis() - startTime < 450L) {
            try { Thread.sleep(50) } catch (_: Exception) {}
            pasteNode = findPasteButtonAcrossWindows()
            if (pasteNode != null) break
        }

        if (pasteNode != null) {
            Log.i(TAG, "Found native Paste popup menu item: ${pasteNode.text ?: pasteNode.contentDescription}")
            val clicked = clickNodeAndTap(pasteNode)
            try { Thread.sleep(80) } catch (_: Exception) {}
            return clicked
        }
        return false
    }

    private fun findPasteButtonAcrossWindows(): AccessibilityNodeInfo? {
        val pasteKeywords = listOf("paste", "चिपकाएं", "पेस्ट", "paste from clipboard", "insert")
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                for (window in windows) {
                    val root = window.root ?: continue
                    val found = searchNodeForKeywords(root, pasteKeywords)
                    if (found != null) return found
                }
            }
        } catch (e: Exception) {
            Log.d(TAG, "Error inspecting windows for paste button: ${e.message}")
        }
        val appRoot = getAppRootNode() ?: getActiveRootNode() ?: return null
        return searchNodeForKeywords(appRoot, pasteKeywords)
    }

    private fun searchNodeForKeywords(node: AccessibilityNodeInfo, keywords: List<String>): AccessibilityNodeInfo? {
        val text = node.text?.toString()?.lowercase(Locale.ROOT) ?: ""
        val desc = node.contentDescription?.toString()?.lowercase(Locale.ROOT) ?: ""
        val vid = node.viewIdResourceName?.lowercase(Locale.ROOT) ?: ""

        for (kw in keywords) {
            if (text == kw || desc == kw || text.contains(kw) || desc.contains(kw) || vid.contains(kw)) {
                if (node.isClickable || node.parent?.isClickable == true) {
                    return if (node.isClickable) node else node.parent
                }
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = searchNodeForKeywords(child, keywords)
            if (found != null) return found
        }
        return null
    }

    /**
     * Searches across ALL active windows — specifically including TYPE_INPUT_METHOD (Gboard) —
     * for a clipboard suggestion chip or paste action button.
     */
    private fun findClipboardChipAcrossAllWindows(textToType: String): AccessibilityNodeInfo? {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                // Priority 1: Check Input Method window (Gboard/keyboard strip)
                for (window in windows) {
                    if (window.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
                        val root = window.root ?: continue
                        val found = findClipboardSuggestionChip(root, textToType)
                        if (found != null) {
                            Log.i(TAG, "Found clipboard suggestion chip in TYPE_INPUT_METHOD window!")
                            return found
                        }
                    }
                }
                // NOTE: other windows (Chrome page, menus, omnibox suggestions) are intentionally NOT searched:
                // matching generic "chip"/"suggestion" ids there caused random mis-taps.
            }
        } catch (e: Exception) {
            Log.d(TAG, "Error searching windows for clipboard chip: ${e.message}")
        }
        return null
    }

    private fun findClipboardSuggestionChip(node: AccessibilityNodeInfo, textToType: String): AccessibilityNodeInfo? {
        val snippet = textToType.take(8).lowercase(Locale.ROOT)
        val text = node.text?.toString()?.lowercase(Locale.ROOT) ?: ""
        val desc = node.contentDescription?.toString()?.lowercase(Locale.ROOT) ?: ""
        val vid = node.viewIdResourceName?.lowercase(Locale.ROOT) ?: ""

        val isChipMatch = (vid.contains("clipboard") || desc.contains("clipboard") ||
            (snippet.length >= 3 && (text.contains(snippet) || desc.contains(snippet))))

        if (isChipMatch && (node.isClickable || node.parent?.isClickable == true)) {
            return if (node.isClickable) node else node.parent
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findClipboardSuggestionChip(child, textToType)
            if (found != null) return found
        }
        return null
    }

    /** True for Chrome's address bar / omnibox / NTP search box. Page prompts must NEVER be typed here. */
    fun isUrlBarNode(node: AccessibilityNodeInfo?): Boolean {
        if (node == null) return false
        val vid = node.viewIdResourceName?.lowercase(Locale.ROOT) ?: ""
        return vid.contains("url_bar") || vid.contains("omnibox") ||
               vid.contains("location_bar") || vid.contains("search_box_text")
    }

    /** True while the soft keyboard (an input-method window) is on screen. */
    fun isKeyboardVisible(): Boolean {
        return try {
            windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        } catch (e: Exception) {
            false
        }
    }

    /** Result of the last smartTypeText call: true only if the typed text was READ BACK from the screen. */
    @Volatile
    var lastTypeVerified: Boolean = false

    /** True when the last smartTypeText call dispatched a verified Submit/Send tap. */
    @Volatile
    var lastTypeSubmitted: Boolean = false

    /**
     * Reads the real screen (application windows only; NOT the keyboard, so the Gboard clipboard chip
     * cannot cause a false positive; NOT the URL bar) and checks whether the start of [text] is visible.
     * Uses bounded node count + deadline so deep WebView DOMs (e.g. ChatGPT) cannot cause 25s timeouts.
     */
    fun verifyTextVisibleAnywhere(text: String): Boolean {
        val snippet = text.trim().take(24).lowercase(Locale.ROOT)
        if (snippet.length < 3) return true
        val deadlineMs = System.currentTimeMillis() + 450L
        var visited = 0
        fun scan(n: AccessibilityNodeInfo, depth: Int): Boolean {
            if (depth > 28 || visited >= 350 || System.currentTimeMillis() > deadlineMs) return false
            visited++
            if (!isUrlBarNode(n)) {
                val t = n.text?.toString()?.lowercase(Locale.ROOT) ?: ""
                val d = n.contentDescription?.toString()?.lowercase(Locale.ROOT) ?: ""
                if (t.contains(snippet) || d.contains(snippet)) return true
            }
            for (i in 0 until n.childCount) {
                val c = n.getChild(i) ?: continue
                if (scan(c, depth + 1)) return true
            }
            return false
        }
        repeat(2) { pass ->
            visited = 0
            try {
                for (w in windows) {
                    if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
                    val r = w.root ?: continue
                    if (scan(r, 0)) return true
                }
            } catch (e: Exception) {
                Log.d(TAG, "verifyTextVisibleAnywhere error: ${e.message}")
            }
            if (pass == 0 && System.currentTimeMillis() < deadlineMs) {
                try { Thread.sleep(110) } catch (_: Exception) {}
            }
        }
        return false
    }

    fun findFirstEditableNode(node: AccessibilityNodeInfo, allowUrlBar: Boolean = false): AccessibilityNodeInfo? {
        var visited = 0
        fun visit(n: AccessibilityNodeInfo, depth: Int): AccessibilityNodeInfo? {
            if (depth > 28 || visited >= 400) return null
            visited++
            if ((n.isEditable || n.className?.toString()?.contains("EditText") == true) &&
                (allowUrlBar || !isUrlBarNode(n))
            ) {
                return n
            }
            for (i in 0 until n.childCount) {
                val child = n.getChild(i) ?: continue
                val res = visit(child, depth + 1)
                if (res != null) return res
            }
            return null
        }
        return visit(node, 0)
    }

    fun isMessagingApp(packageName: String?): Boolean {
        val pkg = packageName?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (pkg.isEmpty()) return false
        return pkg in setOf(
            "com.whatsapp",
            "com.whatsapp.w4b",
            "com.imo.android.imoim",
            "org.telegram.messenger",
            "org.thunderdog.challegram",
            "com.instagram.android",
            "com.facebook.orca",
            "com.discord",
            "com.reddit.frontpage",
            "org.thoughtcrime.securesms",
            "com.snapchat.android",
            "com.viber.voip",
            "com.google.android.apps.messaging",
            "com.samsung.android.messaging"
        )
    }

    fun dispatchMultiTouchTap(cx: Float, cy: Float): Boolean {
        return try {
            val dm = resources.displayMetrics
            val safeX = cx.coerceIn(2f, (dm.widthPixels - 3).coerceAtLeast(2).toFloat())
            val safeY = cy.coerceIn(2f, (dm.heightPixels - 3).coerceAtLeast(2).toFloat())
            val path1 = Path().apply { moveTo(safeX, safeY) }
            val path2 = Path().apply { moveTo((safeX + 1.5f).coerceAtMost(dm.widthPixels - 2f), (safeY + 1.5f).coerceAtMost(dm.heightPixels - 2f)) }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path1, 0L, 48L))
                .addStroke(GestureDescription.StrokeDescription(path2, 6L, 48L))
                .build()
            dispatchGesture(gesture, null, null)
        } catch (e: Exception) {
            Log.w(TAG, "dispatchMultiTouchTap failed: ${e.message}")
            false
        }
    }

    fun clickSendOrSubmitControl(): Boolean {
        val root = getAppRootNode() ?: getActiveRootNode() ?: rootInActiveWindow ?: return false
        if (isStopOrGeneratingControlActive(root)) {
            Log.w(TAG, "clickSendOrSubmitControl aborted: active Stop/Generating control present")
            return false
        }
        val submitBtn = findSearchOrSubmitButton(root) ?: return false
        if (isStopGeneratingNode(submitBtn)) return false
        val bounds = Rect()
        submitBtn.getBoundsInScreen(bounds)
        return SendClickGuard.withSingleClick("send_submit") {
            if (bounds.width() > 0 && bounds.height() > 0) {
                performClickAtRect(bounds) || tapNodeOrParent(submitBtn)
            } else {
                tapNodeOrParent(submitBtn)
            }
        }
    }

    fun isStopOrGeneratingControlActive(root: AccessibilityNodeInfo?): Boolean {
        val deadline = System.currentTimeMillis() + 280L
        var visited = 0
        fun scan(node: AccessibilityNodeInfo, depth: Int): Boolean {
            if (depth > 28 || visited >= 400 || System.currentTimeMillis() > deadline) return false
            visited++
            if (isStopGeneratingNode(node)) return true
            for (i in 0 until node.childCount) {
                val c = node.getChild(i) ?: continue
                if (scan(c, depth + 1)) return true
            }
            return false
        }
        if (root != null && scan(root, 0)) return true
        val activeRootPkg = root?.packageName?.toString().orEmpty()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            try {
                for (w in windows) {
                    if (System.currentTimeMillis() > deadline) break
                    val wRoot = w.root ?: continue
                    val pkg = wRoot.packageName?.toString().orEmpty()
                    if (pkg == applicationContext.packageName || w.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue
                    if (activeRootPkg.isNotBlank() && pkg.isNotBlank() && pkg != activeRootPkg) continue
                    visited = 0
                    if (scan(wRoot, 0)) return true
                }
            } catch (_: Exception) {}
        }
        return false
    }

    private fun isStopGeneratingNode(node: AccessibilityNodeInfo): Boolean {
        if (!node.isClickable && node.parent?.isClickable != true && !node.isVisibleToUser) return false
        val desc = node.contentDescription?.toString()?.trim()?.lowercase(Locale.ROOT) ?: ""
        val text = node.text?.toString()?.trim()?.lowercase(Locale.ROOT) ?: ""
        val vid = node.viewIdResourceName?.trim()?.lowercase(Locale.ROOT) ?: ""
        val combined = "$desc $text $vid"
        if (combined.contains("stop ad") || combined.contains("stop notification") ||
            combined.contains("stop tracking") || combined.contains("stop sharing")
        ) {
            return false
        }
        if (combined.contains("stop generating") || combined.contains("stop generation") ||
            combined.contains("stop streaming") || combined.contains("stop response") ||
            combined.contains("cancel generation") || combined.contains("stop_generating") ||
            combined.contains("stop_button") || combined.contains("cancel_button")
        ) {
            return true
        }
        if (text == "stop" || desc == "stop" || desc == "⏹" || desc == "■" || text == "⏹" || text == "■") {
            return node.isClickable || node.parent?.isClickable == true ||
                vid.contains("send") || vid.contains("action") || vid.contains("composer") || vid.contains("submit")
        }
        return false
    }

    private fun findSearchOrSubmitButton(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (isStopOrGeneratingControlActive(node)) {
            Log.w(TAG, "findSearchOrSubmitButton aborted: an active Stop/Generating control is visible")
            return null
        }
        return findSubmitButtonInTree(node, 0, intArrayOf(0)) ?: findSendButtonByPosition()
    }

    /** Depth-first search for a named send/generate/submit button, explicitly excluding attach/add/+ and Stop or quick-reaction buttons. */
    private fun findSubmitButtonInTree(node: AccessibilityNodeInfo, depth: Int = 0, visitedCount: IntArray = intArrayOf(0)): AccessibilityNodeInfo? {
        if (depth > 28 || visitedCount[0] >= 400) return null
        visitedCount[0]++
        if (isStopGeneratingNode(node)) {
            return null
        }
        val desc = node.contentDescription?.toString()?.lowercase() ?: ""
        val text = node.text?.toString()?.lowercase() ?: ""
        val vid = node.viewIdResourceName?.lowercase() ?: ""

        val explicitlySend = desc.contains("send") || desc.contains("submit") || text == "send" || text == "submit" || vid.contains("send")
        // EXPLICITLY EXCLUDE attachment / add-media / plus / stop / cancel / emoji / sticker / mic / quick-reaction buttons — these are NOT submit buttons
        val isExcludedControl = desc.contains("attach") || desc.contains("add file") ||
                desc.contains("add media") || desc.contains("add image") ||
                desc.contains("add attachment") || desc.contains("add photo") ||
                desc.contains("upload") || desc.contains("insert") ||
                desc.contains("stop") || desc.contains("cancel") || desc.contains("abort") ||
                desc.contains("emoji") || desc.contains("emoticon") || desc.contains("sticker") ||
                desc.contains("gif") || desc.contains("choose an emoji") ||
                (!explicitlySend && (desc.contains("mic") || desc.contains("voice"))) ||
                desc.contains("camera") || desc.contains("gallery") ||
                desc.contains("like") || desc.contains("thumbs up") || desc.contains("reaction") ||
                desc.contains("⭐️") || desc.contains("👍") || text.contains("⭐️") || text.contains("👍") ||
                text == "+" || text == "add" || text == "stop" || text == "cancel" ||
                text.contains("emoji") || text.contains("sticker") || text.contains("gif") ||
                vid.contains("attach") || vid.contains("add_media") ||
                vid.contains("add_file") || vid.contains("add_photo") ||
                vid.contains("media_button") || vid.contains("plus_button") ||
                vid.contains("emoji") || vid.contains("sticker") || vid.contains("gif") ||
                (!explicitlySend && (vid.contains("mic") || vid.contains("voice"))) ||
                vid.contains("camera") || vid.contains("gallery") || vid.contains("like") ||
                vid.contains("stop") || vid.contains("cancel")
        if (isExcludedControl) {
            // Don't match this node, still inspect siblings cleanly through recursion
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                val found = findSubmitButtonInTree(child, depth + 1, visitedCount)
                if (found != null) return found
            }
            return null
        }

        val isMatch = desc.contains("send") || desc.contains("submit") || desc.contains("generate") ||
                desc.contains("send prompt") || desc.contains("send message") || desc.contains("ask anything") ||
                desc.contains("create image") || desc.contains("create video") ||
                desc.contains("run") || desc.contains("done") || desc.contains("apply") ||
                desc.contains("go") || desc.contains("search") || desc.contains("enter") ||
                desc == "→" || desc == "↑" || desc == "▶" || desc.contains("arrow") ||
                text == "send" || text == "go" || text == "generate" || text == "create" ||
                text == "submit" || text == "done" || text == "search" || text == "run" || text == "↑" ||
                vid.contains("send_button") || vid.contains("send_btn") ||
                vid.contains("search_button") || vid.contains("search_go_btn") ||
                vid.contains("submit_button") || vid.contains("generate_button") ||
                vid.contains("action_button") || vid.contains("btn_send")

        if (isMatch && (node.isClickable || node.parent?.isClickable == true)) {
            return node
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findSubmitButtonInTree(child, depth + 1, visitedCount)
            if (found != null) return found
        }
        return null
    }

    /**
     * Position-based fallback: finds the send/generate button by its position relative to the
     * active composer/editable field (works both when the soft keyboard raises the composer and
     * at the bottom-right corner of the screen).
     */
    private fun findSendButtonByPosition(): AccessibilityNodeInfo? {
        val root = getAppRootNode() ?: getActiveRootNode() ?: return null
        val displayMetrics = resources.displayMetrics
        val screenW = displayMetrics.widthPixels
        val screenH = displayMetrics.heightPixels

        val editableNode = findFirstEditableNode(root, allowUrlBar = false)
        val editableRect = Rect().also { editableNode?.getBoundsInScreen(it) }
        val hasEditableAboveBottom = editableNode != null &&
            editableRect.width() > 0 &&
            editableRect.bottom > 0 &&
            editableRect.top < (screenH * 0.88f)
        val keyboardOpen = isKeyboardVisible()

        val searchLeft = (screenW * 0.50f).toInt()
        val searchTop = when {
            hasEditableAboveBottom -> (editableRect.top - 140).coerceAtLeast((screenH * 0.25f).toInt())
            keyboardOpen -> (screenH * 0.35f).toInt()
            else -> (screenH * 0.72f).toInt()
        }
        val searchBottom = when {
            hasEditableAboveBottom -> (editableRect.bottom + 140).coerceAtMost(screenH)
            else -> screenH
        }

        val candidates = mutableListOf<Pair<AccessibilityNodeInfo, Rect>>()

        fun collectCandidates(node: AccessibilityNodeInfo, depth: Int = 0, visited: IntArray = intArrayOf(0)) {
            if (depth > 28 || visited[0] >= 400) return
            visited[0]++
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            val clickableOrParent = node.isClickable || node.parent?.isClickable == true
            if (clickableOrParent && !node.isEditable &&
                bounds.left >= searchLeft && bounds.top >= searchTop && bounds.bottom <= searchBottom &&
                bounds.width() in 24..480 && bounds.height() in 24..280) {
                val desc = node.contentDescription?.toString()?.lowercase() ?: ""
                val text = node.text?.toString()?.lowercase() ?: ""
                val vid = node.viewIdResourceName?.lowercase() ?: ""
                val explicitlySend = desc.contains("send") || desc.contains("submit") || text == "send" || text == "submit" || vid.contains("send")
                // Exclude attach/voice/mic/stop/cancel/emoji/sticker/gif/quick-reaction buttons
                val isExcluded = desc.contains("attach") ||
                        (!explicitlySend && (desc.contains("mic") || desc.contains("voice"))) ||
                        desc.contains("emoji") || desc.contains("emoticon") ||
                        desc.contains("camera") || desc.contains("sticker") || desc.contains("gif") ||
                        desc.contains("gallery") ||
                        desc.contains("like") || desc.contains("thumbs up") || desc.contains("reaction") ||
                        desc.contains("⭐️") || desc.contains("👍") || text.contains("⭐️") || text.contains("👍") ||
                        desc.contains("stop") || desc.contains("cancel") || desc.contains("abort") ||
                        text.contains("stop") || text.contains("cancel") ||
                        (!explicitlySend && (vid.contains("mic") || vid.contains("voice"))) ||
                        vid.contains("attach") ||
                        vid.contains("emoji") || vid.contains("sticker") || vid.contains("gif") ||
                        vid.contains("like") ||
                        vid.contains("stop") || vid.contains("cancel") ||
                        isStopGeneratingNode(node)
                if (!isExcluded) {
                    candidates.add(Pair(node, bounds))
                }
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { collectCandidates(it, depth + 1, visited) }
            }
        }
        collectCandidates(root)

        if (hasEditableAboveBottom) {
            val editableCy = editableRect.centerY()
            return candidates.maxWithOrNull(
                compareBy<Pair<AccessibilityNodeInfo, Rect>>(
                    { -kotlin.math.abs(it.second.centerY() - editableCy) / 60 },
                    { it.second.right }
                )
            )?.first
        }

        // Pick the rightmost button (send/generate is always at far right)
        return candidates.maxByOrNull { it.second.right }?.first
    }

    fun performSystemGesture(gesture: String): Boolean {
        return when (gesture.lowercase()) {
            "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
            "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
            "recents" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
            "notifications" -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
            else -> false
        }
    }

    /**
     * Point 9: Deep scrollable page scraper and clipboard exporter.
     * Collects all text structurally from top to bottom, handles scrolling across articles/lists,
     * deduplicates lines, sets into system ClipboardManager, and verifies read-back.
     */
    fun scrapeAndCopyPageText(startAnchor: String? = null, endAnchor: String? = null, maxScrolls: Int = 8): String {
        val collectedLines = mutableListOf<String>()
        val seenLineHashes = mutableSetOf<Int>()
        var recordingStarted = startAnchor.isNullOrBlank()

        fun extractTextFromTree(node: AccessibilityNodeInfo?) {
            if (node == null) return
            val text = node.text?.toString()?.trim()
            if (!text.isNullOrBlank() && text.length >= 2) {
                if (!recordingStarted && startAnchor != null && text.contains(startAnchor, ignoreCase = true)) {
                    recordingStarted = true
                }
                if (recordingStarted) {
                    val hash = text.hashCode()
                    if (seenLineHashes.add(hash)) {
                        collectedLines.add(text)
                    }
                    if (endAnchor != null && text.contains(endAnchor, ignoreCase = true)) {
                        return
                    }
                }
            }
            for (i in 0 until node.childCount) {
                extractTextFromTree(node.getChild(i))
            }
        }

        // Initial screen pass
        val initialRoot = getAppRootNode() ?: getActiveRootNode() ?: rootInActiveWindow
        extractTextFromTree(initialRoot)

        // Find scrollable container for multi-page extraction
        fun findScrollable(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (node == null) return null
            if (node.isScrollable || node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD }) return node
            for (i in 0 until node.childCount) {
                val found = findScrollable(node.getChild(i))
                if (found != null) return found
            }
            return null
        }

        var scrollCount = 0
        while (scrollCount < maxScrolls) {
            val currentRoot = getAppRootNode() ?: getActiveRootNode() ?: rootInActiveWindow ?: break
            val scrollable = findScrollable(currentRoot) ?: break
            val scrolled = scrollable.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            if (!scrolled) break
            scrollCount++
            try { Thread.sleep(350) } catch (_: Exception) {}
            val freshRoot = getAppRootNode() ?: getActiveRootNode() ?: rootInActiveWindow ?: break
            extractTextFromTree(freshRoot)

            if (endAnchor != null && collectedLines.any { it.contains(endAnchor, ignoreCase = true) }) {
                break
            }
        }

        if (collectedLines.isEmpty()) {
            return "No text could be extracted from the active screen."
        }

        val fullText = collectedLines.joinToString("\n\n")
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        if (clipboard == null) {
            return "Clipboard service is not available on this device."
        }

        clipboard.setPrimaryClip(ClipData.newPlainText("JarvisScrapedText", fullText))
        val readBack = clipboard.primaryClip?.getItemAt(0)?.text?.toString() ?: ""
        val verified = readBack.isNotEmpty()

        return if (verified) {
            "Successfully copied ${collectedLines.size} text sections (${fullText.length} characters) across $scrollCount scrolls to clipboard."
        } else {
            "Text extracted (${fullText.length} characters), but clipboard verification failed."
        }
    }

    /**
     * Point 9.1: Universal paste from clipboard into focused/target input.
     */
    fun smartPasteFromClipboard(targetRect: Rect? = null): Boolean {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val clipText = clipboard?.primaryClip?.getItemAt(0)?.text?.toString()
        if (clipText.isNullOrBlank()) {
            Log.w(TAG, "smartPasteFromClipboard: Clipboard is empty")
            return false
        }
        return smartTypeText(clipText, targetRect, submit = false, appendMode = false)
    }

    /**
     * Point 10: Seamless screenshot capture and persistence.
     * Uses hardware frame capture or native AccessibilityService.takeScreenshot (Android 11+),
     * saves to Pictures/Jarvis with timestamped naming, registers with MediaStore,
     * and falls back to GLOBAL_ACTION_TAKE_SCREENSHOT.
     */
    fun takeAndSaveScreenshot(customTitle: String? = null): String {
        val timeStamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
        val fileName = if (!customTitle.isNullOrBlank()) {
            "Jarvis_${customTitle.trim().replace("\\s+".toRegex(), "_")}_$timeStamp.jpg"
        } else {
            "Jarvis_Screenshot_$timeStamp.jpg"
        }

        // Try getting bitmap from native accessibility capture
        var capturedBitmap: Bitmap? = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val latch = java.util.concurrent.CountDownLatch(1)
            takeScreenCapture { bmp ->
                capturedBitmap = bmp
                latch.countDown()
            }
            try { latch.await(1500L, java.util.concurrent.TimeUnit.MILLISECONDS) } catch (_: Exception) {}
        }

        if (capturedBitmap != null) {
            try {
                val picturesDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)
                val jarvisDir = File(picturesDir, "Jarvis").apply { if (!exists()) mkdirs() }
                val targetFile = File(jarvisDir, fileName)

                FileOutputStream(targetFile).use { out ->
                    capturedBitmap!!.compress(Bitmap.CompressFormat.JPEG, 92, out)
                    out.flush()
                }

                // Register with MediaStore so visible in Gallery
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Jarvis")
                }
                contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                capturedBitmap?.recycle()

                return "Screenshot captured and saved to Pictures/Jarvis/$fileName (${targetFile.length() / 1024} KB)."
            } catch (e: Exception) {
                Log.e(TAG, "Failed saving screenshot to file: ${e.message}")
            }
        }

        // Fallback: Global Accessibility Action (Android 9 / API 28+)
        val triggered = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT)
        } else {
            false
        }
        return if (triggered) {
            "Screenshot captured via system service."
        } else {
            "Unable to capture screenshot. Please verify permissions."
        }
    }

    data class CloseAppOutcome(
        val success: Boolean,
        val verifiedRemoved: Boolean,
        val message: String
    )

    /**
     * Opens Android Recents, locates the target app card (or Clear All when requested),
     * swipes it off Recents, verifies disappearance, kills background processes if permitted,
     * and returns cleanly to the Home screen.
     */
    suspend fun closeAppFromRecents(
        targetQuery: String,
        resolvedPackage: String? = null,
        resolvedLabel: String? = null
    ): CloseAppOutcome {
        val cleanQuery = targetQuery.trim()
        val displayLabel = resolvedLabel?.takeIf { it.isNotBlank() } ?: cleanQuery.ifBlank { "অ্যাপ" }
        val isCloseAll = cleanQuery == "__ALL__"
        val (screenW, screenH) = getRealScreenDimensions()

        com.jarvis.assistant.ui.agent.TaskProgressOverlay.beginAutomationPassThroughAwait()
        try {
            val openedRecents = performGlobalAction(GLOBAL_ACTION_RECENTS)
            if (!openedRecents) {
                return CloseAppOutcome(false, false, "রিসেন্ট / মিনিমাইজ স্ক্রিন ওপেন করা যায়নি।")
            }

            // Wait briefly for SystemUI / Launcher Recents view tree to populate
            var nodes: List<RecentsNodeCandidate> = emptyList()
            for (waitTry in 0..5) {
                kotlinx.coroutines.delay(if (waitTry == 0) 360L else 180L)
                nodes = snapshotRecentsNodes()
                if (nodes.isNotEmpty() && RecentsCardMatcher.isLikelyRecentsScreen(nodes)) {
                    break
                }
            }

            val layoutKind = RecentsCardMatcher.detectRecentsLayout(nodes, screenW, screenH)

            if (isCloseAll) {
                var clearBtn = RecentsCardMatcher.findClearAllButton(nodes)
                if (clearBtn == null) {
                    // On Pixel/Stock Android, "Clear all" sits at the far left of horizontal Recents carousel
                    for (swipeLeft in 0 until 2) {
                        swipeAwait(
                            screenW * 0.22f, screenH * 0.50f,
                            screenW * 0.86f, screenH * 0.50f,
                            240L
                        )
                        kotlinx.coroutines.delay(320L)
                        nodes = snapshotRecentsNodes()
                        clearBtn = RecentsCardMatcher.findClearAllButton(nodes)
                        if (clearBtn != null) break
                    }
                }
                if (clearBtn != null) {
                    val tapped = clickAtAwait(clearBtn.centerX.toFloat(), clearBtn.centerY.toFloat())
                    kotlinx.coroutines.delay(380L)
                    performGlobalAction(GLOBAL_ACTION_HOME)
                    return if (tapped) {
                        CloseAppOutcome(true, true, "মিনিমাইজ থেকে সব রিসেন্ট অ্যাপ সফলভাবে বন্ধ করা হয়েছে।")
                    } else {
                        CloseAppOutcome(false, false, "'Clear all' বাটনে ট্যাপ করা যায়নি।")
                    }
                }
                performGlobalAction(GLOBAL_ACTION_HOME)
                return CloseAppOutcome(false, false, "রিসেন্ট স্ক্রিনে 'Clear all' বাটন খুঁজে পাওয়া যায়নি।")
            }

            // Search visible Recents card, scrolling grid vertically (MIUI) or swiping carousel horizontally
            var matchedCard = RecentsCardMatcher.findMatchingCard(
                nodes = nodes,
                targetQuery = cleanQuery,
                resolvedPackage = resolvedPackage,
                resolvedLabel = resolvedLabel,
                screenWidth = screenW,
                screenHeight = screenH
            )

            if (matchedCard == null) {
                for (scanStep in 0 until 3) {
                    if (layoutKind == RecentsLayoutKind.GRID_2_COLUMN) {
                        val sy = if (scanStep < 2) screenH * 0.70f else screenH * 0.28f
                        val ey = if (scanStep < 2) screenH * 0.28f else screenH * 0.72f
                        swipeAwait(screenW * 0.50f, sy, screenW * 0.50f, ey, 250L)
                    } else {
                        val sx = if (scanStep < 2) screenW * 0.25f else screenW * 0.78f
                        val ex = if (scanStep < 2) screenW * 0.80f else screenW * 0.20f
                        swipeAwait(sx, screenH * 0.48f, ex, screenH * 0.48f, 240L)
                    }
                    kotlinx.coroutines.delay(340L)
                    nodes = snapshotRecentsNodes()
                    matchedCard = RecentsCardMatcher.findMatchingCard(
                        nodes = nodes,
                        targetQuery = cleanQuery,
                        resolvedPackage = resolvedPackage,
                        resolvedLabel = resolvedLabel,
                        screenWidth = screenW,
                        screenHeight = screenH
                    )
                    if (matchedCard != null) break
                }
            }

            if (matchedCard == null) {
                if (!resolvedPackage.isNullOrBlank() && resolvedPackage != packageName) {
                    try {
                        val am = getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
                        am?.killBackgroundProcesses(resolvedPackage)
                    } catch (_: Exception) {}
                }
                performGlobalAction(GLOBAL_ACTION_HOME)
                return CloseAppOutcome(
                    success = false,
                    verifiedRemoved = false,
                    message = "মিনিমাইজ লিস্টে $displayLabel অ্যাপটি পাওয়া যায়নি — সম্ভবত আগেই বন্ধ করা আছে।"
                )
            }

            var removed = false
            for (attempt in 0..1) {
                val liveNodes = snapshotRecentsNodes()
                val liveLayout = RecentsCardMatcher.detectRecentsLayout(liveNodes, screenW, screenH)
                val cardNow = RecentsCardMatcher.findMatchingCard(
                    nodes = liveNodes,
                    targetQuery = cleanQuery,
                    resolvedPackage = resolvedPackage,
                    resolvedLabel = resolvedLabel,
                    screenWidth = screenW,
                    screenHeight = screenH
                ) ?: matchedCard
                val traj = RecentsCardMatcher.computeSwipeToDismiss(
                    card = cardNow,
                    screenWidth = screenW,
                    screenHeight = screenH,
                    attemptIndex = attempt,
                    layoutKind = if (liveNodes.isNotEmpty()) liveLayout else layoutKind
                )
                swipeAwait(traj.startX, traj.startY, traj.endX, traj.endY, traj.durationMs)
                kotlinx.coroutines.delay(450L)

                var remaining = RecentsCardMatcher.findMatchingCard(
                    nodes = snapshotRecentsNodes(),
                    targetQuery = cleanQuery,
                    resolvedPackage = resolvedPackage,
                    resolvedLabel = resolvedLabel,
                    screenWidth = screenW,
                    screenHeight = screenH
                )
                if (remaining != null && (remaining.supportsDismissAction || cardNow.supportsDismissAction)) {
                    if (tryDismissRecentsNodeByAction(remaining) || tryDismissRecentsNodeByAction(cardNow)) {
                        kotlinx.coroutines.delay(360L)
                        remaining = RecentsCardMatcher.findMatchingCard(
                            nodes = snapshotRecentsNodes(),
                            targetQuery = cleanQuery,
                            resolvedPackage = resolvedPackage,
                            resolvedLabel = resolvedLabel,
                            screenWidth = screenW,
                            screenHeight = screenH
                        )
                    }
                }
                if (remaining == null) {
                    removed = true
                    break
                }
            }

            if (!resolvedPackage.isNullOrBlank() && resolvedPackage != packageName) {
                try {
                    val am = getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
                    am?.killBackgroundProcesses(resolvedPackage)
                } catch (_: Exception) {}
            }

            performGlobalAction(GLOBAL_ACTION_HOME)
            return if (removed) {
                CloseAppOutcome(
                    success = true,
                    verifiedRemoved = true,
                    message = "স্যার, মিনিমাইজ (Recents) থেকে $displayLabel সম্পূর্ণভাবে ক্লোজ করা হয়েছে।"
                )
            } else {
                CloseAppOutcome(
                    success = false,
                    verifiedRemoved = false,
                    message = "$displayLabel কার্ডটি সোয়াইপ করা হয়েছিল, তবে এখনও রিসেন্ট লিস্টে দেখাচ্ছে (লক করা থাকতে পারে)।"
                )
            }
        } finally {
            com.jarvis.assistant.ui.agent.TaskProgressOverlay.endAutomationPassThrough()
        }
    }

    private fun tryDismissRecentsNodeByAction(card: RecentsNodeCandidate): Boolean {
        val rootList = try {
            windows?.mapNotNull { it.root }?.takeIf { it.isNotEmpty() }
                ?: listOfNotNull(getActiveRootNode(), rootInActiveWindow)
        } catch (_: Exception) {
            listOfNotNull(getActiveRootNode(), rootInActiveWindow)
        }
        val targetRect = Rect(card.left, card.top, card.right, card.bottom)

        fun visitAndDismiss(node: AccessibilityNodeInfo?): Boolean {
            if (node == null) return false
            val rect = Rect()
            node.getBoundsInScreen(rect)
            val supportsDismiss = try {
                node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_DISMISS }
            } catch (_: Exception) {
                false
            }
            if (supportsDismiss && rect == targetRect) {
                if (node.performAction(AccessibilityNodeInfo.ACTION_DISMISS)) {
                    return true
                }
            }
            for (i in 0 until node.childCount) {
                if (visitAndDismiss(node.getChild(i))) return true
            }
            return false
        }

        return rootList.any { visitAndDismiss(it) }
    }

    internal suspend fun swipeAwait(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long
    ): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        val path = Path().apply {
            moveTo(startX, startY)
            lineTo(endX, endY)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs.coerceIn(120L, 900L)))
            .build()
        return dispatchGestureAwait(gesture, 1_800L)
    }

    private fun snapshotRecentsNodes(): List<RecentsNodeCandidate> {
        val list = mutableListOf<RecentsNodeCandidate>()
        var idx = 0
        val rootList = try {
            windows?.mapNotNull { it.root }?.takeIf { it.isNotEmpty() }
                ?: listOfNotNull(getActiveRootNode(), rootInActiveWindow)
        } catch (_: Exception) {
            listOfNotNull(getActiveRootNode(), rootInActiveWindow)
        }

        fun visit(node: AccessibilityNodeInfo?) {
            if (node == null) return
            val rect = Rect()
            node.getBoundsInScreen(rect)
            val txt = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val vid = node.viewIdResourceName?.trim().orEmpty()
            val pkg = node.packageName?.toString()?.trim().orEmpty()
            val supportsDismiss = try {
                node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_DISMISS }
            } catch (_: Exception) {
                false
            }
            if ((txt.isNotEmpty() || desc.isNotEmpty() || vid.contains("snapshot", true) ||
                    vid.contains("task", true) || vid.contains("clear", true) || supportsDismiss) &&
                rect.width() > 0 && rect.height() > 0
            ) {
                list += RecentsNodeCandidate(
                    index = idx++,
                    label = txt,
                    contentDescription = desc,
                    viewId = vid,
                    packageName = pkg,
                    left = rect.left,
                    top = rect.top,
                    right = rect.right,
                    bottom = rect.bottom,
                    isClickable = node.isClickable,
                    supportsDismissAction = supportsDismiss
                )
            }
            for (i in 0 until node.childCount) {
                visit(node.getChild(i))
            }
        }

        rootList.forEach { visit(it) }
        return list
    }
}
