package com.jarvis.assistant.data.model

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

data class ChatTurn(
    val id: String = UUID.randomUUID().toString(),
    val userTranscript: String,
    val jarvisResponse: String,
    val timestamp: Long = System.currentTimeMillis(),
    val source: String = SOURCE_VOICE,
    val sessionId: String = "",
    val updatedAtMs: Long = timestamp
) {
    val formattedTime: String
        get() {
            val sdf = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
            return sdf.format(Date(timestamp))
        }

    val formattedFullTimestamp: String
        get() {
            val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
            return sdf.format(Date(timestamp))
        }

    val sourceLabel: String
        get() = when (source.lowercase(Locale.ROOT)) {
            SOURCE_TEXT -> "TEXT"
            SOURCE_SYSTEM -> "SYSTEM"
            SOURCE_TTS -> "TTS"
            else -> "VOICE"
        }

    companion object {
        const val SOURCE_VOICE = "voice"
        const val SOURCE_TEXT = "text"
        const val SOURCE_SYSTEM = "system"
        const val SOURCE_TTS = "tts"
    }
}
