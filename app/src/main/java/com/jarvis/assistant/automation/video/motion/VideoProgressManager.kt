package com.jarvis.assistant.automation.video.motion

import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Point 15: Real-Time Progress Narration in Bengali.
 * Broadcasts human-friendly Bengali status narration updates at each stage
 * to keep user informed in real time via UI and voice.
 */
class VideoProgressManager(private val context: Context) {

    companion object {
        private const val TAG = "VideoProgressManager"

        @Volatile
        private var instance: VideoProgressManager? = null

        fun getInstance(context: Context): VideoProgressManager {
            return instance ?: synchronized(this) {
                instance ?: VideoProgressManager(context.applicationContext).also { instance = it }
            }
        }
    }

    data class ProgressState(
        val projectId: String = "",
        val stage: PipelineStage = PipelineStage.INIT,
        val percentage: Int = 0,
        val messageBn: String = "অটোনোমাস ভিডিও ইঞ্জিন প্রস্তুত হচ্ছে...",
        val isCompleted: Boolean = false,
        val isFailed: Boolean = false,
        val isPaused: Boolean = false,
        val outputFilePath: String? = null
    )

    private val _progressFlow = MutableStateFlow(ProgressState())
    val progressFlow: StateFlow<ProgressState> = _progressFlow.asStateFlow()

    fun updateProgress(
        projectId: String,
        stage: PipelineStage,
        percentage: Int,
        customMessageBn: String? = null,
        isCompleted: Boolean = false,
        isFailed: Boolean = false,
        isPaused: Boolean = false,
        outputFilePath: String? = null
    ) {
        val message = customMessageBn ?: stage.titleBn
        Log.i(TAG, "[$projectId] [${percentage}%] ($stage) : $message")

        _progressFlow.value = ProgressState(
            projectId = projectId,
            stage = stage,
            percentage = percentage.coerceIn(0, 100),
            messageBn = message,
            isCompleted = isCompleted,
            isFailed = isFailed,
            isPaused = isPaused,
            outputFilePath = outputFilePath
        )
    }

    fun reset() {
        _progressFlow.value = ProgressState()
    }
}
