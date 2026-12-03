package com.jarvis.assistant.data.model

enum class ConversationState(val displayName: String, val orbKey: String) {
    IDLE("IDLE", "idle"),
    LISTENING("LISTENING", "listening"),
    ACKNOWLEDGING("ACKNOWLEDGING", "thinking"),
    THINKING("THINKING", "thinking"),
    SPEAKING("SPEAKING", "speaking")
}
