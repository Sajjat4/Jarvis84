package com.jarvis.assistant.automation.accessibility

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.util.Log
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.automation.command.JarvisCommand
import com.jarvis.assistant.background.JarvisConversationService
import com.jarvis.assistant.ui.permission.AccessibilityPromptActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Coordinates prompting the user to enable JarvisAccessibilityService when a requested
 * action requires screen/UI automation, detects enabling live within ~250ms, navigates
 * back cleanly from Settings, speaks confirmation aloud, and auto-resumes pending tasks.
 */
object AccessibilityPromptCoordinator {

    private const val TAG = "A11yPromptCoord"
    private const val TASK_TTL_MS = 180_000L
    private const val PROMPT_COOLDOWN_MS = 6_000L
    private const val POLL_INTERVAL_MS = 250L
    private const val MAX_WATCHER_DURATION_MS = 180_000L

    data class PendingAccessibilityTask(
        val description: String,
        val createdAtMs: Long = System.currentTimeMillis(),
        val resumeAction: (suspend (Context) -> Unit)? = null
    )

    @Volatile
    private var pendingTask: PendingAccessibilityTask? = null

    @Volatile
    private var lastPromptAtMs: Long = 0L

    private val resumeDispatchedForWait = AtomicBoolean(false)
    private var watcherJob: Job? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    fun hasPendingTask(): Boolean {
        val task = pendingTask ?: return false
        return System.currentTimeMillis() - task.createdAtMs <= TASK_TTL_MS
    }

    fun peekPendingDescription(): String? =
        pendingTask?.takeIf { System.currentTimeMillis() - it.createdAtMs <= TASK_TTL_MS }?.description

    fun clearPendingTask() {
        pendingTask = null
        watcherJob?.cancel()
        watcherJob = null
        resumeDispatchedForWait.set(false)
    }

    /**
     * Stores a pending task and launches either the guided Accessibility Prompt dialog
     * (or Android Accessibility Settings directly when requested) alongside a 250ms
     * live activation watcher.
     */
    fun requestEnableAccessibility(
        context: Context,
        taskDescription: String,
        command: JarvisCommand? = null,
        openSettingsDirectly: Boolean = false,
        customResume: (suspend (Context) -> Unit)? = null
    ) {
        val resumeBlock: (suspend (Context) -> Unit)? = when {
            customResume != null -> customResume
            command != null -> {
                { appCtx ->
                    val app = appCtx.applicationContext as? JarvisApp ?: JarvisApp.instance
                    val resultMsg = app.commandExecutor.execute(command)
                    if (resultMsg.isNotBlank()) {
                        JarvisConversationService.speakNotification(resultMsg)
                    }
                }
            }
            else -> null
        }

        pendingTask = PendingAccessibilityTask(
            description = taskDescription.ifBlank { "অ্যাক্সেসিবিলিটি টাস্ক সম্পন্ন করা" },
            createdAtMs = System.currentTimeMillis(),
            resumeAction = resumeBlock
        )
        resumeDispatchedForWait.set(false)
        startWatcher(context.applicationContext)

        val now = System.currentTimeMillis()
        if (now - lastPromptAtMs >= PROMPT_COOLDOWN_MS) {
            lastPromptAtMs = now
            if (openSettingsDirectly) {
                try {
                    val settingsIntent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(settingsIntent)
                } catch (_: Exception) {
                    AccessibilityPromptActivity.start(context, taskDescription)
                }
            } else {
                AccessibilityPromptActivity.start(context, taskDescription)
            }
        } else {
            Log.d(TAG, "Accessibility prompt suppressed within cooldown; updated pending task: $taskDescription")
        }
    }

    /**
     * Polls Android Settings & [JarvisAccessibilityService.isEnabled] every 250ms while
     * the user is enabling Accessibility so JARVIS reacts the instant the toggle turns on.
     */
    fun startWatcher(context: Context) {
        val appCtx = context.applicationContext
        if (watcherJob?.isActive == true) return
        resumeDispatchedForWait.set(false)
        watcherJob = scope.launch {
            val startedAt = System.currentTimeMillis()
            while (isActive && System.currentTimeMillis() - startedAt < MAX_WATCHER_DURATION_MS) {
                if (isAccessibilityEffectivelyEnabled(appCtx) && JarvisAccessibilityService.instance != null) {
                    handleAccessibilityActivated(appCtx)
                    break
                }
                delay(POLL_INTERVAL_MS)
            }
        }
    }

    /**
     * Called automatically by [JarvisAccessibilityService.onServiceConnected].
     */
    fun consumeAndResumePendingTask(context: Context) {
        handleAccessibilityActivated(context.applicationContext)
    }

    private fun handleAccessibilityActivated(appContext: Context) {
        if (!resumeDispatchedForWait.compareAndSet(false, true)) return
        watcherJob?.cancel()
        watcherJob = null

        val task = pendingTask
        pendingTask = null
        val isTaskFresh = task != null && (System.currentTimeMillis() - task.createdAtMs <= TASK_TTL_MS)

        Log.i(TAG, "Accessibility live activation detected (freshTask=$isTaskFresh, desc='${task?.description.orEmpty()}')")
        scope.launch {
            delay(120L)
            try {
                AccessibilityPromptActivity.dismissIfOpen()
                navigateOutOfSettingsIfStillThere()
                if (isTaskFresh && task?.resumeAction != null) {
                    JarvisConversationService.speakNotification(
                        "অ্যাক্সেসিবিলিটি পারমিশন চালু হয়েছে, স্যার। আমি এখনি কাজটি সম্পন্ন করছি।"
                    )
                    delay(100L)
                    task.resumeAction.invoke(appContext)
                } else {
                    val hasActiveAuto = JarvisConversationService.notifyAccessibilityEnabledAndMaybeResume()
                    if (!hasActiveAuto) {
                        JarvisConversationService.speakNotification(
                            "অ্যাক্সেসিবিলিটি পারমিশন চালু হয়েছে, স্যার। এখন আমি কাজ করতে প্রস্তুত।"
                        )
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed handling live accessibility activation: ${e.message}", e)
            }
        }
    }

    private suspend fun navigateOutOfSettingsIfStillThere() {
        val service = JarvisAccessibilityService.instance ?: return
        repeat(2) {
            val pkg = service.getActiveRootNode()?.packageName?.toString()?.lowercase().orEmpty()
            val inSettings = pkg.contains("settings") || pkg.contains("permissioncontroller")
            if (!inSettings) return
            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            delay(180L)
        }
    }

    private fun isAccessibilityEffectivelyEnabled(context: Context): Boolean {
        if (JarvisAccessibilityService.isEnabled()) return true
        return try {
            val enabledServices = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ).orEmpty()
            enabledServices.contains(context.packageName, ignoreCase = true)
        } catch (_: Exception) {
            false
        }
    }
}

