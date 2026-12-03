package com.jarvis.assistant.diagnostics

import com.google.gson.GsonBuilder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Pure Kotlin analyzer & developer report formatter for JARVIS A-to-Z action telemetry.
 * Filters events by time range / category / search query, extracts retry bottlenecks,
 * auto-detects optimization/shortcut opportunities, and formats readable chronological logs.
 */
object DiagnosticsReportFormatter {

    enum class TimeWindowPreset {
        LAST_10M, LAST_1H, CUSTOM_RELATIVE, TODAY, ALL, CUSTOM
    }

    fun computeEffectiveRange(
        preset: TimeWindowPreset,
        nowMs: Long = System.currentTimeMillis(),
        customRelativeMinutes: Int = 30,
        customStartMs: Long? = null,
        customEndMs: Long? = null,
        todayMidnightMs: Long? = null
    ): Pair<Long?, Long?> {
        val safeMinutes = customRelativeMinutes.coerceIn(1, 7 * 24 * 60)
        return when (preset) {
            TimeWindowPreset.LAST_10M -> (nowMs - 10 * 60_000L) to nowMs
            TimeWindowPreset.LAST_1H -> (nowMs - 60 * 60_000L) to nowMs
            TimeWindowPreset.CUSTOM_RELATIVE -> (nowMs - safeMinutes * 60_000L) to nowMs
            TimeWindowPreset.TODAY -> {
                val startOfDay = todayMidnightMs ?: run {
                    val cal = java.util.Calendar.getInstance().apply {
                        timeInMillis = nowMs
                        set(java.util.Calendar.HOUR_OF_DAY, 0)
                        set(java.util.Calendar.MINUTE, 0)
                        set(java.util.Calendar.SECOND, 0)
                        set(java.util.Calendar.MILLISECOND, 0)
                    }
                    cal.timeInMillis
                }
                startOfDay to nowMs
            }
            TimeWindowPreset.ALL -> null to null
            TimeWindowPreset.CUSTOM -> {
                if (customStartMs != null && customEndMs != null && customStartMs > customEndMs) {
                    customEndMs to customStartMs
                } else {
                    customStartMs to customEndMs
                }
            }
        }
    }

    fun formatRelativeDurationShort(totalMinutes: Int): String {
        val safe = totalMinutes.coerceAtLeast(1)
        val hrs = safe / 60
        val mins = safe % 60
        return when {
            hrs > 0 && mins > 0 -> "${hrs}h ${mins}m"
            hrs > 0 -> "${hrs}h"
            else -> "${mins}m"
        }
    }

    private val timeFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    private val shortTimeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private val gson get() = com.jarvis.assistant.util.GsonProvider.pretty

    fun filterEvents(
        events: List<JarvisDiagnosticEntry>,
        startMs: Long? = null,
        endMs: Long? = null,
        category: DiagnosticCategory? = null,
        retriesOnly: Boolean = false,
        query: String = ""
    ): List<JarvisDiagnosticEntry> {
        val cleanQuery = query.trim().lowercase()
        val tokens = cleanQuery.split(Regex("\\s+")).filter { it.isNotBlank() }

        return events.filter { entry ->
            if (startMs != null && entry.timestampMs < startMs) return@filter false
            if (endMs != null && entry.timestampMs > endMs) return@filter false
            if (category != null && entry.category != category) return@filter false
            if (retriesOnly && !entry.isRetryOrFailure()) return@filter false
            if (tokens.isNotEmpty()) {
                val haystack = buildString {
                    append(entry.category.label).append(' ')
                    append(entry.taskName).append(' ')
                    append(entry.action).append(' ')
                    append(entry.detail).append(' ')
                    append(entry.target).append(' ')
                    append(entry.packageName).append(' ')
                    append(entry.modelOrProvider).append(' ')
                    append(entry.stage).append(' ')
                    append(entry.waitReason)
                }.lowercase()
                if (!tokens.all { haystack.contains(it) }) return@filter false
            }
            true
        }.sortedBy { it.timestampMs }
    }

    fun detectOptimizationHints(events: List<JarvisDiagnosticEntry>): List<String> {
        if (events.isEmpty()) return emptyList()
        val hints = mutableListOf<String>()

        // 1. Repeated clicks or failures on same target/package
        val clickRetriesByTarget = events
            .filter { it.category == DiagnosticCategory.UI_CLICK && (it.verified == false || it.attemptNumber > 1) }
            .groupBy { "${it.packageName.ifBlank { "unknown" }}::${it.target.ifBlank { "coords(${it.normX},${it.normY})" }}" }
        for ((key, list) in clickRetriesByTarget) {
            if (list.size >= 2) {
                hints += "REPEATED CLICK MISS (${list.size}x) on '$key' -> Consider adding an exact resource-id/content-desc matcher or direct intent shortcut."
            }
        }

        // 2. Unintended long-press / context menu triggers
        val contextMenuEvents = events.filter {
            it.action.contains("context_menu", true) || it.detail.contains("context menu", true)
        }
        if (contextMenuEvents.isNotEmpty()) {
            hints += "STRAY CONTEXT MENU DISMISSED (${contextMenuEvents.size}x) -> Inspect tap duration or focus snap on home/launcher icons."
        }

        // 3. Duplicate tap / Stop button blocks
        val guardBlocks = events.filter {
            it.action.contains("duplicate_tap", true) || it.action.contains("stop_button", true)
        }
        if (guardBlocks.isNotEmpty()) {
            hints += "SAFETY GUARD TRIGGERED (${guardBlocks.size}x) -> Model attempted duplicate tap or Stop/Pause area tap; consider prompt tightening or explicit state step."
        }

        // 4. Slow automation steps (> 1500ms)
        val slowSteps = events.filter { it.durationMs >= 1500L && it.category != DiagnosticCategory.MOTION_AI }
        if (slowSteps.isNotEmpty()) {
            val worst = slowSteps.maxBy { it.durationMs }
            hints += "SLOW STEP DETECTED (${slowSteps.size} steps >=1500ms; slowest: '${worst.action}' ${worst.durationMs}ms in ${worst.packageName.ifBlank { "system" }}) -> Candidate for caching or direct shortcut."
        }

        // 5. High UI step count per task -> suggest dedicated macro/shortcut
        val stepsPerTask = events
            .filter { it.taskName.isNotBlank() && (it.category == DiagnosticCategory.UI_CLICK || it.category == DiagnosticCategory.UI_TYPE || it.category == DiagnosticCategory.UI_NAV_KEY) }
            .groupBy { it.taskName }
        for ((taskName, taskSteps) in stepsPerTask) {
            if (taskSteps.size >= 10) {
                val pkgs = taskSteps.mapNotNull { it.packageName.takeIf(String::isNotBlank) }.distinct().joinToString(", ")
                hints += "HEAVY MULTI-STEP TASK (${taskSteps.size} UI actions) for '$taskName' [$pkgs] -> High candidate for adding a dedicated App Deep-Link or Command Shortcut."
            }
        }

        // 6. API Key / Model failover frequency
        val aiFailovers = events.filter {
            (it.category == DiagnosticCategory.RETRY_FAILOVER || it.category == DiagnosticCategory.ERROR) &&
                it.modelOrProvider.isNotBlank()
        }
        if (aiFailovers.isNotEmpty()) {
            val byModel = aiFailovers.groupBy { it.modelOrProvider }
                .entries.joinToString(", ") { "${it.key} (${it.value.size}x)" }
            hints += "AI OPERATOR/KEY ROTATIONS (${aiFailovers.size}x): $byModel -> Review key quota or pin a faster model in that operator."
        }

        // 7. High Voice Response Latency (>= 2200ms)
        val latencyEvents = events.filter { it.category == DiagnosticCategory.VOICE_LATENCY && it.durationMs > 0L }
        if (latencyEvents.isNotEmpty()) {
            val avgMs = latencyEvents.map { it.durationMs }.average().toLong()
            val maxEvent = latencyEvents.maxBy { it.durationMs }
            if (avgMs >= 1800L || maxEvent.durationMs >= 2500L) {
                hints += "HIGH VOICE LATENCY (avg ${avgMs}ms, worst ${maxEvent.durationMs}ms on '${maxEvent.action}') -> Check network jitter, VAD silence hangover, or model thinking budget."
            }
        }

        // 8. Verbal action promise without any tool invocation
        val missedToolPromises = events.filter { it.action.contains("promise_without_tool_call", true) }
        if (missedToolPromises.isNotEmpty()) {
            hints += "PROMISE WITHOUT TOOL CALL (${missedToolPromises.size}x) -> Assistant verbally promised an action without emitting a tool call; inspect prompt discipline or auto-nudge."
        }

        // 9. Repeated barge-in / media echo interruptions
        val mediaBargeIns = events.filter {
            it.action.contains("barge_in", true) ||
                it.detail.contains("media_echo", true) ||
                it.detail.contains("vad_barge_in", true)
        }
        if (mediaBargeIns.size >= 3) {
            hints += "FREQUENT BARGE-IN INTERRUPTIONS (${mediaBargeIns.size}x) -> Possible loudspeaker or external media echo triggering false barge-in; review VAD speaker margin."
        }

        // 10. UI main-thread jank / Living Orb fallback or timeout
        val uiPerfIssues = events.filter {
            it.category == DiagnosticCategory.UI_PERF && (it.verified == false || it.durationMs >= 120L)
        }
        if (uiPerfIssues.isNotEmpty()) {
            val worstUi = uiPerfIssues.maxBy { it.durationMs }
            hints += "UI / ORB PERF STALL (${uiPerfIssues.size}x, worst '${worstUi.action}' ${worstUi.durationMs}ms) -> Offload StateFlow aggregation or background overlay warm-up."
        }

        // 11. Slow web searches (>= 1000ms) or unnecessary web search triggers
        val slowSearches = events.filter {
            (it.action == "web_search_trace" || it.action == "builtin_chrome_search") &&
                it.durationMs >= 1000L
        }
        if (slowSearches.isNotEmpty()) {
            val worstSearch = slowSearches.maxBy { it.durationMs }
            hints += "SLOW WEB SEARCH (${slowSearches.size}x >=1000ms; worst '${worstSearch.target.ifBlank { worstSearch.action }}' ${worstSearch.durationMs}ms via ${worstSearch.modelOrProvider.ifBlank { "web" }}) -> Check network RTT or rely on direct model/cache answer."
        }

        val unnecessarySearches = events.filter {
            it.action == "web_search_trace" &&
                (it.detail.contains("unnecessary_candidate", true) || it.detail.contains("screen_context_candidate", true))
        }
        if (unnecessarySearches.isNotEmpty()) {
            hints += "UNNECESSARY WEB SEARCH CANDIDATES (${unnecessarySearches.size}x) -> Questions answerable directly or from active Screen Share triggered web search; tighten prompt/tool routing."
        }

        // 12. Ambient noise interruptions blocked during processing vs slow processing phases
        val ambientShieldEvents = events.filter {
            it.action == "ambient_interrupt_ignored" || it.action == "ambient_noise_interrupt_ignored"
        }
        if (ambientShieldEvents.isNotEmpty()) {
            hints += "AMBIENT NOISE SHIELD SAVED PROCESSING (${ambientShieldEvents.size}x) -> Background noise during thinking/tool work was ignored instead of cancelling response."
        }

        val slowProcessing = events.filter {
            it.category == DiagnosticCategory.PROCESSING &&
                it.action != "web_search_trace" &&
                it.durationMs >= 1500L
        }
        if (slowProcessing.isNotEmpty()) {
            val worstProc = slowProcessing.maxBy { it.durationMs }
            hints += "SLOW PROCESSING STAGE (${slowProcessing.size}x >=1500ms; slowest '${worstProc.action}' ${worstProc.durationMs}ms) -> Inspect mutex contention or synchronous waiting."
        }

        // 13. Thinking stage stalls (>= 1200ms), model thought tokens, and stale screen-share frames
        val slowThinking = events.filter {
            it.category == DiagnosticCategory.THINKING && it.durationMs >= 1200L
        }
        if (slowThinking.isNotEmpty()) {
            val avgThinkMs = slowThinking.map { it.durationMs }.average().toLong()
            val worstThink = slowThinking.maxBy { it.durationMs }
            hints += "SLOW THINKING DELAY (${slowThinking.size}x >=1200ms; avg=${avgThinkMs}ms, worst '${worstThink.action}' ${worstThink.durationMs}ms via ${worstThink.modelOrProvider.ifBlank { "gemini" }}) -> Enforce thinking_level='minimal' (3.x) or thinking_budget=0 (2.5), bypass unnecessary inspect_screen calls on Screen Share, and align VAD silence hangover."
        }

        val thoughtTokens = events.filter {
            it.category == DiagnosticCategory.THINKING &&
                (it.action == "model_thought_token" || it.action == "model_thinking_leak")
        }
        if (thoughtTokens.isNotEmpty()) {
            hints += "MODEL EMITTED THINKING TOKENS (${thoughtTokens.size}x) -> Model performed internal reasoning tokens despite low-latency mode; check thinking_config setup acceptance logs and tighten zero-thinking prompt rules."
        }

        val staleScreenFrames = events.filter {
            (it.category == DiagnosticCategory.THINKING || it.category == DiagnosticCategory.PROCESSING) &&
                (it.action.contains("stale_screen_frame", true) ||
                    it.detail.contains("staleFrame=true", true) ||
                    it.detail.contains("sentAfterAudioEnd=true", true))
        }
        if (staleScreenFrames.isNotEmpty()) {
            hints += "STALE SCREEN SHARE FRAME (${staleScreenFrames.size}x) -> Fresh clean frame was stale or sent after audioStreamEnd; ensure fresh screen frame is pushed at speech start and synchronously BEFORE audioStreamEnd."
        }

        // 14. Explicit stage/waitReason breakdown hints
        val stageWaitBottlenecks = events.filter { it.stage.isNotBlank() && it.durationMs >= 600L }
        if (stageWaitBottlenecks.isNotEmpty()) {
            val grouped = stageWaitBottlenecks.groupBy { "${it.stage} (${it.waitReason.ifBlank { "unknown" }})" }
                .entries.maxByOrNull { (_, list) -> list.maxOf { it.durationMs } }
            if (grouped != null) {
                val maxMs = grouped.value.maxOf { it.durationMs }
                hints += "BOTTLENECK STAGE [${grouped.key}] (${grouped.value.size}x, worst ${maxMs}ms) -> Inspect stage and cache/async path."
            }
        }

        return hints
    }

    fun buildDeveloperReport(
        events: List<JarvisDiagnosticEntry>,
        startMs: Long? = null,
        endMs: Long? = null,
        appVersion: String = "",
        deviceSummary: String = ""
    ): String {
        val sorted = events.sortedBy { it.timestampMs }
        val rangeStart = startMs ?: sorted.firstOrNull()?.timestampMs
        val rangeEnd = endMs ?: sorted.lastOrNull()?.timestampMs
        val rangeLabel = if (rangeStart != null && rangeEnd != null) {
            "${formatTimestamp(rangeStart)} -> ${formatTimestamp(rangeEnd)}"
        } else {
            "All recorded events"
        }

        val userPrompts = sorted.filter { it.category == DiagnosticCategory.VOICE_INPUT }
        val retriesAndErrors = sorted.filter { it.isRetryOrFailure() }
        val clickCount = sorted.count { it.category == DiagnosticCategory.UI_CLICK }
        val processingCount = sorted.count { it.category == DiagnosticCategory.PROCESSING }
        val thinkingAndLatency = sorted.filter {
            it.category == DiagnosticCategory.THINKING || it.category == DiagnosticCategory.VOICE_LATENCY
        }
        val thinkingCount = sorted.count { it.category == DiagnosticCategory.THINKING }
        val distinctTasks = sorted.mapNotNull { it.taskName.takeIf(String::isNotBlank) }.distinct()
        val latencyEvents = sorted.filter { it.category == DiagnosticCategory.VOICE_LATENCY && it.durationMs > 0L }
        val uiPerfStalls = sorted.count { it.category == DiagnosticCategory.UI_PERF && (it.verified == false || it.durationMs >= 120L) }
        val hints = detectOptimizationHints(sorted)

        return buildString {
            appendLine("==================================================================")
            appendLine("JARVIS A-TO-Z DEVELOPER DIAGNOSTIC REPORT")
            appendLine("==================================================================")
            appendLine("Generated     : ${formatTimestamp(System.currentTimeMillis())}")
            appendLine("Time Window   : $rangeLabel")
            if (appVersion.isNotBlank()) appendLine("App Version   : $appVersion")
            if (deviceSummary.isNotBlank()) appendLine("Device        : $deviceSummary")
            val latencySummary = if (latencyEvents.isNotEmpty()) {
                val avg = latencyEvents.map { it.durationMs }.average().toLong()
                val worst = latencyEvents.maxOf { it.durationMs }
                " | voiceAvg=${avg}ms (max=${worst}ms)"
            } else ""
            val uiPerfSummary = if (uiPerfStalls > 0) " | uiStalls=$uiPerfStalls" else ""
            val procSummary = if (processingCount > 0) " | procTraces=$processingCount" else ""
            val thinkSummary = if (thinkingCount > 0) " | thinkingTraces=$thinkingCount" else ""
            appendLine("Summary       : ${sorted.size} events | ${distinctTasks.size} tasks | ${userPrompts.size} user prompts | $clickCount UI clicks | ${retriesAndErrors.size} retries/errors$latencySummary$uiPerfSummary$procSummary$thinkSummary")
            appendLine()

            appendLine("------------------------------------------------------------------")
            appendLine("1. WHAT USER ASKED (VOICE / COMMAND PROMPTS: ${userPrompts.size})")
            appendLine("------------------------------------------------------------------")
            if (userPrompts.isEmpty()) {
                appendLine("  (No voice/user prompt entries inside this time window)")
            } else {
                userPrompts.forEachIndexed { idx, e ->
                    appendLine("  ${idx + 1}. [${formatShortTime(e.timestampMs)}] (${e.action}) \"${e.detail}\"")
                }
            }
            appendLine()

            appendLine("------------------------------------------------------------------")
            appendLine("2. RETRIES, FAILOVERS & ERRORS (${retriesAndErrors.size})")
            appendLine("------------------------------------------------------------------")
            if (retriesAndErrors.isEmpty()) {
                appendLine("  (Zero retries or failures in this time window)")
            } else {
                retriesAndErrors.forEachIndexed { idx, e ->
                    append("  ${idx + 1}. [${formatShortTime(e.timestampMs)}] [${e.category.label}]")
                    if (e.taskName.isNotBlank()) append(" [Task: ${e.taskName}]")
                    append(" ${e.action} (attempt #${e.attemptNumber})")
                    if (e.target.isNotBlank()) append(" target='${e.target}'")
                    if (e.hasNormCoords() || e.hasPhysCoords()) {
                        append(" coords=norm(${e.normX},${e.normY})->px(${e.physX},${e.physY})")
                    }
                    if (e.modelOrProvider.isNotBlank()) append(" provider/model='${e.modelOrProvider}'")
                    if (e.detail.isNotBlank()) append(" :: ${e.detail}")
                    appendLine()
                }
            }
            appendLine()

            appendLine("------------------------------------------------------------------")
            appendLine("3. THINKING & LATENCY TRACES (${thinkingAndLatency.size})")
            appendLine("------------------------------------------------------------------")
            if (thinkingAndLatency.isEmpty()) {
                appendLine("  (No thinking or latency traces in this time window)")
            } else {
                thinkingAndLatency.forEachIndexed { idx, e ->
                    append("  ${idx + 1}. [${formatShortTime(e.timestampMs)}] [${e.category.label}] ${e.action}")
                    if (e.durationMs > 0L) append(" (${e.durationMs}ms)")
                    if (e.modelOrProvider.isNotBlank()) append(" model='${e.modelOrProvider}'")
                    if (e.target.isNotBlank()) append(" target='${e.target}'")
                    if (e.detail.isNotBlank()) append(" :: ${e.detail}")
                    appendLine()
                }
            }
            appendLine()

            val stagedEvents = sorted.filter { it.stage.isNotBlank() || it.waitReason.isNotBlank() }
            if (stagedEvents.isNotEmpty()) {
                appendLine("------------------------------------------------------------------")
                appendLine("3B. WHERE & WHY TIME WAS SPENT (${stagedEvents.size})")
                appendLine("------------------------------------------------------------------")
                stagedEvents.groupBy {
                    (it.stage.ifBlank { it.action }) to (it.waitReason.ifBlank { "unspecified" })
                }.forEach { (key, list) ->
                    val avgMs = list.map { it.durationMs }.average().toLong()
                    val maxMs = list.maxOf { it.durationMs }
                    appendLine("  • where='${key.first}' | why='${key.second}' | count=${list.size} | avg=${avgMs}ms | max=${maxMs}ms")
                }
                appendLine()
            }

            appendLine("------------------------------------------------------------------")
            appendLine("4. AUTO-DETECTED OPTIMIZATION & SHORTCUT HINTS (${hints.size})")
            appendLine("------------------------------------------------------------------")
            if (hints.isEmpty()) {
                appendLine("  (No recurring bottlenecks detected in this window)")
            } else {
                hints.forEachIndexed { idx, hint ->
                    appendLine("  * ${idx + 1}. $hint")
                }
            }
            appendLine()

            appendLine("------------------------------------------------------------------")
            appendLine("5. COMPLETE A-TO-Z CHRONOLOGICAL EXECUTION TRACE (${sorted.size})")
            appendLine("------------------------------------------------------------------")
            if (sorted.isEmpty()) {
                appendLine("  (No events logged in selected range)")
            } else {
                for (e in sorted) {
                    append("[${formatShortTime(e.timestampMs)}] [${e.category.label}]")
                    if (e.taskName.isNotBlank()) append(" [${e.taskName}]")
                    append(" ${e.action}")
                    if (e.stage.isNotBlank()) append(" | where=${e.stage}")
                    if (e.waitReason.isNotBlank()) append(" | why=${e.waitReason}")
                    if (e.target.isNotBlank()) append(" | target=${e.target}")
                    if (e.hasNormCoords() || e.hasPhysCoords()) {
                        append(" | norm=(${e.normX},${e.normY}) px=(${e.physX},${e.physY})")
                    }
                    if (e.packageName.isNotBlank()) append(" | pkg=${e.packageName}")
                    if (e.modelOrProvider.isNotBlank()) append(" | model=${e.modelOrProvider}")
                    if (e.attemptNumber > 1) append(" | attempt=#${e.attemptNumber}")
                    if (e.verified != null) append(if (e.verified) " | OK" else " | FAILED")
                    if (e.durationMs > 0L) append(" | ${e.durationMs}ms")
                    if (e.detail.isNotBlank()) append(" -> ${e.detail}")
                    appendLine()
                }
            }
            appendLine("==================================================================")
        }
    }

    fun buildJsonExport(
        events: List<JarvisDiagnosticEntry>,
        startMs: Long? = null,
        endMs: Long? = null
    ): String {
        val sorted = events.sortedBy { it.timestampMs }
        val learnedPatterns = AutonomousLearningManager.getLearnedPatterns()
        val payload = mapOf(
            "generatedAtMs" to System.currentTimeMillis(),
            "generatedAt" to formatTimestamp(System.currentTimeMillis()),
            "startMs" to startMs,
            "endMs" to endMs,
            "totalEvents" to sorted.size,
            "optimizationHints" to detectOptimizationHints(sorted),
            "autonomousLearnedPatternsCount" to learnedPatterns.size,
            "autonomousLearnedPatterns" to learnedPatterns,
            "events" to sorted
        )
        return gson.toJson(payload)
    }

    fun formatTimestamp(ms: Long): String = synchronized(timeFmt) { timeFmt.format(Date(ms)) }

    fun formatShortTime(ms: Long): String = synchronized(shortTimeFmt) { shortTimeFmt.format(Date(ms)) }
}
