package com.jarvis.assistant.data.memory

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.jarvis.assistant.data.model.ChatTurn

@Entity(
    tableName = "conversation_turns",
    indices = [
        Index(value = ["timestampMs"]),
        Index(value = ["sessionId"])
    ]
)
data class ConversationTurnEntity(
    @PrimaryKey
    val id: String,
    val sessionId: String = "",
    val source: String = SOURCE_VOICE,
    val rawUserTranscript: String,
    val rawAssistantTranscript: String,
    val timestampMs: Long,
    val updatedAtMs: Long = timestampMs
) {
    fun toDomain(): ChatTurn = ChatTurn(
        id = id,
        userTranscript = rawUserTranscript,
        jarvisResponse = rawAssistantTranscript,
        timestamp = timestampMs,
        source = source,
        sessionId = sessionId,
        updatedAtMs = updatedAtMs
    )

    companion object {
        const val SOURCE_VOICE = "voice"
        const val SOURCE_TEXT = "text"
        const val SOURCE_SYSTEM = "system"
        const val SOURCE_TTS = "tts"

        fun fromDomain(turn: ChatTurn): ConversationTurnEntity = ConversationTurnEntity(
            id = turn.id,
            sessionId = turn.sessionId,
            source = turn.source.ifBlank { SOURCE_VOICE },
            rawUserTranscript = turn.userTranscript,
            rawAssistantTranscript = turn.jarvisResponse,
            timestampMs = turn.timestamp,
            updatedAtMs = turn.updatedAtMs
        )
    }
}
