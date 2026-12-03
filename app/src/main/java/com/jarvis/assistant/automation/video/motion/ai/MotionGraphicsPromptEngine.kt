package com.jarvis.assistant.automation.video.motion.ai

import com.jarvis.assistant.automation.video.motion.CreativeDirection
import com.jarvis.assistant.automation.video.motion.MusicGenre
import com.jarvis.assistant.automation.video.motion.VideoGenerationRequest
import org.json.JSONObject

/**
 * Analyzes user prompt & production brief via OpenRouter AI to produce an original
 * CreativeDirection tailored exclusively to that prompt.
 */
class MotionGraphicsPromptEngine(
    private val client: OpenRouterClient,
    private val modelRepository: OpenRouterModelRepository
) {

    suspend fun generateCreativeDirection(
        request: VideoGenerationRequest,
        recentProjectTitles: List<String> = emptyList(),
        antiRepetitionNotes: List<String> = emptyList(),
        brief: ExtractedPromptBrief = PromptBriefAnalyzer.analyze(request.topic, request.rawScriptOrNotes, request.targetDurationSeconds),
        modelOverride: String? = null,
        toolDefinitionsSummary: String = ""
    ): Result<CreativeDirection> {
        val modelId = modelOverride?.takeIf { it.isNotBlank() }
            ?: modelRepository.selectModelForStage(OpenRouterStageRole.CREATIVE_DIRECTOR)

        val isShortPrompt = request.topic.length < 320 && (request.rawScriptOrNotes?.length ?: 0) < 120
        val effectiveDuration = brief.requestedDurationSec ?: request.targetDurationSeconds
        val systemPrompt = """
            You are an Emmy-winning Creative Director and Motion Graphics Producer.
            Analyze the user's video brief—including the extracted VIDEO TYPE, numeric values/KPIs, entities, and ordered beats—and invent a fresh, bespoke visual identity, palette, pacing, music genre, and production concept tailored uniquely to the prompt.
            CRITICAL PROMPT UPSCALING RULE:
            - If the user's prompt is short or high-level, DO NOT produce a shallow generic summary or sample template. Autonomously expand and upscale the concept into an exhaustive, high-value $effectiveDuration-second narrative blueprint: introduce authentic domain context, structured chapters (Hook -> Problem/Tension -> Deep-Dive Insights -> Concrete Data/Metrics -> Visual Showcase -> Conclusion -> CTA), specific visual subjects per beat, and real educational/persuasive takeaways matching the topic.
            - Never reuse generic cyberpunk templates unless the user explicitly asks for cyberpunk.
            Return ONLY valid JSON with exact keys:
            {
              "conceptSummary": "Rich 3-5 sentence upscaled production concept + expanded thematic pillars & factual/visual angles specifically tailored to fill ${effectiveDuration}s without fluff",
              "visualIdentity": "distinct aesthetic direction name",
              "tone": "dramatic | playful | sleek | documentary | energetic | serene | investigative | promo",
              "targetAudience": "specific target audience",
              "palettePrimaryHex": "#RRGGBB",
              "paletteSecondaryHex": "#RRGGBB",
              "paletteAccentHex": "#RRGGBB",
              "paletteBgHex": "#RRGGBB",
              "pacingBpm": 80..145,
              "musicGenre": "CINEMATIC|ELECTRONIC|FUTURISTIC|AMBIENT|TECH_CORPORATE|DOCUMENTARY|MINIMALIST|DRAMATIC|ENERGETIC",
              "isAppPromotionMode": true|false
            }
        """.trimIndent()

        val userPrompt = buildString {
            appendLine("USER PROMPT (${request.topic.length} chars): \"${request.topic.take(2400)}\"")
            appendLine(brief.structuredSummaryForAi)
            if (isShortPrompt) {
                appendLine("SHORT PROMPT EXPANSION NEEDED: The prompt is concise — upscale it creatively with concrete facts, multi-angle structure, custom visual motifs, and compelling storytelling sized cleanly for ${effectiveDuration}s.")
            }
            if (!request.rawScriptOrNotes.isNullOrBlank()) {
                appendLine("USER NOTES / SCRIPT BRIEF: ${request.rawScriptOrNotes.take(2400)}")
            }
            if (request.inputMode == com.jarvis.assistant.automation.video.motion.StudioInputMode.AUDIO_TO_VIDEO || !request.decodedSourceAudioPath.isNullOrBlank() || request.speechSegments.isNotEmpty()) {
                val segCount = request.speechSegments.size.takeIf { it > 0 } ?: (request.precomputedSegmentDurationsMs?.size ?: 5)
                val keywords = request.speechSegments.flatMap { it.keywords }.distinct().take(10).joinToString(", ")
                appendLine("AUDIO-TO-VIDEO MODE: PreserveAudio=${request.preserveOriginalAudio}, Duration=${request.targetDurationSeconds}s across $segCount segments. Key terms: [$keywords]. Transcript sample: ${request.speechSegments.take(5).joinToString(" | ") { "${it.text} [${it.emotionCue}]" }.take(460)}")
            }
            if (request.videoSourceInfo != null) {
                val vs = request.videoSourceInfo
                appendLine("VIDEO-TO-VIDEO MODE: Source footage '${vs.displayName}' (${vs.width}x${vs.height}, ${vs.durationMs / 1000}s, ${vs.detectedStyleLabel}, cuts=${vs.sceneCutTimestampsMs.size}, dominant palette ${vs.dominantColorsHex.joinToString(", ")}). Reuse source footage and enhance with crisp overlays, VFX, and SFX.")
            }
            if (toolDefinitionsSummary.isNotBlank()) {
                appendLine("AVAILABLE AUTONOMOUS PRODUCTION TOOLS:")
                appendLine(toolDefinitionsSummary.take(900))
            }
            appendLine("Language: ${request.language}")
            appendLine("Aspect Ratio: ${request.aspectRatio.ratioString}")
            appendLine("Target Duration: ${effectiveDuration} seconds")
            appendLine("App Promotion Mode Requested: ${request.isAppPromotionMode || brief.isAppPromoDetected}")
            if (request.preferredMusicGenre != null) {
                appendLine("Preferred Music Genre: ${request.preferredMusicGenre.name}")
            }
            if (!request.allowMatchingSeriesStyle && recentProjectTitles.isNotEmpty()) {
                appendLine("DIVERSITY CONSTRAINT: Make visual style, colors, and pacing clearly distinct from these recent projects: ${recentProjectTitles.take(5).joinToString(", ")}")
            }
            if (antiRepetitionNotes.isNotEmpty()) {
                appendLine("AVOID REPEATING THESE ELEMENTS: ${antiRepetitionNotes.joinToString("; ")}")
            }
        }

        return client.completeJson(modelId, systemPrompt, userPrompt, temperature = 0.88, maxTokens = 1400)
            .mapCatching { jsonStr ->
                val obj = JSONObject(jsonStr)
                val genreName = obj.optString("musicGenre", request.preferredMusicGenre?.name ?: "ELECTRONIC")
                val parsedGenre = request.preferredMusicGenre
                    ?: MusicGenre.values().firstOrNull { it.name.equals(genreName, ignoreCase = true) }
                    ?: MusicGenre.ELECTRONIC

                val isPromo = request.isAppPromotionMode ||
                    brief.isAppPromoDetected ||
                    obj.optBoolean("isAppPromotionMode", false) ||
                    detectAppPromotion(request.topic)

                CreativeDirection(
                    conceptSummary = obj.optString("conceptSummary", "Original ${brief.videoType.label} production"),
                    visualIdentity = obj.optString("visualIdentity", "${brief.videoType.label} Motion"),
                    tone = obj.optString("tone", "Dynamic"),
                    targetAudience = obj.optString("targetAudience", "Digital Audience"),
                    palettePrimaryHex = sanitizeHex(obj.optString("palettePrimaryHex"), request.visualTheme.primaryColorHex),
                    paletteSecondaryHex = sanitizeHex(obj.optString("paletteSecondaryHex"), request.visualTheme.secondaryColorHex),
                    paletteAccentHex = sanitizeHex(obj.optString("paletteAccentHex"), "#F59E0B"),
                    paletteBgHex = sanitizeHex(obj.optString("paletteBgHex"), request.visualTheme.bgHex),
                    typographyFontFamily = "sans-serif-medium",
                    pacingBpm = obj.optInt("pacingBpm", parsedGenre.defaultBpm).coerceIn(70, 155),
                    musicGenre = parsedGenre,
                    isAppPromotionMode = isPromo,
                    allowMatchingIdentity = request.allowMatchingSeriesStyle,
                    openRouterModelUsed = modelId
                )
            }
    }

    private fun detectAppPromotion(topic: String): Boolean {
        val lower = topic.lowercase()
        return listOf("app", "অ্যাপ", "promo", "প্রোমো", "play store", "mobile app", "apk", "launch my app", "jarvis app")
            .any { lower.contains(it) }
    }

    private fun sanitizeHex(raw: String, fallback: String): String {
        val clean = raw.trim()
        return if (Regex("^#[0-9A-Fa-f]{6}$").matches(clean)) clean else fallback
    }
}
