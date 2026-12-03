package com.jarvis.assistant.automation.video.motion.ai

import android.content.Context
import android.util.Log
import com.jarvis.assistant.automation.video.motion.CreativeDirection
import com.jarvis.assistant.automation.video.motion.MotionProjectBundle
import com.jarvis.assistant.automation.video.motion.PipelineStage
import com.jarvis.assistant.automation.video.motion.StoryboardScene
import com.jarvis.assistant.automation.video.motion.VideoGenerationRequest
import com.jarvis.assistant.automation.video.motion.VideoProjectMetadata
import com.jarvis.assistant.automation.video.motion.VideoProjectStatus
import com.jarvis.assistant.automation.video.motion.VideoScript

/**
 * Isolated AI Manager for Motion Graphics Production.
 * Exclusively uses OpenRouter AI with automatic multi-model failover
 * and dynamic prompt brief analysis — zero hardcoded sample fallbacks.
 */
class MotionGraphicsAIManager(context: Context) {

    companion object {
        private const val TAG = "MotionGraphicsAIMgr"
        private const val MAX_DIVERSITY_ATTEMPTS = 2

        fun reconcileSceneDurations(scenes: MutableList<StoryboardScene>, targetTotalMs: Long) {
            if (scenes.isEmpty() || targetTotalMs <= 0L) return
            val safeTarget = targetTotalMs.coerceAtLeast(scenes.size * 1000L)
            val currentSum = scenes.sumOf { it.durationMs.coerceAtLeast(1000L) }.coerceAtLeast(1L)
            var cursor = 0L
            var assigned = 0L
            for (i in scenes.indices) {
                val scene = scenes[i]
                val scaled = if (i == scenes.lastIndex) {
                    (safeTarget - assigned).coerceAtLeast(1000L)
                } else {
                    ((scene.durationMs.coerceAtLeast(1000L).toDouble() / currentSum.toDouble()) * safeTarget)
                        .toLong()
                        .coerceAtLeast(1000L)
                }
                scene.startMs = cursor
                scene.durationMs = scaled
                scene.endMs = cursor + scaled
                cursor += scaled
                assigned += scaled
            }
        }
    }

    val config: OpenRouterConfig = OpenRouterConfig.getInstance(context)
    val client: OpenRouterClient = OpenRouterClient(config)
    val modelRepository: OpenRouterModelRepository = OpenRouterModelRepository(config, client)

    private val promptEngine = MotionGraphicsPromptEngine(client, modelRepository)
    private val storyboardGenerator = StoryboardGenerator(client, modelRepository)
    private val motionDesignPlanner = MotionDesignPlanner()
    private val assetPromptGenerator = AssetPromptGenerator()
    private val soundDesignPlanner = SoundDesignPlanner()
    private val toolRegistry = com.jarvis.assistant.automation.video.motion.assets.AutonomousAssetToolRegistry(context)

    private fun buildCompactToolSummary(): String =
        toolRegistry.listToolDefinitions().joinToString("\n") { t ->
            "- ${t.name} (available=${t.available}): ${t.purpose}"
        }

    data class PlannedProductionResult(
        val direction: CreativeDirection,
        val script: VideoScript,
        val scenes: MutableList<StoryboardScene>,
        val bundle: MotionProjectBundle,
        val diversityResult: DiversityCheckResult
    )

    suspend fun planDynamicProduction(
        projectId: String,
        sanitizedTitle: String,
        request: VideoGenerationRequest,
        historyForDiversityCheck: List<Pair<VideoProjectMetadata, List<StoryboardScene>>>,
        onWarningRecorded: ((stage: PipelineStage, pct: Int, modelUsed: String, summaryBn: String, technicalCause: String) -> Unit)? = null,
        onStageMessage: ((PipelineStage, Int, String) -> Unit)? = null
    ): Result<PlannedProductionResult> {
        val brief = PromptBriefAnalyzer.analyze(request.topic, request.rawScriptOrNotes, request.targetDurationSeconds)
        val recentTitles = historyForDiversityCheck.map { it.first.title }
        var antiRepetitionNotes = emptyList<String>()
        var lastDirection: CreativeDirection? = null
        var lastPkg: StoryboardGenerator.GeneratedStoryboardPackage? = null
        var lastDiversity = DiversityCheckResult(true, 0.0)

        val provider = config.primaryProvider
        if (!config.hasApiKey(provider)) {
            throw MissingOpenRouterConfigException(
                "${provider.displayName} API Key সংযুক্ত নেই! অনুগ্রহ করে AI & Keys ট্যাব থেকে আপনার ${provider.shortLabel} API Key সেভ করুন।"
            )
        }

        if (modelRepository.getCurrentModels(provider).isEmpty()) {
            modelRepository.refreshModels(provider = provider)
        }

        for (attempt in 1..MAX_DIVERSITY_ATTEMPTS) {
            val basePct = if (attempt == 1) 8 else 11
            onStageMessage?.invoke(
                PipelineStage.PLANNING,
                basePct,
                if (attempt == 1) {
                    "প্রম্পট অ্যানালাইসিস (${brief.videoType.label}) ও ক্রিয়েটিভ ডিরেকশন নির্ধারণ হচ্ছে..."
                } else {
                    "পূর্বের ভিডিওর সাথে সাদৃশ্য পাওয়া গেছে; নতুন কনসেপ্ট তৈরি হচ্ছে (Attempt $attempt)..."
                }
            )

            val direction = resolveDirectionWithFailover(
                request = request,
                brief = brief,
                recentTitles = recentTitles,
                antiRepetitionNotes = antiRepetitionNotes,
                onWarningRecorded = onWarningRecorded,
                onProgressBump = { subPct, msg ->
                    onStageMessage?.invoke(PipelineStage.PLANNING, subPct, msg)
                }
            )

            onStageMessage?.invoke(
                PipelineStage.SCRIPTING,
                16,
                "AI (${direction.openRouterModelUsed.substringAfterLast('/')}) দিয়ে স্ক্রিপ্ট ও মোশন স্টোরিবোর্ড তৈরি হচ্ছে..."
            )

            val pkg = resolveStoryboardWithFailover(
                request = request,
                direction = direction,
                brief = brief,
                antiRepetitionNotes = antiRepetitionNotes,
                onWarningRecorded = onWarningRecorded,
                onProgressBump = { subPct, msg ->
                    onStageMessage?.invoke(PipelineStage.SCRIPTING, subPct, msg)
                }
            )

            val diversity = ProductionValidator.compareDiversity(
                newTopic = request.topic,
                newDirection = direction,
                newScenes = pkg.scenes,
                previousProjects = historyForDiversityCheck
            )

            lastDirection = direction
            lastPkg = pkg
            lastDiversity = diversity

            if (diversity.isDiverseEnough) {
                Log.i(TAG, "Diversity validation finished (score=${diversity.maxSimilarityScore}, model=${direction.openRouterModelUsed})")
                break
            } else {
                Log.w(TAG, "Diversity warning (score=${diversity.maxSimilarityScore}): ${diversity.overlapReasons}")
                antiRepetitionNotes = diversity.overlapReasons +
                    "Do NOT use palette ${direction.palettePrimaryHex} or motif '${direction.visualIdentity}' again."
            }
        }

        val finalDirection = lastDirection
            ?: throw OpenRouterRequestException(502, "OpenRouter AI ক্রিয়েটিভ ডিরেকশন তৈরি করতে পারেনি।")
        val finalPkg = lastPkg
            ?: throw OpenRouterRequestException(502, "OpenRouter AI স্টোরিবোর্ড তৈরি করতে পারেনি।")

        val precomputedTotalMs = request.precomputedSegmentDurationsMs?.takeIf { it.isNotEmpty() }?.sum()
        val desiredTargetMs = when {
            request.inputMode == com.jarvis.assistant.automation.video.motion.StudioInputMode.VIDEO_TO_VIDEO && request.videoSourceInfo != null ->
                request.videoSourceInfo.durationMs.coerceAtLeast(3000L)
            precomputedTotalMs != null -> precomputedTotalMs.coerceAtLeast(3000L)
            else -> ((brief.requestedDurationSec ?: request.targetDurationSeconds).coerceIn(15, 300) * 1000L)
        }
        reconcileSceneDurations(finalPkg.scenes, desiredTargetMs)

        onStageMessage?.invoke(
            PipelineStage.STORYBOARD,
            26,
            "এডিটেবল টাইমলাইন লেয়ার, অ্যাসেট ম্যানিফেস্ট এবং ৫-ট্র্যাক সাউন্ড ডিজাইন সাজানো হচ্ছে..."
        )

        val layeredScenes = motionDesignPlanner.populateEditableLayers(finalPkg.scenes, finalDirection)
        com.jarvis.assistant.automation.video.motion.DynamicAnimationEngine.enrichSceneChoreography(
            scenes = layeredScenes,
            topic = request.topic,
            isVideoToVideo = request.inputMode == com.jarvis.assistant.automation.video.motion.StudioInputMode.VIDEO_TO_VIDEO,
            isAudioToVideo = request.inputMode == com.jarvis.assistant.automation.video.motion.StudioInputMode.AUDIO_TO_VIDEO || !request.decodedSourceAudioPath.isNullOrBlank()
        )
        val manifest = assetPromptGenerator.buildAssetManifest(request, finalDirection, layeredScenes)
        val audioClips = soundDesignPlanner.buildAudioTimeline(request, finalDirection, layeredScenes)

        val fingerprint = ProductionValidator.buildProjectFingerprint(request.topic, finalDirection, layeredScenes)
        val stampedDirection = finalDirection.copy(fingerprintSignature = fingerprint)

        val effectiveTargetSec = (layeredScenes.sumOf { it.durationMs } / 1000L).toInt()
            .coerceAtLeast(1)

        val metadata = VideoProjectMetadata(
            projectId = projectId,
            title = sanitizedTitle,
            topic = request.topic,
            createdAtMs = System.currentTimeMillis(),
            updatedAtMs = System.currentTimeMillis(),
            status = VideoProjectStatus.IN_PROGRESS,
            currentStage = PipelineStage.STORYBOARD,
            progressPercent = 28,
            narrationStatusBn = "স্টোরিবোর্ড ও টাইমলাইন প্রস্তুত (${brief.videoType.label})",
            aspectRatio = request.aspectRatio,
            targetDurationSec = effectiveTargetSec,
            language = request.language,
            visualTheme = request.visualTheme,
            resolutionPreset = request.resolutionPreset,
            frameRate = request.frameRate,
            creativeDirection = stampedDirection,
            voiceEngineMode = request.voiceEngineMode,
            aiVoiceName = request.aiVoiceName,
            sourceAudioPath = request.decodedSourceAudioPath,
            inputMode = request.inputMode,
            sourceVideoPath = request.videoSourceInfo?.sourcePath,
            manifestVersion = 2
        )

        val bundle = MotionProjectBundle(
            metadata = metadata,
            creativeDirection = stampedDirection,
            script = finalPkg.script,
            scenes = layeredScenes,
            assetManifest = manifest,
            audioTracks = audioClips,
            isDraftReadyForPreview = true,
            preUploadedAssets = request.userUploadedAssets.filter { it.isSelected }.toMutableList(),
            videoSourceInfo = request.videoSourceInfo,
            speechSegments = request.speechSegments.toMutableList(),
            animationHistoryIds = layeredScenes.map { it.animationFamily.name }.distinct().toMutableList()
        )

        return Result.success(
            PlannedProductionResult(
                direction = stampedDirection,
                script = finalPkg.script,
                scenes = layeredScenes,
                bundle = bundle,
                diversityResult = lastDiversity
            )
        )
    }

    private suspend fun resolveDirectionWithFailover(
        request: VideoGenerationRequest,
        brief: ExtractedPromptBrief,
        recentTitles: List<String>,
        antiRepetitionNotes: List<String>,
        onWarningRecorded: ((stage: PipelineStage, pct: Int, modelUsed: String, summaryBn: String, technicalCause: String) -> Unit)?,
        onProgressBump: (Int, String) -> Unit
    ): CreativeDirection {
        val candidates = modelRepository.getFailoverCandidates(OpenRouterStageRole.CREATIVE_DIRECTOR, maxAttempts = 3)
        var lastError: Throwable? = null
        var failedModel = ""

        for ((idx, modelId) in candidates.withIndex()) {
            if (idx > 0) {
                com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logRetryOrFailover(
                    action = "motion_direction_model_failover",
                    detail = "Switching creative director model after failure: ${lastError?.message.orEmpty()}",
                    modelOrProvider = "${config.primaryProvider.shortLabel}:$modelId",
                    attempt = idx + 1,
                    taskName = "Motion Video: ${request.topic}"
                )
                onProgressBump(
                    8 + idx * 2,
                    "প্রাথমিক মডেল রেসপন্স করেনি — বিকল্প AI মডেল (${modelId.substringAfterLast('/')})-এ সুইচ হচ্ছে..."
                )
            }
            val result = promptEngine.generateCreativeDirection(
                request = request,
                recentProjectTitles = recentTitles,
                antiRepetitionNotes = antiRepetitionNotes,
                brief = brief,
                modelOverride = modelId,
                toolDefinitionsSummary = buildCompactToolSummary()
            )
            if (result.isSuccess) {
                return result.getOrThrow()
            }
            lastError = result.exceptionOrNull()
            failedModel = modelId
            Log.w(TAG, "Creative direction attempt #${idx + 1} ($modelId) failed: ${lastError?.message}")
        }

        val errSummary = lastError?.message ?: "OpenRouter timeout or invalid JSON at planning step"
        com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logError(
            action = "motion_direction_exhausted",
            detail = errSummary,
            modelOrProvider = "${config.primaryProvider.shortLabel}:$failedModel",
            taskName = "Motion Video: ${request.topic}"
        )
        onWarningRecorded?.invoke(
            PipelineStage.PLANNING,
            12,
            failedModel,
            "OpenRouter মডেল ($failedModel) থেকে ক্রিয়েটিভ ডিরেকশন রেসপন্স পাওয়া যায়নি: $errSummary",
            "CreativeDirection failover exhausted: $errSummary"
        )
        throw (lastError as? OpenRouterRequestException)
            ?: OpenRouterRequestException(502, "OpenRouter AI পরিকল্পনা তৈরি করতে পারেনি ($failedModel): $errSummary")
    }

    private suspend fun resolveStoryboardWithFailover(
        request: VideoGenerationRequest,
        direction: CreativeDirection,
        brief: ExtractedPromptBrief,
        antiRepetitionNotes: List<String>,
        onWarningRecorded: ((stage: PipelineStage, pct: Int, modelUsed: String, summaryBn: String, technicalCause: String) -> Unit)?,
        onProgressBump: (Int, String) -> Unit
    ): StoryboardGenerator.GeneratedStoryboardPackage {
        val preferredFirst = direction.openRouterModelUsed.takeIf { it.isNotBlank() }
        val candidates = buildList {
            if (preferredFirst != null) add(preferredFirst)
            modelRepository.getFailoverCandidates(OpenRouterStageRole.STORYBOARD_DIRECTOR, maxAttempts = 3)
                .forEach { if (it !in this) add(it) }
        }.take(3)

        var lastError: Throwable? = null
        var failedModel = ""

        for ((idx, modelId) in candidates.withIndex()) {
            if (idx > 0) {
                com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logRetryOrFailover(
                    action = "motion_storyboard_model_failover",
                    detail = "Switching storyboard model after failure: ${lastError?.message.orEmpty()}",
                    modelOrProvider = "${config.primaryProvider.shortLabel}:$modelId",
                    attempt = idx + 1,
                    taskName = "Motion Video: ${request.topic}"
                )
                onProgressBump(
                    16 + idx * 2,
                    "স্টোরিবোর্ড জেনারেশনে বিকল্প AI মডেল (${modelId.substringAfterLast('/')}) চেষ্টা করছি..."
                )
            }
            val result = storyboardGenerator.generateDynamicScriptAndStoryboard(
                request = request,
                direction = direction,
                antiRepetitionNotes = antiRepetitionNotes,
                brief = brief,
                modelOverride = modelId,
                toolDefinitionsSummary = buildCompactToolSummary()
            )
            if (result.isSuccess) {
                return result.getOrThrow()
            }
            lastError = result.exceptionOrNull()
            failedModel = modelId
            Log.w(TAG, "Storyboard attempt #${idx + 1} ($modelId) failed: ${lastError?.message}")
        }

        val errSummary = lastError?.message ?: "Storyboard generation timeout or invalid JSON"
        com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logError(
            action = "motion_storyboard_exhausted",
            detail = errSummary,
            modelOrProvider = "${config.primaryProvider.shortLabel}:$failedModel",
            taskName = "Motion Video: ${request.topic}"
        )
        onWarningRecorded?.invoke(
            PipelineStage.SCRIPTING,
            22,
            failedModel,
            "OpenRouter স্টোরিবোর্ড রেসপন্স পাওয়া যায়নি ($failedModel): $errSummary",
            "Storyboard failover exhausted: $errSummary"
        )
        throw (lastError as? OpenRouterRequestException)
            ?: OpenRouterRequestException(502, "OpenRouter স্টোরিবোর্ড তৈরি করতে পারেনি ($failedModel): $errSummary")
    }
}
