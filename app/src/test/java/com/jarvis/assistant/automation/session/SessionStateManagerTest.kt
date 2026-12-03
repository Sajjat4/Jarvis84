package com.jarvis.assistant.automation.session

import com.jarvis.assistant.automation.knowledge.KnowledgeGraphManager
import com.jarvis.assistant.automation.knowledge.LivingOrbState
import com.jarvis.assistant.data.model.ConversationState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SessionStateManagerTest {

    @Before
    fun setup() {
        KnowledgeGraphManager.resetForTests()
        SessionStateManager.resetForTests()
    }

    @Test
    fun testSyncFromService_ListeningState() {
        SessionStateManager.syncFromService(
            convState = ConversationState.LISTENING,
            isMuted = false,
            isSessionOn = true,
            status = "CONNECTED"
        )
        assertEquals(VoiceSessionState.LISTENING, SessionStateManager.voiceState.value)
        assertEquals(LivingOrbState.LISTENING, SessionStateManager.livingOrbState.value)
        assertFalse(SessionStateManager.isPaused.value)
    }

    @Test
    fun testSyncFromService_ThinkingState() {
        SessionStateManager.syncFromService(
            convState = ConversationState.THINKING,
            isMuted = false,
            isSessionOn = true,
            status = "CONNECTED"
        )
        assertEquals(VoiceSessionState.THINKING, SessionStateManager.voiceState.value)
        assertEquals(LivingOrbState.PROCESSING, SessionStateManager.livingOrbState.value)
        assertFalse(SessionStateManager.isPaused.value)
    }

    @Test
    fun testSyncFromService_SpeakingState() {
        SessionStateManager.syncFromService(
            convState = ConversationState.SPEAKING,
            isMuted = false,
            isSessionOn = true,
            status = "CONNECTED"
        )
        assertEquals(VoiceSessionState.SPEAKING, SessionStateManager.voiceState.value)
        assertEquals(LivingOrbState.SPEAKING, SessionStateManager.livingOrbState.value)
        assertFalse(SessionStateManager.isPaused.value)
    }

    @Test
    fun testSyncFromService_MutedIsPaused() {
        SessionStateManager.syncFromService(
            convState = ConversationState.LISTENING,
            isMuted = true,
            isSessionOn = true,
            status = "CONNECTED"
        )
        assertEquals(VoiceSessionState.PAUSED, SessionStateManager.voiceState.value)
        assertEquals(LivingOrbState.PAUSED, SessionStateManager.livingOrbState.value)
        assertTrue(SessionStateManager.isPaused.value)
    }

    @Test
    fun testSyncFromService_SessionOffIsIdle() {
        SessionStateManager.syncFromService(
            convState = ConversationState.LISTENING,
            isMuted = false,
            isSessionOn = false,
            status = "READY"
        )
        assertEquals(VoiceSessionState.IDLE, SessionStateManager.voiceState.value)
        assertEquals(LivingOrbState.IDLE, SessionStateManager.livingOrbState.value)
        assertFalse(SessionStateManager.isPaused.value)
    }

    @Test
    fun testSearchingToolSubStateAndReset() {
        SessionStateManager.syncFromService(
            convState = ConversationState.THINKING,
            isMuted = false,
            isSessionOn = true,
            status = "LIVE"
        )
        SessionStateManager.notifySearching("Tokyo weather")
        assertEquals(LivingOrbState.SEARCHING, SessionStateManager.livingOrbState.value)
        assertTrue(SessionStateManager.orbStatusDetail.value.contains("Tokyo weather"))

        SessionStateManager.clearToolSubState()
        assertEquals(LivingOrbState.PROCESSING, SessionStateManager.livingOrbState.value)
    }

    @Test
    fun testNotifyInterruptedAndErrorStates() {
        SessionStateManager.notifyInterrupted("Voice barge-in")
        assertEquals(LivingOrbState.INTERRUPTED, SessionStateManager.livingOrbState.value)
        assertEquals(LivingOrbState.INTERRUPTED, KnowledgeGraphManager.snapshot.value.orbState)

        SessionStateManager.notifyError("WebSocket timeout")
        assertEquals(LivingOrbState.ERROR, SessionStateManager.livingOrbState.value)
        assertTrue(SessionStateManager.orbStatusDetail.value.contains("WebSocket timeout"))
    }

    @Test
    fun testAudioLevelUpdate() {
        SessionStateManager.updateAudioLevel(0.85f)
        assertEquals(0.85f, SessionStateManager.audioLevel.value, 0.001f)
    }

    @Test
    fun testNotifyAndSyncAcknowledgingState() {
        SessionStateManager.notifyAcknowledging("Opening WhatsApp...")
        assertEquals(VoiceSessionState.ACKNOWLEDGING, SessionStateManager.voiceState.value)
        assertEquals(AvatarState.ACKNOWLEDGING, AvatarState.fromVoiceSessionState(SessionStateManager.voiceState.value))
        assertEquals(LivingOrbState.PROCESSING, SessionStateManager.livingOrbState.value)
        assertEquals("Opening WhatsApp...", SessionStateManager.orbStatusDetail.value)

        SessionStateManager.syncFromService(
            convState = ConversationState.LISTENING,
            isMuted = false,
            isSessionOn = true,
            status = "CONNECTED"
        )
        assertEquals(VoiceSessionState.LISTENING, SessionStateManager.voiceState.value)

        SessionStateManager.syncFromService(
            convState = ConversationState.ACKNOWLEDGING,
            isMuted = false,
            isSessionOn = true,
            status = "CONNECTED"
        )
        assertEquals(VoiceSessionState.ACKNOWLEDGING, SessionStateManager.voiceState.value)
        assertEquals(AvatarState.ACKNOWLEDGING, AvatarState.fromVoiceSessionState(SessionStateManager.voiceState.value))
        assertEquals(LivingOrbState.PROCESSING, SessionStateManager.livingOrbState.value)
    }
}
