package com.jarvis.assistant.handover

import com.jarvis.assistant.automation.AutomationStateMachine
import com.jarvis.assistant.automation.BrowserAutomationState
import com.jarvis.assistant.automation.BrowserVoiceAnnouncer
import com.jarvis.assistant.automation.voice.VoiceResponseType

/**
 * Coordinates clean automation pause and handover to the user whenever a captcha,
 * human verification challenge, 2FA/OTP gate, or Google OAuth sign-in screen appears.
 */
class UserHandoverManager(
    private val stateMachine: AutomationStateMachine,
    private val voiceAnnouncer: BrowserVoiceAnnouncer
) {

    @Volatile
    private var lastAnnouncedKey: String = ""

    fun beginCaptchaHandover(
        detection: CaptchaDetectionResult,
        currentUrl: String
    ) {
        val statusText = detection.reason.ifBlank { "Paused for verification" }
        stateMachine.transitionTo(
            newState = BrowserAutomationState.USER_CONTROL,
            statusMessage = statusText,
            captcha = detection
        )

        val announcementKey = "captcha:${detection.kind.name}:$currentUrl"
        if (lastAnnouncedKey != announcementKey) {
            lastAnnouncedKey = announcementKey
            val spoken = when (detection.kind) {
                CaptchaKind.GOOGLE_OAUTH ->
                    "Google sign-in page found. Please complete Google authentication and tap Done."
                CaptchaKind.CLOUDFLARE_TURNSTILE ->
                    "Security verification detected. Please complete the check and tap Done."
                CaptchaKind.TWO_FACTOR_OR_OTP ->
                    "Two-factor verification required. Please enter your code and tap Done."
                else ->
                    "Captcha verification needed. Automation is paused — complete it and tap Done."
            }
            voiceAnnouncer.speak(
                text = spoken,
                type = VoiceResponseType.CONFIRMATION,
                taskId = "browser_handover"
            )
            stateMachine.setLastVoiceFeedback(spoken)
        }
    }

    fun beginOAuthHandover(buttonLabel: String, currentUrl: String) {
        val detection = CaptchaDetectionResult(
            detected = true,
            kind = CaptchaKind.GOOGLE_OAUTH,
            reason = "Paused for $buttonLabel"
        )
        beginCaptchaHandover(detection, currentUrl)
    }

    fun clearAnnouncementDedupe() {
        lastAnnouncedKey = ""
    }
}
