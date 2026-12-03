package com.jarvis.assistant.automation.session

import android.graphics.Color
import com.jarvis.assistant.automation.state.TaskExecutionState

/**
 * Strict Color-Gated Avatar States for Dynamic Overlay Avatar.
 * Each state specifies exact Primary and Secondary HEX colors as strictly dictated.
 */
enum class AvatarState(
    val displayName: String,
    val primaryHex: String,
    val secondaryHex: String
) {
    IDLE("Idle", "#287BFF", "#00F0FF"),
    CONNECTING("Connecting", "#287BFF", "#9D00FF"),
    LISTENING("Listening", "#00F0FF", "#287BFF"),
    ACKNOWLEDGING("Acknowledging", "#00F0FF", "#38BDF8"),
    THINKING("Thinking", "#9D00FF", "#FF36D1"),
    PLANNING("Planning", "#8B5CF6", "#38BDF8"),
    SPEAKING("Speaking", "#FF36D1", "#00F0FF"),
    EXECUTING("Executing", "#287BFF", "#00F0FF"),
    WAITING("Waiting", "#F59E0B", "#38BDF8"),
    VERIFYING("Verifying", "#00F0FF", "#9D00FF"),
    SUCCESS("Success", "#00E676", "#00F0FF"),
    WARNING("Warning", "#F59E0B", "#FBBF24"),
    RETRYING("Retrying", "#FF6D00", "#FFB020"),
    PAUSED("Paused", "#FFB020", "#FFD166"),
    RECONNECTING("Reconnecting", "#287BFF", "#9D00FF"),
    ERROR("Error", "#FF1744", "#FF6D00"),
    FAILED("Failed", "#FF1744", "#FF6D00"),
    DISCONNECTED("Disconnected", "#AAB4C3", "#AAB4C3"),
    ENDED("Ended", "#FF1744", "#FF36D1");

    val primaryColor: Int get() = Color.parseColor(primaryHex)
    val secondaryColor: Int get() = Color.parseColor(secondaryHex)

    companion object {
        fun fromVoiceSessionState(voiceState: VoiceSessionState): AvatarState = when (voiceState) {
            VoiceSessionState.IDLE -> IDLE
            VoiceSessionState.CONNECTING -> CONNECTING
            VoiceSessionState.LISTENING -> LISTENING
            VoiceSessionState.ACKNOWLEDGING -> ACKNOWLEDGING
            VoiceSessionState.THINKING -> THINKING
            VoiceSessionState.SPEAKING -> SPEAKING
            VoiceSessionState.PAUSED -> PAUSED
            VoiceSessionState.ENDED -> ENDED
        }

        fun fromTaskExecutionState(
            taskState: TaskExecutionState,
            fallbackVoiceState: VoiceSessionState = VoiceSessionState.IDLE
        ): AvatarState = when (taskState) {
            TaskExecutionState.IDLE -> fromVoiceSessionState(fallbackVoiceState)
            TaskExecutionState.INITIALIZING -> CONNECTING
            TaskExecutionState.LISTENING -> LISTENING
            TaskExecutionState.PLANNING -> PLANNING
            TaskExecutionState.EXECUTING -> EXECUTING
            TaskExecutionState.VERIFYING -> VERIFYING
            TaskExecutionState.SUCCESS -> SUCCESS
            TaskExecutionState.FAILED -> FAILED
            TaskExecutionState.RETRYING -> RETRYING
            TaskExecutionState.WAITING_FOR_NETWORK -> WAITING
            TaskExecutionState.CANCELLED -> WARNING
        }
    }
}
