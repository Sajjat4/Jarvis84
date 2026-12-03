package com.jarvis.assistant.data.memory

import androidx.room.Entity
import androidx.room.PrimaryKey
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Entity(tableName = "task_projects")
data class TaskProjectEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    val title: String,
    val projectType: String, // VIDEO, CANVAS, AUTOMATION, ROUTINE
    val appPackage: String? = null,
    val serializedState: String = "",
    val previewUri: String? = null,
    val status: String = "IN_PROGRESS", // IN_PROGRESS, AWAITING_CONFIRMATION, COMPLETED, SAVED
    val timestamp: Long = System.currentTimeMillis()
) {
    val formattedDate: String
        get() {
            val sdf = SimpleDateFormat("MMM dd, yyyy • HH:mm", Locale.getDefault())
            return sdf.format(Date(timestamp))
        }
}
