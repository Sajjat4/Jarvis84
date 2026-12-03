package com.jarvis.assistant.audio

import com.jarvis.assistant.data.model.ConversationState

/**
 * Pure Kotlin policy shielding active in-flight processing (THINKING / ACKNOWLEDGING / tool execution)
 * from ambient background noise interruptions and redundant restarts.
 */
object ProcessingShieldPolicy {

    /**
     * Determines whether an outbound PCM mic chunk should be forwarded to Gemini Live.
     * During active thinking/processing/tool execution, ambient room noise is held back
     * locally so Gemini's server-side VAD does not falsely abort an ongoing reply or search.
     */
    fun shouldStreamMicChunk(
        conversationState: ConversationState,
        isExecutingTool: Boolean,
        externalMediaPlaying: Boolean,
        decisionIsVoiced: Boolean,
        decisionSpeechStarted: Boolean,
        vadIsSpeechActive: Boolean,
        hasSpeechInCurrentUtterance: Boolean,
        isCurrentTurnOwnerVoiceVerified: Boolean,
        ownerVoiceEnabledAndConfigured: Boolean
    ): Boolean {
        val ownerStreamOk = !externalMediaPlaying ||
            !ownerVoiceEnabledAndConfigured ||
            isCurrentTurnOwnerVoiceVerified
        if (!ownerStreamOk) return false

        val activelyProcessing = isExecutingTool ||
            conversationState == ConversationState.ACKNOWLEDGING ||
            conversationState == ConversationState.THINKING

        if (externalMediaPlaying || activelyProcessing) {
            return decisionIsVoiced ||
                decisionSpeechStarted ||
                vadIsSpeechActive ||
                hasSpeechInCurrentUtterance
        }

        return true
    }

    /**
     * Determines whether an incoming server `interrupted=true` signal should be ignored
     * because it was caused by ambient noise while JARVIS is mid-processing rather than
     * genuine user speech.
     */
    fun shouldIgnoreAmbientServerInterruption(
        isOwnAutoResumeInterrupt: Boolean,
        userTurnInProgress: Boolean,
        vadIsSpeechActive: Boolean,
        vadConsecutiveVoicedFrames: Int,
        conversationState: ConversationState,
        isExecutingTool: Boolean,
        activeToolJobsCount: Int
    ): Boolean {
        if (isOwnAutoResumeInterrupt) return false
        val genuineUserSpeech = userTurnInProgress || vadIsSpeechActive || vadConsecutiveVoicedFrames >= 3
        if (genuineUserSpeech) return false

        val activeProcessing = isExecutingTool ||
            activeToolJobsCount > 0 ||
            conversationState == ConversationState.ACKNOWLEDGING ||
            conversationState == ConversationState.THINKING
        return activeProcessing
    }
}
