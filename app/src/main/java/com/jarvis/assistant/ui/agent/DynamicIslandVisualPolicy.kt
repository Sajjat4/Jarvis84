package com.jarvis.assistant.ui.agent

import com.jarvis.assistant.automation.network.NetworkStatus
import com.jarvis.assistant.automation.state.TaskExecutionState

/**
 * Pure Kotlin styling policy determining Dynamic Island capsule fill and rim colors
 * for active voice/task states and network outages.
 */
object DynamicIslandVisualPolicy {

    const val COLOR_OLED_BLACK: Int = 0xFF000000.toInt()
    // Soft translucent crimson-red ("হালকা লাল") for network drop / unstable connectivity
    const val COLOR_NETWORK_ERROR_SOFT_RED_BG: Int = 0xEB42141C.toInt()
    const val COLOR_NETWORK_ERROR_RIM_RED: Int = 0xFFF87171.toInt()
    const val COLOR_NETWORK_ERROR_TEXT: Int = 0xFFFCA5A5.toInt()

    const val COLOR_OFFLINE_BRAIN_BG: Int = 0xEB0B2229.toInt()
    const val COLOR_OFFLINE_BRAIN_RIM: Int = 0xFF22D3EE.toInt()
    const val COLOR_OFFLINE_BRAIN_TEXT: Int = 0xFF67E8F9.toInt()

    data class VisualStyle(
        val backgroundColor: Int,
        val borderColor: Int,
        val isNetworkError: Boolean,
        val statusHint: String?,
        val isOfflineBrain: Boolean = false
    )

    fun isNetworkErrorState(
        networkStatus: NetworkStatus,
        connectionStatus: String,
        taskState: TaskExecutionState? = null
    ): Boolean {
        if (networkStatus == NetworkStatus.OFFLINE ||
            networkStatus == NetworkStatus.UNSTABLE ||
            networkStatus == NetworkStatus.RECONNECTING
        ) {
            return true
        }
        if (taskState == TaskExecutionState.WAITING_FOR_NETWORK) {
            return true
        }
        val normalized = connectionStatus.trim().uppercase()
        return normalized.contains("OFFLINE") ||
            normalized.contains("RECONNECT") ||
            normalized.contains("CONNECTION_ERROR") ||
            normalized.contains("NO INTERNET") ||
            normalized.contains("CONNECTION FAILED")
    }

    fun resolveStyle(
        networkStatus: NetworkStatus,
        connectionStatus: String,
        taskState: TaskExecutionState?,
        defaultBorderColor: Int,
        isOfflineBrainActive: Boolean = false,
        activeOfflineModelLabel: String = ""
    ): VisualStyle {
        if (isOfflineBrainActive) {
            val hint = activeOfflineModelLabel.trim().takeIf { it.isNotEmpty() }
                ?.let { "অফলাইন • $it" }
                ?: "অফলাইন এআই"
            return VisualStyle(
                backgroundColor = COLOR_OFFLINE_BRAIN_BG,
                borderColor = COLOR_OFFLINE_BRAIN_RIM,
                isNetworkError = false,
                statusHint = hint,
                isOfflineBrain = true
            )
        }
        val networkError = isNetworkErrorState(
            networkStatus = networkStatus,
            connectionStatus = connectionStatus,
            taskState = taskState
        )
        if (networkError) {
            val hint = when {
                networkStatus == NetworkStatus.RECONNECTING ||
                    connectionStatus.contains("RECONNECT", ignoreCase = true) -> "Reconnecting…"
                networkStatus == NetworkStatus.UNSTABLE -> "Weak Net"
                else -> "Offline"
            }
            return VisualStyle(
                backgroundColor = COLOR_NETWORK_ERROR_SOFT_RED_BG,
                borderColor = COLOR_NETWORK_ERROR_RIM_RED,
                isNetworkError = true,
                statusHint = hint
            )
        }
        return VisualStyle(
            backgroundColor = COLOR_OLED_BLACK,
            borderColor = defaultBorderColor,
            isNetworkError = false,
            statusHint = null
        )
    }
}
