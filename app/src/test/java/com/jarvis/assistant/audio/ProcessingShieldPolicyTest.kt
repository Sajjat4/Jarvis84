package com.jarvis.assistant.audio

import com.jarvis.assistant.data.model.ConversationState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProcessingShieldPolicyTest {

    @Test
    fun `unvoiced ambient noise mic chunks are held back during thinking acknowledging and tool execution`() {
        listOf(ConversationState.ACKNOWLEDGING, ConversationState.THINKING).forEach { state ->
            assertFalse(
                "Unvoiced noise must not stream during $state",
                ProcessingShieldPolicy.shouldStreamMicChunk(
                    conversationState = state,
                    isExecutingTool = false,
                    externalMediaPlaying = false,
                    decisionIsVoiced = false,
                    decisionSpeechStarted = false,
                    vadIsSpeechActive = false,
                    hasSpeechInCurrentUtterance = false,
                    isCurrentTurnOwnerVoiceVerified = true,
                    ownerVoiceEnabledAndConfigured = false
                )
            )
        }

        assertFalse(
            "Unvoiced noise must not stream during active tool execution even in IDLE",
            ProcessingShieldPolicy.shouldStreamMicChunk(
                conversationState = ConversationState.IDLE,
                isExecutingTool = true,
                externalMediaPlaying = false,
                decisionIsVoiced = false,
                decisionSpeechStarted = false,
                vadIsSpeechActive = false,
                hasSpeechInCurrentUtterance = false,
                isCurrentTurnOwnerVoiceVerified = true,
                ownerVoiceEnabledAndConfigured = false
            )
        )
    }

    @Test
    fun `genuine speech frames still stream immediately during thinking or tool execution`() {
        assertTrue(
            ProcessingShieldPolicy.shouldStreamMicChunk(
                conversationState = ConversationState.THINKING,
                isExecutingTool = true,
                externalMediaPlaying = false,
                decisionIsVoiced = true,
                decisionSpeechStarted = true,
                vadIsSpeechActive = true,
                hasSpeechInCurrentUtterance = true,
                isCurrentTurnOwnerVoiceVerified = true,
                ownerVoiceEnabledAndConfigured = false
            )
        )
    }

    @Test
    fun `ambient server interruption is ignored during active processing but genuine user speech cancels`() {
        assertTrue(
            ProcessingShieldPolicy.shouldIgnoreAmbientServerInterruption(
                isOwnAutoResumeInterrupt = false,
                userTurnInProgress = false,
                vadIsSpeechActive = false,
                vadConsecutiveVoicedFrames = 0,
                conversationState = ConversationState.THINKING,
                isExecutingTool = true,
                activeToolJobsCount = 1
            )
        )

        assertFalse(
            ProcessingShieldPolicy.shouldIgnoreAmbientServerInterruption(
                isOwnAutoResumeInterrupt = false,
                userTurnInProgress = true,
                vadIsSpeechActive = true,
                vadConsecutiveVoicedFrames = 4,
                conversationState = ConversationState.THINKING,
                isExecutingTool = true,
                activeToolJobsCount = 1
            )
        )
    }
}
