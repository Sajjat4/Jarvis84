package com.jarvis.assistant.automation.video.motion

import android.content.Context
import android.net.Uri
import android.util.Log
import com.jarvis.assistant.automation.state.CentralTaskStateManager
import com.jarvis.assistant.automation.state.EvidenceEntry
import com.jarvis.assistant.automation.state.TaskExecutionState
import com.jarvis.assistant.automation.state.VerificationOutcome
import com.jarvis.assistant.automation.video.motion.ai.MissingOpenRouterConfigException
import com.jarvis.assistant.automation.video.motion.ai.MotionGraphicsAIManager
import com.jarvis.assistant.automation.video.motion.ai.ProductionValidator
import com.jarvis.assistant.data.memory.TaskProjectManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/**
 * Autonomous Master Orchestrator for JARVIS Motion Graphics Production Engine.
 * Runs OpenRouter AI planning, Parallel Pipelines (Draft Structure + Audio + Assets),
 * asset hot-swapping, diversity validation, and verified dual-track MP4 export.
 */
class VideoCreationCoordinator(private val context: Context) {

    companion object {
        private const val TAG = "VideoCoordinator"

        @Volatile
        private var instance: VideoCreationCoordinator? = null

        fun getInstance(context: Context): VideoCreationCoordinator {
            return instance ?: synchronized(this) {
                instance ?: VideoCreationCoordinator(context.applicationContext).also { instance = it }
            }
        }
    }

    val repository = VideoProjectRepository.getInstance(context)
    val errorRepository = VideoErrorRepository.getInstance(context)
    val aiManager = MotionGraphicsAIManager(context)
    val assetDispatcher = ExternalAssetDispatcher(context)
    val audioManager = AudioGenerationManager(context)
    val motionGraphicsEngine = MotionGraphicsEngine(context)
    val renderEngine = LocalMediaCodecRenderEngine(context, motionGraphicsEngine)
    val toolDiscoveryManager = VideoToolDiscoveryManager(context)
    val qaEngine = VideoQualityAssurance(context)
    val exportManager = PlatformExportManager(context)
    val progressManager = VideoProgressManager.getInstance(context)
    private val taskProjectManager = TaskProjectManager.getInstance(context)

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private var activeJob: Job? = null
    private var activeProjectId: String? = null
    private var isPaused = false

    @Volatile
    private var lastTrackedStage: PipelineStage = PipelineStage.INIT
    @Volatile
    private var lastTrackedPercent: Int = 0

    private val _activeBundleFlow = MutableStateFlow<MotionProjectBundle?>(null)
    val activeBundleFlow: StateFlow<MotionProjectBundle?> = _activeBundleFlow.asStateFlow()

    sealed class CoordinatorResult {
        data class Success(val metadata: VideoProjectMetadata, val bundle: MotionProjectBundle, val messageBn: String) : CoordinatorResult()
        data class NeedsAssets(val bundle: MotionProjectBundle, val missingCount: Int, val messageBn: String) : CoordinatorResult()
        data class Error(
            val messageBn: String,
            val errorDetails: String,
            val requiresOpenRouterSetup: Boolean = false,
            val errorRecord: VideoErrorRecord? = null
        ) : CoordinatorResult()
    }

    fun startAutonomousVideoCreation(
        request: VideoGenerationRequest,
        onResult: ((CoordinatorResult) -> Unit)? = null
    ): String {
        val projectId = "vid_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(4)}"

        activeJob?.cancel()
        isPaused = false
        activeProjectId = projectId
        lastTrackedStage = PipelineStage.INIT
        lastTrackedPercent = 2
        progressManager.updateProgress(projectId, PipelineStage.INIT, 2, "অটোনোমাস ভিডিও ইঞ্জিন ও প্রম্পট অ্যানালাইজার চালু হচ্ছে...")
        CentralTaskStateManager.startTask(
            command = "Motion Video: ${request.topic.ifBlank { "Untitled Project" }}",
            intent = "CREATE_MOTION_VIDEO",
            parametersJson = """{"durationSec":${request.targetDurationSeconds},"aspect":"${request.aspectRatio.name}"}""",
            taskId = projectId,
            requiresNetwork = false
        )
        val motionTaskName = "Motion Video: ${request.topic.ifBlank { "Untitled Project" }}"
        com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logTaskLifecycle(
            action = "motion_video_started",
            taskName = motionTaskName,
            taskId = projectId,
            detail = "duration=${request.targetDurationSeconds}s, aspect=${request.aspectRatio.name}, operator=${aiManager.config.primaryProvider.shortLabel}"
        )
        CentralTaskStateManager.updateState(
            taskId = projectId,
            newState = TaskExecutionState.PLANNING,
            progressPercent = 2,
            currentStep = "Initializing Motion Graphics Pipeline..."
        )

        activeJob = scope.launch {
            try {
                val result = executeDynamicPipeline(projectId, request)
                withContext(Dispatchers.Main) {
                    onResult?.invoke(result)
                }
            } catch (_: CancellationException) {
                Log.i(TAG, "Video production job cancelled by user")
                CentralTaskStateManager.cancelTask(projectId, "Motion video creation cancelled")
            } catch (e: MissingOpenRouterConfigException) {
                val msg = e.message ?: "OpenRouter API Key অনুপস্থিত।"
                val saved = recordPipelineError(projectId, request, msg, e, isWarningFallback = false)
                progressManager.updateProgress(projectId, lastTrackedStage, lastTrackedPercent, msg, isFailed = true)
                CentralTaskStateManager.completeWithVerification(
                    taskId = projectId,
                    outcome = VerificationOutcome.VERIFIED_FAILURE,
                    summary = msg
                )
                withContext(Dispatchers.Main) {
                    onResult?.invoke(CoordinatorResult.Error(msg, e.stackTraceToString(), requiresOpenRouterSetup = true, errorRecord = saved))
                }
            } catch (e: Exception) {
                Log.e(TAG, "Pipeline failure at $lastTrackedStage ($lastTrackedPercent%): ${e.message}", e)
                val msg = "ভিডিও তৈরিতে সমস্যা হয়েছে (${lastTrackedPercent}%): ${e.message ?: "অজানা ত্রুটি"}"
                val saved = recordPipelineError(projectId, request, msg, e, isWarningFallback = false)
                progressManager.updateProgress(projectId, lastTrackedStage, lastTrackedPercent, msg, isFailed = true)
                CentralTaskStateManager.completeWithVerification(
                    taskId = projectId,
                    outcome = VerificationOutcome.VERIFIED_FAILURE,
                    summary = msg
                )
                withContext(Dispatchers.Main) {
                    onResult?.invoke(CoordinatorResult.Error(msg, e.stackTraceToString(), errorRecord = saved))
                }
            } finally {
                audioManager.shutdown()
            }
        }

        return projectId
    }

    fun retryWithAutoRepair(
        errorRecord: VideoErrorRecord,
        preUploadedAssets: List<PreUploadedAsset> = emptyList(),
        onResult: ((CoordinatorResult, VideoAutoRepairManager.RepairResult) -> Unit)? = null
    ): VideoAutoRepairManager.RepairResult {
        val repair = VideoAutoRepairManager.repairAndBuildRequest(
            context = context,
            errorRecord = errorRecord,
            preUploadedAssets = preUploadedAssets
        )
        startAutonomousVideoCreation(repair.repairedRequest) { res ->
            onResult?.invoke(res, repair)
        }
        return repair
    }

    private fun recordPipelineError(
        projectId: String,
        request: VideoGenerationRequest,
        messageBn: String,
        throwable: Throwable,
        isWarningFallback: Boolean
    ): VideoErrorRecord {
        val techMsg = throwable.message ?: throwable.javaClass.simpleName
        com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logError(
            action = "motion_pipeline_error",
            detail = "${lastTrackedStage.name} (${lastTrackedPercent}%): $techMsg",
            modelOrProvider = "${aiManager.config.primaryProvider.shortLabel}:${aiManager.config.selectedModelId}",
            taskName = "Motion Video: ${request.topic}"
        )
        return errorRepository.recordError(
            VideoErrorRecord(
                projectId = projectId,
                topic = request.topic,
                rawNotesSnapshot = request.rawScriptOrNotes.orEmpty().take(1200),
                stageName = lastTrackedStage.name,
                progressPercent = lastTrackedPercent,
                modelUsed = aiManager.config.selectedModelId,
                userMessageBn = messageBn,
                technicalSummary = techMsg,
                stackTrace = throwable.stackTraceToString(),
                autoFixStrategy = determineAutoFixStrategy(lastTrackedPercent, throwable.message.orEmpty()),
                isWarningFallback = isWarningFallback,
                language = request.language,
                targetDurationSec = request.targetDurationSeconds,
                aspectRatioName = request.aspectRatio.name,
                sourceAudioUriString = request.sourceAudioUriString,
                sourceAudioDisplayName = request.sourceAudioDisplayName
            )
        )
    }

    private fun determineAutoFixStrategy(pct: Int, techMsg: String): String {
        val lower = techMsg.lowercase()
        return when {
            lower.contains("audio") && lower.contains("decode") -> "CLEAR_CORRUPT_AUDIO_AND_RETRY"
            lower.contains("encoder") || lower.contains("codec") -> "DOWNGRADE_TO_720P_HARDWARE_SAFE_MODE"
            pct in 5..30 || lower.contains("openrouter") || lower.contains("timeout") -> "ROTATE_OPENROUTER_MODEL"
            else -> "REBUILD_BRIEF_AND_RETRY_PIPELINE"
        }
    }

    private fun updateTrackedProgress(
        projectId: String,
        stage: PipelineStage,
        percentage: Int,
        messageBn: String,
        isCompleted: Boolean = false,
        isFailed: Boolean = false,
        isPaused: Boolean = false,
        outputFilePath: String? = null
    ) {
        lastTrackedStage = stage
        lastTrackedPercent = percentage
        progressManager.updateProgress(
            projectId = projectId,
            stage = stage,
            percentage = percentage,
            customMessageBn = messageBn,
            isCompleted = isCompleted,
            isFailed = isFailed,
            isPaused = isPaused,
            outputFilePath = outputFilePath
        )
        val mappedState = when {
            isFailed -> TaskExecutionState.FAILED
            isCompleted -> TaskExecutionState.SUCCESS
            stage in setOf(PipelineStage.INIT, PipelineStage.PLANNING, PipelineStage.SCRIPTING, PipelineStage.STORYBOARD) -> TaskExecutionState.PLANNING
            stage in setOf(PipelineStage.QUALITY_ASSURANCE, PipelineStage.FINAL_EXPORT) -> TaskExecutionState.VERIFYING
            else -> TaskExecutionState.EXECUTING
        }
        if (!isCompleted && !isFailed) {
            CentralTaskStateManager.updateState(
                taskId = projectId,
                newState = mappedState,
                progressPercent = percentage,
                currentStep = messageBn
            )
        }
    }

    private fun recordExportError(
        bundle: MotionProjectBundle,
        messageBn: String,
        throwable: Throwable
    ): VideoErrorRecord {
        return errorRepository.recordError(
            VideoErrorRecord(
                projectId = bundle.metadata.projectId,
                topic = bundle.metadata.topic,
                rawNotesSnapshot = bundle.creativeDirection.conceptSummary.take(1200),
                stageName = lastTrackedStage.name,
                progressPercent = lastTrackedPercent,
                modelUsed = bundle.creativeDirection.openRouterModelUsed.ifBlank { aiManager.config.selectedModelId },
                userMessageBn = messageBn,
                technicalSummary = throwable.message ?: throwable.javaClass.simpleName,
                stackTrace = throwable.stackTraceToString(),
                autoFixStrategy = determineAutoFixStrategy(lastTrackedPercent, throwable.message.orEmpty()),
                isWarningFallback = false,
                language = bundle.metadata.language,
                targetDurationSec = (bundle.scenes.sumOf { it.durationMs } / 1000L).toInt().coerceIn(15, 300),
                aspectRatioName = bundle.metadata.aspectRatio.name
            )
        )
    }

    private suspend fun executeDynamicPipeline(
        projectId: String,
        request: VideoGenerationRequest
    ): CoordinatorResult = withContext(Dispatchers.IO) {
        repository.createProjectDirectory(projectId)

        var effectiveRequest = request
        val assetsDir = repository.getAssetsDir(projectId)
        val audioDir = repository.getAudioDir(projectId)

        if (!request.sourceVideoUriString.isNullOrBlank()) {
            lastTrackedStage = PipelineStage.PLANNING
            lastTrackedPercent = 3
            progressManager.updateProgress(
                projectId,
                PipelineStage.PLANNING,
                3,
                "সোর্স ভিডিও বিশ্লেষণ (দৃশ্য কাট, প্যালেট, ফ্রেম ও অডিও এক্সট্র্যাক্ট) হচ্ছে..."
            )
            val analyzer = com.jarvis.assistant.automation.video.motion.multimodal.VideoSourceAnalyzer(context)
            val analysisRes = analyzer.importAndAnalyzeVideo(
                uri = Uri.parse(request.sourceVideoUriString),
                displayName = request.sourceVideoDisplayName ?: "source_video.mp4",
                sourceDir = assetsDir,
                extractAudio = request.preserveOriginalAudio
            )
            val analyzed = analysisRes.getOrElse { err ->
                throw IllegalStateException("Source video analysis failed: ${err.message}")
            }
            val srcInfo = analyzed.sourceInfo
            val targetAspect = if (request.preserveSourceAspectRatio) {
                analyzed.recommendedAspectRatio
            } else {
                request.aspectRatio
            }

            var speechSegs = emptyList<SpeechTranscriptSegment>()
            var segDurationsMs: List<Long> = emptyList()
            val extractedWav = analyzed.extractedAudioWavPath?.let { File(it) }?.takeIf { it.exists() && it.length() > 64L }
            if (extractedWav != null) {
                val transcriptReport = com.jarvis.assistant.automation.video.motion.multimodal.AudioTranscriptAnalyzer(context)
                    .analyzeAudioFile(extractedWav, request.topic, request.language)
                speechSegs = transcriptReport.segments
                segDurationsMs = speechSegs.map { (it.endMs - it.startMs).coerceAtLeast(1200L) }
            }

            if (segDurationsMs.isEmpty()) {
                val cuts = srcInfo.sceneCutTimestampsMs.filter { it in 1000L..(srcInfo.durationMs - 1000L) }.sorted()
                val bounds = (listOf(0L) + cuts + listOf(srcInfo.durationMs)).distinct().sorted()
                segDurationsMs = if (bounds.size >= 3) {
                    bounds.zipWithNext { a, b -> (b - a).coerceAtLeast(1200L) }
                } else {
                    val count = (srcInfo.durationMs / 4500L).toInt().coerceIn(3, 10)
                    val each = (srcInfo.durationMs / count).coerceAtLeast(1500L)
                    List(count) { idx -> if (idx == count - 1) (srcInfo.durationMs - each * (count - 1)).coerceAtLeast(1200L) else each }
                }
            }

            val derivedTopic = request.topic.ifBlank {
                "Enhance '${srcInfo.displayName.substringBeforeLast('.')}' with dynamic motion graphics & overlays"
            }
            effectiveRequest = request.copy(
                topic = derivedTopic,
                inputMode = StudioInputMode.VIDEO_TO_VIDEO,
                aspectRatio = targetAspect,
                targetDurationSeconds = (srcInfo.durationMs / 1000L).toInt().coerceAtLeast(3),
                precomputedSegmentDurationsMs = segDurationsMs,
                decodedSourceAudioPath = if (request.preserveOriginalAudio) extractedWav?.absolutePath else null,
                speechSegments = speechSegs,
                videoSourceInfo = srcInfo
            )
        } else if (!request.sourceAudioUriString.isNullOrBlank()) {
            lastTrackedStage = PipelineStage.PLANNING
            lastTrackedPercent = 3
            progressManager.updateProgress(
                projectId,
                PipelineStage.PLANNING,
                3,
                "আপলোড করা অডিও বিশ্লেষণ (ভয়েস ট্রান্সক্রিপ্ট, পজ ও বিট সিঙ্ক) হচ্ছে..."
            )
            val decodedWav = File(audioDir, "source_master_audio.wav")
            val decodedOk = AudioImportDecoder.decodeUriToWav(context, Uri.parse(request.sourceAudioUriString), decodedWav)
            if (!decodedOk || !decodedWav.exists() || decodedWav.length() <= 64L) {
                throw IllegalStateException("Uploaded audio file could not be decoded. Try MP3, M4A, AAC, or WAV.")
            }
            val transcriptReport = com.jarvis.assistant.automation.video.motion.multimodal.AudioTranscriptAnalyzer(context)
                .analyzeAudioFile(
                    decodedWavFile = decodedWav,
                    fallbackTopicHint = request.topic.ifBlank { request.sourceAudioDisplayName?.substringBeforeLast('.').orEmpty() },
                    languageHint = request.language
                )
            val totalAudioMs = transcriptReport.totalDurationMs.coerceAtLeast(3000L)
            val segDurations = transcriptReport.segments
                .map { (it.endMs - it.startMs).coerceAtLeast(1000L) }
                .ifEmpty {
                    val targetSegs = (totalAudioMs / 4500L).toInt().coerceIn(3, 12)
                    val eachMs = (totalAudioMs / targetSegs).coerceAtLeast(1500L)
                    List(targetSegs) { eachMs }
                }

            val derivedTopic = request.topic.ifBlank {
                request.sourceAudioDisplayName?.substringBeforeLast('.')?.takeIf { it.isNotBlank() }
                    ?: "Audio Motion Visuals"
            }
            val mergedNotes = buildString {
                if (!request.rawScriptOrNotes.isNullOrBlank()) appendLine(request.rawScriptOrNotes)
                if (transcriptReport.fullTranscript.isNotBlank()) {
                    appendLine("AUDIO TRANSCRIPT (${if (transcriptReport.usedCloudTranscription) "Speech Timing" else "Acoustic Timing"}): ${transcriptReport.fullTranscript.take(2200)}")
                }
            }.trim().takeIf { it.isNotBlank() }

            effectiveRequest = request.copy(
                topic = derivedTopic,
                inputMode = StudioInputMode.AUDIO_TO_VIDEO,
                rawScriptOrNotes = mergedNotes,
                targetDurationSeconds = (totalAudioMs / 1000L).toInt().coerceAtLeast(4),
                precomputedSegmentDurationsMs = segDurations,
                decodedSourceAudioPath = if (request.preserveOriginalAudio) decodedWav.absolutePath else null,
                speechSegments = transcriptReport.segments
            )
        }

        val sanitizedTitle = sanitizeTitle(effectiveRequest.topic)

        lastTrackedStage = PipelineStage.PLANNING
        lastTrackedPercent = 5
        progressManager.updateProgress(
            projectId,
            PipelineStage.PLANNING,
            5,
            "পূর্বের প্রজেক্টগুলো যাচাই করে নতুন ইউনিক মোশন পরিকল্পনা শুরু হচ্ছে..."
        )
        checkPause()

        // Diversity History Lookup
        val recentHistory = repository.loadRecentProjectsWithStoryboards(6)

        // Stage 1-3: Dynamic OpenRouter AI Production Plan (with Multi-Model Failover)
        val plannedResult = aiManager.planDynamicProduction(
            projectId = projectId,
            sanitizedTitle = sanitizedTitle,
            request = effectiveRequest,
            historyForDiversityCheck = recentHistory,
            onWarningRecorded = { stage, pct, modelUsed, summaryBn, technicalCause ->
                lastTrackedStage = stage
                lastTrackedPercent = pct
                errorRepository.recordError(
                    VideoErrorRecord(
                        projectId = projectId,
                        topic = effectiveRequest.topic,
                        rawNotesSnapshot = effectiveRequest.rawScriptOrNotes.orEmpty().take(1200),
                        stageName = stage.name,
                        progressPercent = pct,
                        modelUsed = modelUsed,
                        userMessageBn = summaryBn,
                        technicalSummary = technicalCause,
                        autoFixStrategy = "ROTATE_OPENROUTER_MODEL",
                        isWarningFallback = true,
                        language = effectiveRequest.language,
                        targetDurationSec = effectiveRequest.targetDurationSeconds,
                        aspectRatioName = effectiveRequest.aspectRatio.name,
                        sourceAudioUriString = effectiveRequest.sourceAudioUriString,
                        sourceAudioDisplayName = effectiveRequest.sourceAudioDisplayName
                    )
                )
            }
        ) { stage, pct, msgBn ->
            lastTrackedStage = stage
            lastTrackedPercent = pct
            progressManager.updateProgress(projectId, stage, pct, msgBn)
        }

        val planned = plannedResult.getOrElse { throw it }
        val bundle = planned.bundle
        if (!effectiveRequest.decodedSourceAudioPath.isNullOrBlank()) {
            bundle.metadata.sourceAudioPath = effectiveRequest.decodedSourceAudioPath
            val targetTotalMs = (effectiveRequest.precomputedSegmentDurationsMs?.sum() ?: (effectiveRequest.targetDurationSeconds * 1000L))
                .coerceAtLeast(3000L)
            val currentSum = bundle.scenes.sumOf { it.durationMs }.coerceAtLeast(1L)
            if (kotlin.math.abs(currentSum - targetTotalMs) > 600L && bundle.scenes.isNotEmpty()) {
                val ratio = targetTotalMs.toDouble() / currentSum.toDouble()
                var assigned = 0L
                for (i in bundle.scenes.indices) {
                    val s = bundle.scenes[i]
                    val newDur = if (i == bundle.scenes.lastIndex) {
                        (targetTotalMs - assigned).coerceAtLeast(1000L)
                    } else {
                        (s.durationMs * ratio).toLong().coerceAtLeast(1000L)
                    }
                    s.durationMs = newDur
                    assigned += newDur
                }
                audioManager.recalibrateTimelineAfterAudio(bundle)
            }
        }

        // Pipeline A: Immediate editable structure & draft preview readiness
        repository.saveProjectBundle(bundle)
        _activeBundleFlow.value = bundle
        checkPause()

        // Stage 4: Hardware Encoder Verification
        updateTrackedProgress(projectId, PipelineStage.TOOL_DISCOVERY, 32, "ডিভাইসের H.264 ও AAC হার্ডওয়্যার এনকোডার যাচাই হচ্ছে...")
        val caps = renderEngine.getSupportedCapabilities()
        if (!caps.supportsAvc) {
            throw IllegalStateException("Hardware H.264 (video/avc) encoder is unavailable on this device.")
        }
        checkPause()

        // Pipeline B & C Concurrent Execution: Audio Design + Automated Vector/Chart Assets
        updateTrackedProgress(
            projectId,
            PipelineStage.AUDIO_GEN,
            40,
            "সমান্তরালে ভয়েসওভার, ${bundle.creativeDirection.musicGenre.displayName} মিউজিক, SFX ও গ্রাফিক্স অ্যাসেট তৈরি হচ্ছে..."
        )

        val imagesDir = repository.getImagesDir(projectId)

        coroutineScope {
            val audioDeferred = async { audioManager.produceFullAudioDesign(bundle, audioDir, aiManager) }
            val assetDeferred = async { assetDispatcher.prepareAutomatedAssets(bundle, imagesDir, aiManager) }
            audioDeferred.await()
            assetDeferred.await()
        }

        bundle.metadata.currentStage = PipelineStage.ASSET_COLLECT
        bundle.metadata.progressPercent = 54
        repository.saveProjectBundle(bundle)
        _activeBundleFlow.value = bundle.copy()
        checkPause()

        // Validate Export Dependency Gate
        val readiness = ProductionValidator.validateExportReadiness(bundle, repository.getAvailableStorageBytes())
        if (!readiness.isReadyForFinalExport) {
            val missingCount = readiness.missingRequiredAssets.size + readiness.corruptAssets.size
            val msg = if (missingCount > 0) {
                "খসড়া প্রিভিউ প্রস্তুত! চূড়ান্ত MP4 এক্সপোর্টের আগে Asset Center থেকে $missingCount টি আবশ্যিক অ্যাসেট ইম্পোর্ট করো।"
            } else {
                readiness.warnings.firstOrNull() ?: "এক্সপোর্টের জন্য স্টোরেজ বা অ্যাসেট অসম্পূর্ণ।"
            }
            bundle.metadata.status = VideoProjectStatus.NEEDS_ASSETS
            bundle.metadata.narrationStatusBn = msg
            repository.saveProjectBundle(bundle)
            _activeBundleFlow.value = bundle.copy()
            progressManager.updateProgress(projectId, PipelineStage.ASSET_COLLECT, 55, msg, isCompleted = false, isPaused = true)
            return@withContext CoordinatorResult.NeedsAssets(bundle, missingCount, msg)
        }

        // Proceed directly to Hardware Render + Mux + QA + Export
        renderAndExportBundle(
            bundle = bundle,
            resolutionPreset = effectiveRequest.resolutionPreset,
            frameRate = effectiveRequest.frameRate,
            destination = PlatformExportManager.ExportDestination.MOVIES_GALLERY
        )
    }

    fun exportFinalVideo(
        bundle: MotionProjectBundle,
        resolutionPreset: ResolutionPreset = bundle.metadata.resolutionPreset,
        frameRate: FrameRateOption = bundle.metadata.frameRate,
        destination: PlatformExportManager.ExportDestination = PlatformExportManager.ExportDestination.MOVIES_GALLERY,
        onResult: ((CoordinatorResult) -> Unit)? = null
    ) {
        activeJob?.cancel()
        isPaused = false
        activeProjectId = bundle.metadata.projectId

        activeJob = scope.launch {
            try {
                val res = renderAndExportBundle(bundle, resolutionPreset, frameRate, destination)
                withContext(Dispatchers.Main) { onResult?.invoke(res) }
            } catch (_: CancellationException) {
            } catch (e: Exception) {
                Log.e(TAG, "Final export error at $lastTrackedStage ($lastTrackedPercent%): ${e.message}", e)
                val msg = "এক্সপোর্ট ব্যর্থ হয়েছে (${lastTrackedPercent}%): ${e.message ?: "অজানা ত্রুটি"}"
                val saved = recordExportError(bundle, msg, e)
                progressManager.updateProgress(bundle.metadata.projectId, lastTrackedStage, lastTrackedPercent, msg, isFailed = true)
                withContext(Dispatchers.Main) {
                    onResult?.invoke(CoordinatorResult.Error(msg, e.stackTraceToString(), errorRecord = saved))
                }
            }
        }
    }

    private suspend fun renderAndExportBundle(
        bundle: MotionProjectBundle,
        resolutionPreset: ResolutionPreset,
        frameRate: FrameRateOption,
        destination: PlatformExportManager.ExportDestination
    ): CoordinatorResult = withContext(Dispatchers.IO) {
        val projId = bundle.metadata.projectId

        // Strict export dependency check
        val readiness = ProductionValidator.validateExportReadiness(bundle, repository.getAvailableStorageBytes())
        if (!readiness.isReadyForFinalExport) {
            val missingCount = readiness.missingRequiredAssets.size + readiness.corruptAssets.size
            val msg = if (missingCount > 0) {
                "চূড়ান্ত এক্সপোর্ট ব্লক করা হয়েছে: $missingCount টি আবশ্যিক অ্যাসেট এখনো ইম্পোর্ট করা হয়নি।"
            } else {
                readiness.warnings.firstOrNull() ?: "স্টোরেজ বা অ্যাসেট যাচাই ব্যর্থ হয়েছে।"
            }
            bundle.metadata.status = VideoProjectStatus.NEEDS_ASSETS
            repository.saveProjectBundle(bundle)
            _activeBundleFlow.value = bundle.copy()
            return@withContext CoordinatorResult.NeedsAssets(bundle, missingCount, msg)
        }

        bundle.metadata.resolutionPreset = resolutionPreset
        bundle.metadata.frameRate = frameRate

        val audioDir = repository.getAudioDir(projId)
        var masterAudio = bundle.metadata.masterAudioPath?.let { File(it) }
        if (masterAudio == null || !masterAudio.exists()) {
            masterAudio = audioManager.produceFullAudioDesign(bundle, audioDir, aiManager)
        }

        val exportsDir = repository.getExportsDir(projId)
        val rawVideoFile = File(exportsDir, "${bundle.metadata.title}_master.mp4")

        updateTrackedProgress(
            projId,
            PipelineStage.MOTION_GRAPHICS,
            58,
            "কাইনেটিক মোশন গ্রাফিক্স, VFX ও ${frameRate.fps} FPS ভিডিও রেন্ডার শুরু হচ্ছে..."
        )

        var effectiveRes = resolutionPreset
        var renderSuccess = renderEngine.renderBundleVideo(
            bundle = bundle,
            outputFile = rawVideoFile,
            resolutionPreset = effectiveRes,
            frameRate = frameRate,
            masterAudioFile = masterAudio,
            listener = object : LocalMediaCodecRenderEngine.RenderProgressListener {
                override fun onProgress(percentage: Int, messageBn: String) {
                    updateTrackedProgress(projId, PipelineStage.MOTION_GRAPHICS, percentage, messageBn)
                }
            },
            awaitIfPaused = { checkPause() }
        )

        if (!renderSuccess || !rawVideoFile.exists()) {
            throw IllegalStateException("Hardware video/audio encoder failed to produce valid MP4 output.")
        }
        checkPause()

        // Quality Assurance with automatic repair & single safe-mode re-render if needed
        updateTrackedProgress(projId, PipelineStage.QUALITY_ASSURANCE, 91, "ভিডিও, AAC অডিও, FPS ও ফ্রেম কোয়ালিটি যাচাই হচ্ছে...")
        audioManager.recalibrateTimelineAfterAudio(bundle)
        var expectedMs = bundle.scenes.sumOf { it.durationMs }
        var qa = qaEngine.inspectVideo(
            videoFile = rawVideoFile,
            expectedDurationMs = expectedMs,
            expectedAspect = bundle.metadata.aspectRatio,
            expectAudioTrack = masterAudio.exists(),
            expectedFps = frameRate.fps,
            bundle = bundle,
            masterAudioFile = masterAudio
        )

        if (!qa.isPassed) {
            Log.w(TAG, "QA detected issues (${qa.warnings}); running auto-scene repair & safe re-render...")
            updateTrackedProgress(projId, PipelineStage.QUALITY_ASSURANCE, 92, "কোয়ালিটি ইস্যু স্বয়ংক্রিয়ভাবে রিপেয়ার করে পুনরায় রেন্ডার হচ্ছে...")
            audioManager.recalibrateTimelineAfterAudio(bundle)
            audioManager.enforceExactTimelineDuration(bundle, expectedMs)
            masterAudio = audioManager.remixAudioTracks(bundle, audioDir)
            effectiveRes = ResolutionPreset.HD_720P
            renderSuccess = renderEngine.renderBundleVideo(
                bundle = bundle,
                outputFile = rawVideoFile,
                resolutionPreset = effectiveRes,
                frameRate = frameRate,
                masterAudioFile = masterAudio,
                listener = null,
                awaitIfPaused = { checkPause() }
            )
            if (renderSuccess && rawVideoFile.exists()) {
                expectedMs = bundle.scenes.sumOf { it.durationMs }
                qa = qaEngine.inspectVideo(
                    videoFile = rawVideoFile,
                    expectedDurationMs = expectedMs,
                    expectedAspect = bundle.metadata.aspectRatio,
                    expectAudioTrack = masterAudio.exists(),
                    expectedFps = frameRate.fps,
                    bundle = bundle,
                    masterAudioFile = masterAudio
                )
            }
        }

        bundle.metadata.qaReport = qa
        bundle.metadata.durationFormatted = qa.durationFormatted
        CentralTaskStateManager.appendEvidence(
            projId,
            EvidenceEntry(
                id = "qa_$projId",
                timestampMs = System.currentTimeMillis(),
                checkName = "motion_video_qa",
                passed = qa.isPassed,
                detail = if (qa.isPassed) qa.checksPassed.joinToString("; ") else qa.warnings.joinToString("; "),
                outcome = if (qa.isPassed) VerificationOutcome.VERIFIED_SUCCESS else VerificationOutcome.VERIFIED_FAILURE
            )
        )
        if (!qa.isPassed) {
            throw IllegalStateException("Quality Assurance failed: ${qa.warnings.joinToString("; ")}")
        }

        // Public MediaStore Export & Verification
        updateTrackedProgress(projId, PipelineStage.FINAL_EXPORT, 96, "যাচাইকৃত MP4 গ্যালারিতে এক্সপোর্ট হচ্ছে...")
        val exportResult = exportManager.exportToPublicGallery(bundle.metadata, rawVideoFile, destination)
        if (!exportResult.success) {
            throw IllegalStateException("MediaStore export verification failed: ${exportResult.platformNotes}")
        }

        bundle.metadata.exportedVideoPath = rawVideoFile.absolutePath
        bundle.metadata.exportedGalleryUri = exportResult.publicUri?.toString()
        bundle.metadata.status = VideoProjectStatus.COMPLETED
        bundle.metadata.currentStage = PipelineStage.COMPLETED
        bundle.metadata.progressPercent = 100
        bundle.metadata.narrationStatusBn = "যাচাইকৃত MP4 এক্সপোর্ট সম্পূর্ণ হয়েছে।"

        repository.saveProjectBundle(bundle)
        _activeBundleFlow.value = bundle.copy()

        taskProjectManager.saveProject(
            title = bundle.metadata.title,
            type = "VIDEO",
            appPackage = context.packageName,
            serializedState = "STATUS: COMPLETED | PATH: ${rawVideoFile.absolutePath} | MODEL: ${bundle.creativeDirection.openRouterModelUsed}",
            previewUri = exportResult.publicUri?.toString()
        )

        progressManager.updateProgress(
            projectId = projId,
            stage = PipelineStage.COMPLETED,
            percentage = 100,
            customMessageBn = "ফাইনাল MP4 প্রস্তুত! ${exportResult.destinationPath}-এ সংরক্ষিত হয়েছে।",
            isCompleted = true,
            outputFilePath = rawVideoFile.absolutePath
        )
        CentralTaskStateManager.completeWithVerification(
            taskId = projId,
            outcome = VerificationOutcome.VERIFIED_SUCCESS,
            summary = "Motion video rendered & QA verified (${qa.durationFormatted}, ${qa.fileSizeFormatted})"
        )
        com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logTaskLifecycle(
            action = "motion_video_completed",
            taskName = "Motion Video: ${bundle.metadata.title}",
            taskId = projId,
            detail = "Rendered ${qa.durationFormatted}, ${qa.fileSizeFormatted}, model=${bundle.creativeDirection.openRouterModelUsed}",
            verified = true
        )

        CoordinatorResult.Success(
            metadata = bundle.metadata,
            bundle = bundle,
            messageBn = "যাচাইকৃত MP4 ভিডিও সফলভাবে গ্যালারিতে এক্সপোর্ট হয়েছে!"
        )
    }

    suspend fun loadBundleIntoStudio(projectId: String): MotionProjectBundle? {
        val loaded = repository.loadProjectBundle(projectId)
        if (loaded != null) {
            _activeBundleFlow.value = loaded
        }
        return loaded
    }

    suspend fun updateAndPersistBundle(bundle: MotionProjectBundle) {
        audioManager.recalibrateTimelineAfterAudio(bundle)
        repository.saveProjectBundle(bundle)
        _activeBundleFlow.value = bundle.copy()
    }

    suspend fun remixBundleAudio(bundle: MotionProjectBundle): File {
        val audioDir = repository.getAudioDir(bundle.metadata.projectId)
        val master = audioManager.remixAudioTracks(bundle, audioDir)
        repository.saveProjectBundle(bundle)
        _activeBundleFlow.value = bundle.copy()
        return master
    }

    suspend fun replaceAudioClip(bundle: MotionProjectBundle, clipId: String, uri: android.net.Uri, label: String? = null): Pair<Boolean, String> {
        val audioDir = repository.getAudioDir(bundle.metadata.projectId)
        val res = audioManager.replaceAudioClipFromUri(bundle, clipId, uri, audioDir, label)
        if (res.first) {
            repository.saveProjectBundle(bundle)
            _activeBundleFlow.value = bundle.copy()
        }
        return res
    }

    suspend fun replaceSceneVoiceover(bundle: MotionProjectBundle, sceneId: String, uri: android.net.Uri, label: String? = null): Pair<Boolean, String> {
        val audioDir = repository.getAudioDir(bundle.metadata.projectId)
        val res = audioManager.replaceSceneVoiceoverFromUri(bundle, sceneId, uri, audioDir, label)
        if (res.first) {
            repository.saveProjectBundle(bundle)
            _activeBundleFlow.value = bundle.copy()
        }
        return res
    }

    suspend fun deleteAudioClip(bundle: MotionProjectBundle, clipId: String): Boolean {
        val audioDir = repository.getAudioDir(bundle.metadata.projectId)
        val ok = audioManager.deleteAudioClip(bundle, clipId, audioDir)
        if (ok) {
            repository.saveProjectBundle(bundle)
            _activeBundleFlow.value = bundle.copy()
        }
        return ok
    }

    suspend fun addCustomAudioClip(bundle: MotionProjectBundle, role: AudioTrackRole, label: String, startMs: Long, uri: android.net.Uri): AudioTrackClip? {
        val audioDir = repository.getAudioDir(bundle.metadata.projectId)
        val clip = audioManager.addCustomAudioClipFromUri(bundle, role, label, startMs, uri, audioDir)
        if (clip != null) {
            repository.saveProjectBundle(bundle)
            _activeBundleFlow.value = bundle.copy()
        }
        return clip
    }

    fun pause() {
        isPaused = true
        val projId = activeProjectId ?: return
        progressManager.updateProgress(
            projId,
            lastTrackedStage,
            lastTrackedPercent,
            "বিরতি (${lastTrackedPercent}%) — পজ করা হয়েছে, Resume চাপলে এখান থেকেই চলবে।",
            isPaused = true
        )
    }

    fun resume() {
        isPaused = false
        val projId = activeProjectId ?: return
        progressManager.updateProgress(
            projId,
            lastTrackedStage,
            lastTrackedPercent,
            "পুনরায় চালু হয়েছে (${lastTrackedPercent}%) — ${lastTrackedStage.titleBn}",
            isPaused = false
        )
    }

    fun stop() {
        isPaused = false
        activeJob?.cancel()
        activeJob = null
        audioManager.shutdown()
        activeProjectId?.let { projId ->
            CentralTaskStateManager.cancelTask(projId, "Motion video creation stopped by user")
            com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logTaskLifecycle(
                action = "motion_video_stopped",
                taskName = "Motion Video",
                taskId = projId,
                detail = "Stopped at ${lastTrackedStage.name} (${lastTrackedPercent}%)",
                verified = false
            )
        }
        activeProjectId = null
        lastTrackedStage = PipelineStage.INIT
        lastTrackedPercent = 0
        progressManager.reset()
        _activeBundleFlow.value = null
    }

    fun clearActiveSession() {
        isPaused = false
        activeJob?.cancel()
        activeJob = null
        activeProjectId = null
        lastTrackedStage = PipelineStage.INIT
        lastTrackedPercent = 0
        progressManager.reset()
        _activeBundleFlow.value = null
    }

    private suspend fun checkPause() {
        while (isPaused) {
            delay(250)
        }
    }

    private fun sanitizeTitle(topic: String): String {
        val clean = topic.replace(Regex("[\\\\/:*?\"<>|]"), "").trim()
        return if (clean.length > 36) clean.substring(0, 36).trim() else clean.ifBlank { "JARVIS_Motion_Video" }
    }

    suspend fun getRecentProjects(): List<VideoProjectMetadata> = repository.listAllProjects()

    suspend fun getProjectDetails(projectId: String): VideoProjectMetadata? = repository.loadProjectMetadata(projectId)
}
