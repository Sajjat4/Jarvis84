package com.jarvis.assistant.data.memory

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface TaskProjectDao {

    @Query("SELECT * FROM task_projects ORDER BY timestamp DESC")
    fun getAllProjectsFlow(): Flow<List<TaskProjectEntity>>

    @Query("SELECT * FROM task_projects ORDER BY timestamp DESC")
    suspend fun getAllProjects(): List<TaskProjectEntity>

    @Query("SELECT * FROM task_projects WHERE title LIKE '%' || :query || '%' OR projectType LIKE '%' || :query || '%' ORDER BY timestamp DESC")
    suspend fun searchProjects(query: String): List<TaskProjectEntity>

    @Query("SELECT * FROM task_projects WHERE projectType = :type ORDER BY timestamp DESC")
    suspend fun getProjectsByType(type: String): List<TaskProjectEntity>

    @Query("SELECT * FROM task_projects WHERE id = :id LIMIT 1")
    suspend fun getProjectById(id: Long): TaskProjectEntity?

    @Query("SELECT * FROM task_projects WHERE status = 'IN_PROGRESS' ORDER BY timestamp DESC LIMIT 1")
    suspend fun getLatestActiveProject(): TaskProjectEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertProject(project: TaskProjectEntity): Long

    @Update
    suspend fun updateProject(project: TaskProjectEntity)

    @Delete
    suspend fun deleteProject(project: TaskProjectEntity)

    @Query("DELETE FROM task_projects WHERE id = :id")
    suspend fun deleteProjectById(id: Long)
}
