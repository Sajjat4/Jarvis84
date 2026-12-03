package com.jarvis.assistant.data.memory

import androidx.room.Entity
import androidx.room.PrimaryKey
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Entity(tableName = "learned_instructions")
data class LearnedInstructionEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    val routineName: String,
    val targetApp: String? = null,
    val stepsJson: String = "",
    val successCount: Int = 1,
    val timestamp: Long = System.currentTimeMillis()
) {
    val formattedDate: String
        get() {
            val sdf = SimpleDateFormat("MMM dd, yyyy • HH:mm", Locale.getDefault())
            return sdf.format(Date(timestamp))
        }
}
