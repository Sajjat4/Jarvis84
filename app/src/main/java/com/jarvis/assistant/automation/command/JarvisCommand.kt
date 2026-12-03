package com.jarvis.assistant.automation.command

sealed class JarvisCommand {
    data class PlayYouTube(val query: String) : JarvisCommand()
    data class SearchYouTube(val query: String) : JarvisCommand()
    data class OpenApp(val packageName: String) : JarvisCommand()
    data class CloseApp(val appName: String) : JarvisCommand()
    data class WhatsAppMessage(val contact: String, val message: String) : JarvisCommand()
    data class WhatsAppCall(val contact: String, val video: Boolean) : JarvisCommand()
    data class WhatsAppDeleteMessage(val contact: String?, val forEveryone: Boolean) : JarvisCommand()
    object SubscribeChannel : JarvisCommand()
    object ToggleFullscreen : JarvisCommand()
    data class Brightness(val level: Int, val isRelative: Boolean = false, val delta: Int = 0) : JarvisCommand()
    data class Volume(val level: Int, val isRelative: Boolean = false, val delta: Int = 0) : JarvisCommand()
    data class Flash(val enabled: Boolean) : JarvisCommand()
    data class Remember(val text: String) : JarvisCommand()
    data class Forget(val query: String) : JarvisCommand()
    object WhatDoYouRemember : JarvisCommand()
    data class SearchWeb(val query: String) : JarvisCommand()
    data class OpenWebUrls(val urls: List<String>) : JarvisCommand()
    data class PhoneCall(val contactOrNumber: String) : JarvisCommand()
    object PauseMedia : JarvisCommand()
    object ResumeMedia : JarvisCommand()
    object NextMedia : JarvisCommand()
    object PreviousMedia : JarvisCommand()
    data class ConfirmAction(val confirmed: Boolean) : JarvisCommand()
    data class DisambiguationChoice(val choice: String) : JarvisCommand()
    object RecallBirthday : JarvisCommand()
    object RecallFavoriteSong : JarvisCommand()
    object RecallRoutine : JarvisCommand()
    object GoToBackground : JarvisCommand()
    data class TakeScreenshot(val customTitle: String? = null) : JarvisCommand()
    data class ClipboardCopy(val startAnchor: String? = null, val endAnchor: String? = null) : JarvisCommand()
    object ClipboardPaste : JarvisCommand()
    data class SmartEditText(val text: String, val append: Boolean = true, val targetSnippet: String? = null) : JarvisCommand()
    data class OpenCloneApp(val appName: String, val appNumber: Int = 2) : JarvisCommand()
    data class OpenSystemSetting(val settingQuery: String) : JarvisCommand()
    object CheckPermissions : JarvisCommand()
    data class VideoEditing(val title: String, val instruction: String, val referenceTemplate: String? = null) : JarvisCommand()
    data class CanvasDesign(val title: String, val instruction: String) : JarvisCommand()
    data class TeachRoutine(val routineName: String, val instructions: String) : JarvisCommand()
    data class ExecuteRoutine(val routineName: String) : JarvisCommand()
    data class ResumeProject(val query: String? = null) : JarvisCommand()
    data class ToggleScreenShare(val enable: Boolean? = null) : JarvisCommand()
    data class CreateMotionVideo(val topic: String, val rawScript: String? = null, val durationSec: Int = 90, val language: String = "bn") : JarvisCommand()
    data class FixVideoError(val notes: String? = null) : JarvisCommand()
    data class CreateWebsite(val topic: String, val category: String = "agency", val autoGenerateMarketing: Boolean = true) : JarvisCommand()
    data class GenerateMarketing(val websiteOrProject: String, val audience: String? = null) : JarvisCommand()
    data class DownloadApk(val appNameOrUrl: String, val sourceHint: String? = null) : JarvisCommand()
    data class SetAutonomousExecutionMode(val enabled: Boolean) : JarvisCommand()
    object StopAutomation : JarvisCommand()
    data class PauseTask(val reason: String = "") : JarvisCommand()
    object SwitchToPreviousTarget : JarvisCommand()
    object RepeatLastTask : JarvisCommand()
    data class ResolveMissingApp(val action: com.jarvis.assistant.automation.intelligence.MissingAppAction) : JarvisCommand()
    object SkipAd : JarvisCommand()
    data class SetAutoAdSkip(val enabled: Boolean) : JarvisCommand()
    data class UninstallApp(val appName: String) : JarvisCommand()
    object ListDownloadableApps : JarvisCommand()
    data class OpenAccessibilityPopup(val taskDescription: String = "") : JarvisCommand()
    data class SmartTypeInActiveApp(
        val text: String,
        val mode: com.jarvis.assistant.automation.intelligence.TypingMode,
        val targetApp: String? = null
    ) : JarvisCommand()
    data class ContextualTextEdit(val instruction: String) : JarvisCommand()
    data class NaturalComposeMessage(
        val plan: com.jarvis.assistant.automation.intelligence.ComposedMessagePlan
    ) : JarvisCommand()
    data class SmartBrowse(
        val url: String,
        val goal: String? = null,
        val autoRun: Boolean = true
    ) : JarvisCommand()
    data class UnsendLastMessage(
        val targetContact: String? = null,
        val platform: String? = null,
        val forEveryone: Boolean = true
    ) : JarvisCommand()
    data class ResumePausedTask(val hint: String? = null) : JarvisCommand()
    data class OpenJarvisHome(val panel: String = "home") : JarvisCommand()
    data class AdjustJarvisSetting(
        val key: String,
        val value: String,
        val openPanel: Boolean = false
    ) : JarvisCommand()
}
