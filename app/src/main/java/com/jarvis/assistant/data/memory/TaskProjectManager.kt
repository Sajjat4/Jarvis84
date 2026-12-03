package com.jarvis.assistant.data.memory

import android.content.Context
import android.util.Log
import com.jarvis.assistant.util.ActivityLauncherHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Point 7: Task History and Project Memory System.
 * Persists user editing projects, automation flows, and incomplete tasks.
 * Enables seamless recall and resumption ("open my previous video project").
 */
class TaskProjectManager(private val context: Context) {

    private val db = MemoryDatabase.getInstance(context)
    private val dao = db.taskProjectDao()

    companion object {
        private const val TAG = "TaskProjectManager"

        @Volatile
        private var instance: TaskProjectManager? = null

        fun getInstance(context: Context): TaskProjectManager {
            return instance ?: synchronized(this) {
                instance ?: TaskProjectManager(context.applicationContext).also { instance = it }
            }
        }
    }

    suspend fun saveProject(
        title: String,
        type: String, // VIDEO, CANVAS, AUTOMATION
        appPackage: String? = null,
        serializedState: String = "",
        previewUri: String? = null
    ): TaskProjectEntity = withContext(Dispatchers.IO) {
        val existing = dao.searchProjects(title).firstOrNull()
        val entity = if (existing != null) {
            existing.copy(
                projectType = type,
                appPackage = appPackage ?: existing.appPackage,
                serializedState = serializedState.ifBlank { existing.serializedState },
                previewUri = previewUri ?: existing.previewUri,
                status = "IN_PROGRESS",
                timestamp = System.currentTimeMillis()
            ).also { dao.updateProject(it) }
        } else {
            val newProj = TaskProjectEntity(
                title = title,
                projectType = type,
                appPackage = appPackage,
                serializedState = serializedState,
                previewUri = previewUri,
                status = "IN_PROGRESS",
                timestamp = System.currentTimeMillis()
            )
            val id = dao.insertProject(newProj)
            newProj.copy(id = id)
        }
        Log.i(TAG, "Saved project '${entity.title}' ($type) with ID ${entity.id}")
        entity
    }

    sealed class ResumeResult {
        data class Success(val project: TaskProjectEntity, val message: String) : ResumeResult()
        data class NotFound(val message: String) : ResumeResult()
        data class Error(val message: String) : ResumeResult()
    }

    suspend fun resumeProject(query: String? = null): ResumeResult = withContext(Dispatchers.IO) {
        val project = if (!query.isNullOrBlank()) {
            dao.searchProjects(query).firstOrNull()
        } else {
            dao.getLatestActiveProject() ?: dao.getAllProjects().firstOrNull()
        }

        if (project == null) {
            return@withContext ResumeResult.NotFound("No saved project matching '$query' was found in project memory.")
        }

        // Try launching target app if recorded
        var appOpened = false
        val pkg = project.appPackage
        if (!pkg.isNullOrBlank()) {
            val intent = context.packageManager.getLaunchIntentForPackage(pkg)
            if (intent != null) {
                appOpened = ActivityLauncherHelper.startActivitySafely(context, intent)
            }
        }

        val appStatus = if (appOpened) "Opened ${project.appPackage}." else "Target editor ready."
        val summary = "Resuming '${project.title}' (${project.projectType}). $appStatus Last updated: ${project.formattedDate}."
        ResumeResult.Success(project, summary)
    }

    suspend fun listRecentProjects(): List<TaskProjectEntity> = withContext(Dispatchers.IO) {
        dao.getAllProjects()
    }

    suspend fun markCompleted(projectId: Long) = withContext(Dispatchers.IO) {
        val proj = dao.getProjectById(projectId)
        if (proj != null) {
            dao.updateProject(proj.copy(status = "COMPLETED", timestamp = System.currentTimeMillis()))
        }
    }
}
