package com.jarvis.assistant.automation.command

import android.content.Context
import android.util.Log
import com.jarvis.assistant.automation.accessibility.AccessibilityPromptCoordinator
import com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService
import com.jarvis.assistant.automation.ads.AdControlManager
import com.jarvis.assistant.automation.canvas.CanvasDesignManager
import com.jarvis.assistant.automation.phone.PhoneControlManager
import com.jarvis.assistant.automation.teaching.TeachingModeManager
import com.jarvis.assistant.automation.network.NetworkRecoveryManager
import com.jarvis.assistant.automation.state.CentralTaskStateManager
import com.jarvis.assistant.automation.state.TaskExecutionState
import com.jarvis.assistant.automation.state.VerificationOutcome
import com.jarvis.assistant.automation.verification.ExecutionVerificationEngine
import com.jarvis.assistant.automation.verification.PostConditionResult
import com.jarvis.assistant.automation.verification.PreConditionResult
import com.jarvis.assistant.automation.video.VideoEditingAutomationManager
import com.jarvis.assistant.automation.whatsapp.WhatsAppAssistant
import com.jarvis.assistant.automation.youtube.YouTubeAutomationManager
import com.jarvis.assistant.data.memory.MemoryManager
import com.jarvis.assistant.data.memory.TaskProjectManager
import com.jarvis.assistant.util.AppLauncher
import com.jarvis.assistant.util.PermissionHelper
import com.jarvis.assistant.vision.ScreenCaptureManager
import com.jarvis.assistant.vision.ScreenSharePromptActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

class CommandExecutor(
    private val context: Context,
    private val phoneManager: PhoneControlManager,
    private val youtubeManager: YouTubeAutomationManager,
    private val whatsappAssistant: WhatsAppAssistant,
    private val memoryManager: MemoryManager
) {
    companion object {
        private const val TAG = "CommandExecutor"
    }

    private val videoEditingManager by lazy { VideoEditingAutomationManager.getInstance(context) }
    private val canvasDesignManager by lazy { CanvasDesignManager.getInstance(context) }
    private val teachingManager by lazy { TeachingModeManager.getInstance(context) }
    private val projectManager by lazy { TaskProjectManager.getInstance(context) }

    suspend fun execute(command: JarvisCommand): String = withContext(Dispatchers.Default) {
        Log.i(TAG, "Executing command: $command")
        if (shouldBypassCentralPipeline(command)) {
            return@withContext executeRaw(command)
        }

        val intentName = command::class.simpleName ?: "COMMAND"
        val label = describeCommand(command)
        val requiresNet = requiresNetworkFor(command)
        val isIrreversible = isIrreversibleCommand(command)
        val requiresWifi = command is JarvisCommand.DownloadApk

        // Queue offline / cellular-disallowed network tasks instead of pretending success
        if (requiresNet && !NetworkRecoveryManager.isNetworkCurrentlyPermitted()) {
            val task = CentralTaskStateManager.startTask(
                command = label,
                intent = intentName,
                requiresNetwork = true,
                isIrreversible = isIrreversible
            )
            NetworkRecoveryManager.queuePendingTask(
                taskId = task.taskId,
                command = label,
                intent = intentName,
                lastError = "No permitted internet connection available",
                isIrreversible = isIrreversible,
                requiresWifi = requiresWifi
            )
            return@withContext if (isIrreversible) {
                "ইন্টারনেট নেই। '$label' নিরাপদ রাখার জন্য স্থগিত রাখা হয়েছে; নেটওয়ার্ক ফিরলে পাঠানোর আগে আপনার অনুমতি নেওয়া হবে।"
            } else {
                "ইন্টারনেট সংযোগ নেই। '$label' পেন্ডিং কিউতে রাখা হয়েছে; নেটওয়ার্ক ফিরে এলেই স্বয়ংক্রিয়ভাবে সম্পন্ন করা হবে।"
            }
        }

        val pipelineResult = ExecutionVerificationEngine.runVerifiedPipeline(
            command = label,
            intent = intentName,
            planSummary = "Verifying prerequisites for $intentName",
            requiresNetwork = requiresNet,
            isIrreversible = isIrreversible,
            verificationRetries = if (command is JarvisCommand.OpenApp || command is JarvisCommand.OpenCloneApp) 2 else 1,
            preConditionCheck = { evaluatePreConditions(command, intentName) },
            executeAction = { executeRaw(command) },
            postConditionCheck = { rawOutput -> evaluatePostConditions(command, rawOutput) }
        )
        pipelineResult.value ?: pipelineResult.summary
    }

    private fun shouldBypassCentralPipeline(command: JarvisCommand): Boolean = when (command) {
        is JarvisCommand.OpenApp,
        is JarvisCommand.OpenCloneApp,
        is JarvisCommand.StopAutomation,
        is JarvisCommand.PauseTask,
        is JarvisCommand.GoToBackground,
        is JarvisCommand.ConfirmAction,
        is JarvisCommand.DisambiguationChoice,
        is JarvisCommand.ResolveMissingApp,
        is JarvisCommand.RepeatLastTask,
        is JarvisCommand.WhatDoYouRemember,
        is JarvisCommand.RecallBirthday,
        is JarvisCommand.RecallFavoriteSong,
        is JarvisCommand.RecallRoutine,
        is JarvisCommand.ListDownloadableApps,
        is JarvisCommand.UninstallApp,
        is JarvisCommand.OpenAccessibilityPopup,
        is JarvisCommand.UnsendLastMessage,
        is JarvisCommand.ResumePausedTask,
        is JarvisCommand.OpenJarvisHome,
        is JarvisCommand.AdjustJarvisSetting,
        is JarvisCommand.CreateMotionVideo -> true // VideoCreationCoordinator manages its own detailed CentralTaskState lifecycle
        else -> false
    }

    private fun requiresNetworkFor(command: JarvisCommand): Boolean = when (command) {
        is JarvisCommand.PlayYouTube,
        is JarvisCommand.SearchYouTube,
        is JarvisCommand.OpenWebUrls,
        is JarvisCommand.SearchWeb,
        is JarvisCommand.WhatsAppMessage,
        is JarvisCommand.WhatsAppCall,
        is JarvisCommand.DownloadApk,
        is JarvisCommand.CreateWebsite,
        is JarvisCommand.GenerateMarketing,
        is JarvisCommand.SmartBrowse -> true
        else -> false
    }

    private fun isIrreversibleCommand(command: JarvisCommand): Boolean = when (command) {
        is JarvisCommand.WhatsAppMessage,
        is JarvisCommand.WhatsAppCall,
        is JarvisCommand.WhatsAppDeleteMessage,
        is JarvisCommand.PhoneCall -> true
        else -> false
    }

    private fun describeCommand(command: JarvisCommand): String = when (command) {
        is JarvisCommand.OpenApp -> "Open ${command.packageName}"
        is JarvisCommand.CloseApp -> if (command.appName == "__ALL__") "Close all minimized apps" else "Close ${command.appName} from Recents"
        is JarvisCommand.OpenCloneApp -> "Open clone ${command.appName}"
        is JarvisCommand.PlayYouTube -> "Play ${command.query} on YouTube"
        is JarvisCommand.SearchYouTube -> "Search YouTube: ${command.query}"
        is JarvisCommand.OpenWebUrls -> "Open ${command.urls.firstOrNull().orEmpty()}"
        is JarvisCommand.SearchWeb -> "Search Web: ${command.query}"
        is JarvisCommand.PhoneCall -> "Call ${command.contactOrNumber}"
        is JarvisCommand.WhatsAppMessage -> "WhatsApp message to ${command.contact}"
        is JarvisCommand.WhatsAppCall -> "WhatsApp call ${command.contact}"
        is JarvisCommand.DownloadApk -> "Download APK: ${command.appNameOrUrl}"
        is JarvisCommand.SmartTypeInActiveApp -> "Type in ${command.targetApp ?: "active app"}"
        is JarvisCommand.ContextualTextEdit -> "Edit text: ${command.instruction.take(40)}"
        is JarvisCommand.NaturalComposeMessage -> "Compose message to ${command.plan.recipientHint ?: command.plan.targetApp ?: "active chat"}"
        is JarvisCommand.SmartBrowse -> "Smart Browser: ${command.url}"
        else -> command::class.simpleName ?: "Automation Task"
    }

    private fun evaluatePreConditions(command: JarvisCommand, intentName: String): PreConditionResult {
        return when (command) {
            is JarvisCommand.TakeScreenshot,
            is JarvisCommand.ClipboardCopy,
            is JarvisCommand.ClipboardPaste,
            is JarvisCommand.SmartEditText,
            is JarvisCommand.ContextualTextEdit,
            is JarvisCommand.NaturalComposeMessage,
            is JarvisCommand.SkipAd,
            is JarvisCommand.CloseApp -> {
                if (JarvisAccessibilityService.instance == null) {
                    PreConditionResult(true, "accessibility_precheck", "Accessibility prompt will be requested if unavailable")
                } else {
                    PreConditionResult(true, "accessibility_precheck", "Accessibility service active")
                }
            }
            is JarvisCommand.DownloadApk -> {
                if (NetworkRecoveryManager.currentPolicy().wifiOnlyDownloads && !NetworkRecoveryManager.isWifiConnected.value) {
                    PreConditionResult(false, "wifi_only_policy", "Wi-Fi Only Downloads is enabled in Settings; connect to Wi-Fi to download.")
                } else {
                    PreConditionResult(true, "network_precheck", "Network policy satisfied")
                }
            }
            else -> PreConditionResult(true, "pre_check_${intentName.lowercase()}", "Pre-conditions satisfied")
        }
    }

    private suspend fun evaluatePostConditions(command: JarvisCommand, rawOutput: String): PostConditionResult {
        val lower = rawOutput.lowercase()
        val obviousFailure = listOf(
            "could not", "failed", "unable to", "not found", "error", "missing",
            "পারমিশন", "বন্ধ", "যায়নি", "পাওয়া যায়নি", "ব্যর্থ", "চালু করুন"
        ).any { lower.contains(it) } && !lower.contains("স্বয়ংক্রিয়ভাবে")

        if (obviousFailure) {
            return PostConditionResult(
                outcome = VerificationOutcome.VERIFIED_FAILURE,
                checkName = "command_output_check",
                detail = rawOutput
            )
        }

        if (command is JarvisCommand.OpenApp) {
            val a11y = JarvisAccessibilityService.instance
            if (a11y != null) {
                return ExecutionVerificationEngine.verifyForegroundPackage(
                    expectedPackage = command.packageName,
                    timeoutMs = 1800L,
                    pollIntervalMs = 200L,
                    foregroundPackageProvider = { a11y.getActiveRootNode()?.packageName?.toString() },
                    isAppInstalledProvider = { true }
                )
            }
            return PostConditionResult(
                outcome = VerificationOutcome.PARTIAL_SUCCESS,
                checkName = "launch_intent_check",
                detail = "$rawOutput (enable Accessibility for foreground confirmation)"
            )
        }

        if (command is JarvisCommand.PlayYouTube || command is JarvisCommand.SearchYouTube) {
            val a11y = JarvisAccessibilityService.instance
            if (a11y != null) {
                val fg = ExecutionVerificationEngine.verifyForegroundPackage(
                    expectedPackage = "youtube",
                    timeoutMs = 1500L,
                    pollIntervalMs = 200L,
                    foregroundPackageProvider = { a11y.getActiveRootNode()?.packageName?.toString() },
                    isAppInstalledProvider = { true }
                )
                if (fg.outcome == VerificationOutcome.VERIFIED_SUCCESS) return fg
            }
        }

        return PostConditionResult(
            outcome = VerificationOutcome.VERIFIED_SUCCESS,
            checkName = "post_execution_check",
            detail = rawOutput
        )
    }

    private suspend fun executeRaw(command: JarvisCommand): String = withContext(Dispatchers.Default) {
        when (command) {
            // YouTube
            is JarvisCommand.PlayYouTube -> {
                val resolvedSong = memoryManager.resolveSongQuery(command.query)
                memoryManager.trackSongPlay(resolvedSong)
                youtubeManager.playVideo(resolvedSong)
            }
            is JarvisCommand.SearchYouTube -> youtubeManager.searchYouTube(command.query)
            is JarvisCommand.PauseMedia -> youtubeManager.pausePlayback()
            is JarvisCommand.ResumeMedia -> youtubeManager.resumePlayback()
            is JarvisCommand.NextMedia -> youtubeManager.nextMedia()
            is JarvisCommand.PreviousMedia -> youtubeManager.previousMedia()
            is JarvisCommand.SubscribeChannel -> youtubeManager.subscribeToChannel()
            is JarvisCommand.ToggleFullscreen -> youtubeManager.toggleFullscreen()
            is JarvisCommand.SkipAd -> {
                val service = JarvisAccessibilityService.instance
                if (service == null) {
                    AccessibilityPromptCoordinator.requestEnableAccessibility(
                        context = context,
                        taskDescription = "অ্যাড স্কিপ ও কন্ট্রোল করা",
                        command = command
                    )
                    "অ্যাড স্কিপ করতে অ্যাক্সেসিবিলিটি চালু করুন। সেটিংস থেকে চালু করলেই আমি সাথে সাথে অ্যাড স্কিপ করবো।"
                } else {
                    AdControlManager.inspectAndHandleAds(
                        service = service,
                        root = service.getActiveRootNode() ?: service.rootInActiveWindow,
                        forceManual = true
                    ).message
                }
            }
            is JarvisCommand.SetAutoAdSkip -> {
                val prefs = (context.applicationContext as? com.jarvis.assistant.JarvisApp)?.preferences
                    ?: com.jarvis.assistant.data.preferences.AppPreferences(context)
                prefs.isAutoAdSkipEnabled = command.enabled
                if (command.enabled) {
                    if (JarvisAccessibilityService.instance == null) {
                        AccessibilityPromptCoordinator.requestEnableAccessibility(
                            context = context,
                            taskDescription = "অটো অ্যাড স্কিপ চালু রাখা",
                            command = command
                        )
                    }
                    "অটো অ্যাড স্কিপ চালু করা হয়েছে। YouTube বা অন্যান্য অ্যাপে স্কিপযোগ্য অ্যাড এলে আমি স্বয়ংক্রিয়ভাবে স্কিপ করবো।"
                } else {
                    "অটো অ্যাড স্কিপ বন্ধ করা হয়েছে।"
                }
            }

            // Phone Controls
            is JarvisCommand.Flash -> phoneManager.setFlashlight(command.enabled)
            is JarvisCommand.Brightness -> {
                if (command.isRelative) {
                    phoneManager.adjustBrightness(command.delta > 0)
                } else {
                    phoneManager.setBrightnessPercent(command.level)
                }
            }
            is JarvisCommand.Volume -> {
                if (command.isRelative) {
                    phoneManager.adjustVolume(command.delta > 0)
                } else {
                    phoneManager.setVolumePercent(command.level)
                }
            }
            is JarvisCommand.OpenApp -> {
                val jarvisApp = com.jarvis.assistant.JarvisApp.instance
                when (val outcome = jarvisApp.highPriorityAppLaunchQueue.enqueueAndAwait(command.packageName)) {
                    is com.jarvis.assistant.automation.intelligence.HighPriorityLaunchOutcome.Launched -> {
                        com.jarvis.assistant.automation.agent.AgentTaskEngine.notifyForegroundAppSwitch(outcome.app.packageName)
                        "Opening ${outcome.app.appName}."
                    }
                    is com.jarvis.assistant.automation.intelligence.HighPriorityLaunchOutcome.DisabledApp -> {
                        outcome.promptMessage
                    }
                    is com.jarvis.assistant.automation.intelligence.HighPriorityLaunchOutcome.DisambiguationRequired -> {
                        outcome.promptMessage
                    }
                    is com.jarvis.assistant.automation.intelligence.HighPriorityLaunchOutcome.RouteWebsite -> {
                        com.jarvis.assistant.automation.agent.AgentTaskEngine.notifyForegroundAppSwitch("chrome")
                        "Opening ${outcome.website.url}."
                    }
                    else -> {
                        // Secondary fallback through PhoneControlManager package matcher
                        val res = phoneManager.openApp(command.packageName)
                        com.jarvis.assistant.automation.agent.AgentTaskEngine.notifyForegroundAppSwitch(command.packageName)
                        jarvisApp.conversationContextManager.recordTaskStarted("open:${command.packageName}")
                        res
                    }
                }
            }
            is JarvisCommand.CloseApp -> {
                val service = JarvisAccessibilityService.instance
                if (service == null) {
                    AccessibilityPromptCoordinator.requestEnableAccessibility(
                        context = context,
                        taskDescription = "মিনিমাইজ থেকে অ্যাপ বন্ধ করা",
                        command = command
                    )
                    "মিনিমাইজ থেকে অ্যাপ বন্ধ করতে অ্যাক্সেসিবিলিটি সার্ভিস চালু করুন।"
                } else {
                    val isAll = command.appName == "__ALL__"
                    val resolved = if (isAll) null else AppLauncher.resolvePackageForApp(context, command.appName)
                    val outcome = withContext(Dispatchers.IO) {
                        service.closeAppFromRecents(
                            targetQuery = command.appName,
                            resolvedPackage = resolved?.packageName,
                            resolvedLabel = resolved?.label
                        )
                    }
                    outcome.message
                }
            }
            is JarvisCommand.OpenWebUrls -> {
                val first = command.urls.firstOrNull()
                if (first != null) {
                    com.jarvis.assistant.JarvisApp.instance.conversationContextManager.setActiveTarget(
                        appName = first,
                        websiteUrl = first
                    )
                    com.jarvis.assistant.automation.agent.AgentTaskEngine.notifyForegroundAppSwitch("chrome")
                }
                phoneManager.openMultipleUrls(command.urls)
            }
            is JarvisCommand.SmartBrowse -> {
                com.jarvis.assistant.browser.JarvisBrowserActivity.start(
                    context = context,
                    url = command.url,
                    goal = command.goal.orEmpty(),
                    autoStart = command.autoRun
                )
                "JARVIS Smart Browser চালু হয়েছে: ${command.url}"
            }
            is JarvisCommand.PhoneCall -> phoneManager.makePhoneCall(command.contactOrNumber)
            is JarvisCommand.SearchWeb -> phoneManager.searchWeb(command.query)

            // WhatsApp
            is JarvisCommand.WhatsAppMessage -> whatsappAssistant.sendMessageDirectly(command.contact, command.message)
            is JarvisCommand.WhatsAppCall -> whatsappAssistant.makeCall(command.contact, command.video)
            is JarvisCommand.WhatsAppDeleteMessage -> whatsappAssistant.deleteLastMessage(command.contact, command.forEveryone)
            is JarvisCommand.ConfirmAction -> {
                if (videoEditingManager.getPendingExportReview() != null) {
                    videoEditingManager.confirmAndExport(command.confirmed)
                } else if (command.confirmed) {
                    whatsappAssistant.confirmAndSend()
                } else {
                    whatsappAssistant.cancelDraft()
                }
            }
            is JarvisCommand.DisambiguationChoice -> {
                val jarvisApp = context.applicationContext as? com.jarvis.assistant.JarvisApp
                val pendingApps = jarvisApp?.conversationContextManager?.snapshot()?.pendingDisambiguationCandidates.orEmpty()
                if (pendingApps.isNotEmpty()) {
                    val idx = command.choice.trim().toIntOrNull()?.minus(1)
                    val picked = if (idx != null && idx in pendingApps.indices) {
                        pendingApps[idx]
                    } else {
                        pendingApps.firstOrNull {
                            it.appName.contains(command.choice, ignoreCase = true)
                        }
                    }
                    if (picked != null) {
                        jarvisApp?.conversationContextManager?.setPendingDisambiguation(emptyList())
                        jarvisApp?.directAppLauncher?.launchExactRecord(picked)
                        jarvisApp?.conversationContextManager?.setActiveTarget(picked.appName, picked.packageName)
                        "Opening ${picked.appName}."
                    } else {
                        "Please tell me the exact app name or number."
                    }
                } else {
                    whatsappAssistant.handleDisambiguationChoice(command.choice)
                }
            }

            // Memory
            is JarvisCommand.Remember -> memoryManager.rememberFact(command.text)
            is JarvisCommand.Forget -> memoryManager.forgetFact(command.query)
            is JarvisCommand.WhatDoYouRemember -> memoryManager.getWhatDoYouRemember()
            is JarvisCommand.RecallBirthday -> memoryManager.getBirthdayResponse()
            is JarvisCommand.RecallFavoriteSong -> memoryManager.getFavoriteSongResponse()
            is JarvisCommand.RecallRoutine -> memoryManager.getRoutineResponse()
            is JarvisCommand.GoToBackground -> "Going to background."

            // Point 10: Screenshot Capture
            is JarvisCommand.TakeScreenshot -> {
                val service = JarvisAccessibilityService.instance
                if (service == null) {
                    AccessibilityPromptCoordinator.requestEnableAccessibility(
                        context = context,
                        taskDescription = "স্ক্রিনশট ক্যাপচার করা",
                        command = command
                    )
                    "স্ক্রিনশট নেওয়ার জন্য অ্যাক্সেসিবিলিটি পারমিশন দরকার। চালু করার সাথে সাথেই আমি স্ক্রিনশট নেবো।"
                } else {
                    service.takeAndSaveScreenshot(command.customTitle)
                }
            }

            // Point 9: Clipboard Copy & Deep Page Scraping
            is JarvisCommand.ClipboardCopy -> {
                val service = JarvisAccessibilityService.instance
                if (service == null) {
                    AccessibilityPromptCoordinator.requestEnableAccessibility(
                        context = context,
                        taskDescription = "স্ক্রিন থেকে টেক্সট কপি করা",
                        command = command
                    )
                    "স্ক্রিনের লেখা কপি করার জন্য অ্যাক্সেসিবিলিটি পারমিশন চালু করুন।"
                } else {
                    service.scrapeAndCopyPageText(command.startAnchor, command.endAnchor)
                }
            }

            // Point 9.1: Clipboard Paste
            is JarvisCommand.ClipboardPaste -> {
                val service = JarvisAccessibilityService.instance
                if (service == null) {
                    AccessibilityPromptCoordinator.requestEnableAccessibility(
                        context = context,
                        taskDescription = "ক্লিপবোর্ড থেকে পেস্ট করা",
                        command = command
                    )
                    "পেস্ট করার জন্য অ্যাক্সেসিবিলিটি পারমিশন চালু করুন।"
                } else {
                    val pasted = service.smartPasteFromClipboard()
                    if (pasted) "Pasted from clipboard." else "Unable to paste into current field."
                }
            }

            // Point 11: Non-Destructive Text Appending
            is JarvisCommand.SmartEditText -> {
                val service = JarvisAccessibilityService.instance
                if (service == null) {
                    AccessibilityPromptCoordinator.requestEnableAccessibility(
                        context = context,
                        taskDescription = "অ্যাপে টেক্সট এডিট করা",
                        command = command
                    )
                    "টেক্সট এডিট করার জন্য অ্যাক্সেসিবিলিটি পারমিশন চালু করুন।"
                } else {
                    val ok = service.smartEditText(
                        newContent = command.text,
                        appendMode = command.append,
                        targetSnippetToReplace = command.targetSnippet
                    )
                    if (ok) "Text updated cleanly without modifying previous content." else "Could not edit text."
                }
            }

            // Point 5: Clone / Dual App Launch
            is JarvisCommand.OpenCloneApp -> {
                val res = AppLauncher.openAppResult(context, command.appName, command.appNumber)
                when (res) {
                    is AppLauncher.OpenAppResult.Success -> "Opening ${if (command.appNumber == 2) "clone" else "main"} ${res.app.label}."
                    is AppLauncher.OpenAppResult.MultipleFound -> "Found multiple versions. Opening ${res.matches.first().label}."
                    is AppLauncher.OpenAppResult.NotFound -> "Could not find a clone version of '${command.appName}'."
                    is AppLauncher.OpenAppResult.Failure -> "Failed to open clone app due to device profile restrictions."
                }
            }

            // Point 6: System Settings & Permissions
            is JarvisCommand.OpenSystemSetting -> phoneManager.openSystemSetting(command.settingQuery)
            is JarvisCommand.CheckPermissions -> phoneManager.checkDevicePermissions()

            // Autonomous Motion Video Creation
            is JarvisCommand.CreateMotionVideo -> {
                com.jarvis.assistant.ui.video.VideoCreationStudioActivity.start(
                    context = context,
                    topic = command.topic,
                    script = command.rawScript,
                    durationSec = command.durationSec,
                    language = command.language,
                    autoRun = true
                )
                "আমি '${command.topic}' নিয়ে অটোনোমাস মোশন ভিডিও তৈরি শুরু করেছি। স্টুডিও স্ক্রিনে অগ্রগতি দেখা যাচ্ছে।"
            }

            is JarvisCommand.FixVideoError -> {
                val errorRepo = com.jarvis.assistant.automation.video.motion.VideoErrorRepository.getInstance(context)
                val latest = errorRepo.getLatestUnresolvedError()
                if (latest == null) {
                    com.jarvis.assistant.ui.video.VideoCreationStudioActivity.start(context = context, autoRun = false)
                    "কোনো অমীমাংসিত ভিডিও এরর পাওয়া যায়নি। অটোনোমাস মডেল ফেইলওভার ও ব্যাকআপ প্ল্যানার সক্রিয় রয়েছে।"
                } else {
                    val repair = com.jarvis.assistant.automation.video.motion.VideoAutoRepairManager.repairAndBuildRequest(
                        context = context,
                        errorRecord = latest
                    )
                    com.jarvis.assistant.ui.video.VideoCreationStudioActivity.start(
                        context = context,
                        topic = repair.repairedRequest.topic,
                        script = repair.repairedRequest.rawScriptOrNotes,
                        durationSec = repair.repairedRequest.targetDurationSeconds,
                        language = repair.repairedRequest.language,
                        autoRun = true
                    )
                    "স্যার, সেভ করা ভিডিও এরর (${latest.stageName} ${latest.progressPercent}%) বিশ্লেষণ করে ফিক্স করা হয়েছে: ${repair.summaryBn}। এখন ভিডিও তৈরি পুনরায় শুরু হচ্ছে।"
                }
            }

            // Zero-Interruption Autonomous Mode Toggle
            is JarvisCommand.SetAutonomousExecutionMode -> {
                val prefs = (context.applicationContext as? com.jarvis.assistant.JarvisApp)?.preferences
                    ?: com.jarvis.assistant.data.preferences.AppPreferences(context)
                prefs.uninterruptedAutonomousMode = command.enabled
                if (command.enabled) {
                    "স্যার, ফুল অটোনোমাস এক্সিকিউশন মোড সক্রিয় করা হয়েছে। এখন থেকে কোনো কাজ দিলে আমি বারবার জিজ্ঞাসা না করে সরাসরি নিজে থেকে শেষ করবো।"
                } else {
                    "স্যার, অটোনোমাস মোড সাধারণ অবস্থায় ফিরিয়ে আনা হয়েছে।"
                }
            }

            // Direct APK Downloader (Bypasses Google Play Store & Ads)
            is JarvisCommand.DownloadApk -> {
                val dlResult = withContext(Dispatchers.IO) {
                    val apkMgr = com.jarvis.assistant.automation.apk.AutonomousApkManager(context)
                    apkMgr.resolveAndDownloadApk(command.appNameOrUrl)
                }
                dlResult.message
            }

            // Autonomous Website Creation Engine
            is JarvisCommand.CreateWebsite -> {
                com.jarvis.assistant.ui.web.AutonomousWebsiteStudioActivity.start(
                    context = context,
                    topic = command.topic,
                    category = command.category,
                    autoGenerate = true
                )
                "স্যার, আমি '${command.topic}'-এর জন্য আধুনিক রেসপনসিভ ওয়েবসাইট এবং স্বয়ংক্রিয় মার্কেটিং প্ল্যান তৈরি শুরু করেছি। স্টুডিও স্ক্রিন ওপেন হয়েছে।"
            }

            // Autonomous Marketing Campaign Engine
            is JarvisCommand.GenerateMarketing -> {
                com.jarvis.assistant.ui.web.AutonomousWebsiteStudioActivity.start(
                    context = context,
                    topic = command.websiteOrProject,
                    autoGenerate = true
                )
                "স্যার, আমি '${command.websiteOrProject}'-এর জন্য সম্পূর্ণ ডিজিটাল মার্কেটিং ও সোশ্যাল মিডিয়া ক্যাম্পেইন প্রস্তুত করছি।"
            }

            // Point 2: Video Editing Automation
            is JarvisCommand.VideoEditing -> videoEditingManager.executeVideoEditing(
                title = command.title,
                instruction = command.instruction,
                referenceTemplate = command.referenceTemplate
            )

            // Point 3: Canvas Design
            is JarvisCommand.CanvasDesign -> canvasDesignManager.executeDesignInstruction(
                projectTitle = command.title,
                instruction = command.instruction
            )

            // Point 4: Teaching Mode
            is JarvisCommand.TeachRoutine -> teachingManager.learnNewRoutine(
                routineName = command.routineName,
                rawInstructions = command.instructions
            )
            is JarvisCommand.ExecuteRoutine -> teachingManager.executeLearnedRoutine(command.routineName)

            // Point 7: Project Resumption
            is JarvisCommand.ResumeProject -> {
                val res = projectManager.resumeProject(command.query)
                when (res) {
                    is TaskProjectManager.ResumeResult.Success -> res.message
                    is TaskProjectManager.ResumeResult.NotFound -> res.message
                    is TaskProjectManager.ResumeResult.Error -> res.message
                }
            }

            // Point 8: Screen Share Control
            is JarvisCommand.ToggleScreenShare -> {
                val scm = ScreenCaptureManager.getInstance()
                val targetOn = command.enable ?: !scm.isScreenShareActive()
                if (!targetOn) {
                    scm.stopCapture()
                    "Screen sharing stopped."
                } else {
                    ScreenSharePromptActivity.start(context)
                    "Requesting screen share permission..."
                }
            }

            is JarvisCommand.StopAutomation -> {
                com.jarvis.assistant.automation.agent.AgentTaskEngine.requestCancellation()
                com.jarvis.assistant.automation.agent.AgentTaskEngine.clearPausedTaskStack()
                com.jarvis.assistant.automation.agent.SerializedActionExecutor.cancelAllPendingActions()
                com.jarvis.assistant.JarvisApp.instance.conversationContextManager.markCancelled()
                CentralTaskStateManager.activeTask.value?.let { active ->
                    CentralTaskStateManager.cancelTask(active.taskId, "Stopped by user command")
                }
                "অটোমেশন বন্ধ করা হয়েছে, স্যার।"
            }

            is JarvisCommand.PauseTask -> {
                com.jarvis.assistant.automation.agent.AgentTaskEngine.pauseTask()
                com.jarvis.assistant.JarvisApp.instance.conversationContextManager.markPaused()
                "ঠিক আছে, আমি এখানেই থামলাম। আপনি বললে আবার শুরু করবো।"
            }

            is JarvisCommand.SwitchToPreviousTarget -> {
                val jarvisApp = com.jarvis.assistant.JarvisApp.instance
                com.jarvis.assistant.automation.agent.AgentTaskEngine.clearPersistentForegroundTarget()
                val prev = jarvisApp.conversationContextManager.switchToPreviousTarget()
                if (prev == null) {
                    "আগের কোনো অ্যাপ বা টার্গেট পাওয়া যায়নি।"
                } else if (!prev.websiteUrl.isNullOrBlank() && prev.packageName.isNullOrBlank()) {
                    com.jarvis.assistant.automation.agent.AgentTaskEngine.notifyForegroundAppSwitch("chrome")
                    phoneManager.openUrl(prev.websiteUrl)
                } else {
                    com.jarvis.assistant.automation.agent.AgentTaskEngine.notifyForegroundAppSwitch(prev.packageName ?: prev.appName)
                    phoneManager.openApp(prev.packageName ?: prev.appName)
                }
            }

            is JarvisCommand.RepeatLastTask -> {
                val jarvisApp = com.jarvis.assistant.JarvisApp.instance
                val snap = jarvisApp.conversationContextManager.snapshot()
                val last = snap.lastCompletedTask ?: snap.currentTask
                if (last.isNullOrBlank()) {
                    "আগে কোন কাজটা করতে হবে তা জানা নেই।"
                } else if (last.startsWith("open:")) {
                    phoneManager.openApp(last.removePrefix("open:"))
                } else {
                    val reParsed = CommandParser.parse(last, contextManager = jarvisApp.conversationContextManager).command
                    if (reParsed != null && reParsed !is JarvisCommand.RepeatLastTask) {
                        execute(reParsed)
                    } else {
                        "আগের কাজটি পুনরায় চালানো যাচ্ছে না।"
                    }
                }
            }

            is JarvisCommand.ResolveMissingApp -> {
                val jarvisApp = com.jarvis.assistant.JarvisApp.instance
                val pending = jarvisApp.conversationContextManager.snapshot().pendingNotInstalledPrompt
                if (pending == null) {
                    "কোনো মিসিং অ্যাপ কনফার্মেশন বাকি নেই।"
                } else {
                    jarvisApp.conversationContextManager.setPendingNotInstalledPrompt(null)
                    jarvisApp.directAppLauncher.handleMissingAppChoice(pending, command.action)
                }
            }

            is JarvisCommand.ListDownloadableApps -> {
                val appNames = com.jarvis.assistant.automation.apk.AutonomousApkManager.getSupportedAppNames()
                "স্যার, সরাসরি ডাউনলোড করা যাবে এমন অ্যাপগুলো হলো: ${appNames.joinToString(", ")}।"
            }

            is JarvisCommand.UninstallApp -> {
                val resolved = AppLauncher.resolvePackageForApp(context, command.appName)
                if (resolved == null) {
                    "স্যার, '${command.appName}' অ্যাপটি ফোনে ইনস্টল করা পাওয়া যায়নি।"
                } else {
                    try {
                        val deleteIntent = android.content.Intent(
                            android.content.Intent.ACTION_DELETE,
                            android.net.Uri.parse("package:${resolved.packageName}")
                        ).apply {
                            addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        context.startActivity(deleteIntent)
                        "স্যার, '${resolved.label}' আনইনস্টল করার জন্য সিস্টেম পপ-আপ ওপেন করা হয়েছে — OK ট্যাপ করলেই আনইনস্টল হয়ে যাবে।"
                    } catch (e: Exception) {
                        try {
                            val appInfoIntent = android.content.Intent(
                                android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                android.net.Uri.parse("package:${resolved.packageName}")
                            ).apply {
                                addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            context.startActivity(appInfoIntent)
                            "স্যার, '${resolved.label}'-এর অ্যাপ সেটিংস খুলে দেওয়া হয়েছে — সেখান থেকে ১-ট্যাপে আনইনস্টল করা যাবে।"
                        } catch (fallbackEx: Exception) {
                            "স্যার, '${resolved.label}' আনইনস্টল পপ-আপ খোলা যায়নি: ${e.message ?: fallbackEx.message}"
                        }
                    }
                }
            }

            is JarvisCommand.OpenAccessibilityPopup -> {
                if (JarvisAccessibilityService.isEnabled()) {
                    "স্যার, অ্যাক্সেসিবিলিটি পারমিশন আগে থেকেই চালু আছে।"
                } else {
                    AccessibilityPromptCoordinator.requestEnableAccessibility(
                        context = context,
                        taskDescription = command.taskDescription.ifBlank { "স্ক্রিন অটোমেশন ও ভয়েস কন্ট্রোল" },
                        openSettingsDirectly = true
                    )
                    "স্যার, অ্যাক্সেসিবিলিটি চালু করার সেটিংস ওপেন করা হয়েছে। JARVIS চালু করলেই আমি সাথে সাথে বুঝতে পারবো।"
                }
            }

            is JarvisCommand.SmartTypeInActiveApp -> {
                val jarvisApp = com.jarvis.assistant.JarvisApp.instance
                if (!command.targetApp.isNullOrBlank()) {
                    phoneManager.openApp(command.targetApp)
                }
                jarvisApp.conversationContextManager.setDraftText(
                    command.text,
                    awaitingSendApproval = (command.mode == com.jarvis.assistant.automation.intelligence.TypingMode.TYPE_ONLY)
                )
                val service = JarvisAccessibilityService.instance
                if (service == null) {
                    AccessibilityPromptCoordinator.requestEnableAccessibility(
                        context = context,
                        taskDescription = "সক্রিয় অ্যাপে টাইপ করা",
                        command = command
                    )
                    return@withContext "অ্যাক্সেসিবিলিটি সার্ভিস চালু করুন। চালু করলেই আমি নিজে থেকে লেখা শুরু করবো।"
                }
                val probe = com.jarvis.assistant.automation.intelligence.AccessibilityInputTreeProbe(service)
                val activeRoot = service.getActiveRootNode()
                val activePkg = activeRoot?.packageName?.toString()?.takeIf { it.isNotBlank() && it != context.packageName }
                val hasActiveEditable = activeRoot != null &&
                    com.jarvis.assistant.vision.UiGroundingEngine().scanScreen(activeRoot).any {
                        val label = it.primaryLabel.lowercase(Locale.ROOT)
                        it.isEditable ||
                            it.className.contains("EditText", ignoreCase = true) ||
                            label.contains("ask gemini") ||
                            label.contains("enter a prompt") ||
                            label.contains("start typing") ||
                            label.contains("type something") ||
                            label == "message"
                    }
                val resolvedExpectedPkg = when {
                    !command.targetApp.isNullOrBlank() -> jarvisApp.conversationContextManager.snapshot().currentTarget?.packageName
                    hasActiveEditable && activePkg != null -> activePkg
                    else -> jarvisApp.conversationContextManager.snapshot().currentTarget?.packageName
                }
                val req = com.jarvis.assistant.automation.intelligence.SmartTypingRequest(
                    text = command.text,
                    mode = command.mode,
                    expectedPackage = resolvedExpectedPkg,
                    cancelCheck = {
                        com.jarvis.assistant.automation.agent.AgentTaskEngine.isCancelled() ||
                            jarvisApp.conversationContextManager.snapshot().executionState ==
                            com.jarvis.assistant.automation.intelligence.ContextExecutionState.CANCELLED ||
                            jarvisApp.conversationContextManager.snapshot().executionState ==
                            com.jarvis.assistant.automation.intelligence.ContextExecutionState.PAUSED
                    }
                )
                val res = withContext(Dispatchers.IO) {
                    jarvisApp.smartTypingEngine.typeAndOptionallySend(probe, req) { expected ->
                        service.verifyTextVisibleAnywhere(expected)
                    }
                }
                when {
                    res.success && res.sendExecuted -> {
                        jarvisApp.conversationContextManager.markCompleted("type_and_send:${command.text}")
                        "টেক্সট লিখে ভেরিফাই করে পাঠিয়ে দেওয়া হয়েছে।"
                    }
                    res.success && !res.sendExecuted -> {
                        if (res.duplicateSendBlocked) {
                            "এই টেক্সট আগেই পাঠানো হয়েছে, তাই ডুপ্লিকেট সেন্ড আটকানো হয়েছে।"
                        } else {
                            "টেক্সট সঠিকভাবে লিখে রাখা হয়েছে এবং ভেরিফাই করা হয়েছে (পাঠানো হয়নি)।"
                        }
                    }
                    else -> {
                        jarvisApp.conversationContextManager.markFailed(res.failureReason ?: "Typing verification failed")
                        res.failureReason ?: "ইনপুট ফিল্ডে টেক্সট লেখা যায়নি।"
                    }
                }
            }

            is JarvisCommand.ContextualTextEdit -> {
                val service = JarvisAccessibilityService.instance
                if (service == null) {
                    AccessibilityPromptCoordinator.requestEnableAccessibility(
                        context = context,
                        taskDescription = "ইনপুট ফিল্ডের লেখা এডিট করা",
                        command = command
                    )
                    "লেখা পরিবর্তন করার জন্য অ্যাক্সেসিবিলিটি সার্ভিস চালু করুন।"
                } else {
                    val result = com.jarvis.assistant.vision.VisualTaskOrchestrator
                        .getInstance()
                        .handleContextualTextEdit(command.instruction)
                    result.message
                }
            }

            is JarvisCommand.NaturalComposeMessage -> {
                val plan = command.plan
                val service = JarvisAccessibilityService.instance
                if (service == null) {
                    AccessibilityPromptCoordinator.requestEnableAccessibility(
                        context = context,
                        taskDescription = "মেসেজ লিখে পাঠানো",
                        command = command
                    )
                    "মেসেজ লেখার জন্য অ্যাক্সেসিবিলিটি সার্ভিস চালু করুন।"
                } else if (plan.targetApp.equals("Messenger", ignoreCase = true)) {
                    val action = com.jarvis.assistant.automation.messenger.MessengerAction.SEND_MESSAGE
                    val res = com.jarvis.assistant.automation.messenger.MessengerSmartDirector.execute(
                        action = action,
                        targetName = plan.recipientHint.orEmpty(),
                        message = plan.composedText,
                        taskGoal = "send message ${plan.recipientHint.orEmpty()} ${plan.composedText}".trim()
                    )
                    if (res.success && res.verified) res.message else "মেসেঞ্জারে মেসেজ পাঠানো যাচাই করা যায়নি: ${res.message}"
                } else if (plan.targetApp.equals("WhatsApp", ignoreCase = true) && !plan.recipientHint.isNullOrBlank()) {
                    whatsappAssistant.sendMessageDirectly(plan.recipientHint, plan.composedText)
                } else {
                    val typeResult = com.jarvis.assistant.vision.VisualTaskOrchestrator.getInstance().handleType(
                        text = plan.composedText,
                        submit = plan.shouldSubmit,
                        appendMode = false,
                        taskGoal = "write and send ${plan.composedText}"
                    )
                    if (typeResult.success && typeResult.verified == true) {
                        if (typeResult.submitted) {
                            "'${plan.composedText}' মেসেজটি পাঠানো ও যাচাই করা হয়েছে।"
                        } else {
                            "'${plan.composedText}' লেখা ও যাচাই করা হয়েছে।"
                        }
                    } else {
                        "সক্রিয় চ্যাট বা ইনপুট বক্সে মেসেজ লেখা যাচাই করা যায়নি: ${typeResult.message}"
                    }
                }
            }

            is JarvisCommand.UnsendLastMessage -> {
                val recent = com.jarvis.assistant.automation.messaging.RecentSentMessageLedger.getMostRecent(command.platform)
                val targetPlatform = command.platform
                    ?: recent?.platformPackage
                    ?: JarvisAccessibilityService.instance?.getActiveRootNode()?.packageName?.toString()
                    ?: "com.whatsapp"
                val targetContact = command.targetContact?.takeIf { it.isNotBlank() } ?: recent?.recipientName

                if (targetPlatform.contains("orca", ignoreCase = true) || targetPlatform.contains("messenger", ignoreCase = true)) {
                    val res = com.jarvis.assistant.automation.messenger.MessengerSmartDirector.execute(
                        action = com.jarvis.assistant.automation.messenger.MessengerAction.UNSEND_MESSAGE,
                        targetName = targetContact.orEmpty(),
                        targetMessageSnippet = recent?.messageSnippet,
                        taskGoal = "unsend last message ${targetContact.orEmpty()}".trim()
                    )
                    res.message
                } else {
                    whatsappAssistant.deleteLastMessage(targetContact, command.forEveryone)
                }
            }

            is JarvisCommand.ResumePausedTask -> {
                val hasPaused = com.jarvis.assistant.automation.agent.AgentTaskEngine.hasPausedTasks()
                if (!hasPaused) {
                    "এই মুহূর্তে পজ করা কোনো আগের কাজ নেই।"
                } else if (!com.jarvis.assistant.automation.agent.AgentTaskEngine.canAutoResumePausedTask(explicitUserResume = true)) {
                    "কাজটি রিজিউম করার অবস্থায় নেই।"
                } else {
                    val resumed = com.jarvis.assistant.background.JarvisConversationService.resumePausedTaskExplicitly(
                        reason = command.hint ?: "User resume command"
                    )
                    if (resumed) {
                        "ঠিক আছে, পজ করা আগের কাজটি আবার শুরু করছি।"
                    } else {
                        "আগের কাজটি চালু করতে সক্রিয় ভয়েস সেশন দরকার।"
                    }
                }
            }

            is JarvisCommand.OpenJarvisHome -> {
                val targetActivity = when (command.panel.lowercase(Locale.ROOT)) {
                    "settings" -> com.jarvis.assistant.ui.settings.SettingsActivity::class.java
                    "diagnostics" -> com.jarvis.assistant.ui.settings.DiagnosticsActivity::class.java
                    "offline_hub" -> com.jarvis.assistant.ui.offline.OfflineAiHubActivity::class.java
                    "wake_word" -> com.jarvis.assistant.ui.settings.WakeWordTestActivity::class.java
                    else -> com.jarvis.assistant.ui.home.MainActivity::class.java
                }
                val launchIntent = android.content.Intent(context, targetActivity).apply {
                    addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(launchIntent)
                when (command.panel.lowercase(Locale.ROOT)) {
                    "settings" -> "JARVIS সেটিংস খোলা হয়েছে।"
                    "diagnostics" -> "JARVIS ডায়াগনস্টিকস খোলা হয়েছে।"
                    "offline_hub" -> "JARVIS অফলাইন AI হাব খোলা হয়েছে।"
                    "wake_word" -> "ওয়েক-ওয়ার্ড ডায়াগনস্টিকস খোলা হয়েছে।"
                    else -> "JARVIS হোম স্ক্রিন খোলা হয়েছে।"
                }
            }

            is JarvisCommand.AdjustJarvisSetting -> {
                val prefs = (context.applicationContext as? com.jarvis.assistant.JarvisApp)?.preferences
                    ?: com.jarvis.assistant.data.preferences.AppPreferences(context)
                val valLower = command.value.trim().lowercase(Locale.ROOT)
                val boolVal = valLower in setOf("true", "on", "1", "yes", "enable", "enabled")
                val reply = when (command.key.trim().lowercase(Locale.ROOT)) {
                    "voice_diag_retention_days" -> {
                        val days = if ((valLower.toIntOrNull() ?: 7) <= 3) 3 else 7
                        prefs.voiceDiagRetentionDays = days
                        com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.applyRetentionCleanup(days)
                        "ডায়াগনস্টিক ভয়েস অডিও অটো-ডিলিট এখন $days দিনে সেট করা হয়েছে।"
                    }
                    "living_orb_overlay" -> {
                        prefs.isLivingOrbOverlayEnabled = boolVal
                        "লিভিং অর্ব ওভারলে ${if (boolVal) "চালু" else "বন্ধ"} করা হয়েছে।"
                    }
                    "dynamic_island" -> {
                        prefs.isDynamicIslandEnabled = boolVal
                        "ডাইনামিক আইল্যান্ড ${if (boolVal) "চালু" else "বন্ধ"} করা হয়েছে।"
                    }
                    "silent_execution" -> {
                        prefs.isSilentExecutionMode = boolVal
                        "সাইলেন্ট এক্সিকিউশন মোড ${if (boolVal) "চালু" else "বন্ধ"} করা হয়েছে।"
                    }
                    "step_by_step_status" -> {
                        prefs.isStepByStepStatusEnabled = boolVal
                        "স্টেপ-বাই-স্টেপ ভয়েস স্ট্যাটাস ${if (boolVal) "চালু" else "বন্ধ"} করা হয়েছে।"
                    }
                    "mic_muted" -> {
                        com.jarvis.assistant.background.JarvisConversationService.setMicMuted(boolVal)
                        "মাইক্রোফোন ${if (boolVal) "মিউট" else "আনমিউট"} করা হয়েছে।"
                    }
                    "edge_lighting" -> {
                        prefs.isEdgeLightingEnabled = boolVal
                        "এজ লাইটিং ${if (boolVal) "চালু" else "বন্ধ"} করা হয়েছে।"
                    }
                    "auto_ad_skip" -> {
                        prefs.isAutoAdSkipEnabled = boolVal
                        "অটো অ্যাড স্কিপ ${if (boolVal) "চালু" else "বন্ধ"} করা হয়েছে।"
                    }
                    "autonomous_mode" -> {
                        prefs.uninterruptedAutonomousMode = boolVal
                        "অটোনোমাস মোড ${if (boolVal) "চালু" else "বন্ধ"} করা হয়েছে।"
                    }
                    else -> {
                        val settingsIntent = android.content.Intent(
                            context,
                            com.jarvis.assistant.ui.settings.SettingsActivity::class.java
                        ).apply { addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK) }
                        context.startActivity(settingsIntent)
                        "সেটিংস পেজ খুলে দিয়েছি।"
                    }
                }
                if (command.openPanel) {
                    val panelIntent = android.content.Intent(
                        context,
                        com.jarvis.assistant.ui.settings.SettingsActivity::class.java
                    ).apply { addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK) }
                    context.startActivity(panelIntent)
                }
                reply
            }
        }
    }
}
