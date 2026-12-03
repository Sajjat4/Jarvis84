package com.jarvis.assistant.data.appintelligence

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "installed_apps")
data class InstalledAppEntity(
    @PrimaryKey
    val packageName: String,
    val appName: String,
    val normalizedName: String,
    val normalizedAliases: String,
    val launchActivity: String?,
    val category: String,
    val versionName: String,
    val isInstalled: Boolean,
    val isLaunchable: Boolean,
    val lastUpdatedMs: Long,
    val isSystemApp: Boolean = false,
    val isEnabled: Boolean = true
) {
    fun toRecord(): InstalledAppRecord = InstalledAppRecord(
        packageName = packageName,
        appName = appName,
        normalizedName = normalizedName,
        aliases = if (normalizedAliases.isBlank()) emptyList()
        else normalizedAliases.split('|').filter { it.isNotBlank() },
        launchActivity = launchActivity,
        category = category,
        versionName = versionName,
        isInstalled = isInstalled,
        isLaunchable = isLaunchable,
        lastUpdatedMs = lastUpdatedMs,
        isSystemApp = isSystemApp,
        isEnabled = isEnabled
    )

    companion object {
        fun fromRecord(record: InstalledAppRecord): InstalledAppEntity = InstalledAppEntity(
            packageName = record.packageName,
            appName = record.appName,
            normalizedName = record.normalizedName,
            normalizedAliases = record.aliases.distinct().joinToString("|"),
            launchActivity = record.launchActivity,
            category = record.category,
            versionName = record.versionName,
            isInstalled = record.isInstalled,
            isLaunchable = record.isLaunchable,
            lastUpdatedMs = record.lastUpdatedMs,
            isSystemApp = record.isSystemApp,
            isEnabled = record.isEnabled
        )
    }
}

data class InstalledAppRecord(
    val packageName: String,
    val appName: String,
    val normalizedName: String,
    val aliases: List<String> = emptyList(),
    val launchActivity: String? = null,
    val category: String = "other",
    val versionName: String = "",
    val isInstalled: Boolean = true,
    val isLaunchable: Boolean = true,
    val lastUpdatedMs: Long = System.currentTimeMillis(),
    val isSystemApp: Boolean = false,
    val isEnabled: Boolean = true
)
