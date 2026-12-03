package com.jarvis.assistant.automation.video.motion.ai

import com.jarvis.assistant.automation.video.motion.CameraMotionType
import com.jarvis.assistant.automation.video.motion.CreativeDirection
import com.jarvis.assistant.automation.video.motion.EasingType
import com.jarvis.assistant.automation.video.motion.ParticlePreset
import com.jarvis.assistant.automation.video.motion.SceneTransitionType
import com.jarvis.assistant.automation.video.motion.SfxKind
import com.jarvis.assistant.automation.video.motion.SoundEffectType
import com.jarvis.assistant.automation.video.motion.StoryboardScene
import com.jarvis.assistant.automation.video.motion.TextAnimationStyle
import com.jarvis.assistant.automation.video.motion.TransitionSpec
import com.jarvis.assistant.automation.video.motion.TransitionType15
import com.jarvis.assistant.automation.video.motion.VectorOverlayType
import com.jarvis.assistant.automation.video.motion.VideoGenerationRequest
import com.jarvis.assistant.automation.video.motion.VideoScript
import com.jarvis.assistant.automation.video.motion.VideoScriptSection
import com.jarvis.assistant.automation.video.motion.VisualEffectType
import com.jarvis.assistant.automation.video.motion.VisualLayoutStyle
import org.json.JSONArray
import org.json.JSONObject

/**
 * Generates dynamic, prompt-unique scene scripts & motion storyboards via OpenRouter AI.
 * Never returns static canned templates.
 */
class StoryboardGenerator(
    private val client: OpenRouterClient,
    private val modelRepository: OpenRouterModelRepository
) {

    data class GeneratedStoryboardPackage(
        val script: VideoScript,
        val scenes: MutableList<StoryboardScene>,
        val modelUsed: String
    )

    suspend fun generateDynamicScriptAndStoryboard(
        request: VideoGenerationRequest,
        direction: CreativeDirection,
        antiRepetitionNotes: List<String> = emptyList(),
        brief: ExtractedPromptBrief = PromptBriefAnalyzer.analyze(request.topic, request.rawScriptOrNotes, request.targetDurationSeconds),
        modelOverride: String? = null,
        toolDefinitionsSummary: String = ""
    ): Result<GeneratedStoryboardPackage> {
        val modelId = modelOverride?.takeIf { it.isNotBlank() }
            ?: modelRepository.selectModelForStage(OpenRouterStageRole.STORYBOARD_DIRECTOR)
        val isBn = request.language.equals("bn", ignoreCase = true) || request.language.contains("bengali", true)
        val langLabel = if (isBn) "Natural conversational Bengali (বাংলা)" else "Clear modern English"
        val selectedUploads = request.userUploadedAssets.filter { it.isSelected }
        val effectiveTargetSec = brief.requestedDurationSec ?: request.targetDurationSeconds
        val precomputedDurations = request.precomputedSegmentDurationsMs.orEmpty()
        val baseScenes = when {
            precomputedDurations.isNotEmpty() -> precomputedDurations.size
            brief.sceneBeats.size in 4..10 -> brief.sceneBeats.size
            effectiveTargetSec <= 35 -> 4
            effectiveTargetSec <= 65 -> 5
            effectiveTargetSec <= 110 -> 7
            else -> 9
        }
        val suggestedScenes = maxOf(baseScenes, selectedUploads.size).coerceIn(2, 16)

        val systemPrompt = """
            You are a Lead Motion Graphics Director & Scriptwriter.
            Design an original, bespoke $suggestedScenes-scene motion graphics storyboard specifically for the user's prompt, VIDEO TYPE (${brief.videoType.label}), and extracted values/numbers.
            Language for narrationText, title, onScreenHeadline, onScreenSubtext: $langLabel.
            CRITICAL RULES FOR ALL PROMPTS (SHORT OR LONG):
            - Match the requested video type (${brief.videoType.name}) visually (e.g. SPLIT_COMPARISON for versus/comparison, DATA_DASHBOARD for stats/KPIs, CODE_TERMINAL/TIMELINE_NODES for tutorials, DEVICE_FRAME/HERO_CALLOUT for promos).
            - Preserve ALL numeric values, prices, percentages, counts, and entities from CRITICAL VALUES verbatim inside onScreenHeadline/onScreenSubtext and spoken voiceoverText.
            - PROMPT UPSCALING FOR SHORT PROMPTS: Even if the user gave only a brief 1-sentence topic, autonomously expand it into a richly researched, compelling $suggestedScenes-scene production totaling ~$effectiveTargetSec seconds — supply concrete examples, domain insights, comparative metrics/facts, distinct bespoke visual objects/diagrams per scene, and natural energetic storytelling. NEVER emit generic sample filler or repeat the same visual description across scenes.
            - Spoken narration per scene MUST comfortably fit its scene duration (~2.3 words/sec in natural $langLabel) with seamless transitions and zero awkward dead pauses.
            If user provided custom notes/script, preserve their core message while choreographing scenes cleanly.
            If the user provided pre-uploaded images, dedicate scenes to showcase ALL of them naturally using "preUploadedIndex" (0-based index, or null for scenes using newly generated visuals).
            Vary visualLayoutStyle, camera motion, text animation styles, VFX combinations, particle systems, vector HUDs, transitions, and sound cues meaningfully per scene — NEVER repeat a uniform pattern.

            Allowed enums:
            - sectionType: HOOK | INTRO | MAIN_POINT | VISUAL_DEMO | CONCLUSION | CTA
            - visualLayoutStyle: HERO_CALLOUT | SPLIT_COMPARISON | DATA_DASHBOARD | DEVICE_FRAME | TIMELINE_NODES | CODE_TERMINAL | BLUEPRINT_SCHEMATIC | QUOTE_SPOTLIGHT
            - cameraMotion: ZOOM_IN | ZOOM_OUT | PAN_LEFT | PAN_RIGHT | PARALLAX | PULSE | STATIC | TILT_2_5D_LEFT | TILT_2_5D_RIGHT | PUSH_IN_DRAMATIC | ORBIT_DRIFT
            - transitionType: FADE | CROSS_DISSOLVE | ZOOM | WHIP_PAN | DIRECTIONAL_WIPE | MASK_REVEAL | GLITCH | LIGHT_SWEEP | FLASH | MOTION_BLUR | MORPH | SHAPE | PARTICLE | CINEMATIC_CAMERA | CUSTOM_KEYFRAME
            - textAnimation: KINETIC_POP | LETTER_BY_LETTER | WORD_REVEAL | TYPEWRITER | MASK_SLIDE | TRACKING_EXPAND | EXTRUDED_3D | GLITCH_DECODE
            - vfxEffects (pick 2-4): GLOW_NEON | BLOOM | MOTION_BLUR | RADIAL_BLUR | GAUSSIAN_SOFT | LENS_FLARE | LIGHT_RAYS | CHROMATIC_ABERRATION | RGB_SPLIT | SCANLINES | FILM_GRAIN | VIGNETTE | LIGHT_LEAK | COLOR_GRADE | WAVE_DISTORTION | DROP_SHADOW_REFLECTION
            - particlePreset: NONE | FLOATING_BOKEH | ENERGY_STREAMS | AMBIENT_DUST | SPARK_SHOWER | NEURAL_NETWORK | ORBIT_TRAILS | BURST_EXPLOSION
            - vectorOverlay: NONE | HUD_RETICLE | AUDIO_WAVEFORM | EQUALIZER_BARS | PROGRESS_RING | SCANNER_GRID | DATA_CHART | LOGO_BADGE | MORPHING_GEOMETRY | TIMELINE_AXIS
            - sfxKind: NONE | UI_CLICK | DIGITAL_BEEP | NOTIFICATION_CHIME | WHOOSH | SWISH | CINEMATIC_IMPACT | RISER_BUILD | ELECTRONIC_PULSE | SCANNING_SWEEP | MECHANICAL_CLICK | AMBIENT_HUM | TRANSITION_SWELL
            - iconCategory: BRAIN | ROCKET | CHART | CODE | PLAY | GLOBE | SHIELD | TECH

            Return ONLY valid JSON:
            {
              "scenes": [
                {
                  "sectionType": "HOOK",
                  "title": "short scene title",
                  "durationSec": 5,
                  "voiceoverText": "spoken narration in target language",
                  "onScreenHeadline": "bold 2-5 word headline",
                  "onScreenSubtext": "concise supporting line",
                  "visualPrompt": "detailed AI image / scene composition description tailored exclusively to this exact scene",
                  "visualLayoutStyle": "HERO_CALLOUT",
                  "preUploadedIndex": null,
                  "iconCategory": "ROCKET",
                  "cameraMotion": "PUSH_IN_DRAMATIC",
                  "transitionType": "WHIP_PAN",
                  "textAnimation": "KINETIC_POP",
                  "vfxEffects": ["GLOW_NEON", "CHROMATIC_ABERRATION", "VIGNETTE"],
                  "particlePreset": "SPARK_SHOWER",
                  "vectorOverlay": "HUD_RETICLE",
                  "sfxKind": "CINEMATIC_IMPACT"
                }
              ]
            }
        """.trimIndent()

        val userPrompt = buildString {
            appendLine("TOPIC (${request.topic.length} chars): ${request.topic.take(2200)}")
            appendLine(brief.structuredSummaryForAi)
            appendLine("CREATIVE CONCEPT: ${direction.conceptSummary}")
            appendLine("VISUAL IDENTITY: ${direction.visualIdentity} (Tone: ${direction.tone})")
            appendLine("TARGET DURATION TOTAL: ~${effectiveTargetSec} seconds across $suggestedScenes scenes")
            appendLine("APP PROMOTION MODE: ${direction.isAppPromotionMode}")
            if (toolDefinitionsSummary.isNotBlank()) {
                appendLine("AVAILABLE ASSET & AUDIO TOOLS:")
                appendLine(toolDefinitionsSummary.take(900))
            }
            if (precomputedDurations.isNotEmpty()) {
                appendLine("USER UPLOADED SOURCE AUDIO MODE: Generate visuals synchronized to these exact ${precomputedDurations.size} audio segments (seconds): ${precomputedDurations.joinToString(", ") { "${(it / 1000.0).let { s -> String.format("%.1fs", s) }}" }}")
            }
            if (request.speechSegments.isNotEmpty()) {
                appendLine("SPEECH TRANSCRIPT & KEYWORDS PER SEGMENT:")
                request.speechSegments.take(10).forEachIndexed { idx, seg ->
                    appendLine("  [${idx}] ${seg.startMs / 1000.0}s-${seg.endMs / 1000.0}s (${seg.emotionCue}, intensity=${"%.2f".format(seg.intensity)}): \"${seg.text.take(120)}\" keywords=${seg.keywords.joinToString(",")}")
                }
            }
            if (request.videoSourceInfo != null) {
                val vs = request.videoSourceInfo
                appendLine("VIDEO-TO-VIDEO FOOTAGE: '${vs.displayName}' ${vs.width}x${vs.height} (${vs.durationMs / 1000}s, cuts at ${vs.sceneCutTimestampsMs.joinToString(",") { "${it}ms" }}). Choreograph overlays/HUD/captions over live source footage.")
            }
            if (selectedUploads.isNotEmpty()) {
                appendLine("USER PRE-UPLOADED IMAGES (${selectedUploads.size} selected — incorporate ALL indices 0..${selectedUploads.lastIndex} across scenes):")
                selectedUploads.forEachIndexed { idx, asset ->
                    val desc = asset.label.ifBlank { asset.displayName }
                    appendLine("  [$idx] \"$desc\" (file: ${asset.displayName})")
                }
            }
            if (!request.rawScriptOrNotes.isNullOrBlank()) {
                appendLine("USER PROVIDED SCRIPT/NOTES (incorporate faithfully):")
                appendLine(request.rawScriptOrNotes.take(2600))
            }
            if (antiRepetitionNotes.isNotEmpty()) {
                appendLine("MANDATORY DIVERSITY RETRY — CHANGE EVERYTHING ABOUT THESE PRIOR OVERLAPS:")
                antiRepetitionNotes.forEach { appendLine("- $it") }
            }
        }

        return client.completeJson(modelId, systemPrompt, userPrompt, temperature = 0.85, maxTokens = 4096)
            .mapCatching { jsonStr ->
                val root = JSONObject(jsonStr)
                val arr = root.optJSONArray("scenes") ?: throw IllegalStateException("OpenRouter response missing 'scenes' array")
                if (arr.length() < 2) throw IllegalStateException("OpenRouter returned fewer than 2 scenes")

                val scenes = mutableListOf<StoryboardScene>()
                val scriptSections = mutableListOf<VideoScriptSection>()
                var currentMs = 0L
                val layoutCycle = VisualLayoutStyle.entries

                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val sectionType = obj.optString("sectionType", defaultSectionType(i, arr.length())).uppercase()
                    val title = obj.optString("title", "Scene ${i + 1}").trim()
                    val precomputedMs = precomputedDurations.getOrNull(scenes.size)
                    val durSec = if (precomputedMs != null) {
                        (precomputedMs / 1000L).toInt().coerceAtLeast(1)
                    } else {
                        obj.optInt("durationSec", (request.targetDurationSeconds / arr.length()).coerceIn(3, 12)).coerceIn(3, 16)
                    }
                    val durMs = precomputedMs ?: (durSec * 1000L)
                    val voiceover = obj.optString("voiceoverText", title).trim()
                    val headline = obj.optString("onScreenHeadline", title).trim()
                    val subtext = obj.optString("onScreenSubtext", "").trim()
                    val visualPrompt = obj.optString("visualPrompt", "Cinematic motion graphic for $headline in ${direction.visualIdentity} style").trim()

                    val rawUploadIdx = if (obj.has("preUploadedIndex") && !obj.isNull("preUploadedIndex")) {
                        obj.optInt("preUploadedIndex", -1)
                    } else {
                        -1
                    }
                    val assignedUploadId = selectedUploads.getOrNull(rawUploadIdx)?.id

                    val layoutStyle = parseEnum(
                        obj.optString("visualLayoutStyle"),
                        layoutCycle[i % layoutCycle.size]
                    )

                    val icon = obj.optString("iconCategory", "TECH").uppercase()
                    val cam = parseEnum(obj.optString("cameraMotion"), CameraMotionType.ZOOM_IN)
                    val trans15 = parseEnum(obj.optString("transitionType"), TransitionType15.CROSS_DISSOLVE)
                    val textAnim = parseEnum(obj.optString("textAnimation"), TextAnimationStyle.KINETIC_POP)
                    val particles = parseEnum(obj.optString("particlePreset"), ParticlePreset.AMBIENT_DUST)
                    val vector = parseEnum(obj.optString("vectorOverlay"), VectorOverlayType.NONE)
                    val sfx = parseEnum(obj.optString("sfxKind"), SfxKind.WHOOSH)
                    val vfxList = parseVfxArray(obj.optJSONArray("vfxEffects"))

                    val shakeVal = obj.optDouble("shakeIntensity", -1.0).toFloat().let { raw ->
                        when {
                            raw in 0f..1f -> raw
                            sectionType == "HOOK" || trans15 in setOf(TransitionType15.GLITCH, TransitionType15.WHIP_PAN, TransitionType15.FLASH) -> 0.72f
                            cam in setOf(CameraMotionType.PUSH_IN_DRAMATIC, CameraMotionType.PULSE, CameraMotionType.PARALLAX) -> 0.34f
                            else -> 0.16f
                        }
                    }

                    val isVideoMode = request.inputMode == com.jarvis.assistant.automation.video.motion.StudioInputMode.VIDEO_TO_VIDEO && request.videoSourceInfo != null
                    val speechSeg = request.speechSegments.getOrNull(scenes.size)

                    val sceneId = "scene_%02d".format(i + 1)
                    val scene = StoryboardScene(
                        sceneId = sceneId,
                        sceneIndex = i,
                        sectionType = sectionType,
                        title = title,
                        startMs = currentMs,
                        endMs = currentMs + durMs,
                        durationMs = durMs,
                        voiceoverText = voiceover,
                        onScreenHeadline = headline,
                        onScreenSubtext = subtext,
                        iconCategory = icon,
                        cameraMotion = cam,
                        transition = trans15.toLegacy(),
                        soundEffect = mapSfxLegacy(sfx),
                        visualPrompt = visualPrompt,
                        transitionSpec = TransitionSpec(
                            type = trans15,
                            durationMs = 450L,
                            easing = EasingType.CUBIC_BEZIER,
                            directionDegrees = if (i % 2 == 0) 0f else 180f,
                            intensity = 0.85f
                        ),
                        textAnimationStyle = textAnim,
                        vfxEffects = vfxList,
                        particlePreset = particles,
                        vectorOverlay = vector,
                        sfxKind = sfx,
                        palettePrimaryHex = direction.palettePrimaryHex,
                        paletteSecondaryHex = direction.paletteSecondaryHex,
                        paletteAccentHex = direction.paletteAccentHex,
                        paletteBgHex = direction.paletteBgHex,
                        showCaptions = request.enableSubtitles,
                        assignedPreUploadedId = assignedUploadId,
                        visualLayoutStyle = layoutStyle,
                        shakeIntensity = shakeVal,
                        sourceVideoStartMs = currentMs,
                        sourceVideoEndMs = currentMs + durMs,
                        useSourceVideoBackground = isVideoMode,
                        emotionalTone = speechSeg?.emotionCue ?: direction.tone,
                        audioReactiveBoost = speechSeg?.intensity ?: 0.35f
                    )
                    scenes.add(scene)

                    scriptSections.add(
                        VideoScriptSection(
                            sectionNumber = i + 1,
                            sectionType = sectionType,
                            title = title,
                            narrationText = voiceover,
                            onScreenKeywords = listOfNotNull(headline.takeIf { it.isNotBlank() }, subtext.takeIf { it.isNotBlank() }),
                            visualActionDescription = visualPrompt,
                            estimatedDurationSec = durSec
                        )
                    )
                    currentMs += durMs
                }

                // Guarantee ALL selected user pre-uploaded assets get mapped cleanly into scenes
                assignUnmappedUploadsToScenes(selectedUploads, scenes)

                val hookSec = scriptSections.first()
                val introSec = scriptSections.getOrElse(1) { hookSec }
                val ctaSec = scriptSections.last()
                val conclusionSec = scriptSections.getOrElse(scriptSections.size - 2) { ctaSec }
                val mainSecs = if (scriptSections.size > 4) {
                    scriptSections.subList(2, scriptSections.size - 2)
                } else {
                    emptyList()
                }
                val formatted = buildString {
                    appendLine("=== ${request.topic} (${direction.visualIdentity}) ===")
                    scriptSections.forEach { s ->
                        appendLine("[${s.sectionType}] ${s.title}: ${s.narrationText}")
                    }
                }

                val script = VideoScript(
                    topic = request.topic,
                    language = if (isBn) "bn" else "en",
                    hook = hookSec,
                    intro = introSec,
                    mainSections = mainSecs,
                    conclusion = conclusionSec,
                    callToAction = ctaSec,
                    fullFormattedText = formatted
                )

                GeneratedStoryboardPackage(script = script, scenes = scenes, modelUsed = modelId)
            }
    }

    internal fun assignUnmappedUploadsToScenes(
        selectedUploads: List<com.jarvis.assistant.automation.video.motion.PreUploadedAsset>,
        scenes: MutableList<StoryboardScene>
    ) {
        if (selectedUploads.isEmpty() || scenes.isEmpty()) return
        val usedIds = scenes.mapNotNull { it.assignedPreUploadedId }.toMutableSet()
        val unmapped = selectedUploads.filter { it.id !in usedIds }
        if (unmapped.isEmpty()) return

        var uploadIdx = 0
        // First fill scenes without an assigned pre-uploaded image (preferring MAIN_POINT / VISUAL_DEMO / INTRO first)
        val preferredOrder = scenes.sortedBy { s ->
            when (s.sectionType) {
                "VISUAL_DEMO" -> 0
                "MAIN_POINT" -> 1
                "INTRO" -> 2
                "HOOK" -> 3
                else -> 4
            }
        }
        for (scene in preferredOrder) {
            if (uploadIdx >= unmapped.size) break
            if (scene.assignedPreUploadedId == null) {
                scene.assignedPreUploadedId = unmapped[uploadIdx++].id
            }
        }
    }

    private fun defaultSectionType(index: Int, total: Int): String = when {
        index == 0 -> "HOOK"
        index == 1 -> "INTRO"
        index == total - 1 -> "CTA"
        index == total - 2 -> "CONCLUSION"
        else -> "MAIN_POINT"
    }

    private inline fun <reified T : Enum<T>> parseEnum(raw: String?, defaultVal: T): T {
        if (raw.isNullOrBlank()) return defaultVal
        val normalized = raw.trim().uppercase().replace(" ", "_").replace("-", "_")
        return enumValues<T>().firstOrNull { it.name == normalized } ?: defaultVal
    }

    private fun parseVfxArray(arr: JSONArray?): List<VisualEffectType> {
        if (arr == null || arr.length() == 0) {
            return listOf(VisualEffectType.GLOW_NEON, VisualEffectType.VIGNETTE)
        }
        val list = mutableListOf<VisualEffectType>()
        for (i in 0 until arr.length()) {
            val raw = arr.optString(i)
            val parsed = parseEnum(raw, VisualEffectType.GLOW_NEON)
            if (parsed !in list) list.add(parsed)
        }
        return if (list.isEmpty()) listOf(VisualEffectType.GLOW_NEON, VisualEffectType.VIGNETTE) else list
    }

    private fun mapSfxLegacy(sfx: SfxKind): SoundEffectType = when (sfx) {
        SfxKind.WHOOSH, SfxKind.SWISH, SfxKind.TRANSITION_SWELL -> SoundEffectType.WHOOSH
        SfxKind.NOTIFICATION_CHIME -> SoundEffectType.BELL
        SfxKind.UI_CLICK, SfxKind.MECHANICAL_CLICK -> SoundEffectType.POP
        SfxKind.SCANNING_SWEEP, SfxKind.RISER_BUILD -> SoundEffectType.SWEEP
        SfxKind.NONE -> SoundEffectType.NONE
        else -> SoundEffectType.TECH_CHIME
    }
}
