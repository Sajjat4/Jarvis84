package com.jarvis.assistant.automation.video.motion.ai

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

/**
 * Isolated Multi-Provider & Multi-Key Configuration Store exclusively for JARVIS Motion Graphics Production.
 * Supports Apiqik, TokenHarbor, OpenRouter, Gemini Direct, and Groq with independent EncryptedSharedPreferences
 * key pools, base URLs, cached model catalogs, and strict Primary-Operator locking.
 * NEVER automatically switches operators when a key or model fails — only rotates within the active Primary Operator.
 */
class OpenRouterConfig(context: Context) {

    companion object {
        private const val TAG = "OpenRouterConfig"
        private const val PREF_FILE = "jarvis_motion_openrouter_prefs"
        private const val SECURE_PREF_FILE = "jarvis_motion_openrouter_secure_prefs"

        private const val KEY_OPENROUTER_API_KEY = "or_api_key_encrypted"
        private const val KEY_PRIMARY_PROVIDER = "motion_primary_provider_id"
        private const val KEY_SELECTED_MODEL_ID = "or_selected_model_id"
        private const val KEY_AUTO_SELECT_MODEL = "or_auto_select_model"
        private const val KEY_BASE_URL = "or_base_url"
        private const val KEY_CACHED_MODELS_JSON = "or_cached_models_json"
        private const val KEY_LAST_MODEL_SYNC_MS = "or_last_model_sync_ms"
        private const val KEY_TOTAL_REQUESTS = "or_total_requests"
        private const val KEY_PROMPT_TOKENS = "or_prompt_tokens"
        private const val KEY_COMPLETION_TOKENS = "or_completion_tokens"
        private const val KEY_ESTIMATED_COST_USD = "or_estimated_cost_usd"
        private const val KEY_LAST_MODEL_USED = "or_last_model_used"
        private const val KEY_LAST_STATUS = "or_last_status"
        private const val KEY_LAST_LATENCY_MS = "or_last_latency_ms"
        private const val KEY_LAST_PROVIDER_ID = "motion_last_provider_id"

        const val DEFAULT_BASE_URL = "https://openrouter.ai/api/v1"
        const val DEFAULT_RECOMMENDED_MODEL = "openrouter/auto"

        @Volatile
        private var instance: OpenRouterConfig? = null

        fun getInstance(context: Context): OpenRouterConfig {
            return instance ?: synchronized(this) {
                instance ?: OpenRouterConfig(context.applicationContext).also { instance = it }
            }
        }

        fun defaultRecommendedModelFor(provider: MotionAiProvider): String = when (provider) {
            MotionAiProvider.APIQIK -> "deepseek-v4.1-plus"
            MotionAiProvider.TOKENHARBOR -> "deepseek-v4.1-plus"
            MotionAiProvider.OPENROUTER -> DEFAULT_RECOMMENDED_MODEL
            MotionAiProvider.GEMINI -> "gemini-2.5-flash"
            MotionAiProvider.GROQ -> "llama-3.3-70b-versatile"
        }

        fun extractApiKeys(rawInput: String): List<String> {
            return rawInput
                .split(Regex("[\\r\\n,;\\s]+"))
                .map { it.trim() }
                .filter { it.length >= 8 }
                .distinct()
        }
    }

    private val appContext = context.applicationContext
    private val prefs: SharedPreferences = appContext.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
    private val gson get() = com.jarvis.assistant.util.GsonProvider.shared
    private val keyPoolLock = Any()

    @Volatile
    private var securePrefs: SharedPreferences? = null

    private val _primaryProviderFlow = MutableStateFlow(loadPrimaryProvider())
    val primaryProviderFlow: StateFlow<MotionAiProvider> = _primaryProviderFlow.asStateFlow()

    init {
        initSecurePrefs()
        migrateLegacyOpenRouterKeyIfNeeded()
    }

    @Synchronized
    private fun initSecurePrefs() {
        if (securePrefs != null) return
        try {
            val masterKey = MasterKey.Builder(appContext)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            securePrefs = EncryptedSharedPreferences.create(
                appContext,
                SECURE_PREF_FILE,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (e: Exception) {
            Log.e(TAG, "EncryptedSharedPreferences unavailable for Motion AI key storage", e)
        }
    }

    private fun loadPrimaryProvider(): MotionAiProvider {
        val id = prefs.getString(KEY_PRIMARY_PROVIDER, null)
        return if (id.isNullOrBlank()) MotionAiProvider.OPENROUTER else MotionAiProvider.fromId(id)
    }

    var primaryProvider: MotionAiProvider
        get() = _primaryProviderFlow.value
        set(value) {
            prefs.edit().putString(KEY_PRIMARY_PROVIDER, value.id).apply()
            _primaryProviderFlow.value = value
        }

    private fun migrateLegacyOpenRouterKeyIfNeeded() {
        synchronized(keyPoolLock) {
            if (securePrefs == null) initSecurePrefs()
            val secure = securePrefs ?: return
            val legacyKey = secure.getString(KEY_OPENROUTER_API_KEY, "")?.trim().orEmpty()
            val poolPrefKey = poolStorageKey(MotionAiProvider.OPENROUTER)
            if (legacyKey.isNotBlank() && secure.getString(poolPrefKey, "").isNullOrBlank()) {
                val entry = ProviderApiKeyEntry(
                    id = "key_${UUID.randomUUID().toString().take(8)}",
                    label = "OpenRouter Key 1",
                    key = legacyKey,
                    isActive = true,
                    status = ProviderKeyStatus.HEALTHY
                )
                saveKeysLocked(MotionAiProvider.OPENROUTER, listOf(entry))
            }
        }
    }

    private fun poolStorageKey(provider: MotionAiProvider) = "motion_key_pool_${provider.id}"
    private fun modelPrefKey(provider: MotionAiProvider) =
        if (provider == MotionAiProvider.OPENROUTER) KEY_SELECTED_MODEL_ID else "motion_model_${provider.id}"
    private fun autoSelectPrefKey(provider: MotionAiProvider) =
        if (provider == MotionAiProvider.OPENROUTER) KEY_AUTO_SELECT_MODEL else "motion_auto_select_${provider.id}"
    private fun baseUrlPrefKey(provider: MotionAiProvider) =
        if (provider == MotionAiProvider.OPENROUTER) KEY_BASE_URL else "motion_base_url_${provider.id}"
    private fun cachedModelsPrefKey(provider: MotionAiProvider) =
        if (provider == MotionAiProvider.OPENROUTER) KEY_CACHED_MODELS_JSON else "motion_models_cache_${provider.id}"
    private fun lastSyncPrefKey(provider: MotionAiProvider) =
        if (provider == MotionAiProvider.OPENROUTER) KEY_LAST_MODEL_SYNC_MS else "motion_models_sync_${provider.id}"
    private fun lastStatusPrefKey(provider: MotionAiProvider) =
        if (provider == MotionAiProvider.OPENROUTER) KEY_LAST_STATUS else "motion_status_${provider.id}"

    val isSecureStorageAvailable: Boolean
        get() {
            if (securePrefs == null) initSecurePrefs()
            return securePrefs != null
        }

    // -------------------------------------------------------------------------
    // Per-Provider Multi-Key Pool Management
    // -------------------------------------------------------------------------

    fun getKeys(provider: MotionAiProvider = primaryProvider): List<ProviderApiKeyEntry> {
        synchronized(keyPoolLock) {
            if (securePrefs == null) initSecurePrefs()
            val secure = securePrefs ?: return emptyList()
            val raw = secure.getString(poolStorageKey(provider), null)
            if (raw.isNullOrBlank()) return emptyList()
            return try {
                val type = object : TypeToken<List<ProviderApiKeyEntry>>() {}.type
                val parsed: List<ProviderApiKeyEntry> = gson.fromJson(raw, type) ?: emptyList()
                normalizeActiveFlag(parsed)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to parse key pool for ${provider.id}: ${e.message}")
                emptyList()
            }
        }
    }

    private fun normalizeActiveFlag(list: List<ProviderApiKeyEntry>): List<ProviderApiKeyEntry> {
        if (list.isEmpty()) return emptyList()
        val now = System.currentTimeMillis()
        val refreshed = list.map { entry ->
            if (entry.status == ProviderKeyStatus.COOLDOWN && now >= entry.cooldownUntilMs) {
                entry.copy(status = ProviderKeyStatus.HEALTHY, cooldownUntilMs = 0L, lastError = "")
            } else {
                entry
            }
        }
        if (refreshed.count { it.isActive } == 1) return refreshed
        val firstHealthyIdx = refreshed.indexOfFirst { it.status == ProviderKeyStatus.HEALTHY }.takeIf { it >= 0 } ?: 0
        return refreshed.mapIndexed { index, e -> e.copy(isActive = index == firstHealthyIdx) }
    }

    private fun saveKeysLocked(provider: MotionAiProvider, entries: List<ProviderApiKeyEntry>): Boolean {
        if (securePrefs == null) initSecurePrefs()
        val secure = securePrefs ?: return false
        val normalized = normalizeActiveFlag(entries)
        val editor = secure.edit().putString(poolStorageKey(provider), gson.toJson(normalized))
        if (provider == MotionAiProvider.OPENROUTER) {
            val activeKey = normalized.firstOrNull { it.isActive }?.key ?: normalized.firstOrNull()?.key.orEmpty()
            if (activeKey.isBlank()) {
                editor.remove(KEY_OPENROUTER_API_KEY)
            } else {
                editor.putString(KEY_OPENROUTER_API_KEY, activeKey)
            }
        }
        return editor.commit()
    }

    fun addKeys(
        provider: MotionAiProvider,
        rawInput: String,
        customLabel: String = "",
        activateFirstAdded: Boolean = true
    ): List<ProviderApiKeyEntry> {
        val parsed = extractApiKeys(rawInput).ifEmpty {
            val single = rawInput.trim()
            if (single.isNotBlank()) listOf(single) else emptyList()
        }
        if (parsed.isEmpty()) return emptyList()

        synchronized(keyPoolLock) {
            val current = getKeys(provider).toMutableList()
            val added = mutableListOf<ProviderApiKeyEntry>()
            val existingByValue = current.associateBy { it.key }

            for ((idx, keyStr) in parsed.withIndex()) {
                val existing = existingByValue[keyStr]
                if (existing != null) {
                    val refreshed = existing.copy(
                        label = if (customLabel.isNotBlank() && parsed.size == 1) customLabel else existing.label,
                        status = ProviderKeyStatus.HEALTHY,
                        cooldownUntilMs = 0L,
                        lastError = ""
                    )
                    val pos = current.indexOfFirst { it.id == existing.id }
                    if (pos >= 0) current[pos] = refreshed
                    added += refreshed
                } else {
                    val number = current.size + 1
                    val label = when {
                        customLabel.isNotBlank() && parsed.size == 1 -> customLabel.trim()
                        customLabel.isNotBlank() -> "${customLabel.trim()} ${idx + 1}"
                        else -> "${provider.shortLabel} Key $number"
                    }
                    val entry = ProviderApiKeyEntry(
                        id = "key_${UUID.randomUUID().toString().take(8)}",
                        label = label,
                        key = keyStr,
                        isActive = false,
                        status = ProviderKeyStatus.HEALTHY
                    )
                    current += entry
                    added += entry
                }
            }

            if (activateFirstAdded && added.isNotEmpty()) {
                val firstId = added.first().id
                for (i in current.indices) {
                    current[i] = current[i].copy(isActive = current[i].id == firstId)
                }
            }

            saveKeysLocked(provider, current)
            return added
        }
    }

    fun removeKey(provider: MotionAiProvider, keyId: String) {
        synchronized(keyPoolLock) {
            val current = getKeys(provider).filterNot { it.id == keyId }
            saveKeysLocked(provider, current)
        }
    }

    fun clearKeys(provider: MotionAiProvider) {
        synchronized(keyPoolLock) {
            saveKeysLocked(provider, emptyList())
            prefs.edit().putString(lastStatusPrefKey(provider), "Cleared").apply()
        }
    }

    fun selectKey(provider: MotionAiProvider, keyId: String): Boolean {
        synchronized(keyPoolLock) {
            val current = getKeys(provider)
            if (current.none { it.id == keyId }) return false
            val updated = current.map { entry ->
                if (entry.id == keyId) {
                    entry.copy(isActive = true, status = ProviderKeyStatus.HEALTHY, cooldownUntilMs = 0L, lastError = "")
                } else {
                    entry.copy(isActive = false)
                }
            }
            return saveKeysLocked(provider, updated)
        }
    }

    fun getActiveKeyEntry(provider: MotionAiProvider = primaryProvider): ProviderApiKeyEntry? {
        val all = getKeys(provider)
        return all.firstOrNull { it.isActive } ?: all.firstOrNull()
    }

    /**
     * Returns keys strictly belonging to [provider] ordered for rotation:
     * 1) Active key if healthy/expired cooldown
     * 2) Remaining HEALTHY keys
     * 3) Remaining COOLDOWN keys (sorted by earliest expiry) if everything is cooling down
     * Note: Never returns keys belonging to any other provider!
     */
    fun getHealthyKeysInOrder(provider: MotionAiProvider = primaryProvider): List<ProviderApiKeyEntry> {
        val now = System.currentTimeMillis()
        val all = getKeys(provider)
        if (all.isEmpty()) return emptyList()

        val activeHealthy = all.filter { it.isActive && it.isAvailableNow(now) }
        val otherHealthy = all.filter { !it.isActive && it.isAvailableNow(now) }
        val combinedHealthy = activeHealthy + otherHealthy
        if (combinedHealthy.isNotEmpty()) return combinedHealthy

        // If every key is temporarily cooling down, try cooldown keys in order (skipping strictly INVALID keys)
        val coolingDown = all.filter { it.status == ProviderKeyStatus.COOLDOWN }
            .sortedBy { it.cooldownUntilMs }
        return if (coolingDown.isNotEmpty()) coolingDown else all
    }

    fun markKeyCooldown(
        provider: MotionAiProvider,
        keyId: String,
        cooldownMs: Long = 5 * 60_000L,
        reason: String
    ) {
        synchronized(keyPoolLock) {
            val until = System.currentTimeMillis() + cooldownMs.coerceAtLeast(15_000L)
            val current = getKeys(provider).toMutableList()
            var nextActiveAssigned = false
            for (i in current.indices) {
                if (current[i].id == keyId) {
                    current[i] = current[i].copy(
                        isActive = false,
                        status = ProviderKeyStatus.COOLDOWN,
                        cooldownUntilMs = until,
                        lastError = reason.take(140)
                    )
                }
            }
            for (i in current.indices) {
                if (current[i].isAvailableNow()) {
                    current[i] = current[i].copy(isActive = !nextActiveAssigned)
                    nextActiveAssigned = true
                }
            }
            saveKeysLocked(provider, current)
        }
    }

    fun markKeyInvalid(provider: MotionAiProvider, keyId: String, reason: String) {
        synchronized(keyPoolLock) {
            val current = getKeys(provider).toMutableList()
            for (i in current.indices) {
                if (current[i].id == keyId) {
                    current[i] = current[i].copy(
                        isActive = false,
                        status = ProviderKeyStatus.INVALID,
                        cooldownUntilMs = 0L,
                        lastError = reason.take(140)
                    )
                }
            }
            saveKeysLocked(provider, current)
        }
    }

    fun markKeyHealthy(provider: MotionAiProvider, keyId: String) {
        synchronized(keyPoolLock) {
            val current = getKeys(provider).map { entry ->
                if (entry.id == keyId && (entry.status != ProviderKeyStatus.HEALTHY || entry.lastError.isNotEmpty())) {
                    entry.copy(status = ProviderKeyStatus.HEALTHY, cooldownUntilMs = 0L, lastError = "")
                } else {
                    entry
                }
            }
            saveKeysLocked(provider, current)
        }
    }

    fun hasApiKey(provider: MotionAiProvider): Boolean =
        getKeys(provider).any { it.key.isNotBlank() }

    fun getMaskedApiKey(provider: MotionAiProvider = primaryProvider): String {
        val active = getActiveKeyEntry(provider) ?: return "Not configured"
        val total = getKeys(provider).size
        return if (total > 1) "${active.maskedKey()} (+${total - 1})" else active.maskedKey()
    }

    // -------------------------------------------------------------------------
    // Per-Provider URL, Model ID, Auto-Select, & Model Catalog Cache
    // -------------------------------------------------------------------------

    fun getBaseUrl(provider: MotionAiProvider = primaryProvider): String =
        prefs.getString(baseUrlPrefKey(provider), provider.defaultBaseUrl)
            ?.trim()?.trimEnd('/')?.ifBlank { provider.defaultBaseUrl } ?: provider.defaultBaseUrl

    fun setBaseUrl(provider: MotionAiProvider, rawUrl: String) {
        val clean = rawUrl.trim().trimEnd('/').ifBlank { provider.defaultBaseUrl }
        prefs.edit().putString(baseUrlPrefKey(provider), clean).apply()
    }

    fun getSelectedModelId(provider: MotionAiProvider = primaryProvider): String {
        val defaultModel = defaultRecommendedModelFor(provider)
        val stored = prefs.getString(modelPrefKey(provider), defaultModel)?.trim().orEmpty()
        return if (stored.isBlank() || (provider == MotionAiProvider.OPENROUTER && stored.equals("google/gemini-2.0-flash-exp:free", ignoreCase = true))) {
            defaultModel
        } else {
            stored
        }
    }

    fun setSelectedModelId(provider: MotionAiProvider, modelId: String) {
        val clean = modelId.trim().ifBlank { defaultRecommendedModelFor(provider) }
        prefs.edit().putString(modelPrefKey(provider), clean).apply()
    }

    fun isAutoSelectModel(provider: MotionAiProvider = primaryProvider): Boolean =
        prefs.getBoolean(autoSelectPrefKey(provider), true)

    fun setAutoSelectModel(provider: MotionAiProvider, enabled: Boolean) {
        prefs.edit().putBoolean(autoSelectPrefKey(provider), enabled).apply()
    }

    fun saveCachedModels(provider: MotionAiProvider, models: List<OpenRouterModelInfo>) {
        prefs.edit()
            .putString(cachedModelsPrefKey(provider), gson.toJson(models))
            .putLong(lastSyncPrefKey(provider), System.currentTimeMillis())
            .apply()
    }

    fun loadCachedModels(provider: MotionAiProvider = primaryProvider): List<OpenRouterModelInfo> {
        val json = prefs.getString(cachedModelsPrefKey(provider), null) ?: return emptyList()
        return try {
            val type = object : TypeToken<List<OpenRouterModelInfo>>() {}.type
            gson.fromJson(json, type) ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun getLastModelSyncMs(provider: MotionAiProvider = primaryProvider): Long =
        prefs.getLong(lastSyncPrefKey(provider), 0L)

    fun updateTestStatus(provider: MotionAiProvider, status: String, latencyMs: Long) {
        prefs.edit()
            .putString(lastStatusPrefKey(provider), status)
            .putLong(KEY_LAST_LATENCY_MS, latencyMs)
            .apply()
    }

    fun getLastStatus(provider: MotionAiProvider = primaryProvider): String =
        prefs.getString(lastStatusPrefKey(provider), "Not tested") ?: "Not tested"

    // -------------------------------------------------------------------------
    // Legacy-Compatible Accessors (scoped strictly to Primary Operator)
    // -------------------------------------------------------------------------

    fun getApiKey(): String = getActiveKeyEntry(primaryProvider)?.key?.trim().orEmpty()

    fun setApiKey(rawKey: String): Boolean {
        val clean = rawKey.trim()
        return if (clean.isEmpty()) {
            clearKeys(primaryProvider)
            true
        } else {
            addKeys(primaryProvider, clean, activateFirstAdded = true).isNotEmpty()
        }
    }

    fun clearApiKey() {
        clearKeys(primaryProvider)
    }

    fun hasApiKey(): Boolean = hasApiKey(primaryProvider)

    fun getMaskedApiKey(): String = getMaskedApiKey(primaryProvider)

    var selectedModelId: String
        get() = getSelectedModelId(primaryProvider)
        set(value) = setSelectedModelId(primaryProvider, value)

    var autoSelectModel: Boolean
        get() = isAutoSelectModel(primaryProvider)
        set(value) = setAutoSelectModel(primaryProvider, value)

    var baseUrl: String
        get() = getBaseUrl(primaryProvider)
        set(value) = setBaseUrl(primaryProvider, value)

    fun saveCachedModels(models: List<OpenRouterModelInfo>) = saveCachedModels(primaryProvider, models)

    fun loadCachedModels(): List<OpenRouterModelInfo> = loadCachedModels(primaryProvider)

    fun getLastModelSyncMs(): Long = getLastModelSyncMs(primaryProvider)

    fun recordRequestUsage(
        modelId: String,
        promptTokens: Long,
        completionTokens: Long,
        costUsd: Double,
        status: String,
        latencyMs: Long,
        provider: MotionAiProvider = primaryProvider
    ) {
        val prevCount = prefs.getInt(KEY_TOTAL_REQUESTS, 0)
        val prevPrompt = prefs.getLong(KEY_PROMPT_TOKENS, 0L)
        val prevComp = prefs.getLong(KEY_COMPLETION_TOKENS, 0L)
        val prevCost = java.lang.Double.longBitsToDouble(prefs.getLong(KEY_ESTIMATED_COST_USD, 0L))
        val nextCost = (if (prevCost.isNaN()) 0.0 else prevCost) + costUsd

        prefs.edit()
            .putInt(KEY_TOTAL_REQUESTS, prevCount + 1)
            .putLong(KEY_PROMPT_TOKENS, prevPrompt + promptTokens)
            .putLong(KEY_COMPLETION_TOKENS, prevComp + completionTokens)
            .putLong(KEY_ESTIMATED_COST_USD, java.lang.Double.doubleToRawLongBits(nextCost))
            .putString(KEY_LAST_MODEL_USED, modelId)
            .putString(KEY_LAST_STATUS, status)
            .putString(lastStatusPrefKey(provider), status)
            .putString(KEY_LAST_PROVIDER_ID, provider.id)
            .putLong(KEY_LAST_LATENCY_MS, latencyMs)
            .apply()
    }

    fun updateTestStatus(status: String, latencyMs: Long) {
        prefs.edit()
            .putString(KEY_LAST_STATUS, status)
            .putString(lastStatusPrefKey(primaryProvider), status)
            .putLong(KEY_LAST_LATENCY_MS, latencyMs)
            .apply()
    }

    fun getUsageStats(): OpenRouterUsageStats {
        val rawCostBits = prefs.getLong(KEY_ESTIMATED_COST_USD, 0L)
        val cost = if (rawCostBits == 0L) 0.0 else java.lang.Double.longBitsToDouble(rawCostBits)
        return OpenRouterUsageStats(
            totalRequests = prefs.getInt(KEY_TOTAL_REQUESTS, 0),
            totalPromptTokens = prefs.getLong(KEY_PROMPT_TOKENS, 0L),
            totalCompletionTokens = prefs.getLong(KEY_COMPLETION_TOKENS, 0L),
            estimatedCostUsd = if (cost.isNaN()) 0.0 else cost,
            lastUsedModel = prefs.getString(KEY_LAST_MODEL_USED, "") ?: "",
            lastRequestStatus = prefs.getString(KEY_LAST_STATUS, "Not tested") ?: "Not tested",
            lastLatencyMs = prefs.getLong(KEY_LAST_LATENCY_MS, 0L),
            lastProviderId = prefs.getString(KEY_LAST_PROVIDER_ID, primaryProvider.id) ?: primaryProvider.id
        )
    }
}
