package com.jarvis.assistant.automation.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.util.Log
import com.jarvis.assistant.automation.state.CentralTaskStateManager
import com.jarvis.assistant.automation.state.TaskExecutionState
import com.jarvis.assistant.automation.state.VerificationOutcome
import com.jarvis.assistant.automation.voice.VoiceResponseManager
import com.jarvis.assistant.automation.voice.VoiceResponseType
import com.jarvis.assistant.data.memory.PendingTaskDao
import com.jarvis.assistant.data.memory.PendingTaskEntity
import com.jarvis.assistant.data.preferences.AppPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

enum class NetworkStatus {
    ONLINE,
    OFFLINE,
    UNSTABLE,
    RECONNECTING,
    RESTORED
}

data class NetworkRecoveryPolicy(
    val autoRetryEnabled: Boolean = true,
    val resumePendingTasksEnabled: Boolean = true,
    val retryLimit: Int = 3,
    val retryDelaySec: Int = 5,
    val wifiOnlyDownloads: Boolean = false,
    val mobileDataAllowed: Boolean = true
)

data class ResumeEligibility(
    val canAutoResume: Boolean,
    val reason: String,
    val nextDelayMs: Long = 0L
)

/**
 * Monitors OS default network callbacks + real parallel reachability probes,
 * distinguishes general internet vs captive portal vs policy vs Gemini API endpoint timeouts,
 * evicts stale pooled sockets immediately on handoff/reconnect, and auto-resumes pending tasks.
 */
object NetworkRecoveryManager {
    private const val TAG = "NetworkRecoveryManager"

    fun interface PendingTaskRunner {
        suspend fun resumeTask(entity: PendingTaskEntity): Boolean
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _networkStatus = MutableStateFlow(NetworkStatus.ONLINE)
    val networkStatus: StateFlow<NetworkStatus> = _networkStatus.asStateFlow()

    private val _isWifiConnected = MutableStateFlow(false)
    val isWifiConnected: StateFlow<Boolean> = _isWifiConnected.asStateFlow()

    private val _latestAssessment = MutableStateFlow(ConnectivityAssessment())
    val latestAssessment: StateFlow<ConnectivityAssessment> = _latestAssessment.asStateFlow()

    private val generationCounter = AtomicLong(0L)
    private val _networkGeneration = MutableStateFlow(0L)
    val networkGeneration: StateFlow<Long> = _networkGeneration.asStateFlow()

    private val poolResetCallbacks = ConcurrentHashMap<String, () -> Unit>()

    private var appContext: Context? = null
    private var connectivityManager: ConnectivityManager? = null
    private var pendingTaskDao: PendingTaskDao? = null
    private var preferences: AppPreferences? = null
    private var taskRunner: PendingTaskRunner? = null
    private var callbackRegistered = false
    private var probeJob: Job? = null
    private var followUpProbeJob: Job? = null
    private var geminiEndpointCheckJob: Job? = null
    private var resumeJob: Job? = null

    @Volatile
    private var currentDefaultNetworkHandle: Long = -1L

    @Volatile
    private var lastCapabilitySignature: String = ""

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val handle = safeNetworkHandle(network)
            val networkChanged = handle != currentDefaultNetworkHandle
            currentDefaultNetworkHandle = handle
            lastCapabilitySignature = ""
            if (networkChanged) {
                bumpGenerationAndEvictPools(reason = "default_network_available:$handle")
            }
            scheduleConnectivityEvaluation(isTransitionHint = true, forceEvaluate = true)
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            val handle = safeNetworkHandle(network)
            val sig = buildCapabilitySignature(handle, networkCapabilities)
            if (sig == lastCapabilitySignature &&
                _networkStatus.value == NetworkStatus.ONLINE &&
                _latestAssessment.value.failureKind == NetworkFailureKind.NONE
            ) {
                return
            }
            val hadHandleMismatch = handle != currentDefaultNetworkHandle
            currentDefaultNetworkHandle = handle
            lastCapabilitySignature = sig
            if (hadHandleMismatch) {
                bumpGenerationAndEvictPools(reason = "default_network_switched:$handle")
            }
            scheduleConnectivityEvaluation(
                isTransitionHint = hadHandleMismatch || _networkStatus.value != NetworkStatus.ONLINE,
                forceEvaluate = hadHandleMismatch
            )
        }

        override fun onLost(network: Network) {
            val lostHandle = safeNetworkHandle(network)
            val cm = connectivityManager
            val activeNet = cm?.activeNetwork
            val activeHandle = activeNet?.let { safeNetworkHandle(it) } ?: -1L

            // Only react if the lost network was our tracked default network or no active network remains.
            if (activeNet != null && activeHandle != -1L && activeHandle != lostHandle) {
                currentDefaultNetworkHandle = activeHandle
                lastCapabilitySignature = ""
                bumpGenerationAndEvictPools(reason = "fallback_network_active:$activeHandle")
                scheduleConnectivityEvaluation(isTransitionHint = true, forceEvaluate = true)
                return
            }

            val caps = activeNet?.let { cm.getNetworkCapabilities(it) }
            val hasInternet = caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            if (!hasInternet) {
                currentDefaultNetworkHandle = -1L
                lastCapabilitySignature = ""
                evictAllRegisteredPools()
                _networkStatus.value = NetworkStatus.OFFLINE
                _latestAssessment.value = NetworkDiagnosticsClassifier.evaluateAssessment(
                    hasDeviceTransport = false,
                    isValidatedByOs = false,
                    isCaptivePortal = false,
                    isWifi = false,
                    isCellular = false,
                    mobileDataAllowed = currentPolicy().mobileDataAllowed,
                    generalInternetReachable = false,
                    geminiEndpointReachable = false,
                    previousStatus = _networkStatus.value,
                    networkGeneration = _networkGeneration.value
                )
            }
            scheduleConnectivityEvaluation(isTransitionHint = false, forceEvaluate = true)
        }

        override fun onUnavailable() {
            currentDefaultNetworkHandle = -1L
            lastCapabilitySignature = ""
            evictAllRegisteredPools()
            _networkStatus.value = NetworkStatus.OFFLINE
            _latestAssessment.value = NetworkDiagnosticsClassifier.evaluateAssessment(
                hasDeviceTransport = false,
                isValidatedByOs = false,
                isCaptivePortal = false,
                isWifi = false,
                isCellular = false,
                mobileDataAllowed = currentPolicy().mobileDataAllowed,
                generalInternetReachable = false,
                geminiEndpointReachable = false,
                previousStatus = _networkStatus.value,
                networkGeneration = _networkGeneration.value
            )
            scope.launch { pauseActiveNetworkTaskForOffline() }
        }
    }

    fun initialize(
        context: Context,
        dao: PendingTaskDao,
        prefs: AppPreferences
    ) {
        appContext = context.applicationContext
        pendingTaskDao = dao
        preferences = prefs
        connectivityManager = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (!callbackRegistered && connectivityManager != null) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    connectivityManager?.registerDefaultNetworkCallback(networkCallback)
                } else {
                    val request = android.net.NetworkRequest.Builder()
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        .build()
                    connectivityManager?.registerNetworkCallback(request, networkCallback)
                }
                callbackRegistered = true
            } catch (e: Exception) {
                Log.w(TAG, "Failed to register DefaultNetworkCallback: ${e.message}")
            }
        }
        scheduleConnectivityEvaluation(isTransitionHint = false, forceEvaluate = true)
    }

    fun attachTaskRunner(runner: PendingTaskRunner?) {
        taskRunner = runner
    }

    fun registerConnectionPoolReset(id: String, reset: () -> Unit) {
        if (id.isBlank()) return
        poolResetCallbacks[id] = reset
    }

    fun evictAllRegisteredPools() {
        poolResetCallbacks.forEach { (id, callback) ->
            runCatching { callback() }.onFailure {
                Log.w(TAG, "Pool reset failed for $id: ${it.message}")
            }
        }
    }

    fun currentPolicy(): NetworkRecoveryPolicy {
        val prefs = preferences
        return if (prefs == null) {
            NetworkRecoveryPolicy()
        } else {
            NetworkRecoveryPolicy(
                autoRetryEnabled = prefs.isAutoRetryEnabled,
                resumePendingTasksEnabled = prefs.isResumePendingTasksEnabled,
                retryLimit = prefs.retryLimit,
                retryDelaySec = prefs.retryDelaySec,
                wifiOnlyDownloads = prefs.isWifiOnlyDownloadsEnabled,
                mobileDataAllowed = prefs.isMobileDataAllowed
            )
        }
    }

    fun hasAnyUsableTransportNow(context: Context? = appContext): Boolean {
        val cm = (context?.applicationContext?.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager)
            ?: connectivityManager
            ?: return _networkStatus.value != NetworkStatus.OFFLINE
        val active = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(active) ?: return false
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return false
        if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)) return false
        val isWifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        val isCellular = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
        if (!isWifi && isCellular && !currentPolicy().mobileDataAllowed) return false
        return true
    }

    fun isNetworkCurrentlyPermitted(): Boolean {
        val cm = connectivityManager
        val policy = currentPolicy()
        if (cm != null) {
            val active = cm.activeNetwork
            val caps = active?.let { cm.getNetworkCapabilities(it) }
            val hasTransport = caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            if (!hasTransport) {
                return false
            }
            if (caps!!.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)) {
                return false
            }
            val isWifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
            val isCellular = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
            _isWifiConnected.value = isWifi
            if (!isWifi && isCellular && !policy.mobileDataAllowed) {
                return false
            }
            // If OS confirms live internet transport while cached status was stale OFFLINE, kick recovery right away.
            if (_networkStatus.value == NetworkStatus.OFFLINE) {
                scheduleConnectivityEvaluation(isTransitionHint = true, forceEvaluate = true)
            }
            return true
        }

        // Unit-test / no-ConnectivityManager fallback
        val status = _networkStatus.value
        if (status == NetworkStatus.OFFLINE) return false
        val assessment = _latestAssessment.value
        if (assessment.isCaptivePortal || assessment.failureKind == NetworkFailureKind.MOBILE_DATA_RESTRICTED) {
            return false
        }
        val wifi = _isWifiConnected.value
        if (!wifi && !policy.mobileDataAllowed) return false
        return status == NetworkStatus.ONLINE ||
            status == NetworkStatus.RESTORED ||
            status == NetworkStatus.RECONNECTING ||
            status == NetworkStatus.UNSTABLE
    }

    fun computeBackoffDelayMs(baseDelaySec: Int, retryCount: Int): Long {
        val baseMs = baseDelaySec.coerceIn(2, 60) * 1000L
        val shift = retryCount.coerceIn(0, 5)
        return (baseMs * (1L shl shift)).coerceAtMost(120_000L)
    }

    fun evaluateResumeEligibility(
        task: PendingTaskEntity,
        policy: NetworkRecoveryPolicy,
        isWifi: Boolean,
        isCellularAllowedNow: Boolean
    ): ResumeEligibility {
        if (!policy.resumePendingTasksEnabled || !policy.autoRetryEnabled) {
            return ResumeEligibility(false, "auto_resume_disabled")
        }
        if (task.isIrreversible) {
            return ResumeEligibility(false, "irreversible_action_requires_user_confirmation")
        }
        if (task.retryCount >= policy.retryLimit) {
            return ResumeEligibility(false, "retry_limit_exceeded")
        }
        if ((task.requiresWifi || policy.wifiOnlyDownloads) && !isWifi) {
            return ResumeEligibility(false, "waiting_for_wifi")
        }
        if (!isWifi && !isCellularAllowedNow) {
            return ResumeEligibility(false, "mobile_data_not_permitted")
        }
        return ResumeEligibility(
            canAutoResume = true,
            reason = "eligible",
            nextDelayMs = computeBackoffDelayMs(policy.retryDelaySec, task.retryCount)
        )
    }

    suspend fun queuePendingTask(
        taskId: String,
        command: String,
        intent: String,
        parametersJson: String = "{}",
        lastError: String = "Network connection unavailable",
        isIrreversible: Boolean = false,
        requiresWifi: Boolean = false
    ) {
        val dao = pendingTaskDao ?: return
        val existing = dao.getById(taskId)
        val retryCount = existing?.retryCount ?: 0
        val policy = currentPolicy()
        val status = if (isIrreversible) "AWAITING_CONFIRMATION" else "WAITING_FOR_NETWORK"
        val entity = PendingTaskEntity(
            taskId = taskId,
            command = command,
            intent = intent,
            parametersJson = parametersJson,
            createdAt = existing?.createdAt ?: System.currentTimeMillis(),
            status = status,
            retryCount = retryCount,
            lastError = lastError,
            isIrreversible = isIrreversible,
            requiresWifi = requiresWifi,
            nextRetryAtMs = System.currentTimeMillis() + computeBackoffDelayMs(policy.retryDelaySec, retryCount)
        )
        dao.upsert(entity)
        val count = dao.countActivePending()
        CentralTaskStateManager.updatePendingNetworkCount(count)
        CentralTaskStateManager.updateState(
            taskId = taskId,
            newState = TaskExecutionState.WAITING_FOR_NETWORK,
            currentStep = if (isIrreversible) {
                "Paused offline • User confirmation required before resending"
            } else {
                "Waiting for internet connection..."
            },
            errorMessage = lastError
        )
    }

    suspend fun cancelAllPendingTasks() {
        val dao = pendingTaskDao ?: return
        val activePending = dao.getRunnableAndWaitingTasks()
        dao.cancelAllPending()
        activePending.forEach { entity ->
            CentralTaskStateManager.cancelTask(entity.taskId, "Cancelled from pending network queue")
        }
        CentralTaskStateManager.updatePendingNetworkCount(0)
    }

    fun triggerManualResumeCheck() {
        lastCapabilitySignature = ""
        evictAllRegisteredPools()
        scheduleConnectivityEvaluation(isTransitionHint = true, forceEvaluate = true)
    }

    internal fun simulateStatusForTests(
        status: NetworkStatus,
        isWifi: Boolean = true,
        assessment: ConnectivityAssessment? = null
    ) {
        _isWifiConnected.value = isWifi
        _networkStatus.value = status
        if (assessment != null) {
            _latestAssessment.value = assessment
        } else {
            _latestAssessment.value = ConnectivityAssessment(
                status = status,
                failureKind = if (status == NetworkStatus.OFFLINE) NetworkFailureKind.NO_DEVICE_NETWORK else NetworkFailureKind.NONE,
                hasDeviceTransport = status != NetworkStatus.OFFLINE,
                isValidatedByOs = status == NetworkStatus.ONLINE || status == NetworkStatus.RESTORED,
                isWifi = isWifi,
                isCellular = !isWifi && status != NetworkStatus.OFFLINE,
                hasGeneralInternet = status == NetworkStatus.ONLINE || status == NetworkStatus.RESTORED,
                hasGeminiEndpoint = status == NetworkStatus.ONLINE || status == NetworkStatus.RESTORED,
                networkGeneration = _networkGeneration.value
            )
        }
    }

    private fun bumpGenerationAndEvictPools(reason: String) {
        val next = generationCounter.incrementAndGet()
        _networkGeneration.value = next
        Log.d(TAG, "Network transition #$next ($reason); evicting stale connection pools")
        evictAllRegisteredPools()
    }

    private fun safeNetworkHandle(network: Network): Long {
        return try {
            network.networkHandle
        } catch (_: Throwable) {
            network.hashCode().toLong()
        }
    }

    private fun buildCapabilitySignature(handle: Long, caps: NetworkCapabilities): String {
        val hasNet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        val captive = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
        val wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        val cell = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
        return "$handle|$hasNet|$validated|$captive|$wifi|$cell"
    }

    private fun scheduleConnectivityEvaluation(isTransitionHint: Boolean, forceEvaluate: Boolean = false) {
        if (!forceEvaluate && probeJob?.isActive == true) {
            return
        }
        probeJob?.cancel()
        followUpProbeJob?.cancel()
        probeJob = scope.launch {
            val previous = _networkStatus.value
            val cm = connectivityManager
            val activeNetwork = cm?.activeNetwork
            val caps = activeNetwork?.let { cm.getNetworkCapabilities(it) }
            val hasTransport = caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            val isValidated = caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            val isCaptivePortal = caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
            val isWifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            val isCellular = caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
            val policy = currentPolicy()
            _isWifiConnected.value = isWifi

            if (!hasTransport) {
                val offlineAssessment = NetworkDiagnosticsClassifier.evaluateAssessment(
                    hasDeviceTransport = false,
                    isValidatedByOs = false,
                    isCaptivePortal = false,
                    isWifi = false,
                    isCellular = false,
                    mobileDataAllowed = policy.mobileDataAllowed,
                    generalInternetReachable = false,
                    geminiEndpointReachable = false,
                    previousStatus = previous,
                    networkGeneration = _networkGeneration.value
                )
                _latestAssessment.value = offlineAssessment
                _networkStatus.value = NetworkStatus.OFFLINE
                pauseActiveNetworkTaskForOffline()
                return@launch
            }

            if (isCaptivePortal || (!isWifi && isCellular && !policy.mobileDataAllowed)) {
                val blockedAssessment = NetworkDiagnosticsClassifier.evaluateAssessment(
                    hasDeviceTransport = true,
                    isValidatedByOs = isValidated,
                    isCaptivePortal = isCaptivePortal,
                    isWifi = isWifi,
                    isCellular = isCellular,
                    mobileDataAllowed = policy.mobileDataAllowed,
                    generalInternetReachable = false,
                    geminiEndpointReachable = false,
                    previousStatus = previous,
                    networkGeneration = _networkGeneration.value
                )
                _latestAssessment.value = blockedAssessment
                _networkStatus.value = NetworkStatus.UNSTABLE
                return@launch
            }

            if (isTransitionHint && previous in setOf(NetworkStatus.OFFLINE, NetworkStatus.UNSTABLE, NetworkStatus.RECONNECTING)) {
                _networkStatus.value = NetworkStatus.RECONNECTING
            }

            // Fast path: OS already validated internet connectivity. Promote immediately without waiting for slow socket probes.
            if (isValidated) {
                val fastAssessment = NetworkDiagnosticsClassifier.evaluateAssessment(
                    hasDeviceTransport = true,
                    isValidatedByOs = true,
                    isCaptivePortal = false,
                    isWifi = isWifi,
                    isCellular = isCellular,
                    mobileDataAllowed = policy.mobileDataAllowed,
                    generalInternetReachable = true,
                    geminiEndpointReachable = true,
                    previousStatus = previous,
                    networkGeneration = _networkGeneration.value
                )
                publishHealthyAssessment(fastAssessment, previous)
                refreshGeminiEndpointReachabilityAsync(
                    isWifi = isWifi,
                    isCellular = isCellular,
                    mobileDataAllowed = policy.mobileDataAllowed
                )
                return@launch
            }

            // Unvalidated transport (common for 300–1200ms right after Wi-Fi/Data reconnect):
            // race general internet vs Gemini endpoint in parallel.
            val (generalOk, geminiOk) = probeConnectivityInParallel()
            val assessment = NetworkDiagnosticsClassifier.evaluateAssessment(
                hasDeviceTransport = true,
                isValidatedByOs = false,
                isCaptivePortal = false,
                isWifi = isWifi,
                isCellular = isCellular,
                mobileDataAllowed = policy.mobileDataAllowed,
                generalInternetReachable = generalOk,
                geminiEndpointReachable = geminiOk,
                previousStatus = previous,
                networkGeneration = _networkGeneration.value
            )

            if (assessment.status == NetworkStatus.ONLINE || assessment.status == NetworkStatus.RESTORED) {
                publishHealthyAssessment(assessment, previous)
            } else {
                _latestAssessment.value = assessment
                _networkStatus.value = assessment.status
                scheduleFollowUpValidationProbe()
            }
        }
    }

    private suspend fun publishHealthyAssessment(
        assessment: ConnectivityAssessment,
        previousStatus: NetworkStatus
    ) {
        val cameFromOutage = previousStatus in setOf(
            NetworkStatus.OFFLINE,
            NetworkStatus.UNSTABLE,
            NetworkStatus.RECONNECTING
        )
        _latestAssessment.value = assessment
        if (cameFromOutage || assessment.status == NetworkStatus.RESTORED) {
            bumpGenerationAndEvictPools(reason = "connectivity_restored")
            _networkStatus.value = NetworkStatus.RESTORED
            onNetworkRestored()
            delay(800L)
        }
        if (_networkStatus.value != NetworkStatus.OFFLINE) {
            _networkStatus.value = NetworkStatus.ONLINE
            _latestAssessment.value = _latestAssessment.value.copy(
                status = NetworkStatus.ONLINE,
                networkGeneration = _networkGeneration.value
            )
        }
    }

    private fun scheduleFollowUpValidationProbe() {
        followUpProbeJob?.cancel()
        followUpProbeJob = scope.launch {
            val delays = listOf(900L, 1800L, 3000L)
            for (waitMs in delays) {
                delay(waitMs)
                if (!isActive || _networkStatus.value == NetworkStatus.ONLINE) return@launch
                if (!hasAnyUsableTransportNow()) return@launch
                val cm = connectivityManager ?: return@launch
                val active = cm.activeNetwork ?: return@launch
                val caps = cm.getNetworkCapabilities(active) ?: return@launch
                val isValidated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                val (generalOk, geminiOk) = if (isValidated) {
                    true to true
                } else {
                    probeConnectivityInParallel()
                }
                if (isValidated || generalOk || geminiOk) {
                    scheduleConnectivityEvaluation(isTransitionHint = true, forceEvaluate = true)
                    return@launch
                }
            }
        }
    }

    private fun refreshGeminiEndpointReachabilityAsync(
        isWifi: Boolean,
        isCellular: Boolean,
        mobileDataAllowed: Boolean
    ) {
        geminiEndpointCheckJob?.cancel()
        geminiEndpointCheckJob = scope.launch(Dispatchers.IO) {
            val geminiOk = probeTcpHost("generativelanguage.googleapis.com", 443, 2200)
            val current = _latestAssessment.value
            if (current.hasDeviceTransport && !current.isCaptivePortal && current.hasGeneralInternet) {
                val updated = NetworkDiagnosticsClassifier.evaluateAssessment(
                    hasDeviceTransport = true,
                    isValidatedByOs = current.isValidatedByOs,
                    isCaptivePortal = false,
                    isWifi = isWifi,
                    isCellular = isCellular,
                    mobileDataAllowed = mobileDataAllowed,
                    generalInternetReachable = true,
                    geminiEndpointReachable = geminiOk,
                    previousStatus = NetworkStatus.ONLINE,
                    networkGeneration = _networkGeneration.value
                )
                _latestAssessment.value = updated.copy(status = _networkStatus.value)
            }
        }
    }

    private suspend fun probeConnectivityInParallel(): Pair<Boolean, Boolean> = withContext(Dispatchers.IO) {
        coroutineScope {
            val geminiDeferred = async {
                probeTcpHost("generativelanguage.googleapis.com", 443, 1800)
            }
            val gstaticDeferred = async {
                probeTcpHost("connectivitycheck.gstatic.com", 443, 1500)
            }
            val cloudflareDeferred = async {
                probeTcpHost("1.1.1.1", 443, 1400)
            }
            val dnsGoogleDeferred = async {
                probeTcpHost("8.8.8.8", 443, 1400)
            }
            val geminiOk = geminiDeferred.await()
            val generalOk = gstaticDeferred.await() || cloudflareDeferred.await() || dnsGoogleDeferred.await()
            generalOk to geminiOk
        }
    }

    private fun probeTcpHost(host: String, port: Int, timeoutMs: Int): Boolean {
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), timeoutMs)
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun pauseActiveNetworkTaskForOffline() {
        val active = CentralTaskStateManager.activeTask.value ?: return
        if (!active.state.isTerminal && active.requiresNetwork && active.state != TaskExecutionState.WAITING_FOR_NETWORK) {
            queuePendingTask(
                taskId = active.taskId,
                command = active.command,
                intent = active.intent,
                parametersJson = active.parametersJson,
                lastError = "Network lost during execution",
                isIrreversible = active.isIrreversible,
                requiresWifi = false
            )
        }
    }

    private fun onNetworkRestored() {
        resumeJob?.cancel()
        resumeJob = scope.launch {
            val dao = pendingTaskDao ?: return@launch
            val pending = dao.getRunnableAndWaitingTasks()
            CentralTaskStateManager.updatePendingNetworkCount(pending.size)
            if (pending.isEmpty()) return@launch

            val policy = currentPolicy()
            val isWifi = _isWifiConnected.value
            val runner = taskRunner

            var announcedRecovery = false
            for (task in pending) {
                if (!isActive || _networkStatus.value == NetworkStatus.OFFLINE) break
                val eligibility = evaluateResumeEligibility(
                    task = task,
                    policy = policy,
                    isWifi = isWifi,
                    isCellularAllowedNow = policy.mobileDataAllowed
                )
                if (!eligibility.canAutoResume) {
                    if (eligibility.reason == "retry_limit_exceeded") {
                        dao.deleteById(task.taskId)
                        CentralTaskStateManager.completeWithVerification(
                            taskId = task.taskId,
                            outcome = VerificationOutcome.VERIFIED_FAILURE,
                            summary = "Retry limit (${policy.retryLimit}) exceeded after network recovery."
                        )
                    } else if (eligibility.reason == "irreversible_action_requires_user_confirmation") {
                        VoiceResponseManager.enqueue(
                            taskId = task.taskId,
                            sessionId = "network_recovery",
                            text = "ইন্টারনেট ফিরে এসেছে। '${task.command.take(40)}' পাঠানোর আগে আপনার অনুমতি প্রয়োজন।",
                            type = VoiceResponseType.CONFIRMATION
                        )
                    }
                    continue
                }

                if (!announcedRecovery) {
                    announcedRecovery = true
                    VoiceResponseManager.enqueue(
                        taskId = task.taskId,
                        sessionId = "network_recovery",
                        text = "ইন্টারনেট সংযোগ ফিরে এসেছে। আগের অসমাপ্ত কাজটি আবার চালু করছি।",
                        type = VoiceResponseType.NETWORK_RECOVERY
                    )
                }

                val waitMs = (task.nextRetryAtMs - System.currentTimeMillis()).coerceAtLeast(0L)
                    .coerceAtMost(eligibility.nextDelayMs)
                if (waitMs > 0L) delay(waitMs)
                if (_networkStatus.value == NetworkStatus.OFFLINE) break

                val nextAttempt = task.retryCount + 1
                dao.updateRetryState(
                    taskId = task.taskId,
                    status = "RETRYING",
                    retryCount = nextAttempt,
                    lastError = "",
                    nextRetryAtMs = System.currentTimeMillis() + computeBackoffDelayMs(policy.retryDelaySec, nextAttempt)
                )
                CentralTaskStateManager.updateState(
                    taskId = task.taskId,
                    newState = TaskExecutionState.RETRYING,
                    progressPercent = 25,
                    currentStep = "Retrying after network recovery (attempt $nextAttempt/${policy.retryLimit})",
                    retryCount = nextAttempt
                )

                val ok = try {
                    runner?.resumeTask(task) ?: false
                } catch (e: Exception) {
                    dao.updateRetryState(
                        taskId = task.taskId,
                        status = "WAITING_FOR_NETWORK",
                        retryCount = nextAttempt,
                        lastError = e.message ?: "Retry failed",
                        nextRetryAtMs = System.currentTimeMillis() + computeBackoffDelayMs(policy.retryDelaySec, nextAttempt)
                    )
                    false
                }

                if (ok) {
                    dao.deleteById(task.taskId)
                }
            }
            CentralTaskStateManager.updatePendingNetworkCount(dao.countActivePending())
        }
    }

    internal fun resetForTests() {
        probeJob?.cancel()
        followUpProbeJob?.cancel()
        geminiEndpointCheckJob?.cancel()
        resumeJob?.cancel()
        _networkStatus.value = NetworkStatus.ONLINE
        _isWifiConnected.value = false
        _latestAssessment.value = ConnectivityAssessment()
        generationCounter.set(0L)
        _networkGeneration.value = 0L
        currentDefaultNetworkHandle = -1L
        lastCapabilitySignature = ""
        poolResetCallbacks.clear()
        connectivityManager = null
        taskRunner = null
        pendingTaskDao = null
        preferences = null
        callbackRegistered = false
    }
}
