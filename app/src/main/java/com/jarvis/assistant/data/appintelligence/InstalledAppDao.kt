package com.jarvis.assistant.data.appintelligence

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface InstalledAppDao {

    @Query("SELECT * FROM installed_apps WHERE isInstalled = 1 ORDER BY appName ASC")
    suspend fun getAllInstalled(): List<InstalledAppEntity>

    @Query("SELECT * FROM installed_apps WHERE isInstalled = 1 AND isEnabled = 1 ORDER BY appName ASC")
    suspend fun getAllEnabledInstalled(): List<InstalledAppEntity>

    @Query("SELECT * FROM installed_apps ORDER BY appName ASC")
    suspend fun getAll(): List<InstalledAppEntity>

    @Query("SELECT * FROM installed_apps WHERE isInstalled = 1 ORDER BY appName ASC")
    fun observeAllInstalled(): Flow<List<InstalledAppEntity>>

    @Query("SELECT * FROM installed_apps WHERE packageName = :packageName LIMIT 1")
    suspend fun getByPackageName(packageName: String): InstalledAppEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(apps: List<InstalledAppEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(app: InstalledAppEntity)

    @Query("UPDATE installed_apps SET isInstalled = 0, lastUpdatedMs = :updatedMs WHERE packageName = :packageName")
    suspend fun markUninstalled(packageName: String, updatedMs: Long)

    @Query("DELETE FROM installed_apps WHERE packageName = :packageName")
    suspend fun deleteByPackageName(packageName: String)

    @Query("DELETE FROM installed_apps")
    suspend fun deleteAll()
}
