package com.jarvis.assistant.data.preferences

import com.google.gson.annotations.SerializedName
import com.google.gson.reflect.TypeToken
import com.jarvis.assistant.data.model.GeminiConstants
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

enum class GeminiKeyStatus {
    @SerializedName("HEALTHY")
    HEALTHY,
    @SerializedName("COOLDOWN")
    COOLDOWN,
    @SerializedName("INVALID")
    INVALID
}

data class GeminiApiKeyEntry(
    @SerializedName("id")
    val id: String,
    @SerializedName("key")
    val key: String,
    @SerializedName("label")
    val label: String,
    @SerializedName("isActive")
    val isActive: Boolean = false,
    @SerializedName("status")
    val status: GeminiKeyStatus = GeminiKeyStatus.HEALTHY,
    @SerializedName("cooldownUntilMs")
    val cooldownUntilMs: Long = 0L,
    @SerializedName("lastError")
    val lastError: String = "",
    @SerializedName("lastUsedMs")
    val lastUsedMs: Long = 0L,
    @SerializedName("quotaHitCount")
    val quotaHitCount: Int = 0
) {
    fun maskedKey(): String {
        val clean = key.trim()
        return if (clean.length <= 10) "••••${clean.takeLast(4)}"
        else "${clean.take(6)}••••${clean.takeLast(4)}"
    }
}

data class GeminiKeySwitchEvent(
    val fromKeyId: String?,
    val fromLabel: String?,
    val toKeyId: String,
    val toLabel: String,
    val toMaskedKey: String,
    val reason: String,
    val isRecoveryToEarlierKey: Boolean,
    val timestampMs: Long
)

interface KeyPoolStorage {
    fun loadRawJson(): String?
    fun saveRawJson(json: String)
    fun getLegacyActiveKey(): String
    fun setLegacyActiveKey(key: String)
}

/**
 * Pure Kotlin core manager for multiple Gemini API keys with automatic quota failover,
 * invalid-key skipping, and cooldown recovery checks back to earlier preferred keys.
 */
class GeminiApiKeyPool(
    private val storage: KeyPoolStorage,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    companion object {
        const val DEFAULT_QUOTA_COOLDOWN_MS = 60_000L
        const val MAX_QUOTA_COOLDOWN_MS = 300_000L
    }

    private val lock = Any()
    private val gson get() = com.jarvis.assistant.util.GsonProvider.shared
    private val _entries = MutableStateFlow<List<GeminiApiKeyEntry>>(emptyList())
    val entries: StateFlow<List<GeminiApiKeyEntry>> = _entries.asStateFlow()

    private val _switchEvents = MutableSharedFlow<GeminiKeySwitchEvent>(extraBufferCapacity = 16)
    val switchEvents: SharedFlow<GeminiKeySwitchEvent> = _switchEvents.asSharedFlow()

    init {
        reloadFromStorage()
    }

    fun reloadFromStorage() {
        synchronized(lock) {
            val loaded = parseJson(storage.loadRawJson())
            val normalized = if (loaded.isEmpty()) {
                val legacy = storage.getLegacyActiveKey().trim()
                if (legacy.isNotBlank()) {
                    listOf(
                        GeminiApiKeyEntry(
                            id = UUID.randomUUID().toString(),
                            key = legacy,
                            label = "Primary Key 1",
                            isActive = true,
                            status = GeminiKeyStatus.HEALTHY,
                            lastUsedMs = clock()
                        )
                    )
                } else {
                    emptyList()
                }
            } else {
                ensureSingleActive(loaded)
            }
            persistLocked(normalized)
        }
    }

    fun getKeys(): List<GeminiApiKeyEntry> = synchronized(lock) {
        refreshExpiredCooldownsLocked()
        _entries.value
    }

    fun getActiveEntry(): GeminiApiKeyEntry? = synchronized(lock) {
        refreshExpiredCooldownsLocked()
        _entries.value.firstOrNull { it.isActive } ?: _entries.value.firstOrNull()
    }

    fun getActiveKey(): String {
        return getActiveEntry()?.key?.trim().orEmpty().ifBlank {
            storage.getLegacyActiveKey().trim().ifBlank { GeminiConstants.RELEASE_API_KEY.trim() }
        }
    }

    fun addOrActivateKey(rawKey: String, customLabel: String = "", makeActive: Boolean = true): GeminiApiKeyEntry? {
        val cleanKey = rawKey.trim()
        if (cleanKey.isBlank()) return null

        synchronized(lock) {
            val current = _entries.value.toMutableList()
            val existingIdx = current.indexOfFirst { it.key == cleanKey }
            val resultEntry: GeminiApiKeyEntry
            if (existingIdx >= 0) {
                val existing = current[existingIdx]
                val updated = existing.copy(
                    label = customLabel.trim().ifBlank { existing.label },
                    isActive = if (makeActive) true else existing.isActive,
                    status = GeminiKeyStatus.HEALTHY,
                    cooldownUntilMs = 0L,
                    lastError = "",
                    lastUsedMs = if (makeActive) clock() else existing.lastUsedMs
                )
                if (makeActive) {
                    for (i in current.indices) {
                        current[i] = if (i == existingIdx) updated else current[i].copy(isActive = false)
                    }
                } else {
                    current[existingIdx] = updated
                }
                resultEntry = updated
            } else {
                val nextIndex = current.size + 1
                val entryLabel = customLabel.trim().ifBlank {
                    if (nextIndex == 1) "Primary Key 1" else "Backup Key $nextIndex"
                }
                val newEntry = GeminiApiKeyEntry(
                    id = UUID.randomUUID().toString(),
                    key = cleanKey,
                    label = entryLabel,
                    isActive = makeActive || current.isEmpty(),
                    status = GeminiKeyStatus.HEALTHY,
                    lastUsedMs = if (makeActive || current.isEmpty()) clock() else 0L
                )
                if (newEntry.isActive) {
                    for (i in current.indices) {
                        current[i] = current[i].copy(isActive = false)
                    }
                }
                current.add(newEntry)
                resultEntry = newEntry
            }
            persistLocked(ensureSingleActive(current))
            return resultEntry
        }
    }

    fun addKeys(rawKeys: List<String>, customLabelPrefix: String = "", activateFirstAdded: Boolean = true): List<GeminiApiKeyEntry> {
        val cleaned = rawKeys.map { it.trim() }.filter { it.isNotBlank() }.distinct()
        if (cleaned.isEmpty()) return emptyList()

        synchronized(lock) {
            val current = _entries.value.toMutableList()
            val addedOrUpdated = mutableListOf<GeminiApiKeyEntry>()
            val hadExisting = current.isNotEmpty()
            var activatedOne = false

            cleaned.forEachIndexed { idx, cleanKey ->
                val existingIdx = current.indexOfFirst { it.key == cleanKey }
                val shouldActivate = activateFirstAdded && !activatedOne && (idx == 0)
                if (existingIdx >= 0) {
                    val existing = current[existingIdx]
                    val label = if (customLabelPrefix.isNotBlank()) {
                        if (cleaned.size == 1) customLabelPrefix.trim() else "${customLabelPrefix.trim()} ${idx + 1}"
                    } else existing.label
                    val updated = existing.copy(
                        label = label,
                        isActive = if (shouldActivate) true else existing.isActive,
                        status = GeminiKeyStatus.HEALTHY,
                        cooldownUntilMs = 0L,
                        lastError = "",
                        lastUsedMs = if (shouldActivate) clock() else existing.lastUsedMs
                    )
                    current[existingIdx] = updated
                    addedOrUpdated.add(updated)
                    if (shouldActivate) activatedOne = true
                } else {
                    val nextIndex = current.size + 1
                    val entryLabel = if (customLabelPrefix.isNotBlank()) {
                        if (cleaned.size == 1) customLabelPrefix.trim() else "${customLabelPrefix.trim()} ${idx + 1}"
                    } else {
                        if (nextIndex == 1 && !hadExisting) "Primary Key 1" else "Backup Key $nextIndex"
                    }
                    val makeActiveNow = shouldActivate || current.isEmpty()
                    val newEntry = GeminiApiKeyEntry(
                        id = UUID.randomUUID().toString(),
                        key = cleanKey,
                        label = entryLabel,
                        isActive = makeActiveNow,
                        status = GeminiKeyStatus.HEALTHY,
                        lastUsedMs = if (makeActiveNow) clock() else 0L
                    )
                    current.add(newEntry)
                    addedOrUpdated.add(newEntry)
                    if (makeActiveNow) activatedOne = true
                }
            }

            if (activatedOne) {
                val activeId = addedOrUpdated.firstOrNull { it.isActive }?.id
                for (i in current.indices) {
                    current[i] = current[i].copy(isActive = current[i].id == activeId)
                }
            }

            persistLocked(ensureSingleActive(current))
            return addedOrUpdated
        }
    }

    fun selectKey(id: String): GeminiApiKeyEntry? {
        synchronized(lock) {
            val current = _entries.value
            val target = current.firstOrNull { it.id == id } ?: return null
            val previous = current.firstOrNull { it.isActive }
            val now = clock()
            val updated = current.map { entry ->
                if (entry.id == id) {
                    entry.copy(
                        isActive = true,
                        status = if (entry.status == GeminiKeyStatus.INVALID) GeminiKeyStatus.HEALTHY else entry.status,
                        cooldownUntilMs = if (entry.cooldownUntilMs <= now) 0L else entry.cooldownUntilMs,
                        lastUsedMs = now
                    )
                } else {
                    entry.copy(isActive = false)
                }
            }
            persistLocked(updated)
            val newActive = updated.first { it.id == id }
            if (previous?.id != newActive.id) {
                _switchEvents.tryEmit(
                    GeminiKeySwitchEvent(
                        fromKeyId = previous?.id,
                        fromLabel = previous?.label,
                        toKeyId = newActive.id,
                        toLabel = newActive.label,
                        toMaskedKey = newActive.maskedKey(),
                        reason = "MANUAL_SWITCH",
                        isRecoveryToEarlierKey = false,
                        timestampMs = now
                    )
                )
            }
            return newActive
        }
    }

    fun removeKey(id: String): Boolean {
        synchronized(lock) {
            val current = _entries.value
            val filtered = current.filterNot { it.id == id }
            if (filtered.size == current.size) return false
            persistLocked(ensureSingleActive(filtered))
            return true
        }
    }

    fun markKeyHealthy(keyOrId: String) {
        synchronized(lock) {
            val updated = _entries.value.map { entry ->
                if (entry.id == keyOrId || entry.key == keyOrId) {
                    entry.copy(
                        status = GeminiKeyStatus.HEALTHY,
                        cooldownUntilMs = 0L,
                        lastError = "",
                        quotaHitCount = 0
                    )
                } else entry
            }
            persistLocked(updated)
        }
    }

    fun markKeyInvalid(keyOrId: String, reason: String) {
        synchronized(lock) {
            val updated = _entries.value.map { entry ->
                if (entry.id == keyOrId || entry.key == keyOrId) {
                    entry.copy(
                        status = GeminiKeyStatus.INVALID,
                        cooldownUntilMs = 0L,
                        lastError = reason.take(120)
                    )
                } else entry
            }
            persistLocked(updated)
        }
    }

    /**
     * Marks [failedKey] as cooldown/invalid and immediately switches to the next healthy key in the pool.
     * Returns null if no healthy alternative key exists right now.
     */
    fun rotateOnError(
        failedKey: String,
        isInvalidKey: Boolean,
        reason: String,
        baseCooldownMs: Long = DEFAULT_QUOTA_COOLDOWN_MS
    ): GeminiKeySwitchEvent? {
        synchronized(lock) {
            val now = clock()
            refreshExpiredCooldownsLocked(now)
            val current = _entries.value.toMutableList()
            if (current.isEmpty()) return null

            val failedIdx = current.indexOfFirst { it.key == failedKey.trim() }
                .takeIf { it >= 0 } ?: current.indexOfFirst { it.isActive }
            if (failedIdx < 0) return null

            val failedEntry = current[failedIdx]
            val newHits = failedEntry.quotaHitCount + 1
            val cooldownDuration = (baseCooldownMs * newHits.coerceAtMost(4)).coerceAtMost(MAX_QUOTA_COOLDOWN_MS)
            current[failedIdx] = if (isInvalidKey) {
                failedEntry.copy(
                    isActive = false,
                    status = GeminiKeyStatus.INVALID,
                    cooldownUntilMs = 0L,
                    lastError = reason.take(120)
                )
            } else {
                failedEntry.copy(
                    isActive = false,
                    status = GeminiKeyStatus.COOLDOWN,
                    cooldownUntilMs = now + cooldownDuration,
                    lastError = reason.take(120),
                    quotaHitCount = newHits
                )
            }

            // Pick next available healthy key wrapping around from failedIdx + 1
            var candidateIdx = -1
            for (offset in 1 until current.size) {
                val idx = (failedIdx + offset) % current.size
                val cand = current[idx]
                if (cand.status == GeminiKeyStatus.HEALTHY ||
                    (cand.status == GeminiKeyStatus.COOLDOWN && cand.cooldownUntilMs <= now)
                ) {
                    candidateIdx = idx
                    break
                }
            }

            if (candidateIdx < 0) {
                // Keep failed entry marked active if no other key is currently usable,
                // so the UI still displays the active key instead of dropping to empty.
                current[failedIdx] = current[failedIdx].copy(isActive = true)
                persistLocked(current)
                return null
            }

            val nextEntry = current[candidateIdx].copy(
                isActive = true,
                status = GeminiKeyStatus.HEALTHY,
                cooldownUntilMs = 0L,
                lastError = "",
                lastUsedMs = now
            )
            current[candidateIdx] = nextEntry
            for (i in current.indices) {
                if (i != candidateIdx) current[i] = current[i].copy(isActive = false)
            }

            persistLocked(current)
            val event = GeminiKeySwitchEvent(
                fromKeyId = failedEntry.id,
                fromLabel = failedEntry.label,
                toKeyId = nextEntry.id,
                toLabel = nextEntry.label,
                toMaskedKey = nextEntry.maskedKey(),
                reason = if (isInvalidKey) "API_KEY_INVALID" else "QUOTA_EXHAUSTED",
                isRecoveryToEarlierKey = candidateIdx < failedIdx,
                timestampMs = now
            )
            _switchEvents.tryEmit(event)
            return event
        }
    }

    /**
     * Checks keys whose cooldown timer has expired.
     * Marks recovered keys as HEALTHY, and if a higher-priority earlier key (lower index than the
     * current active key, OR the current active key is itself on cooldown) becomes healthy and passes
     * [verifyKey], switches to it automatically.
     */
    fun checkCooldownRecovery(verifyKey: (String) -> Boolean = { true }): GeminiKeySwitchEvent? {
        synchronized(lock) {
            val now = clock()
            val current = _entries.value.toMutableList()
            if (current.isEmpty()) return null

            val activeIdx = current.indexOfFirst { it.isActive }.coerceAtLeast(0)
            val activeEntry = current.getOrNull(activeIdx)
            var changed = false
            var recoveredTargetIdx = -1

            for (i in current.indices) {
                val entry = current[i]
                if (entry.status == GeminiKeyStatus.COOLDOWN && entry.cooldownUntilMs <= now) {
                    val isUsable = try {
                        verifyKey(entry.key)
                    } catch (_: Exception) {
                        false
                    }
                    if (isUsable) {
                        current[i] = entry.copy(
                            status = GeminiKeyStatus.HEALTHY,
                            cooldownUntilMs = 0L,
                            lastError = ""
                        )
                        changed = true
                        if (recoveredTargetIdx < 0 &&
                            (activeEntry?.status != GeminiKeyStatus.HEALTHY || i < activeIdx)
                        ) {
                            recoveredTargetIdx = i
                        }
                    } else {
                        // Extend cooldown modestly if still failing probe
                        current[i] = entry.copy(cooldownUntilMs = now + DEFAULT_QUOTA_COOLDOWN_MS)
                        changed = true
                    }
                }
            }

            if (recoveredTargetIdx >= 0 && recoveredTargetIdx != activeIdx) {
                val prev = current.getOrNull(activeIdx)
                val target = current[recoveredTargetIdx].copy(
                    isActive = true,
                    status = GeminiKeyStatus.HEALTHY,
                    cooldownUntilMs = 0L,
                    lastUsedMs = now
                )
                for (i in current.indices) {
                    current[i] = if (i == recoveredTargetIdx) target else current[i].copy(isActive = false)
                }
                persistLocked(current)
                val event = GeminiKeySwitchEvent(
                    fromKeyId = prev?.id,
                    fromLabel = prev?.label,
                    toKeyId = target.id,
                    toLabel = target.label,
                    toMaskedKey = target.maskedKey(),
                    reason = "COOLDOWN_RECOVERED",
                    isRecoveryToEarlierKey = true,
                    timestampMs = now
                )
                _switchEvents.tryEmit(event)
                return event
            }

            if (changed) {
                persistLocked(current)
            }
            return null
        }
    }

    fun earliestCooldownRemainingMs(): Long? = synchronized(lock) {
        val now = clock()
        val earliest = _entries.value
            .filter { it.status == GeminiKeyStatus.COOLDOWN && it.cooldownUntilMs > 0L }
            .minOfOrNull { it.cooldownUntilMs } ?: return@synchronized null
        (earliest - now).coerceAtLeast(0L)
    }

    fun hasAnyCooledDownKeys(): Boolean = synchronized(lock) {
        _entries.value.any { it.status == GeminiKeyStatus.COOLDOWN }
    }

    private fun refreshExpiredCooldownsLocked(now: Long = clock()) {
        var changed = false
        val updated = _entries.value.map { entry ->
            if (entry.status == GeminiKeyStatus.COOLDOWN && entry.cooldownUntilMs <= now) {
                changed = true
                entry.copy(status = GeminiKeyStatus.HEALTHY, cooldownUntilMs = 0L, lastError = "")
            } else entry
        }
        if (changed) {
            persistLocked(updated)
        }
    }

    private fun ensureSingleActive(list: List<GeminiApiKeyEntry>): List<GeminiApiKeyEntry> {
        if (list.isEmpty()) return emptyList()
        val firstActive = list.indexOfFirst { it.isActive }.takeIf { it >= 0 } ?: 0
        return list.mapIndexed { idx, item -> item.copy(isActive = idx == firstActive) }
    }

    private fun persistLocked(list: List<GeminiApiKeyEntry>) {
        _entries.value = list
        storage.saveRawJson(serializeJson(list))
        val activeKey = list.firstOrNull { it.isActive }?.key?.trim().orEmpty()
        if (activeKey.isNotEmpty() || list.isEmpty()) {
            storage.setLegacyActiveKey(activeKey)
        }
    }

    private fun serializeJson(list: List<GeminiApiKeyEntry>): String = gson.toJson(list)

    private fun parseJson(raw: String?): List<GeminiApiKeyEntry> {
        if (raw.isNullOrBlank()) return emptyList()
        return try {
            val type = object : TypeToken<List<GeminiApiKeyEntry>>() {}.type
            val parsed: List<GeminiApiKeyEntry> = gson.fromJson(raw, type) ?: emptyList()
            parsed.filter { it.key.isNotBlank() }
        } catch (_: Exception) {
            emptyList()
        }
    }
}

object GeminiApiKeyManager {
    @Volatile
    private var poolInstance: GeminiApiKeyPool? = null
    private val GEMINI_KEY_REGEX = Regex("AIza[0-9A-Za-z_-]{20,}")

    /**
     * Parses either a single Gemini API key or a batch of pasted keys separated by
     * newlines, spaces, commas, or semicolons.
     */
    fun extractApiKeys(rawInput: String): List<String> {
        val trimmed = rawInput.trim()
        if (trimmed.isBlank()) return emptyList()
        val regexMatches = GEMINI_KEY_REGEX.findAll(trimmed).map { it.value.trim() }.distinct().toList()
        if (regexMatches.isNotEmpty()) return regexMatches
        return trimmed.split(Regex("[\\s,;]+"))
            .map { it.trim() }
            .filter { it.length >= 16 }
            .distinct()
            .ifEmpty { listOf(trimmed) }
    }

    fun initialize(preferences: AppPreferences) {
        if (poolInstance == null) {
            synchronized(this) {
                if (poolInstance == null) {
                    poolInstance = GeminiApiKeyPool(AppPreferencesKeyStorage(preferences))
                }
            }
        }
    }

    fun getPool(preferences: AppPreferences): GeminiApiKeyPool {
        initialize(preferences)
        return poolInstance!!
    }

    private class AppPreferencesKeyStorage(private val preferences: AppPreferences) : KeyPoolStorage {
        override fun loadRawJson(): String? = preferences.rawApiKeyPoolJson
        override fun saveRawJson(json: String) {
            preferences.rawApiKeyPoolJson = json
        }
        override fun getLegacyActiveKey(): String = preferences.rawLegacyApiKey
        override fun setLegacyActiveKey(key: String) {
            preferences.rawLegacyApiKey = key
        }
    }
}
