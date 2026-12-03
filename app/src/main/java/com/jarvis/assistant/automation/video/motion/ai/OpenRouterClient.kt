package com.jarvis.assistant.automation.video.motion.ai

import android.util.Base64
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Multi-Provider HTTPS Client for JARVIS Motion Production Engine.
 * Supports Apiqik, TokenHarbor, OpenRouter, Gemini Direct, and Groq endpoints.
 * Rotates healthy API keys and models strictly within the user's selected Primary Operator —
 * NEVER switches automatically to a different operator.
 */
class OpenRouterClient(
    private val config: OpenRouterConfig
) {

    enum class ErrorKind {
        AUTH_INVALID,
        QUOTA_OR_RATE_LIMIT,
        MODEL_UNAVAILABLE,
        OTHER
    }

    companion object {
        private const val TAG = "OpenRouterClient"
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        private const val QUOTA_COOLDOWN_MS = 5 * 60_000L

        fun extractJsonBlock(rawText: String): String {
            // Strip <think>...</think> reasoning blocks emitted by DeepSeek-R1/V4/reasoning models
            val cleaned = rawText
                .replace(Regex("<think>[\\s\\S]*?</think>", RegexOption.IGNORE_CASE), "")
                .trim()
            val trimmed = if (cleaned.isNotBlank()) cleaned else rawText.trim()
            val fenceRegex = Regex("```(?:json)?\\s*([\\s\\S]*?)```", RegexOption.IGNORE_CASE)
            fenceRegex.find(trimmed)?.let { match ->
                val inner = match.groupValues[1].trim()
                if (inner.startsWith("{") || inner.startsWith("[")) return inner
            }
            val firstBrace = trimmed.indexOf('{')
            val lastBrace = trimmed.lastIndexOf('}')
            if (firstBrace >= 0 && lastBrace > firstBrace) {
                return trimmed.substring(firstBrace, lastBrace + 1)
            }
            return trimmed
        }

        fun classifyHttpFailure(httpCode: Int, rawBody: String): ErrorKind {
            val lower = rawBody.lowercase()
            return when {
                httpCode == 401 || httpCode == 403 -> ErrorKind.AUTH_INVALID
                httpCode == 402 || httpCode == 429 -> ErrorKind.QUOTA_OR_RATE_LIMIT
                lower.contains("quota") ||
                    lower.contains("rate limit") ||
                    lower.contains("rate_limit") ||
                    lower.contains("insufficient") ||
                    lower.contains("credit") ||
                    lower.contains("exceeded") ||
                    lower.contains("limit reached") -> ErrorKind.QUOTA_OR_RATE_LIMIT
                lower.contains("invalid api key") ||
                    lower.contains("incorrect api key") ||
                    lower.contains("unauthorized") ||
                    lower.contains("revoked") -> ErrorKind.AUTH_INVALID
                httpCode == 404 || lower.contains("model_not_found") || lower.contains("not found") -> ErrorKind.MODEL_UNAVAILABLE
                else -> ErrorKind.OTHER
            }
        }

        fun parseModelsJson(rawJson: String): List<OpenRouterModelInfo> =
            parseOpenAiCompatibleModelsJson(rawJson, MotionAiProvider.OPENROUTER.id)

        fun parseOpenAiCompatibleModelsJson(
            rawJson: String,
            aiProviderId: String = MotionAiProvider.OPENROUTER.id
        ): List<OpenRouterModelInfo> {
            val trimmed = rawJson.trim()
            if (trimmed.isBlank()) return emptyList()

            val arr: JSONArray = when {
                trimmed.startsWith("[") -> JSONArray(trimmed)
                else -> {
                    val root = JSONObject(trimmed)
                    root.optJSONArray("data")
                        ?: root.optJSONArray("models")
                        ?: return emptyList()
                }
            }

            val out = mutableListOf<OpenRouterModelInfo>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id").trim()
                if (id.isBlank()) continue

                val name = obj.optString("name").trim()
                    .ifBlank { obj.optString("display_name").trim() }
                    .ifBlank { id }
                val ownedBy = obj.optString("owned_by").trim()
                val provider = when {
                    id.contains("/") -> id.substringBefore("/")
                    ownedBy.isNotBlank() -> ownedBy
                    else -> aiProviderId
                }
                val desc = obj.optString("description", "").trim()

                val rawCtx = listOf(
                    obj.optInt("context_length", -1),
                    obj.optInt("max_context_length", -1),
                    obj.optInt("context_window", -1),
                    obj.optInt("input_token_limit", -1)
                ).firstOrNull { it > 0 } ?: 65_536

                val pricing = obj.optJSONObject("pricing")
                val pRaw = pricing?.optString("prompt")?.toDoubleOrNull()
                    ?: pricing?.optString("input")?.toDoubleOrNull()
                val cRaw = pricing?.optString("completion")?.toDoubleOrNull()
                    ?: pricing?.optString("output")?.toDoubleOrNull()
                val pPerMillion = if (pRaw != null && pRaw >= 0.0) pRaw * 1_000_000.0 else 0.0
                val cPerMillion = if (cRaw != null && cRaw >= 0.0) cRaw * 1_000_000.0 else 0.0
                val tierStr = obj.optString("tier", obj.optString("pricing_tier", "")).lowercase()
                val tagsStr = obj.optJSONArray("tags")?.toString()?.lowercase().orEmpty()
                val pricingKnown = pricing != null
                val isFree = id.endsWith(":free", ignoreCase = true) ||
                    obj.optBoolean("is_free", false) ||
                    obj.optBoolean("free", false) ||
                    tierStr.contains("free") ||
                    tagsStr.contains("free") ||
                    (pRaw != null && cRaw != null && pRaw == 0.0 && cRaw == 0.0)

                val supportedParams = obj.optJSONArray("supported_parameters")
                val paramList = mutableListOf<String>()
                if (supportedParams != null) {
                    for (p in 0 until supportedParams.length()) {
                        paramList.add(supportedParams.optString(p))
                    }
                }

                val arch = obj.optJSONObject("architecture")
                val modalitiesArr = arch?.optJSONArray("input_modalities") ?: obj.optJSONArray("input_modalities")
                val modalities = mutableListOf<String>()
                if (modalitiesArr != null) {
                    for (m in 0 until modalitiesArr.length()) {
                        modalities.add(modalitiesArr.optString(m))
                    }
                }
                if (modalities.isEmpty()) modalities.add("text")

                val outModalitiesArr = arch?.optJSONArray("output_modalities") ?: obj.optJSONArray("output_modalities")
                val outModalities = mutableListOf<String>()
                if (outModalitiesArr != null) {
                    for (m in 0 until outModalitiesArr.length()) {
                        outModalities.add(outModalitiesArr.optString(m))
                    }
                }
                if (outModalities.isEmpty()) outModalities.add("text")

                val lowerId = id.lowercase()
                val isUtilityOnly = (lowerId.contains("whisper") ||
                    lowerId.contains("text-embedding") ||
                    lowerId.contains("embedding") ||
                    lowerId.contains("rerank") ||
                    lowerId.contains("moderation") ||
                    lowerId.startsWith("tts-") ||
                    lowerId.contains("dall-e")) &&
                    !lowerId.contains("chat")

                val jsonCapable = !isUtilityOnly && (
                    aiProviderId != MotionAiProvider.OPENROUTER.id ||
                        paramList.contains("response_format") ||
                        paramList.contains("structured_outputs") ||
                        paramList.isEmpty() ||
                        lowerId.contains("gemini") ||
                        lowerId.contains("gpt") ||
                        lowerId.contains("claude") ||
                        lowerId.contains("llama") ||
                        lowerId.contains("qwen") ||
                        lowerId.contains("deepseek") ||
                        lowerId.contains("fable") ||
                        lowerId.contains("argon") ||
                        lowerId.contains("mistral") ||
                        lowerId.contains("grok")
                    )

                val visionCapable = modalities.contains("image") ||
                    lowerId.contains("vision") ||
                    lowerId.contains("gemini") ||
                    lowerId.contains("gpt-4o") ||
                    lowerId.contains("gpt-4.1") ||
                    lowerId.contains("gpt-5") ||
                    lowerId.contains("claude-3") ||
                    lowerId.contains("claude-4") ||
                    lowerId.contains("llama-4") ||
                    lowerId.contains("vl")

                out.add(
                    OpenRouterModelInfo(
                        id = id,
                        name = name,
                        provider = provider,
                        description = desc,
                        contextLength = rawCtx,
                        promptPricePerMillionUsd = pPerMillion,
                        completionPricePerMillionUsd = cPerMillion,
                        isFree = isFree,
                        supportsJsonOutput = jsonCapable,
                        supportsToolCalling = paramList.contains("tools") || !isUtilityOnly,
                        supportsVision = visionCapable,
                        modalities = modalities,
                        outputModalities = outModalities,
                        supportsImageGeneration = outModalities.contains("image") ||
                            lowerId.contains("-image") ||
                            lowerId.contains("flux"),
                        supportsAudioOutput = outModalities.contains("audio") ||
                            lowerId.contains("gpt-audio") ||
                            lowerId.contains("audio-preview"),
                        pricingKnown = pricingKnown,
                        aiProviderId = aiProviderId
                    )
                )
            }

            return out.sortedWith(
                compareByDescending<OpenRouterModelInfo> { flagshipBoostScore(it.id) }
                    .thenByDescending { it.isFree }
                    .thenByDescending { it.contextLength }
                    .thenBy { it.name.lowercase() }
            )
        }

        fun parseGeminiModelsJson(rawJson: String): List<OpenRouterModelInfo> {
            val trimmed = rawJson.trim()
            if (trimmed.isBlank()) return emptyList()
            val root = JSONObject(trimmed)
            val arr = root.optJSONArray("models") ?: return emptyList()
            val out = mutableListOf<OpenRouterModelInfo>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val fullName = obj.optString("name").trim()
                if (fullName.isBlank()) continue
                val cleanId = fullName.removePrefix("models/")
                val methods = obj.optJSONArray("supportedGenerationMethods")
                val methodList = buildList {
                    if (methods != null) {
                        for (m in 0 until methods.length()) add(methods.optString(m))
                    }
                }
                if (methodList.isNotEmpty() && methodList.none { it.equals("generateContent", ignoreCase = true) }) {
                    continue
                }
                val lowerId = cleanId.lowercase()
                if (lowerId.contains("embedding") || lowerId.contains("aqa") || lowerId.contains("imagen-")) {
                    continue
                }
                val displayName = obj.optString("displayName", cleanId).trim().ifBlank { cleanId }
                val desc = obj.optString("description", "").trim()
                val ctx = obj.optInt("inputTokenLimit", 1_000_000).coerceAtLeast(8192)
                out.add(
                    OpenRouterModelInfo(
                        id = cleanId,
                        name = displayName,
                        provider = "google",
                        description = desc,
                        contextLength = ctx,
                        isFree = false,
                        supportsJsonOutput = true,
                        supportsToolCalling = true,
                        supportsVision = true,
                        modalities = listOf("text", "image"),
                        outputModalities = listOf("text"),
                        supportsImageGeneration = lowerId.contains("image"),
                        supportsAudioOutput = false,
                        pricingKnown = false,
                        aiProviderId = MotionAiProvider.GEMINI.id
                    )
                )
            }
            return out.sortedWith(
                compareByDescending<OpenRouterModelInfo> { flagshipBoostScore(it.id) }
                    .thenByDescending { it.contextLength }
                    .thenBy { it.name.lowercase() }
            )
        }

        private fun flagshipBoostScore(modelId: String): Int {
            val id = modelId.lowercase()
            return when {
                id.contains("deepseek-v4.1-plus") -> 100
                id.contains("deepseek-v4.1") -> 90
                id.contains("fable-5") -> 85
                id.contains("gemini-4-argon") -> 82
                id.contains("deepseek") -> 75
                id.contains("gemini-2.5") -> 70
                id.contains("gemini-2.0") -> 65
                else -> 0
            }
        }
    }

    private val httpClient: OkHttpClient = com.jarvis.assistant.network.HttpClientProvider.newBuilder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(75, TimeUnit.SECONDS)
        .writeTimeout(25, TimeUnit.SECONDS)
        .callTimeout(90, TimeUnit.SECONDS)
        .build()

    @Volatile
    var onFailoverEventListener: ((provider: MotionAiProvider, detail: String, keyLabel: String?, modelId: String?, attempt: Int) -> Unit)? = null

    suspend fun fetchAvailableModels(
        overrideKey: String? = null,
        provider: MotionAiProvider = config.primaryProvider
    ): Result<List<OpenRouterModelInfo>> = withContext(Dispatchers.IO) {
        val baseUrl = config.getBaseUrl(provider)
        val explicit = overrideKey?.trim()?.takeIf { it.isNotBlank() }
        val keyEntries = if (explicit != null) {
            listOf(ProviderApiKeyEntry(id = "override", label = "Manual Key", key = explicit, isActive = true))
        } else {
            config.getHealthyKeysInOrder(provider).ifEmpty {
                // Allow unauthenticated catalog check if provider exposes /models publicly
                listOf(ProviderApiKeyEntry(id = "anon", label = "Unauthenticated", key = "", isActive = false))
            }
        }

        var lastError: Throwable? = null
        for ((idx, entry) in keyEntries.withIndex()) {
            val req = if (provider == MotionAiProvider.GEMINI) {
                val url = if (entry.key.isNotBlank()) "$baseUrl/models?key=${entry.key}&pageSize=100" else "$baseUrl/models"
                Request.Builder().url(url).get().header("Accept", "application/json").build()
            } else {
                Request.Builder()
                    .url("$baseUrl/models")
                    .get()
                    .header("Accept", "application/json")
                    .header("HTTP-Referer", "https://jarvis-motion-studio.local")
                    .header("X-Title", "JARVIS Motion Production Engine")
                    .apply {
                        if (entry.key.isNotBlank()) header("Authorization", "Bearer ${entry.key}")
                    }
                    .build()
            }

            try {
                var shouldRotateKey = false
                httpClient.newCall(req).execute().use { resp ->
                    val bodyStr = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        val kind = classifyHttpFailure(resp.code, bodyStr)
                        val msg = "${provider.shortLabel} model sync failed (HTTP ${resp.code})"
                        lastError = OpenRouterRequestException(resp.code, msg)
                        if (entry.id != "override" && entry.id != "anon") {
                            when (kind) {
                                ErrorKind.AUTH_INVALID -> config.markKeyInvalid(provider, entry.id, msg)
                                ErrorKind.QUOTA_OR_RATE_LIMIT -> config.markKeyCooldown(provider, entry.id, QUOTA_COOLDOWN_MS, msg)
                                else -> {}
                            }
                            if (idx < keyEntries.lastIndex && (kind == ErrorKind.AUTH_INVALID || kind == ErrorKind.QUOTA_OR_RATE_LIMIT)) {
                                com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logRetryOrFailover(
                                    action = "motion_ai_sync_key_rotate",
                                    detail = msg,
                                    modelOrProvider = "${provider.shortLabel} (key=${entry.label})",
                                    attempt = idx + 1,
                                    taskName = "Motion Studio AI"
                                )
                                onFailoverEventListener?.invoke(provider, "Model sync key rotation: $msg", entry.label, null, idx + 1)
                                shouldRotateKey = true
                                return@use
                            }
                        }
                        if (idx == keyEntries.lastIndex || (kind != ErrorKind.AUTH_INVALID && kind != ErrorKind.QUOTA_OR_RATE_LIMIT)) {
                            com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logMotionAi(
                                action = "sync_models",
                                detail = msg,
                                providerOrModel = provider.shortLabel,
                                verified = false,
                                taskName = "Motion Studio AI"
                            )
                            return@withContext Result.failure(lastError!!)
                        }
                        return@use
                    }

                    val models = parseModelsResponse(bodyStr, provider)
                    if (models.isNotEmpty()) {
                        config.saveCachedModels(provider, models)
                    }
                    if (entry.id != "override" && entry.id != "anon") {
                        config.markKeyHealthy(provider, entry.id)
                    }
                    com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logMotionAi(
                        action = "sync_models",
                        detail = "Synced ${models.size} models",
                        providerOrModel = provider.shortLabel,
                        verified = true,
                        taskName = "Motion Studio AI"
                    )
                    return@withContext Result.success(models)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Model fetch exception (${provider.id}): ${e.message}")
                lastError = e
            }
        }
        Result.failure(lastError ?: OpenRouterRequestException(502, "${provider.shortLabel} model sync failed"))
    }

    suspend fun testConnection(
        overrideKey: String? = null,
        provider: MotionAiProvider = config.primaryProvider
    ): OpenRouterTestResult = withContext(Dispatchers.IO) {
        val activeEntry = config.getActiveKeyEntry(provider)
        val keyToTest = overrideKey?.trim()?.takeIf { it.isNotBlank() } ?: activeEntry?.key?.trim().orEmpty()
        if (keyToTest.isBlank()) {
            return@withContext OpenRouterTestResult(
                success = false,
                latencyMs = 0L,
                httpCode = 0,
                message = "No ${provider.shortLabel} API key entered."
            )
        }

        val start = System.currentTimeMillis()
        val baseUrl = config.getBaseUrl(provider)

        if (provider == MotionAiProvider.OPENROUTER) {
            val authReq = Request.Builder()
                .url("$baseUrl/auth/key")
                .get()
                .header("Authorization", "Bearer $keyToTest")
                .header("Accept", "application/json")
                .header("X-Title", "JARVIS Motion Production Engine")
                .build()

            try {
                httpClient.newCall(authReq).execute().use { resp ->
                    val latency = System.currentTimeMillis() - start
                    val body = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        val statusMsg = when (resp.code) {
                            401, 403 -> "Invalid or revoked OpenRouter key (HTTP ${resp.code})"
                            429 -> "OpenRouter rate limit reached (HTTP 429)"
                            else -> "OpenRouter rejected connection (HTTP ${resp.code})"
                        }
                        if (overrideKey == null && activeEntry != null) {
                            when (classifyHttpFailure(resp.code, body)) {
                                ErrorKind.AUTH_INVALID -> config.markKeyInvalid(provider, activeEntry.id, statusMsg)
                                ErrorKind.QUOTA_OR_RATE_LIMIT -> config.markKeyCooldown(provider, activeEntry.id, QUOTA_COOLDOWN_MS, statusMsg)
                                else -> {}
                            }
                        }
                        config.updateTestStatus(provider, statusMsg, latency)
                        return@withContext OpenRouterTestResult(false, latency, resp.code, statusMsg)
                    }

                    val modelResult = fetchAvailableModels(keyToTest, provider)
                    val count = modelResult.getOrNull()?.size ?: config.loadCachedModels(provider).size
                    val label = runCatching {
                        JSONObject(body).optJSONObject("data")?.optString("label").orEmpty()
                    }.getOrDefault("")
                    val okMsg = buildString {
                        append("Connected (OpenRouter)")
                        if (label.isNotBlank()) append(" [$label]")
                        append(" • ${latency}ms")
                        if (count > 0) append(" • $count models")
                    }
                    if (overrideKey == null && activeEntry != null) {
                        config.markKeyHealthy(provider, activeEntry.id)
                    }
                    config.updateTestStatus(provider, okMsg, latency)
                    return@withContext OpenRouterTestResult(true, latency, resp.code, okMsg, count)
                }
            } catch (e: Exception) {
                val latency = System.currentTimeMillis() - start
                val errMsg = "Network error: ${e.message ?: "Unable to reach OpenRouter"}"
                config.updateTestStatus(provider, errMsg, latency)
                return@withContext OpenRouterTestResult(false, latency, -1, errMsg)
            }
        }

        // For Apiqik, TokenHarbor, Gemini Direct, and Groq: test /models directly with key
        try {
            val modelResult = fetchAvailableModels(keyToTest, provider)
            val latency = System.currentTimeMillis() - start
            val models = modelResult.getOrNull()
            if (models != null) {
                val okMsg = "Connected (${provider.shortLabel}) • ${latency}ms • ${models.size} live models"
                if (overrideKey == null && activeEntry != null) {
                    config.markKeyHealthy(provider, activeEntry.id)
                }
                config.updateTestStatus(provider, okMsg, latency)
                return@withContext OpenRouterTestResult(true, latency, 200, okMsg, models.size)
            }

            // If /models returned 404 on a strict completion proxy, verify via minimal completion probe
            val err = modelResult.exceptionOrNull()
            val errCode = (err as? OpenRouterRequestException)?.httpCode ?: -1
            if (provider != MotionAiProvider.GEMINI && errCode == 404) {
                val probeModel = config.getSelectedModelId(provider)
                val probeRes = executeSingleOpenAiCompletion(
                    provider = provider,
                    baseUrl = baseUrl,
                    apiKey = keyToTest,
                    modelId = probeModel,
                    systemPrompt = "Reply JSON only.",
                    userPrompt = "{\"ok\":true}",
                    temperature = 0.0,
                    maxTokens = 16
                )
                val probeLatency = System.currentTimeMillis() - start
                if (probeRes.isSuccess) {
                    val okMsg = "Connected (${provider.shortLabel} / $probeModel) • ${probeLatency}ms"
                    if (overrideKey == null && activeEntry != null) {
                        config.markKeyHealthy(provider, activeEntry.id)
                    }
                    config.updateTestStatus(provider, okMsg, probeLatency)
                    return@withContext OpenRouterTestResult(true, probeLatency, 200, okMsg, config.loadCachedModels(provider).size)
                }
            }

            val errMsg = err?.message ?: "${provider.shortLabel} connection failed"
            config.updateTestStatus(provider, errMsg, latency)
            OpenRouterTestResult(false, latency, errCode, errMsg)
        } catch (e: Exception) {
            val latency = System.currentTimeMillis() - start
            val errMsg = "Network error (${provider.shortLabel}): ${e.message ?: "Unreachable"}"
            config.updateTestStatus(provider, errMsg, latency)
            OpenRouterTestResult(false, latency, -1, errMsg)
        }
    }

    /**
     * Executes a JSON chat/generateContent completion using ONLY the current Primary Operator.
     * Automatically rotates through healthy API keys of that SAME operator on 401/402/403/429/quota errors.
     * NEVER switches to another operator!
     */
    suspend fun completeJson(
        modelId: String,
        systemPrompt: String,
        userPrompt: String,
        temperature: Double = 0.85,
        maxTokens: Int = 3500
    ): Result<String> = completeJsonForProvider(
        provider = config.primaryProvider,
        modelId = modelId,
        systemPrompt = systemPrompt,
        userPrompt = userPrompt,
        temperature = temperature,
        maxTokens = maxTokens
    )

    suspend fun completeJsonForProvider(
        provider: MotionAiProvider,
        modelId: String,
        systemPrompt: String,
        userPrompt: String,
        temperature: Double = 0.85,
        maxTokens: Int = 3500
    ): Result<String> = withContext(Dispatchers.IO) {
        val keys = config.getHealthyKeysInOrder(provider)
        if (keys.isEmpty()) {
            return@withContext Result.failure(
                MissingOpenRouterConfigException(
                    "Primary operator ${provider.displayName}-এ কোনো API Key সেট করা নেই। AI & Keys থেকে একটি key যোগ করুন।"
                )
            )
        }

        val baseUrl = config.getBaseUrl(provider)
        var lastError: Throwable? = null

        for ((index, keyEntry) in keys.withIndex()) {
            val reqStart = System.currentTimeMillis()
            val result = if (provider == MotionAiProvider.GEMINI) {
                executeSingleGeminiCompletion(
                    baseUrl = baseUrl,
                    apiKey = keyEntry.key,
                    modelId = modelId,
                    systemPrompt = systemPrompt,
                    userPrompt = userPrompt,
                    temperature = temperature,
                    maxTokens = maxTokens
                )
            } else {
                executeSingleOpenAiCompletion(
                    provider = provider,
                    baseUrl = baseUrl,
                    apiKey = keyEntry.key,
                    modelId = modelId,
                    systemPrompt = systemPrompt,
                    userPrompt = userPrompt,
                    temperature = temperature,
                    maxTokens = maxTokens
                )
            }
            val elapsedMs = System.currentTimeMillis() - reqStart

            if (result.isSuccess) {
                config.markKeyHealthy(provider, keyEntry.id)
                com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logMotionAi(
                    action = "complete_json",
                    detail = "Key '${keyEntry.label}' succeeded (attempt ${index + 1})",
                    providerOrModel = "${provider.shortLabel}:$modelId",
                    verified = true,
                    durationMs = elapsedMs,
                    taskName = "Motion Video"
                )
                return@withContext Result.success(result.getOrThrow())
            }

            val failure = result.exceptionOrNull()
            lastError = failure
            val httpCode = (failure as? OpenRouterRequestException)?.httpCode ?: -1
            val errMsg = failure?.message.orEmpty()
            val kind = classifyHttpFailure(httpCode, errMsg)

            when (kind) {
                ErrorKind.AUTH_INVALID -> {
                    config.markKeyInvalid(provider, keyEntry.id, errMsg)
                    Log.w(TAG, "${provider.shortLabel} key '${keyEntry.label}' invalid ($errMsg); rotating within ${provider.shortLabel}")
                    com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logRetryOrFailover(
                        action = "motion_ai_key_invalid_rotate",
                        detail = "Key '${keyEntry.label}' rejected ($errMsg)",
                        modelOrProvider = "${provider.shortLabel}:$modelId",
                        attempt = index + 1,
                        taskName = "Motion Video"
                    )
                    if (index < keys.lastIndex) {
                        onFailoverEventListener?.invoke(provider, "Key invalid -> rotating to next key", keyEntry.label, modelId, index + 1)
                        continue
                    }
                }
                ErrorKind.QUOTA_OR_RATE_LIMIT -> {
                    config.markKeyCooldown(provider, keyEntry.id, QUOTA_COOLDOWN_MS, errMsg)
                    Log.w(TAG, "${provider.shortLabel} key '${keyEntry.label}' quota/rate hit ($errMsg); rotating within ${provider.shortLabel}")
                    com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logRetryOrFailover(
                        action = "motion_ai_quota_rotate",
                        detail = "Key '${keyEntry.label}' quota/rate limit ($errMsg)",
                        modelOrProvider = "${provider.shortLabel}:$modelId",
                        attempt = index + 1,
                        taskName = "Motion Video"
                    )
                    if (index < keys.lastIndex) {
                        onFailoverEventListener?.invoke(provider, "Quota/Rate hit -> rotating to next key", keyEntry.label, modelId, index + 1)
                        continue
                    }
                }
                else -> {
                    com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logMotionAi(
                        action = "complete_json_failed",
                        detail = errMsg.ifBlank { "HTTP $httpCode" },
                        providerOrModel = "${provider.shortLabel}:$modelId",
                        verified = false,
                        durationMs = elapsedMs,
                        taskName = "Motion Video"
                    )
                    // Model error / timeout / network issue — no reason to burn remaining healthy keys for the same model error
                    break
                }
            }
        }

        Result.failure(
            lastError ?: OpenRouterRequestException(502, "${provider.shortLabel} request failed for model '$modelId'")
        )
    }

    private fun executeSingleOpenAiCompletion(
        provider: MotionAiProvider,
        baseUrl: String,
        apiKey: String,
        modelId: String,
        systemPrompt: String,
        userPrompt: String,
        temperature: Double,
        maxTokens: Int
    ): Result<String> {
        val payload = JSONObject().apply {
            put("model", modelId)
            put("temperature", temperature)
            put("max_tokens", maxTokens)
            put("messages", JSONArray().apply {
                put(JSONObject().apply {
                    put("role", "system")
                    put("content", systemPrompt)
                })
                put(JSONObject().apply {
                    put("role", "user")
                    put("content", userPrompt)
                })
            })
        }

        val request = Request.Builder()
            .url("$baseUrl/chat/completions")
            .post(payload.toString().toRequestBody(JSON_MEDIA))
            .header("Authorization", "Bearer $apiKey")
            .header("Content-Type", "application/json")
            .header("HTTP-Referer", "https://jarvis-motion-studio.local")
            .header("X-Title", "JARVIS Motion Production Engine")
            .build()

        val startMs = System.currentTimeMillis()
        return try {
            httpClient.newCall(request).execute().use { resp ->
                val latency = System.currentTimeMillis() - startMs
                val rawBody = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val parsedErr = runCatching {
                        JSONObject(rawBody).optJSONObject("error")?.optString("message").orEmpty()
                    }.getOrDefault("").ifBlank { rawBody.take(180) }
                    val msg = when (resp.code) {
                        401, 403 -> "${provider.shortLabel} auth failed (HTTP ${resp.code}): $parsedErr"
                        402 -> "${provider.shortLabel} credit limit reached for '$modelId': $parsedErr"
                        429 -> "${provider.shortLabel} rate limit (HTTP 429): $parsedErr"
                        else -> "${provider.shortLabel} HTTP ${resp.code}: $parsedErr"
                    }.trim()
                    config.recordRequestUsage(modelId, 0, 0, 0.0, "Error HTTP ${resp.code}", latency, provider)
                    return Result.failure(OpenRouterRequestException(resp.code, msg))
                }

                val json = JSONObject(rawBody)
                val usage = json.optJSONObject("usage")
                val promptTokens = usage?.optLong("prompt_tokens", 0L) ?: 0L
                val compTokens = usage?.optLong("completion_tokens", 0L) ?: 0L
                val totalCost = usage?.optDouble("cost", 0.0)?.takeIf { !it.isNaN() } ?: 0.0

                val choices = json.optJSONArray("choices")
                val msgObj = choices?.optJSONObject(0)?.optJSONObject("message")
                val rawContent = msgObj?.optString("content")?.trim().orEmpty()
                val reasoningFallback = msgObj?.optString("reasoning")?.trim().orEmpty()
                    .ifBlank { msgObj?.optString("reasoning_content")?.trim().orEmpty() }
                val effectiveText = when {
                    rawContent.contains("{") -> rawContent
                    reasoningFallback.contains("{") -> reasoningFallback
                    else -> rawContent
                }

                if (effectiveText.isBlank()) {
                    config.recordRequestUsage(modelId, promptTokens, compTokens, totalCost, "Empty response", latency, provider)
                    return Result.failure(OpenRouterRequestException(resp.code, "${provider.shortLabel} model '$modelId' returned empty text."))
                }

                config.recordRequestUsage(modelId, promptTokens, compTokens, totalCost, "OK (${latency}ms)", latency, provider)
                Result.success(extractJsonBlock(effectiveText))
            }
        } catch (e: Exception) {
            val latency = System.currentTimeMillis() - startMs
            config.recordRequestUsage(modelId, 0, 0, 0.0, "Failed: ${e.message}", latency, provider)
            Result.failure(e)
        }
    }

    private fun executeSingleGeminiCompletion(
        baseUrl: String,
        apiKey: String,
        modelId: String,
        systemPrompt: String,
        userPrompt: String,
        temperature: Double,
        maxTokens: Int
    ): Result<String> {
        val cleanModel = modelId.trim().removePrefix("models/")
        val firstTry = callGeminiGenerateContent(
            baseUrl = baseUrl,
            apiKey = apiKey,
            modelId = cleanModel,
            systemPrompt = systemPrompt,
            userPrompt = userPrompt,
            temperature = temperature,
            maxTokens = maxTokens,
            forceJsonMime = true
        )
        if (firstTry.isSuccess) return firstTry

        val err = firstTry.exceptionOrNull()
        val code = (err as? OpenRouterRequestException)?.httpCode ?: -1
        // Some Gemini / Gemma models reject responseMimeType=application/json with HTTP 400 -> retry plain
        if (code == 400) {
            return callGeminiGenerateContent(
                baseUrl = baseUrl,
                apiKey = apiKey,
                modelId = cleanModel,
                systemPrompt = systemPrompt,
                userPrompt = userPrompt,
                temperature = temperature,
                maxTokens = maxTokens,
                forceJsonMime = false
            )
        }
        return firstTry
    }

    private fun callGeminiGenerateContent(
        baseUrl: String,
        apiKey: String,
        modelId: String,
        systemPrompt: String,
        userPrompt: String,
        temperature: Double,
        maxTokens: Int,
        forceJsonMime: Boolean
    ): Result<String> {
        val genConfig = JSONObject().apply {
            put("temperature", temperature)
            put("maxOutputTokens", maxTokens)
            if (forceJsonMime) put("responseMimeType", "application/json")
        }
        val payload = JSONObject().apply {
            put("systemInstruction", JSONObject().apply {
                put("parts", JSONArray().apply {
                    put(JSONObject().put("text", systemPrompt))
                })
            })
            put("contents", JSONArray().apply {
                put(JSONObject().apply {
                    put("role", "user")
                    put("parts", JSONArray().apply {
                        put(JSONObject().put("text", userPrompt))
                    })
                })
            })
            put("generationConfig", genConfig)
        }

        val url = "$baseUrl/models/$modelId:generateContent?key=$apiKey"
        val request = Request.Builder()
            .url(url)
            .post(payload.toString().toRequestBody(JSON_MEDIA))
            .header("Content-Type", "application/json")
            .build()

        val startMs = System.currentTimeMillis()
        return try {
            httpClient.newCall(request).execute().use { resp ->
                val latency = System.currentTimeMillis() - startMs
                val rawBody = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val parsedErr = runCatching {
                        JSONObject(rawBody).optJSONObject("error")?.optString("message").orEmpty()
                    }.getOrDefault("").ifBlank { rawBody.take(180) }
                    val msg = "Gemini HTTP ${resp.code}: $parsedErr"
                    config.recordRequestUsage(modelId, 0, 0, 0.0, "Error HTTP ${resp.code}", latency, MotionAiProvider.GEMINI)
                    return Result.failure(OpenRouterRequestException(resp.code, msg))
                }

                val json = JSONObject(rawBody)
                val usage = json.optJSONObject("usageMetadata")
                val promptTokens = usage?.optLong("promptTokenCount", 0L) ?: 0L
                val compTokens = usage?.optLong("candidatesTokenCount", 0L) ?: 0L

                val parts = json.optJSONArray("candidates")
                    ?.optJSONObject(0)
                    ?.optJSONObject("content")
                    ?.optJSONArray("parts")
                val text = buildString {
                    if (parts != null) {
                        for (i in 0 until parts.length()) {
                            val pText = parts.optJSONObject(i)?.optString("text").orEmpty()
                            if (pText.isNotBlank()) append(pText)
                        }
                    }
                }.trim()

                if (text.isBlank()) {
                    config.recordRequestUsage(modelId, promptTokens, compTokens, 0.0, "Empty response", latency, MotionAiProvider.GEMINI)
                    return Result.failure(OpenRouterRequestException(resp.code, "Gemini model '$modelId' returned empty content."))
                }

                config.recordRequestUsage(modelId, promptTokens, compTokens, 0.0, "OK (${latency}ms)", latency, MotionAiProvider.GEMINI)
                Result.success(extractJsonBlock(text))
            }
        } catch (e: Exception) {
            val latency = System.currentTimeMillis() - startMs
            config.recordRequestUsage(modelId, 0, 0, 0.0, "Failed: ${e.message}", latency, MotionAiProvider.GEMINI)
            Result.failure(e)
        }
    }

    /**
     * Generates a raster image via OpenRouter image-capable models (`modalities: ["image", "text"]`).
     */
    suspend fun generateImageBytes(
        modelId: String,
        prompt: String,
        aspectRatio: String = "16:9"
    ): Result<ByteArray> = withContext(Dispatchers.IO) {
        val provider = config.primaryProvider
        if (provider != MotionAiProvider.OPENROUTER) {
            return@withContext Result.failure(
                IllegalStateException("${provider.displayName} does not support OpenRouter inline chat image generation; using bespoke AI vector synthesis.")
            )
        }
        val keys = config.getHealthyKeysInOrder(provider)
        if (keys.isEmpty()) return@withContext Result.failure(MissingOpenRouterConfigException())

        val payload = JSONObject().apply {
            put("model", modelId)
            put("modalities", JSONArray(listOf("image", "text")))
            put("image_config", JSONObject().apply {
                put("aspect_ratio", aspectRatio)
            })
            put("messages", JSONArray().apply {
                put(JSONObject().apply {
                    put("role", "user")
                    put("content", prompt)
                })
            })
        }

        val baseUrl = config.getBaseUrl(provider)
        var lastError: Throwable? = null
        for ((idx, keyEntry) in keys.withIndex()) {
            val request = Request.Builder()
                .url("$baseUrl/chat/completions")
                .post(payload.toString().toRequestBody(JSON_MEDIA))
                .header("Authorization", "Bearer ${keyEntry.key}")
                .header("Content-Type", "application/json")
                .header("HTTP-Referer", "https://jarvis-motion-studio.local")
                .header("X-Title", "JARVIS Motion Production Engine")
                .build()

            val startMs = System.currentTimeMillis()
            try {
                httpClient.newCall(request).execute().use { resp ->
                    val latency = System.currentTimeMillis() - startMs
                    val rawBody = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        val kind = classifyHttpFailure(resp.code, rawBody)
                        val msg = "Image gen failed HTTP ${resp.code}"
                        config.recordRequestUsage(modelId, 0, 0, 0.0, "Img Err HTTP ${resp.code}", latency, provider)
                        lastError = OpenRouterRequestException(resp.code, msg)
                        if (idx < keys.lastIndex && (kind == ErrorKind.AUTH_INVALID || kind == ErrorKind.QUOTA_OR_RATE_LIMIT)) {
                            if (kind == ErrorKind.AUTH_INVALID) config.markKeyInvalid(provider, keyEntry.id, msg)
                            else config.markKeyCooldown(provider, keyEntry.id, QUOTA_COOLDOWN_MS, msg)
                            return@use
                        }
                        return@withContext Result.failure(lastError!!)
                    }
                    val json = JSONObject(rawBody)
                    val msg = json.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
                    val images = msg?.optJSONArray("images")
                    var dataUrl = images?.optJSONObject(0)?.optJSONObject("image_url")?.optString("url").orEmpty()
                    if (dataUrl.isBlank()) {
                        val content = msg?.optString("content").orEmpty()
                        val match = Regex("data:image/[a-zA-Z0-9+]+;base64,([A-Za-z0-9+/=\\s]+)").find(content)
                        if (match != null) dataUrl = match.value
                    }
                    val b64 = dataUrl.substringAfter("base64,", "").replace("\\s+".toRegex(), "")
                    if (b64.isBlank()) {
                        return@withContext Result.failure(IllegalStateException("Model '$modelId' returned no image bytes"))
                    }
                    val bytes = Base64.decode(b64, Base64.DEFAULT)
                    config.markKeyHealthy(provider, keyEntry.id)
                    config.recordRequestUsage(modelId, 0, 0, 0.0, "Img OK (${latency}ms)", latency, provider)
                    return@withContext Result.success(bytes)
                }
            } catch (e: Exception) {
                lastError = e
                break
            }
        }
        Result.failure(lastError ?: IllegalStateException("Image generation failed"))
    }

    /**
     * Generates natural human-sounding voiceover WAV bytes via OpenRouter audio-output models.
     */
    suspend fun generateSpeechWav(
        modelId: String,
        text: String,
        voice: String = "nova",
        language: String = "bn"
    ): Result<ByteArray> = withContext(Dispatchers.IO) {
        val provider = config.primaryProvider
        if (provider != MotionAiProvider.OPENROUTER) {
            return@withContext Result.failure(
                IllegalStateException("${provider.displayName} uses Neural HD Android voiceover.")
            )
        }
        val keys = config.getHealthyKeysInOrder(provider)
        if (keys.isEmpty()) return@withContext Result.failure(MissingOpenRouterConfigException())

        val langName = if (language.equals("bn", true)) "Bengali" else "English"
        val payload = JSONObject().apply {
            put("model", modelId)
            put("modalities", JSONArray(listOf("text", "audio")))
            put("audio", JSONObject().apply {
                put("voice", voice.ifBlank { "nova" })
                put("format", "wav")
            })
            put("messages", JSONArray().apply {
                put(JSONObject().apply {
                    put("role", "system")
                    put("content", "You are a warm, expressive, studio-quality human voiceover narrator speaking $langName. Read ONLY the exact script text naturally with authentic breathing, clear articulation, and engaging rhythm. Do not add commentary.")
                })
                put(JSONObject().apply {
                    put("role", "user")
                    put("content", text)
                })
            })
        }

        val baseUrl = config.getBaseUrl(provider)
        var lastError: Throwable? = null
        for ((idx, keyEntry) in keys.withIndex()) {
            val request = Request.Builder()
                .url("$baseUrl/chat/completions")
                .post(payload.toString().toRequestBody(JSON_MEDIA))
                .header("Authorization", "Bearer ${keyEntry.key}")
                .header("Content-Type", "application/json")
                .header("HTTP-Referer", "https://jarvis-motion-studio.local")
                .header("X-Title", "JARVIS Motion Production Engine")
                .build()

            val startMs = System.currentTimeMillis()
            try {
                httpClient.newCall(request).execute().use { resp ->
                    val latency = System.currentTimeMillis() - startMs
                    val rawBody = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        val kind = classifyHttpFailure(resp.code, rawBody)
                        val msg = "Audio gen failed HTTP ${resp.code}"
                        config.recordRequestUsage(modelId, 0, 0, 0.0, "Audio Err HTTP ${resp.code}", latency, provider)
                        lastError = OpenRouterRequestException(resp.code, msg)
                        if (idx < keys.lastIndex && (kind == ErrorKind.AUTH_INVALID || kind == ErrorKind.QUOTA_OR_RATE_LIMIT)) {
                            if (kind == ErrorKind.AUTH_INVALID) config.markKeyInvalid(provider, keyEntry.id, msg)
                            else config.markKeyCooldown(provider, keyEntry.id, QUOTA_COOLDOWN_MS, msg)
                            return@use
                        }
                        return@withContext Result.failure(lastError!!)
                    }
                    val json = JSONObject(rawBody)
                    val audioB64 = json.optJSONArray("choices")
                        ?.optJSONObject(0)
                        ?.optJSONObject("message")
                        ?.optJSONObject("audio")
                        ?.optString("data")
                        .orEmpty()
                    if (audioB64.isBlank()) {
                        return@withContext Result.failure(IllegalStateException("Model '$modelId' returned no audio data"))
                    }
                    val bytes = Base64.decode(audioB64, Base64.DEFAULT)
                    config.markKeyHealthy(provider, keyEntry.id)
                    config.recordRequestUsage(modelId, 0, 0, 0.0, "Audio OK (${latency}ms)", latency, provider)
                    return@withContext Result.success(bytes)
                }
            } catch (e: Exception) {
                lastError = e
                break
            }
        }
        Result.failure(lastError ?: IllegalStateException("Audio generation failed"))
    }

    internal fun parseModelsResponse(
        rawJson: String,
        provider: MotionAiProvider = config.primaryProvider
    ): List<OpenRouterModelInfo> = when (provider) {
        MotionAiProvider.GEMINI -> parseGeminiModelsJson(rawJson)
        else -> parseOpenAiCompatibleModelsJson(rawJson, provider.id)
    }

    internal fun extractJsonBlock(rawText: String): String = Companion.extractJsonBlock(rawText)
}
