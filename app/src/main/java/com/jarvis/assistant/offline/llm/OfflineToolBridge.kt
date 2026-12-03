package com.jarvis.assistant.offline.llm

import org.json.JSONArray
import org.json.JSONObject

data class ParsedOfflineToolCall(
    val name: String,
    val args: JSONObject,
    val rawTag: String
)

/**
 * Bridges Gemma / Qwen offline model `<tool_call>...</tool_call>` outputs to JARVIS's native
 * `JarvisConversationService.handleToolCallExecution` and provides concise tool schema prompts
 * + canonical tool-name/arg normalization.
 */
object OfflineToolBridge {

    private val toolCallRegex = Regex("(?is)<tool_call>\\s*(\\{.*?\\})\\s*</tool_call>")
    private val toolCallUnclosedRegex = Regex("(?is)<tool_call>\\s*(\\{.*\\})$")

    fun buildOfflineSystemPrompt(
        userName: String,
        personality: String,
        screenContext: OfflineScreenSnapshot,
        isStudyMode: Boolean = false,
        alreadySpokeOpener: Boolean = false
    ): String {
        val sb = StringBuilder()
        sb.appendLine("You are JARVIS, a fast, helpful, warm AI assistant. Reply concisely and naturally in the user's language (Bangla or English — use natural conversational Bangla when spoken in Bangla, no markdown formatting or asterisks).")
        if (userName.isNotBlank()) {
            sb.appendLine("Address the user respectfully as '$userName' when appropriate.")
        }
        if (personality.isNotBlank()) {
            sb.appendLine("Persona: $personality")
        }
        if (isStudyMode) {
            sb.appendLine()
            sb.appendLine(com.jarvis.assistant.teaching.StudyModePolicy.buildOfflineStudyModePromptBlock(alreadySpokeOpener))
        }
        sb.appendLine()
        sb.appendLine("To perform any phone, screen, web search, or app action, emit a JSON block inside <tool_call>...</tool_call>:")
        sb.appendLine("""<tool_call>{"name":"TOOL_NAME","arguments":{...}}</tool_call>""")
        sb.appendLine("Available tools (use exact names):")
        sb.appendLine("- builtin_chrome_search(query) [verify uncertain facts/grammar/MCQ via web search]")
        sb.appendLine("- open_app(app_name)")
        sb.appendLine("- click_ui_element(target_name, x_percent?, y_percent?)")
        sb.appendLine("- type_text(target_input_name?, text_to_type, submit_after?)")
        sb.appendLine("- scroll_screen(direction: up|down|left|right)")
        sb.appendLine("- press_key(key: back|home|recents|enter)")
        sb.appendLine("- inspect_screen()")
        sb.appendLine("- open_website(urls: [url])")
        sb.appendLine("- search_in_chrome(query)")
        sb.appendLine("- search_and_play_youtube(query)")
        sb.appendLine("- call_contact(contact_name)")
        sb.appendLine("- send_whatsapp_message(recipient_name, message)")
        sb.appendLine("- whatsapp_call(recipient_name, is_video?)")
        sb.appendLine("- set_volume(level_percent)")
        sb.appendLine("- set_brightness(level_percent)")
        sb.appendLine("- set_flashlight(turn_on: true|false)")
        sb.appendLine("- show_quiz(mode?: single|continuous, control?: start|pause|resume|stop|skip|repeat, items?: [...])")
        sb.appendLine("- camera_control(action: open|close|capture, focus_hint?)")
        sb.appendLine("- vision_mark(summary, replace?, marks: [{id, label, type, shape: dot_with_ring|capsule|polygon|rounded_rect|circle|line_highlight, angle_deg?, points?, correction_of_id?, left, top, right, bottom}])")
        sb.appendLine("- save_memory(content, category?)")
        sb.appendLine("- recall_memories(query)")
        sb.appendLine("- unsend_last_message(target_contact?, platform?, for_everyone?)")
        sb.appendLine("- resume_paused_task(hint?)")
        sb.appendLine("- adjust_jarvis_setting(setting_key?, value?, open_panel?)")
        if (screenContext.isScreenShareActive) {
            sb.appendLine()
            sb.appendLine("[Live Screen Share is ACTIVE — FIRST compare the user's speech with the current live screen image and visible UI elements to decide if it is a SCREEN-GROUNDED question or GENERAL CONVERSATION. For screen-grounded questions, answer strictly from what is actually visible right now — never guess from memory or answer before checking the screen.]")
        }
        val normalizedUi = com.jarvis.assistant.teaching.StudyModePolicy.cleanBrokenScreenRubySpacing(screenContext.uiSummaryText)
        if (normalizedUi.isNotBlank()) {
            if (com.jarvis.assistant.teaching.StudyModePolicy.hasMissingKanjiOrTrailingFurigana(normalizedUi)) {
                sb.appendLine("[Note: Screen text may have missing Kanji or trailing furigana — reconstruct the complete sentence FIRST before reading or answering!]")
            }
            sb.appendLine("Current visible screen UI elements:")
            sb.appendLine(normalizedUi)
        }
        return sb.toString().trim()
    }

    fun extractToolCalls(rawOutput: String): List<ParsedOfflineToolCall> {
        if (rawOutput.isBlank()) return emptyList()
        val found = mutableListOf<ParsedOfflineToolCall>()
        for (match in toolCallRegex.findAll(rawOutput)) {
            parseJsonBlock(match.groupValues[1], match.value)?.let { found.add(normalizeToolCall(it)) }
        }
        if (found.isEmpty()) {
            toolCallUnclosedRegex.find(rawOutput)?.let { match ->
                parseJsonBlock(match.groupValues[1], match.value)?.let { found.add(normalizeToolCall(it)) }
            }
        }
        return found
    }

    fun normalizeToolCall(call: ParsedOfflineToolCall): ParsedOfflineToolCall {
        val rawName = call.name.trim().lowercase()
        val args = JSONObject(call.args.toString())

        return when (rawName) {
            "make_phone_call", "phone_call", "call" -> {
                if (!args.has("contact_name")) {
                    val target = args.optString("name", args.optString("recipient_name", ""))
                    if (target.isNotBlank()) args.put("contact_name", target)
                }
                call.copy(name = "call_contact", args = args)
            }
            "play_youtube_video", "play_youtube" -> {
                if (!args.has("query")) {
                    val q = args.optString("title", args.optString("song", ""))
                    if (q.isNotBlank()) args.put("query", q)
                }
                call.copy(name = "search_and_play_youtube", args = args)
            }
            "show_teaching_pointer", "point_at" -> {
                if (!args.has("query_text")) {
                    val target = args.optString("target_text", args.optString("target", ""))
                    if (target.isNotBlank()) args.put("query_text", target)
                }
                call.copy(name = "focus_target", args = args)
            }
            "control_phone" -> {
                val action = args.optString("action", "").lowercase()
                when {
                    action.contains("flash") || action.contains("torch") -> {
                        val on = action.contains("on") || args.optBoolean("turn_on", true)
                        call.copy(name = "set_flashlight", args = JSONObject().put("turn_on", on))
                    }
                    action.contains("brightness_up") -> {
                        call.copy(name = "set_brightness", args = JSONObject().put("level_percent", 85))
                    }
                    action.contains("brightness_down") -> {
                        call.copy(name = "set_brightness", args = JSONObject().put("level_percent", 25))
                    }
                    action.contains("mute") -> {
                        call.copy(name = "set_volume", args = JSONObject().put("level_percent", 0))
                    }
                    action.contains("volume_up") || action.contains("unmute") -> {
                        call.copy(name = "set_volume", args = JSONObject().put("level_percent", 75))
                    }
                    action.contains("volume_down") -> {
                        call.copy(name = "set_volume", args = JSONObject().put("level_percent", 25))
                    }
                    else -> call.copy(name = "open_app", args = JSONObject().put("app_name", "Settings"))
                }
            }
            "click_ui_element" -> {
                if (!args.has("target_name")) {
                    val alt = args.optString("target_text", args.optString("label", ""))
                    if (alt.isNotBlank()) args.put("target_name", alt)
                }
                call.copy(name = "click_ui_element", args = args)
            }
            "type_text" -> {
                if (!args.has("target_input_name") && args.has("field_hint")) {
                    args.put("target_input_name", args.optString("field_hint"))
                }
                if (!args.has("submit_after") && args.has("press_enter")) {
                    args.put("submit_after", args.optBoolean("press_enter"))
                }
                call.copy(name = "type_text", args = args)
            }
            "send_whatsapp_message" -> {
                if (!args.has("recipient_name") && args.has("contact_name")) {
                    args.put("recipient_name", args.optString("contact_name"))
                }
                call.copy(name = "send_whatsapp_message", args = args)
            }
            "builtin_chrome_search", "search_web", "web_search", "google_search" -> {
                if (!args.has("query")) {
                    val q = args.optString("q", args.optString("topic", ""))
                    if (q.isNotBlank()) args.put("query", q)
                }
                call.copy(name = "builtin_chrome_search", args = args)
            }
            "open_website" -> {
                if (!args.has("urls")) {
                    val single = args.optString("url", "")
                    if (single.isNotBlank()) {
                        args.put("urls", JSONArray().put(single))
                    }
                }
                call.copy(name = "open_website", args = args)
            }
            else -> call.copy(name = rawName, args = args)
        }
    }

    fun stripToolTags(rawOutput: String): String {
        return rawOutput
            .replace(toolCallRegex, " ")
            .replace(toolCallUnclosedRegex, " ")
            .replace(Regex("(?is)<think>.*?</think>"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun parseJsonBlock(jsonText: String, rawTag: String): ParsedOfflineToolCall? {
        return try {
            val obj = JSONObject(jsonText.trim())
            val name = obj.optString("name").ifBlank { obj.optString("tool") }.trim()
            if (name.isBlank()) return null
            val args = obj.optJSONObject("arguments")
                ?: obj.optJSONObject("args")
                ?: obj.optJSONObject("parameters")
                ?: JSONObject()
            ParsedOfflineToolCall(name = name, args = args, rawTag = rawTag)
        } catch (_: Exception) {
            null
        }
    }
}
