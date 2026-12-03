package com.jarvis.assistant.diagnostics

import com.google.gson.Gson
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticsReportFormatterTest {

    private fun sampleEvents(): List<JarvisDiagnosticEntry> {
        val base = 1_760_000_000_000L
        return listOf(
            JarvisDiagnosticEntry(
                id = "e1",
                timestampMs = base + 100,
                taskName = "Open Chrome",
                category = DiagnosticCategory.VOICE_INPUT,
                action = "user_utterance",
                detail = "Open Chrome and search weather"
            ),
            JarvisDiagnosticEntry(
                id = "e2",
                timestampMs = base + 500,
                taskName = "Open Chrome",
                category = DiagnosticCategory.UI_CLICK,
                action = "visual_tap_node",
                detail = "Tapped near launcher icon",
                target = "Chrome",
                packageName = "com.google.android.apps.nexuslauncher",
                normX = 480,
                normY = 520,
                physX = 518,
                physY = 1248,
                verified = false,
                attemptNumber = 1,
                durationMs = 1750L
            ),
            JarvisDiagnosticEntry(
                id = "e3",
                timestampMs = base + 900,
                taskName = "Open Chrome",
                category = DiagnosticCategory.RETRY_FAILOVER,
                action = "stray_context_menu_dismissed",
                detail = "Dismissed unexpected context menu popup before retry",
                target = "Add contact",
                packageName = "com.google.android.apps.nexuslauncher",
                attemptNumber = 2
            ),
            JarvisDiagnosticEntry(
                id = "e4",
                timestampMs = base + 1_300,
                taskName = "Open Chrome",
                category = DiagnosticCategory.UI_CLICK,
                action = "visual_tap_node",
                detail = "Retried tap on Chrome",
                target = "Chrome",
                packageName = "com.google.android.apps.nexuslauncher",
                normX = 505,
                normY = 500,
                physX = 545,
                physY = 1200,
                verified = false,
                attemptNumber = 2
            ),
            JarvisDiagnosticEntry(
                id = "e5",
                timestampMs = base + 1_800,
                taskName = "Open Chrome",
                category = DiagnosticCategory.RETRY_FAILOVER,
                action = "blocked_duplicate_tap",
                detail = "Blocked duplicate tap at same coords",
                target = "Chrome",
                attemptNumber = 3
            ),
            JarvisDiagnosticEntry(
                id = "e6",
                timestampMs = base + 2_200,
                taskName = "Motion Video",
                category = DiagnosticCategory.RETRY_FAILOVER,
                action = "motion_ai_quota_rotate",
                detail = "Rotated key within Apiqik",
                modelOrProvider = "Apiqik:deepseek-v4.1-plus",
                attemptNumber = 2
            ),
            JarvisDiagnosticEntry(
                id = "e7",
                timestampMs = base + 3_000,
                taskName = "Open Chrome",
                category = DiagnosticCategory.TASK_LIFECYCLE,
                action = "task_finished",
                detail = "Chrome opened cleanly",
                verified = true
            )
        )
    }

    @Test
    fun `filterEvents filters accurately by time range, category, retriesOnly, and multi-token search`() {
        val events = sampleEvents()
        val base = 1_760_000_000_000L

        val rangeFiltered = DiagnosticsReportFormatter.filterEvents(
            events = events,
            startMs = base + 400,
            endMs = base + 1_900
        )
        assertEquals(listOf("e2", "e3", "e4", "e5"), rangeFiltered.map { it.id })

        val retriesOnly = DiagnosticsReportFormatter.filterEvents(
            events = events,
            retriesOnly = true
        )
        assertEquals(listOf("e2", "e3", "e4", "e5", "e6"), retriesOnly.map { it.id })

        val clickSearch = DiagnosticsReportFormatter.filterEvents(
            events = events,
            category = DiagnosticCategory.UI_CLICK,
            query = "chrome nexuslauncher"
        )
        assertEquals(listOf("e2", "e4"), clickSearch.map { it.id })
    }

    @Test
    fun `detectOptimizationHints identifies repeated click misses, context menu, safety guards, slow steps, heavy flows, and AI rotations`() {
        val events = sampleEvents().toMutableList()
        val base = 1_760_000_000_000L
        // Add 10 UI actions under one task to trigger heavy multi-step hint
        repeat(10) { idx ->
            events += JarvisDiagnosticEntry(
                id = "heavy_$idx",
                timestampMs = base + 5_000 + idx,
                taskName = "Book Ride Macro",
                category = DiagnosticCategory.UI_TYPE,
                action = "type_text",
                packageName = "com.example.rides",
                verified = true
            )
        }

        val hints = DiagnosticsReportFormatter.detectOptimizationHints(events)
        assertTrue(hints.any { it.contains("REPEATED CLICK MISS") })
        assertTrue(hints.any { it.contains("STRAY CONTEXT MENU DISMISSED") })
        assertTrue(hints.any { it.contains("SAFETY GUARD TRIGGERED") })
        assertTrue(hints.any { it.contains("SLOW STEP DETECTED") })
        assertTrue(hints.any { it.contains("HEAVY MULTI-STEP TASK") && it.contains("Book Ride Macro") })
        assertTrue(hints.any { it.contains("AI OPERATOR/KEY ROTATIONS") && it.contains("Apiqik:deepseek-v4.1-plus") })
    }

    @Test
    fun `buildDeveloperReport and buildJsonExport produce structured output with coords and user voice prompt`() {
        val events = sampleEvents()
        val report = DiagnosticsReportFormatter.buildDeveloperReport(
            events = events,
            appVersion = "1.8.7",
            deviceSummary = "Pixel Test (Android 14)"
        )
        assertTrue(report.contains("JARVIS A-TO-Z DEVELOPER DIAGNOSTIC REPORT"))
        assertTrue(report.contains("Open Chrome and search weather"))
        assertTrue(report.contains("norm(480,520)->px(518,1248)"))
        assertTrue(report.contains("AUTO-DETECTED OPTIMIZATION & SHORTCUT HINTS"))
        assertFalse(report.contains("(Zero retries or failures in this time window)"))

        val jsonStr = DiagnosticsReportFormatter.buildJsonExport(events)
        val parsed = JsonParser.parseString(jsonStr).asJsonObject
        assertEquals(events.size, parsed.get("totalEvents").asInt)
        assertTrue(parsed.getAsJsonArray("optimizationHints").size() >= 4)
        assertEquals(events.size, parsed.getAsJsonArray("events").size())
        // Ensure Gson serialization stays valid
        assertTrue(Gson().fromJson(jsonStr, Map::class.java).containsKey("events"))
    }

    @Test
    fun `detectOptimizationHints and report surface voice latency, unfulfilled promises, barge-ins, and UI stalls`() {
        val base = 1_760_000_000_000L
        val events = listOf(
            JarvisDiagnosticEntry(
                id = "l1",
                timestampMs = base + 100,
                category = DiagnosticCategory.VOICE_LATENCY,
                action = "speech_to_first_audio",
                durationMs = 2600L,
                verified = false
            ),
            JarvisDiagnosticEntry(
                id = "p1",
                timestampMs = base + 200,
                category = DiagnosticCategory.RETRY_FAILOVER,
                action = "promise_without_tool_call",
                detail = "User='Open Chrome' | Assistant='আমি খুলছি'",
                verified = false
            ),
            JarvisDiagnosticEntry(
                id = "b1",
                timestampMs = base + 300,
                category = DiagnosticCategory.VOICE_INPUT,
                action = "vad_barge_in_interrupt"
            ),
            JarvisDiagnosticEntry(
                id = "b2",
                timestampMs = base + 400,
                category = DiagnosticCategory.VOICE_INPUT,
                action = "vad_barge_in_interrupt"
            ),
            JarvisDiagnosticEntry(
                id = "b3",
                timestampMs = base + 500,
                category = DiagnosticCategory.VOICE_INPUT,
                action = "vad_barge_in_interrupt"
            ),
            JarvisDiagnosticEntry(
                id = "u1",
                timestampMs = base + 600,
                category = DiagnosticCategory.UI_PERF,
                action = "ui_main_thread_stall",
                durationMs = 240L,
                verified = false
            )
        )

        val hints = DiagnosticsReportFormatter.detectOptimizationHints(events)
        assertTrue(hints.any { it.contains("HIGH VOICE LATENCY") })
        assertTrue(hints.any { it.contains("PROMISE WITHOUT TOOL CALL") })
        assertTrue(hints.any { it.contains("FREQUENT BARGE-IN INTERRUPTIONS") })
        assertTrue(hints.any { it.contains("UI / ORB PERF STALL") })

        val report = DiagnosticsReportFormatter.buildDeveloperReport(events)
        assertTrue(report.contains("voiceAvg=2600ms (max=2600ms)"))
        assertTrue(report.contains("uiStalls=1"))
    }

    @Test
    fun `detectOptimizationHints and report surface slow search, unnecessary search, ambient shield, and slow processing stage`() {
        val base = 1_760_000_000_000L
        val events = listOf(
            JarvisDiagnosticEntry(
                id = "pr1",
                timestampMs = base + 100,
                category = DiagnosticCategory.PROCESSING,
                action = "web_search_trace",
                target = "explain gravity",
                modelOrProvider = "ddg_html",
                durationMs = 1450L,
                detail = "cacheHit=false, unnecessaryCandidate=unnecessary_candidate, screenShare=true",
                verified = true
            ),
            JarvisDiagnosticEntry(
                id = "pr2",
                timestampMs = base + 200,
                category = DiagnosticCategory.PROCESSING,
                action = "ambient_interrupt_ignored",
                detail = "state=THINKING, isExecutingTool=true",
                verified = true
            ),
            JarvisDiagnosticEntry(
                id = "pr3",
                timestampMs = base + 300,
                category = DiagnosticCategory.PROCESSING,
                action = "tool_execution_trace",
                target = "inspect_screen",
                durationMs = 1850L,
                detail = "mode=screen_share_visual_only",
                verified = true
            )
        )

        val hints = DiagnosticsReportFormatter.detectOptimizationHints(events)
        assertTrue(hints.any { it.contains("SLOW WEB SEARCH") && it.contains("1450ms") })
        assertTrue(hints.any { it.contains("UNNECESSARY WEB SEARCH CANDIDATES") })
        assertTrue(hints.any { it.contains("AMBIENT NOISE SHIELD SAVED PROCESSING") })
        assertTrue(hints.any { it.contains("SLOW PROCESSING STAGE") && it.contains("1850ms") })

        val report = DiagnosticsReportFormatter.buildDeveloperReport(events)
        assertTrue(report.contains("procTraces=3"))
    }

    @Test
    fun `computeEffectiveRange handles relative Last Xh Ym to Now and strictly filters out older events`() {
        val nowMs = 1_760_005_000_000L
        val (startMs, endMs) = DiagnosticsReportFormatter.computeEffectiveRange(
            preset = DiagnosticsReportFormatter.TimeWindowPreset.CUSTOM_RELATIVE,
            customStartMs = null,
            customEndMs = null,
            customRelativeMinutes = 25,
            nowMs = nowMs
        )
        assertEquals(nowMs - 25 * 60_000L, startMs)
        assertEquals(nowMs, endMs)
        assertEquals("25m", DiagnosticsReportFormatter.formatRelativeDurationShort(25))
        assertEquals("1h 30m", DiagnosticsReportFormatter.formatRelativeDurationShort(90))
        assertEquals("2h", DiagnosticsReportFormatter.formatRelativeDurationShort(120))

        val events = listOf(
            JarvisDiagnosticEntry(
                id = "old_before_window",
                timestampMs = nowMs - 40 * 60_000L,
                category = DiagnosticCategory.VOICE_INPUT,
                action = "user_utterance",
                detail = "Old unrelated prompt"
            ),
            JarvisDiagnosticEntry(
                id = "inside_window",
                timestampMs = nowMs - 10 * 60_000L,
                category = DiagnosticCategory.VOICE_INPUT,
                action = "user_utterance",
                detail = "Recent prompt in selected window"
            )
        )
        val filtered = DiagnosticsReportFormatter.filterEvents(
            events = events,
            startMs = startMs,
            endMs = endMs
        )
        assertEquals(listOf("inside_window"), filtered.map { it.id })
        val report = DiagnosticsReportFormatter.buildDeveloperReport(
            events = filtered,
            startMs = startMs,
            endMs = endMs
        )
        assertTrue(report.contains("Recent prompt in selected window"))
        assertFalse(report.contains("Old unrelated prompt"))
    }

    @Test
    fun `detectOptimizationHints and report surface THINKING traces, slow thinking delays, thought tokens, and stale screen frames`() {
        val base = 1_760_010_000_000L
        val events = listOf(
            JarvisDiagnosticEntry(
                id = "th1",
                timestampMs = base + 50,
                category = DiagnosticCategory.THINKING,
                action = "model_thought_token",
                modelOrProvider = "models/gemini-3.1-flash-live-preview",
                target = "এই লাইনটা কী বলছে?",
                detail = "**Analyzing visible sentence slowly**",
                durationMs = 2400L,
                verified = false
            ),
            JarvisDiagnosticEntry(
                id = "th2",
                timestampMs = base + 120,
                category = DiagnosticCategory.THINKING,
                action = "stale_screen_frame_turn_end",
                modelOrProvider = "models/gemini-3.1-flash-live-preview",
                target = "স্ক্রিনে কী লেখা?",
                detail = "screenShare=true, frameAgeMs=1420, staleFrame=true",
                durationMs = 1420L,
                verified = false
            ),
            JarvisDiagnosticEntry(
                id = "th3",
                timestampMs = base + 300,
                category = DiagnosticCategory.THINKING,
                action = "thinking_to_first_audio",
                modelOrProvider = "models/gemini-3.1-flash-live-preview",
                detail = "totalTurnaroundMs=8650, config=THINKING_LEVEL_MINIMAL, thoughtTokens=1",
                durationMs = 8650L,
                verified = false
            )
        )

        val thinkingOnly = DiagnosticsReportFormatter.filterEvents(
            events = events,
            category = DiagnosticCategory.THINKING
        )
        assertEquals(3, thinkingOnly.size)

        val hints = DiagnosticsReportFormatter.detectOptimizationHints(events)
        assertTrue(hints.any { it.contains("SLOW THINKING DELAY") && it.contains("8650ms") })
        assertTrue(hints.any { it.contains("MODEL EMITTED THINKING TOKENS") })
        assertTrue(hints.any { it.contains("STALE SCREEN SHARE FRAME") })

        val report = DiagnosticsReportFormatter.buildDeveloperReport(events)
        assertTrue(report.contains("thinkingTraces=3"))
        assertTrue(report.contains("THINKING & LATENCY TRACES"))
        assertTrue(report.contains("model_thought_token"))
        assertTrue(report.contains("totalTurnaroundMs=8650"))
    }
}
