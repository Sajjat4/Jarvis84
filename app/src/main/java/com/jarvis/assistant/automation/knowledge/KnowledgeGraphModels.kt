package com.jarvis.assistant.automation.knowledge

/**
 * Rich, state-driven visual and conversational states for the Living Orb & Knowledge Graph engine.
 */
enum class LivingOrbState(
    val orbKey: String,
    val displayLabel: String
) {
    IDLE("idle", "READY"),
    LISTENING("listening", "LISTENING"),
    PROCESSING("thinking", "THINKING"),
    SEARCHING("searching", "SEARCHING"),
    SPEAKING("speaking", "SPEAKING"),
    INTERRUPTED("interrupted", "INTERRUPTED"),
    ERROR("error", "ERROR"),
    PAUSED("paused", "PAUSED");

    companion object {
        fun fromOrbKey(key: String?): LivingOrbState {
            return when (key?.lowercase()?.trim()) {
                "listening" -> LISTENING
                "thinking", "processing" -> PROCESSING
                "searching" -> SEARCHING
                "speaking" -> SPEAKING
                "interrupted" -> INTERRUPTED
                "error" -> ERROR
                "paused" -> PAUSED
                else -> IDLE
            }
        }
    }
}

/**
 * Canonical source categories displayed around the Living Orb and inside the Knowledge Inspector.
 */
enum class SourceType(
    val badgeTag: String,
    val displayName: String
) {
    LOCAL_FILE("FILE", "Local Context"),
    WEB_SEARCH("WEB", "Web Search"),
    CONVERSATION_MEMORY("MEM", "Memory Core"),
    AI_MODEL("AI", "AI Model"),
    CONNECTED_TOOL("TOOL", "Connected Tool"),
    GENERATED_ASSET("ASSET", "Generated Asset")
}

/**
 * Lifecycle status for an individual Knowledge Graph source node.
 */
enum class SourceStatus(val wireKey: String) {
    INDEXED("indexed"),
    FETCHING("fetching"),
    ACTIVE("active"),
    DONE("done"),
    ERROR("error");

    val priorityOrder: Int
        get() = when (this) {
            FETCHING -> 5
            ACTIVE -> 4
            ERROR -> 3
            DONE -> 2
            INDEXED -> 1
        }
}

/**
 * Single real knowledge, memory, tool, web, or asset node in the Visual Knowledge Graph.
 */
data class KnowledgeSourceNode(
    val id: String,
    val type: SourceType,
    val title: String,
    val subtitle: String = "",
    val status: SourceStatus = SourceStatus.INDEXED,
    val relevanceScore: Float = 0.5f,
    val timestampMs: Long = System.currentTimeMillis(),
    val detail: String = "",
    val iconKey: String = "",
    val iconDataUri: String = "",
    val domain: String = ""
) {
    fun resolvedIconKey(): String {
        if (iconKey.isNotBlank()) return iconKey
        val text = "$id $title $subtitle $domain".lowercase(java.util.Locale.ROOT)
        return when {
            text.contains("wikipedia") -> "wikipedia"
            text.contains("youtube") -> "youtube"
            text.contains("instagram") -> "instagram"
            text.contains("whatsapp") -> "whatsapp"
            text.contains("spotify") -> "spotify"
            text.contains("github") -> "github"
            text.contains("facebook") -> "facebook"
            text.contains("reddit") -> "reddit"
            text.contains("weather") || text.contains("forecast") -> "weather"
            text.contains("mail") || text.contains("gmail") -> "mail"
            text.contains("maps") -> "maps"
            text.contains("calendar") || text.contains("alarm") || text.contains("timer") || text.contains("routine") -> "calendar"
            text.contains("music") || text.contains("song") -> "music"
            text.contains("call") || text.contains("phone") || text.contains("contact") -> "phone"
            text.contains("video") || text.contains("motion") -> "video"
            type == SourceType.WEB_SEARCH || text.contains("chrome") || text.contains("web") || domain.isNotBlank() -> "web"
            type == SourceType.AI_MODEL || text.contains("gemini") -> "gemini"
            type == SourceType.LOCAL_FILE || text.contains(".md") || text.contains("note") -> "note"
            type == SourceType.CONVERSATION_MEMORY -> "memory"
            type == SourceType.GENERATED_ASSET -> "video"
            else -> "tool"
        }
    }

    fun toJsonString(): String {
        return buildString {
            append('{')
            append("\"id\":\"").append(escapeJson(id)).append("\",")
            append("\"type\":\"").append(type.name).append("\",")
            append("\"tag\":\"").append(escapeJson(type.badgeTag)).append("\",")
            append("\"icon\":\"").append(escapeJson(resolvedIconKey())).append("\",")
            if (iconDataUri.isNotBlank()) {
                append("\"iconUri\":\"").append(escapeJson(iconDataUri)).append("\",")
            }
            if (domain.isNotBlank()) {
                append("\"domain\":\"").append(escapeJson(domain)).append("\",")
            }
            append("\"title\":\"").append(escapeJson(title)).append("\",")
            append("\"subtitle\":\"").append(escapeJson(subtitle)).append("\",")
            append("\"status\":\"").append(status.wireKey).append("\",")
            append("\"relevance\":").append(formatScore(relevanceScore)).append(',')
            append("\"ts\":").append(timestampMs)
            append('}')
        }
    }
}

/**
 * Immutable snapshot emitted by [KnowledgeGraphManager] for the Orb WebView and Native UI.
 */
data class KnowledgeGraphSnapshot(
    val orbState: LivingOrbState = LivingOrbState.IDLE,
    val activeSources: List<KnowledgeSourceNode> = emptyList(),
    val indexedSources: List<KnowledgeSourceNode> = emptyList(),
    val totalLayerCount: Int = 0,
    val activeQuery: String = "",
    val statusMessage: String = "",
    val updatedAtMs: Long = 0L
) {
    fun toJsonString(): String {
        return buildString {
            append('{')
            append("\"orbState\":\"").append(orbState.orbKey).append("\",")
            append("\"orbLabel\":\"").append(escapeJson(orbState.displayLabel)).append("\",")
            append("\"totalLayers\":").append(totalLayerCount).append(',')
            append("\"activeQuery\":\"").append(escapeJson(activeQuery)).append("\",")
            append("\"statusMessage\":\"").append(escapeJson(statusMessage)).append("\",")
            append("\"updatedAtMs\":").append(updatedAtMs).append(',')
            append("\"activeSources\":[")
            activeSources.forEachIndexed { idx, node ->
                if (idx > 0) append(',')
                append(node.toJsonString())
            }
            append("],")
            append("\"indexedSources\":[")
            indexedSources.forEachIndexed { idx, node ->
                if (idx > 0) append(',')
                append(node.toJsonString())
            }
            append(']')
            append('}')
        }
    }
}

/**
 * Emitted whenever speech or execution is interrupted so UI & Orb can play a unified snap ripple.
 */
data class InterruptionSignal(
    val reason: String,
    val timestampMs: Long,
    val sequence: Long
)

private fun formatScore(score: Float): String {
    val clamped = score.coerceIn(0f, 1f)
    val hundredths = kotlin.math.round(clamped * 100f).toInt()
    val whole = hundredths / 100
    val frac = hundredths % 100
    return "$whole.${frac.toString().padStart(2, '0')}"
}

internal fun escapeJson(raw: String): String {
    if (raw.isEmpty()) return ""
    val sb = StringBuilder(raw.length + 8)
    for (ch in raw) {
        when (ch) {
            '\\' -> sb.append("\\\\")
            '"' -> sb.append("\\\"")
            '\n' -> sb.append("\\n")
            '\r' -> sb.append("\\r")
            '\t' -> sb.append("\\t")
            '\b' -> sb.append("\\b")
            '\u000C' -> sb.append("\\f")
            else -> {
                if (ch.code < 0x20) {
                    sb.append("\\u").append(ch.code.toString(16).padStart(4, '0'))
                } else {
                    sb.append(ch)
                }
            }
        }
    }
    return sb.toString()
}
