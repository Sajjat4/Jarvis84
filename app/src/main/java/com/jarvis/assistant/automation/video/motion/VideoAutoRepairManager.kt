package com.jarvis.assistant.automation.video.motion

import android.content.Context
import com.jarvis.assistant.automation.video.motion.ai.OpenRouterConfig
import com.jarvis.assistant.automation.video.motion.ai.PromptBriefAnalyzer

/**
 * Automatic diagnostic analyzer and repair coordinator for saved VideoErrorRecord entries.
 * Supports one-tap "Fix with Jarvis" from Motion Studio or via voice command.
 */
object VideoAutoRepairManager {

    data class RepairResult(
        val appliedFixes: List<String>,
        val repairedRequest: VideoGenerationRequest,
        val summaryBn: String
    )

    fun repairAndBuildRequest(
        context: Context,
        errorRecord: VideoErrorRecord,
        fallbackTopic: String = "",
        preUploadedAssets: List<PreUploadedAsset> = emptyList()
    ): RepairResult {
        val orConfig = OpenRouterConfig.getInstance(context)
        val errorRepo = VideoErrorRepository.getInstance(context)
        val fixes = mutableListOf<String>()

        val causeLower = "${errorRecord.technicalSummary} ${errorRecord.userMessageBn}".lowercase()

        // 1. Model / Provider 404 / 429 / 402 / Timeout / JSON Parse fix (strictly within active Primary Operator)
        val activeProvider = orConfig.primaryProvider
        if (errorRecord.progressPercent in 5..30 ||
            causeLower.contains("openrouter") ||
            causeLower.contains("apiqik") ||
            causeLower.contains("tokenharbor") ||
            causeLower.contains("gemini") ||
            causeLower.contains("groq") ||
            causeLower.contains("timeout") ||
            causeLower.contains("http 4") ||
            causeLower.contains("json") ||
            causeLower.contains("empty") ||
            causeLower.contains("missing")
        ) {
            val currentModel = orConfig.selectedModelId
            val replacementModel = chooseHealthyAlternativeModel(orConfig, currentModel)
            if (replacementModel != currentModel) {
                orConfig.selectedModelId = replacementModel
                fixes += "${activeProvider.shortLabel} মডেল '$currentModel' থেকে '$replacementModel'-এ পরিবর্তন করা হয়েছে"
            }
            orConfig.autoSelectModel = true
            fixes += "${activeProvider.shortLabel} অটো মডেল ও মাল্টি-কী ফেইলওভার সক্রিয় করা হয়েছে"
        }

        // 2. Large/long prompt normalization via PromptBriefAnalyzer
        val rawTopic = errorRecord.topic.ifBlank { fallbackTopic }.trim()
        val brief = PromptBriefAnalyzer.analyze(rawTopic, errorRecord.rawNotesSnapshot, errorRecord.targetDurationSec)
        val cleanNotes = buildString {
            appendLine(brief.structuredSummaryForAi)
            if (errorRecord.rawNotesSnapshot.isNotBlank()) {
                appendLine(errorRecord.rawNotesSnapshot)
            } else if (rawTopic.length > 260) {
                appendLine(rawTopic)
            }
        }.trim().takeIf { it.isNotBlank() }

        if (rawTopic.length > 260 || brief.extractedValues.isNotEmpty()) {
            fixes += "বড় প্রম্পট থেকে '${brief.videoType.label}' টাইপ ও ${brief.extractedValues.size}টি মূল মান এক্সট্র্যাক্ট করা হয়েছে"
        }

        // 3. Hardware codec / resolution safety downgrade on encoder failure
        val targetResolution = if (causeLower.contains("encoder") || causeLower.contains("codec") || causeLower.contains("avc")) {
            fixes += "ভিডিও এনকোডার সুরক্ষার জন্য রেজোলিউশন 720p HD-তে সেট করা হয়েছে"
            ResolutionPreset.HD_720P
        } else {
            ResolutionPreset.HD_720P
        }

        // 4. Audio decode recovery hint
        val safeSourceAudioUri = if (causeLower.contains("audio file could not be decoded")) {
            fixes += "ত্রুটিপূর্ণ সোর্স অডিও বাদ দিয়ে পরিষ্কার ভয়েসওভার মোড চালু করা হয়েছে"
            null
        } else {
            errorRecord.sourceAudioUriString
        }

        val ratio = VideoAspectRatio.entries.firstOrNull { it.name == errorRecord.aspectRatioName }
            ?: VideoAspectRatio.RATIO_16_9
        val platform = when (ratio) {
            VideoAspectRatio.RATIO_9_16 -> VideoPlatform.YOUTUBE_SHORTS
            VideoAspectRatio.RATIO_1_1 -> VideoPlatform.UNIVERSAL_SQUARE
            VideoAspectRatio.RATIO_16_9 -> VideoPlatform.YOUTUBE_LONG
        }

        val repaired = VideoGenerationRequest(
            topic = rawTopic,
            rawScriptOrNotes = cleanNotes,
            targetDurationSeconds = (brief.requestedDurationSec ?: errorRecord.targetDurationSec).coerceIn(15, 300),
            language = errorRecord.language.ifBlank { "bn" },
            targetPlatform = platform,
            aspectRatio = ratio,
            resolutionPreset = targetResolution,
            userUploadedAssets = preUploadedAssets,
            sourceAudioUriString = safeSourceAudioUri,
            sourceAudioDisplayName = if (safeSourceAudioUri != null) errorRecord.sourceAudioDisplayName else null
        )

        val summary = if (fixes.isEmpty()) {
            "সিস্টেম কনফিগারেশন রিফ্রেশ করে ভিডিও জেনারেশন পুনরায় চালু করা হয়েছে।"
        } else {
            fixes.joinToString(" • ")
        }

        errorRepo.markResolved(errorRecord.id, summary)

        return RepairResult(
            appliedFixes = fixes,
            repairedRequest = repaired,
            summaryBn = summary
        )
    }

    private fun chooseHealthyAlternativeModel(config: OpenRouterConfig, failingModel: String): String {
        val provider = config.primaryProvider
        val cachedHealthy = config.loadCachedModels(provider)
            .filter { m ->
                m.id != failingModel &&
                    !(provider == com.jarvis.assistant.automation.video.motion.ai.MotionAiProvider.OPENROUTER &&
                        m.id.equals("google/gemini-2.0-flash-exp:free", ignoreCase = true)) &&
                    m.supportsJsonOutput &&
                    (provider != com.jarvis.assistant.automation.video.motion.ai.MotionAiProvider.OPENROUTER || m.isFree) &&
                    m.contextLength >= 8_000
            }
            .sortedByDescending { m ->
                when {
                    m.id.contains("deepseek-v4.1-plus", ignoreCase = true) -> 260
                    m.id.contains("fable-5", ignoreCase = true) -> 240
                    m.id.contains("gemini-4-argon", ignoreCase = true) -> 230
                    m.id.contains("deepseek", ignoreCase = true) -> 200
                    m.id.contains("flash", ignoreCase = true) -> 150
                    else -> 100
                }
            }
            .map { it.id }

        val preferredBackups = com.jarvis.assistant.automation.video.motion.ai.OpenRouterModelRepository
            .providerDefaultFallbacks(provider)

        return (cachedHealthy + preferredBackups)
            .firstOrNull { it != failingModel }
            ?: OpenRouterConfig.defaultRecommendedModelFor(provider)
    }
}
