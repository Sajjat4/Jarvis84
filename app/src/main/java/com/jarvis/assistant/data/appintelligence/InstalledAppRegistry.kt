package com.jarvis.assistant.data.appintelligence

import com.jarvis.assistant.automation.intelligence.AppAliasResolver
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap

interface AppRegistryPersistence {
    suspend fun loadAll(): List<InstalledAppRecord>
    suspend fun upsert(record: InstalledAppRecord)
    suspend fun upsertAll(records: List<InstalledAppRecord>)
    suspend fun markUninstalled(packageName: String, updatedMs: Long)
}

class RoomAppRegistryPersistence(private val dao: InstalledAppDao) : AppRegistryPersistence {
    override suspend fun loadAll(): List<InstalledAppRecord> = dao.getAllInstalled().map { it.toRecord() }
    override suspend fun upsert(record: InstalledAppRecord) = dao.upsert(InstalledAppEntity.fromRecord(record))
    override suspend fun upsertAll(records: List<InstalledAppRecord>) = dao.upsertAll(records.map { InstalledAppEntity.fromRecord(it) })
    override suspend fun markUninstalled(packageName: String, updatedMs: Long) = dao.markUninstalled(packageName, updatedMs)
}

/**
 * High-speed hybrid in-memory + Room installed application registry.
 * Warmed on app startup and kept synchronized incrementally via PackageChangeReceiver & LauncherApps.Callback.
 */
class InstalledAppRegistry(
    private val persistence: AppRegistryPersistence? = null,
    private val discoveryManager: AppDiscoveryManager? = null
) {
    private val cache = ConcurrentHashMap<String, InstalledAppRecord>()
    private val _appsFlow = MutableStateFlow<List<InstalledAppRecord>>(emptyList())
    val appsFlow: StateFlow<List<InstalledAppRecord>> = _appsFlow.asStateFlow()

    @Volatile
    private var initialized = false

    suspend fun warmUp() {
        val persisted = try {
            persistence?.loadAll().orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
        if (persisted.isNotEmpty() && cache.isEmpty()) {
            persisted.filter { it.isInstalled }.forEach { cache[it.packageName] = it }
            publishSnapshot()
        }

        val discovered = try {
            discoveryManager?.discoverAllLaunchableApps().orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
        if (discovered.isNotEmpty()) {
            syncFullInventory(discovered)
        } else {
            initialized = true
        }
    }

    suspend fun refreshIndex(): List<InstalledAppRecord> {
        val discovered = try {
            discoveryManager?.discoverAllLaunchableApps().orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
        if (discovered.isNotEmpty()) {
            syncFullInventory(discovered)
        } else {
            publishSnapshot()
        }
        return getInstalledApps()
    }

    suspend fun syncFullInventory(discovered: List<InstalledAppRecord>) {
        val now = System.currentTimeMillis()
        val activePackages = discovered.map { it.packageName }.toSet()

        // Mark removed packages as uninstalled
        val removed = cache.keys.filter { it !in activePackages }
        for (pkg in removed) {
            cache.remove(pkg)
            try {
                persistence?.markUninstalled(pkg, now)
            } catch (_: Exception) {}
        }

        val toPersist = mutableListOf<InstalledAppRecord>()
        for (item in discovered) {
            val normalizedItem = ensureNormalized(item)
            cache[normalizedItem.packageName] = normalizedItem
            toPersist.add(normalizedItem)
        }
        if (toPersist.isNotEmpty()) {
            try {
                persistence?.upsertAll(toPersist)
            } catch (_: Exception) {}
        }
        initialized = true
        publishSnapshot()
    }

    suspend fun onPackageInstalledOrUpdated(packageName: String): InstalledAppRecord? {
        val record = discoveryManager?.discoverPackage(packageName) ?: return null
        saveOrUpdate(record)
        return record
    }

    suspend fun saveOrUpdate(record: InstalledAppRecord) {
        val normalized = ensureNormalized(record)
        if (normalized.isInstalled) {
            cache[normalized.packageName] = normalized
        } else {
            cache.remove(normalized.packageName)
        }
        try {
            persistence?.upsert(normalized)
        } catch (_: Exception) {}
        publishSnapshot()
    }

    suspend fun onPackageRemoved(packageName: String) {
        val now = System.currentTimeMillis()
        cache.remove(packageName)
        try {
            persistence?.markUninstalled(packageName, now)
        } catch (_: Exception) {}
        publishSnapshot()
    }

    suspend fun onPackageEnabledStateChanged(packageName: String, enabled: Boolean) {
        val existing = cache[packageName]
        if (existing != null) {
            saveOrUpdate(
                existing.copy(
                    isEnabled = enabled,
                    isLaunchable = if (enabled) true else false,
                    lastUpdatedMs = System.currentTimeMillis()
                )
            )
        } else {
            onPackageInstalledOrUpdated(packageName)
        }
    }

    fun getInstalledApps(): List<InstalledAppRecord> {
        return cache.values.filter { it.isInstalled }.sortedBy { it.appName.lowercase() }
    }

    fun getEnabledApps(): List<InstalledAppRecord> {
        return cache.values.filter { it.isInstalled && it.isEnabled }.sortedBy { it.appName.lowercase() }
    }

    fun getDisabledApps(): List<InstalledAppRecord> {
        return cache.values.filter { it.isInstalled && !it.isEnabled }.sortedBy { it.appName.lowercase() }
    }

    fun getLaunchableApps(): List<InstalledAppRecord> {
        return cache.values.filter { it.isInstalled && it.isEnabled && it.isLaunchable }.sortedBy { it.appName.lowercase() }
    }

    fun findByPackage(packageName: String): InstalledAppRecord? = cache[packageName]?.takeIf { it.isInstalled }

    fun invalidateCache() {
        cache.clear()
        initialized = false
        publishSnapshot()
    }

    fun isInitialized(): Boolean = initialized

    private fun ensureNormalized(record: InstalledAppRecord): InstalledAppRecord {
        val normName = record.normalizedName.ifBlank { AppAliasResolver.normalizeToken(record.appName) }
        val aliases = if (record.aliases.isNotEmpty()) {
            record.aliases
        } else {
            AppAliasResolver.buildAliasesForApp(record.appName, record.packageName)
        }
        return record.copy(normalizedName = normName, aliases = aliases.distinct())
    }

    private fun publishSnapshot() {
        _appsFlow.value = getInstalledApps()
    }
}
