package com.jarvis.assistant.automation.video.motion.ai

import java.util.Locale

enum class DetectedVideoType(val label: String, val preferredLayoutHint: String) {
    PROMO("Product / App Promo", "HERO_CALLOUT & DEVICE_FRAME"),
    EXPLAINER("Concept Explainer", "TIMELINE_NODES & HERO_CALLOUT"),
    TUTORIAL("Step-by-Step Tutorial", "CODE_TERMINAL & TIMELINE_NODES"),
    COMPARISON("Comparison / Versus", "SPLIT_COMPARISON & DATA_DASHBOARD"),
    DATA_REPORT("Stats & Data Breakdown", "DATA_DASHBOARD & CHART"),
    DOCUMENTARY("Deep-Dive Documentary", "QUOTE_SPOTLIGHT & BLUEPRINT_SCHEMATIC"),
    STORY("Narrative Story / Reel", "QUOTE_SPOTLIGHT & HERO_CALLOUT"),
    GENERAL("Dynamic Motion Showcase", "HERO_CALLOUT & TIMELINE_NODES")
}

data class ExtractedPromptBrief(
    val videoType: DetectedVideoType,
    val extractedValues: List<String>,
    val keyEntities: List<String>,
    val sceneBeats: List<String>,
    val requestedDurationSec: Int?,
    val isAppPromoDetected: Boolean,
    val structuredSummaryForAi: String
)

/**
 * Deterministic analyzer for long and complex video prompts in English, Bengali, and Banglish.
 * Extracts video format/type, key numeric values/metrics/prices/URLs, and ordered scene beats
 * so vital requirements are never dropped by arbitrary prompt truncation.
 */
object PromptBriefAnalyzer {

    private val VALUE_REGEX = Regex(
        """(?:[$৳€£₹]\s?\d[\d,.]*(?:\s?[kKmMbB%+]|\s?(?:টাকা|লাখ|কোটি|হাজার))?|\d[\d,.]*\s?%|\d[\d,.]*\s?(?:percent|শতাংশ|সেকেণ্ড|সেকেন্ড|sec|seconds|min|minutes|মিনিট|x|X|fps|FPS|GB|MB|TB|K|M|B|হাজার|লাখ|কোটি|টাকা|BDT|USD|pts|steps?)\b|https?://\S+|\b[a-zA-Z0-9-]+\.(?:com|io|dev|ai|org|app|net)\b)""",
        RegexOption.IGNORE_CASE
    )

    private val NUMBER_TOKEN_REGEX = Regex("""\b\d[\d,.]{1,12}\b""")

    private val DURATION_SEC_REGEX = Regex(
        """(?<![\d.])(\d{1,3})\s*(?:sec|secs|second|seconds|সেকেণ্ড|সেকেন্ড|s\b)""",
        RegexOption.IGNORE_CASE
    )
    private val DURATION_MIN_REGEX = Regex(
        """(?<![\d.])(\d{1,2})\s*(?:min|mins|minute|minutes|মিনিট(?:ের)?)""",
        RegexOption.IGNORE_CASE
    )

    private fun normalizeIndicDigits(text: String): String {
        val sb = StringBuilder(text.length)
        for (ch in text) {
            when (ch) {
                in '\u09E6'..'\u09EF' -> sb.append(('0'.code + (ch.code - '\u09E6'.code)).toChar())
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    fun analyze(topic: String, rawNotes: String? = null, fallbackDurationSec: Int = 90): ExtractedPromptBrief {
        val combinedRaw = buildString {
            append(topic.trim())
            if (!rawNotes.isNullOrBlank()) {
                append('\n')
                append(rawNotes.trim())
            }
        }.trim()
        val combined = normalizeIndicDigits(combinedRaw)
        val lower = combined.lowercase(Locale.ROOT)

        val videoType = detectVideoType(lower)
        val isAppPromo = videoType == DetectedVideoType.PROMO &&
            listOf("app", "apk", "play store", "android", "ios", "অ্যাপ", "সফটওয়্যার", "সফটওয়্যার").any(lower::contains)

        val rawValues = linkedSetOf<String>()
        VALUE_REGEX.findAll(combined).forEach { match ->
            val v = match.value.trim().trimEnd('.', ',', ';')
            if (v.length >= 2) rawValues.add(v)
        }
        if (rawValues.size < 8) {
            NUMBER_TOKEN_REGEX.findAll(combined).forEach { match ->
                val v = match.value.trim()
                if (rawValues.none { it.contains(v) }) rawValues.add(v)
            }
        }
        val extractedValues = rawValues.take(18)

        val durationHintSec = DURATION_MIN_REGEX.find(combined)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { it * 60 }
            ?: DURATION_SEC_REGEX.find(combined)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val boundedDuration = durationHintSec?.coerceIn(15, 300)

        val entities = extractKeyEntities(combined)
        val beats = extractSceneBeats(combined)

        val structuredSummary = buildString {
            appendLine("DETECTED VIDEO TYPE: ${videoType.name} (${videoType.label}) — Recommended Layouts: ${videoType.preferredLayoutHint}")
            if (boundedDuration != null) {
                appendLine("PROMPT DURATION HINT: ${boundedDuration}s (User slider fallback: ${fallbackDurationSec}s)")
            }
            if (extractedValues.isNotEmpty()) {
                appendLine("CRITICAL VALUES / NUMBERS TO DISPLAY EXACTLY ON SCREEN & NARRATION: ${extractedValues.joinToString(" | ")}")
            }
            if (entities.isNotEmpty()) {
                appendLine("KEY ENTITIES / BRANDS / KEYWORDS: ${entities.joinToString(", ")}")
            }
            if (beats.isNotEmpty()) {
                appendLine("ORDERED KEY POINTS FROM LONG PROMPT (${beats.size} beats — COVER ALL OF THESE IN SCENES):")
                beats.forEachIndexed { idx, beat ->
                    appendLine("  ${idx + 1}. $beat")
                }
            }
        }.trim()

        return ExtractedPromptBrief(
            videoType = videoType,
            extractedValues = extractedValues,
            keyEntities = entities,
            sceneBeats = beats,
            requestedDurationSec = boundedDuration,
            isAppPromoDetected = isAppPromo,
            structuredSummaryForAi = structuredSummary
        )
    }

    private fun detectVideoType(lower: String): DetectedVideoType {
        fun score(vararg cues: String): Int = cues.count { lower.contains(it) }

        val scores = listOf(
            DetectedVideoType.COMPARISON to score("vs", "versus", "compare", "comparison", "difference", "better than", "তুলনা", "পার্থক্য", "কোনটা ভালো"),
            DetectedVideoType.TUTORIAL to score("how to", "tutorial", "step by step", "guide", "setup", "install", "code", "workflow", "কিভাবে", "কীভাবে", "ধাপে ধাপে", "গাইড", "টিউটোরিয়াল", "টিউটোরিয়াল"),
            DetectedVideoType.PROMO to score("promo", "launch", "offer", "discount", "download", "install now", "app", "product", "saas", "buy", "প্রোমো", "লঞ্চ", "অফার", "ডিসকাউন্ট", "অ্যাপ"),
            DetectedVideoType.DATA_REPORT to score("report", "analytics", "statistics", "growth", "revenue", "profit", "percent", "%", "billion", "million", "ডেটা", "রিপোর্ট", "গ্রোথ", "আয়", "আয়", "কোটি", "লক্ষ"),
            DetectedVideoType.DOCUMENTARY to score("documentary", "history", "story of", "why ", "future of", "evolution", "case study", "ডকুমেন্টারি", "ইতিহাস", "ভবিষ্যৎ", "কেন "),
            DetectedVideoType.EXPLAINER to score("explain", "what is", "understand", "architecture", "works", "overview", "ব্যাখ্যা", "কীভাবে কাজ", "সম্পর্কে", "ধারণা"),
            DetectedVideoType.STORY to score("story", "short film", "reel", "motivation", "quote", "journey", "গল্প", "রিল", "অনুপ্রেরণা")
        )
        val best = scores.maxByOrNull { it.second }
        return if (best != null && best.second > 0) best.first else DetectedVideoType.GENERAL
    }

    private fun extractKeyEntities(text: String): List<String> {
        val out = linkedSetOf<String>()
        Regex("""["'“”‘’]([^"'“”‘’]{2,40})["'“”‘’]""").findAll(text).forEach { m ->
            out.add(m.groupValues[1].trim())
        }
        Regex("""\b([A-Z][a-zA-Z0-9_-]{2,}(?:\s+[A-Z][a-zA-Z0-9_-]{2,}){0,2})\b""").findAll(text).forEach { m ->
            val cand = m.groupValues[1].trim()
            if (cand.lowercase(Locale.ROOT) !in setOf("the", "this", "that", "with", "from", "make", "video", "create", "scene", "user", "prompt")) {
                out.add(cand)
            }
        }
        return out.take(12)
    }

    private fun extractSceneBeats(text: String): List<String> {
        // Prefer explicit numbered lines, bullets, or multi-sentence structure
        val rawLines = text.split(Regex("""[\r\n]+|(?<=[.!?।])\s+(?=[A-Z0-9\u0980-\u09FF])"""))
            .map { it.replace(Regex("""^(?:[-*•]+|\d+[.):])\s*"""), "").trim() }
            .filter { it.length >= 6 }

        if (rawLines.isEmpty()) return emptyList()
        if (rawLines.size <= 10) {
            return rawLines.map { if (it.length > 220) it.take(217) + "..." else it }
        }

        // Compress >10 beats evenly so very long prompts still keep beginning, middle, and conclusion
        val maxBeats = 10
        val selected = mutableListOf<String>()
        for (i in 0 until maxBeats) {
            val idx = ((i.toFloat() / (maxBeats - 1)) * (rawLines.lastIndex)).toInt().coerceIn(0, rawLines.lastIndex)
            val line = rawLines[idx]
            val clipped = if (line.length > 220) line.take(217) + "..." else line
            if (clipped !in selected) selected.add(clipped)
        }
        return selected
    }
}
