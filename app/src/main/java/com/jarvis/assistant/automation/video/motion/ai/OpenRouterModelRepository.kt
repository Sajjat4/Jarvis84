package com.jarvis.assistant.automation.video.motion.ai

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class ModelFilterMode {
    ALL,
    FREE_ONLY,
    JSON_STRUCTURED,
    VISION_MULTIMODAL
}

/**
 * Manages per-provider model catalog discovery, caching, search, filtering, and
 * intelligent auto-selection by Motion Graphics task role.
 * Strictly isolates selection and failover to the currently chosen Primary Operator —
 * NEVER leaks or fails over across different operators.
 */
class OpenRouterModelRepository(
    private val config: OpenRouterConfig,
    private val client: OpenRouterClient
) {
    private val _models = MutableStateFlow<List<OpenRouterModelInfo>>(config.loadCachedModels(config.primaryProvider))
    val models: StateFlow<List<OpenRouterModelInfo>> = _models.asStateFlow()

    companion object {
        fun providerDefaultFallbacks(provider: MotionAiProvider): List<String> = when (provider) {
            MotionAiProvider.APIQIK -> listOf("deepseek-v4.1-plus", "fable-5", "gemini-4-argon")
            MotionAiProvider.TOKENHARBOR -> listOf("deepseek-v4.1-plus", "fable-5", "gemini-4-argon")
            MotionAiProvider.OPENROUTER -> listOf(
                "deepseek/deepseek-chat-v3-0324:free",
                "meta-llama/llama-3.3-70b-instruct:free",
                "qwen/qwen-2.5-72b-instruct:free",
                "openrouter/auto"
            )
            MotionAiProvider.GEMINI -> listOf("gemini-2.5-flash", "gemini-2.0-flash", "gemini-2.5-pro")
            MotionAiProvider.GROQ -> listOf("llama-3.3-70b-versatile", "deepseek-r1-distill-llama-70b", "llama-3.1-8b-instant")
        }

        fun selectFailoverCandidatesForCatalog(
            provider: MotionAiProvider,
            manualSelectedId: String,
            autoSelect: Boolean,
            catalogue: List<OpenRouterModelInfo>,
            role: OpenRouterStageRole,
            maxAttempts: Int = 3
        ): List<String> {
            val cleanManual = manualSelectedId.trim().ifBlank { OpenRouterConfig.defaultRecommendedModelFor(provider) }
            if (!autoSelect) {
                return listOf(cleanManual)
            }

            val primary = pickBestModelFromCatalog(provider, cleanManual, catalogue, role)
            val ordered = linkedSetOf(primary)

            val scoped = catalogue.filter { m ->
                (m.aiProviderId.isBlank() || m.aiProviderId.equals(provider.id, ignoreCase = true)) &&
                    m.id != primary &&
                    m.supportsJsonOutput &&
                    m.contextLength >= 8_000 &&
                    !(provider == MotionAiProvider.OPENROUTER && m.id.equals("google/gemini-2.0-flash-exp:free", ignoreCase = true))
            }

            val backups = if (provider == MotionAiProvider.OPENROUTER) {
                scoped.filter { it.isFree }.ifEmpty { scoped }
            } else {
                scoped
            }.map { it.id }

            ordered.addAll(backups.take(maxAttempts))
            if (ordered.size < maxAttempts && catalogue.isEmpty()) {
                ordered.addAll(providerDefaultFallbacks(provider))
            }
            return ordered.take(maxAttempts)
        }

        fun pickBestModelFromCatalog(
            provider: MotionAiProvider,
            manualSelectedId: String,
            catalogue: List<OpenRouterModelInfo>,
            role: OpenRouterStageRole
        ): String {
            val cleanManual = manualSelectedId.trim().ifBlank { OpenRouterConfig.defaultRecommendedModelFor(provider) }
            if (catalogue.isEmpty()) return cleanManual

            val scoped = catalogue.filter {
                it.aiProviderId.isBlank() || it.aiProviderId.equals(provider.id, ignoreCase = true)
            }
            if (scoped.isEmpty()) return cleanManual

            val manualInfo = scoped.firstOrNull { it.id == cleanManual }
            val preferFreeOnly = provider == MotionAiProvider.OPENROUTER && manualInfo?.isFree != false

            val candidates = scoped.filter { m ->
                (!preferFreeOnly || m.isFree) &&
                    m.contextLength >= 8_000 &&
                    !(provider == MotionAiProvider.OPENROUTER && m.id.equals("google/gemini-2.0-flash-exp:free", ignoreCase = true)) &&
                    !m.id.contains("embed", ignoreCase = true) &&
                    !m.id.contains("moderation", ignoreCase = true) &&
                    !m.id.contains("whisper", ignoreCase = true) &&
                    !m.id.startsWith("tts-", ignoreCase = true)
            }

            if (candidates.isEmpty()) return cleanManual

            val preferredHints = when (provider) {
                MotionAiProvider.APIQIK,
                MotionAiProvider.TOKENHARBOR -> listOf(
                    "deepseek-v4.1-plus",
                    "deepseek-v4.1",
                    "fable-5",
                    "gemini-4-argon",
                    "deepseek",
                    "gemini",
                    "claude",
                    "gpt",
                    "qwen",
                    "llama"
                )
                MotionAiProvider.GEMINI -> listOf("gemini-2.5-flash", "gemini-2.5-pro", "gemini-2.0-flash", "gemini")
                MotionAiProvider.GROQ -> listOf("llama-3.3-70b", "deepseek", "qwen", "llama-3.1", "mixtral")
                MotionAiProvider.OPENROUTER -> when (role) {
                    OpenRouterStageRole.CREATIVE_DIRECTOR,
                    OpenRouterStageRole.STORYBOARD_DIRECTOR -> listOf("deepseek", "gemini", "claude", "gpt-4", "qwen", "llama")
                    OpenRouterStageRole.SCRIPTWRITER -> listOf("deepseek", "claude", "gpt", "gemini", "mistral", "llama", "qwen")
                    OpenRouterStageRole.ASSET_PLANNER,
                    OpenRouterStageRole.SOUND_DESIGNER -> listOf("gemini", "deepseek", "gpt", "qwen", "llama")
                }
            }

            for (hint in preferredHints) {
                val match = candidates.firstOrNull { it.id.contains(hint, ignoreCase = true) && it.supportsJsonOutput }
                if (match != null) return match.id
            }
            return candidates.firstOrNull()?.id ?: cleanManual
        }
    }

    suspend fun refreshModels(
        overrideKey: String? = null,
        provider: MotionAiProvider = config.primaryProvider
    ): Result<List<OpenRouterModelInfo>> {
        val res = client.fetchAvailableModels(overrideKey, provider)
        res.onSuccess { list ->
            if (list.isNotEmpty() && provider == config.primaryProvider) {
                _models.value = list
            }
        }
        return res
    }

    fun getCurrentModels(provider: MotionAiProvider = config.primaryProvider): List<OpenRouterModelInfo> {
        val cached = config.loadCachedModels(provider)
        if (provider == config.primaryProvider && cached.isNotEmpty()) {
            _models.value = cached
        }
        return cached
    }

    fun filterModels(
        query: String,
        mode: ModelFilterMode,
        provider: MotionAiProvider = config.primaryProvider
    ): List<OpenRouterModelInfo> {
        val cleanQuery = query.trim().lowercase()
        val tokens = cleanQuery.split(Regex("\\s+")).filter { it.isNotBlank() }
        val source = getCurrentModels(provider)
        return source.filter { model ->
            val matchesMode = when (mode) {
                ModelFilterMode.ALL -> true
                ModelFilterMode.FREE_ONLY -> model.isFree
                ModelFilterMode.JSON_STRUCTURED -> model.supportsJsonOutput
                ModelFilterMode.VISION_MULTIMODAL -> model.supportsVision
            }
            val haystack = "${model.id} ${model.name} ${model.provider} ${model.description}".lowercase()
            val matchesQuery = tokens.isEmpty() || tokens.all { token -> haystack.contains(token) }
            matchesMode && matchesQuery
        }
    }

    /**
     * Picks the best model for the given stage role strictly inside the Primary Operator.
     */
    fun selectModelForStage(role: OpenRouterStageRole): String {
        val provider = config.primaryProvider
        val manual = config.getSelectedModelId(provider)
        if (!config.isAutoSelectModel(provider)) return manual
        return pickBestModelFromCatalog(
            provider = provider,
            manualSelectedId = manual,
            catalogue = config.loadCachedModels(provider),
            role = role
        )
    }

    fun getFailoverCandidates(role: OpenRouterStageRole, maxAttempts: Int = 3): List<String> {
        val provider = config.primaryProvider
        return selectFailoverCandidatesForCatalog(
            provider = provider,
            manualSelectedId = config.getSelectedModelId(provider),
            autoSelect = config.isAutoSelectModel(provider),
            catalogue = config.loadCachedModels(provider),
            role = role,
            maxAttempts = maxAttempts
        )
    }

    fun findImageGenerationModel(): String? {
        if (config.primaryProvider != MotionAiProvider.OPENROUTER) return null
        val catalogue = config.loadCachedModels(MotionAiProvider.OPENROUTER)
        val manualInfo = catalogue.firstOrNull { it.id == config.selectedModelId }
        if (manualInfo?.supportsImageGeneration == true) return manualInfo.id

        val imgModels = catalogue.filter { it.supportsImageGeneration }
        val preferred = listOf("gemini-2.5-flash-image", "gemini-2.0-flash", "gpt-5-image", "flux", "image")
        for (hint in preferred) {
            imgModels.firstOrNull { it.id.contains(hint, ignoreCase = true) && it.isFree }?.let { return it.id }
        }
        for (hint in preferred) {
            imgModels.firstOrNull { it.id.contains(hint, ignoreCase = true) }?.let { return it.id }
        }
        return imgModels.firstOrNull()?.id
    }

    fun findAudioOutputModel(): String? {
        if (config.primaryProvider != MotionAiProvider.OPENROUTER) return null
        val catalogue = config.loadCachedModels(MotionAiProvider.OPENROUTER)
        val audioModels = catalogue.filter { it.supportsAudioOutput }
        val preferred = listOf("gpt-audio", "gpt-4o-audio", "audio")
        for (hint in preferred) {
            audioModels.firstOrNull { it.id.contains(hint, ignoreCase = true) }?.let { return it.id }
        }
        return audioModels.firstOrNull()?.id
    }
}
