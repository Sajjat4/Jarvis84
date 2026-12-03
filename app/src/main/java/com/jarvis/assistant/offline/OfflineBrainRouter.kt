package com.jarvis.assistant.offline

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.automation.network.NetworkRecoveryManager
import com.jarvis.assistant.automation.network.NetworkStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentLinkedQueue

data class PendingNetworkPrompt(
    val promptText: String,
    val capturedAtMs: Long = System.currentTimeMillis(),
    val screenShareWasActive: Boolean = false
)

/**
 * Coordinates seamless switching between Cloud Gemini Live and the local Offline AI Brain
 * (Gemma/Qwen + Whisper PCM STT + Neural TTS) according to 3-state routing mode and real network state.
 * Also queues unanswered prompts spoken during momentary network drops for automatic replay on reconnect.
 */
object OfflineBrainRouter {

    private val _brainStatus = MutableStateFlow(
        ActiveBrainStatus(
            routingMode = AiRoutingMode.AUTO,
            effectiveOfflineActive = false,
            isNetworkAvailable = true,
            hasCloudApiKey = false,
            hasInstalledLlm = false,
            activeLlmTitle = "",
            activeLlmSupportsVision = false,
            hasInstalledStt = false,
            hasInstalledBengaliTts = false,
            hasInstalledEnglishTts = false,
            statusBadgeText = "ONLINE",
            statusDetailBn = "জেমিনি ক্লাউড প্রস্তুত"
        )
    )
    val brainStatus: StateFlow<ActiveBrainStatus> = _brainStatus.asStateFlow()

    private val pendingPrompts = ConcurrentLinkedQueue<PendingNetworkPrompt>()

    fun isNetworkOnline(context: Context): Boolean {
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (cm == null) {
            val status = NetworkRecoveryManager.networkStatus.value
            return status == NetworkStatus.ONLINE || status == NetworkStatus.RESTORED || status == NetworkStatus.RECONNECTING
        }
        val active = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(active) ?: return false
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return false
        if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)) return false
        val isWifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        val isCellular = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
        if (!isWifi && isCellular && !NetworkRecoveryManager.currentPolicy().mobileDataAllowed) {
            return false
        }
        val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        val status = NetworkRecoveryManager.networkStatus.value
        if (status == NetworkStatus.OFFLINE) {
            NetworkRecoveryManager.triggerManualResumeCheck()
            return validated
        }
        return validated ||
            NetworkRecoveryManager.latestAssessment.value.hasGeneralInternet ||
            status == NetworkStatus.ONLINE ||
            status == NetworkStatus.RESTORED ||
            status == NetworkStatus.RECONNECTING
    }

    fun getRoutingMode(context: Context): AiRoutingMode {
        val prefs = (context.applicationContext as? JarvisApp)?.preferences
        return AiRoutingMode.fromKey(prefs?.aiRoutingMode)
    }

    fun setRoutingMode(context: Context, mode: AiRoutingMode): ActiveBrainStatus {
        val appContext = context.applicationContext
        val prefs = (appContext as? JarvisApp)?.preferences
        prefs?.aiRoutingMode = mode.storageKey
        return refreshStatus(appContext)
    }

    fun refreshStatus(context: Context): ActiveBrainStatus {
        val appContext = context.applicationContext
        val prefs = (appContext as? JarvisApp)?.preferences
        val mode = AiRoutingMode.fromKey(prefs?.aiRoutingMode)
        val networkOk = isNetworkOnline(appContext)
        val assessment = NetworkRecoveryManager.latestAssessment.value
        val hasApiKey = if (prefs != null) {
            val pool = com.jarvis.assistant.data.preferences.GeminiApiKeyManager.getPool(prefs)
            pool.getActiveKey().isNotBlank() ||
                pool.getKeys().any {
                    it.key.isNotBlank() &&
                        it.status != com.jarvis.assistant.data.preferences.GeminiKeyStatus.INVALID
                } ||
                prefs.apiKey.isNotBlank()
        } else {
            false
        }
        val activeLlm = OfflineModelRepository.getActiveLlmAsset(appContext)
        val activeStt = OfflineModelRepository.getActiveSttAsset(appContext)
        val bnTts = OfflineModelRepository.getActiveTtsAsset(appContext, "bn")
        val enTts = OfflineModelRepository.getActiveTtsAsset(appContext, "en")

        val hasLlm = activeLlm != null
        val cloudUsable = networkOk && hasApiKey
        val shouldUseOffline = when (mode) {
            AiRoutingMode.FORCE_OFFLINE -> true
            AiRoutingMode.FORCE_ONLINE -> false
            AiRoutingMode.AUTO -> !cloudUsable && hasLlm
        }

        val badge = when {
            shouldUseOffline && activeLlm != null -> "OFFLINE • ${activeLlm.family.uppercase()}"
            shouldUseOffline -> "OFFLINE"
            assessment.isCaptivePortal -> "WIFI SIGN-IN"
            !networkOk -> "RECONNECTING"
            else -> "ONLINE"
        }

        val detailBn = when {
            shouldUseOffline && activeLlm != null ->
                "অফলাইন ব্রেন সক্রিয় (${activeLlm.title}) • নেট ছাড়াই উত্তর ও টুল চলবে"
            shouldUseOffline ->
                "অফলাইন মোড চালু • Offline AI Hub থেকে একটি Gemma বা Qwen মডেল নামান"
            assessment.isCaptivePortal ->
                "Wi-Fi নেটওয়ার্কে লগইন/সাইন-ইন প্রয়োজন"
            !networkOk && hasLlm ->
                "নেটওয়ার্ক নেই — স্বয়ংক্রিয়ভাবে অফলাইন মডেলে সুইচ হবে"
            !networkOk ->
                "ইন্টারনেট সংযোগ বিচ্ছিন্ন • অফলাইন মডেল ইনস্টল থাকলে নেট ছাড়াই চলবে"
            assessment.failureKind == com.jarvis.assistant.automation.network.NetworkFailureKind.API_ENDPOINT_UNREACHABLE ->
                "ইন্টারনেট চালু আছে, তবে জেমিনি সার্ভার ধীর — ব্যাকগ্রাউন্ডে রিট্রাই চলছে"
            !hasApiKey && hasLlm ->
                "জেমিনি API কী নেই — অফলাইন মডেল দিয়ে চলছে"
            else ->
                "জেমিনি ক্লাউড অনলাইন • প্রয়োজনে অটো অফলাইন ফলব্যাক প্রস্তুত"
        }

        val next = ActiveBrainStatus(
            routingMode = mode,
            effectiveOfflineActive = shouldUseOffline,
            isNetworkAvailable = networkOk,
            hasCloudApiKey = hasApiKey,
            hasInstalledLlm = hasLlm,
            activeLlmTitle = activeLlm?.title.orEmpty(),
            activeLlmSupportsVision = activeLlm?.supportsVision == true,
            hasInstalledStt = activeStt != null,
            hasInstalledBengaliTts = bnTts != null,
            hasInstalledEnglishTts = enTts != null,
            statusBadgeText = badge,
            statusDetailBn = detailBn
        )
        _brainStatus.value = next
        return next
    }

    fun shouldRouteToOffline(context: Context): Boolean {
        return refreshStatus(context).effectiveOfflineActive
    }

    fun shouldUseZeroBeepOfflinePcmStt(context: Context): Boolean {
        val status = refreshStatus(context)
        return status.hasInstalledStt && (status.effectiveOfflineActive || !status.isNetworkAvailable)
    }

    fun enqueueUnansweredPrompt(promptText: String, screenShareWasActive: Boolean = false) {
        val clean = promptText.trim()
        if (clean.length < 2) return
        // Avoid duplicates back-to-back
        val last = pendingPrompts.lastOrNull()
        if (last != null && last.promptText.equals(clean, ignoreCase = true) &&
            System.currentTimeMillis() - last.capturedAtMs < 15_000L
        ) {
            return
        }
        while (pendingPrompts.size >= 5) {
            pendingPrompts.poll()
        }
        pendingPrompts.offer(PendingNetworkPrompt(clean, System.currentTimeMillis(), screenShareWasActive))
    }

    fun drainFreshPendingPrompts(maxAgeMs: Long = 120_000L): List<PendingNetworkPrompt> {
        val now = System.currentTimeMillis()
        val out = mutableListOf<PendingNetworkPrompt>()
        while (true) {
            val item = pendingPrompts.poll() ?: break
            if (now - item.capturedAtMs <= maxAgeMs) {
                out.add(item)
            }
        }
        return out
    }

    fun clearPendingPrompts() {
        pendingPrompts.clear()
    }
}
