package com.jarvis.assistant.handover

import com.jarvis.assistant.automation.AutomationStateMachine
import com.jarvis.assistant.automation.BrowserAutomationState
import com.jarvis.assistant.automation.BrowserVoiceAnnouncer
import com.jarvis.assistant.automation.voice.VoiceResponseType

/**
 * Handles the user's explicit takeover back to JARVIS ("Done" button or resume trigger),
 * announcing resumption cleanly and continuing from the current workflow page.
 */
class TakeoverResumeManager(
    private val stateMachine: AutomationStateMachine,
    private val voiceAnnouncer: BrowserVoiceAnnouncer,
    private val handoverManager: UserHandoverManager
) {

    fun resumeFromUserControl(
        reason: String = "Taking control back — inspecting next step...",
        announceVoice: Boolean = true,
        onReadyToContinue: () -> Unit
    ) {
        handoverManager.clearAnnouncementDedupe()
        stateMachine.transitionTo(
            newState = BrowserAutomationState.RESUMING,
            statusMessage = reason,
            captcha = null,
            passwordCard = null
        )
        if (announceVoice) {
            val spoken = "Control resumed. Continuing browser workflow."
            voiceAnnouncer.speak(
                text = spoken,
                type = VoiceResponseType.PROGRESS,
                taskId = "browser_resume"
            )
            stateMachine.setLastVoiceFeedback(spoken)
        }
        onReadyToContinue()
    }
}
