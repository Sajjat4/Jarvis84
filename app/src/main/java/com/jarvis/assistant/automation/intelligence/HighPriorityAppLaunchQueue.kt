package com.jarvis.assistant.automation.intelligence

import android.os.Process
import android.util.Log
import com.jarvis.assistant.data.appintelligence.InstalledAppRecord
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import java.util.Locale

sealed class HighPriorityLaunchOutcome {
    data class Launched(
        val app: InstalledAppRecord,
        val launchTimeMs: Long,
        val deduplicated: Boolean = false,
        val resolutionTimeMs: Long = 0L
    ) : HighPriorityLaunchOutcome()

    data class DisabledApp(
        val app: InstalledAppRecord,
        val promptMessage: String
    ) : HighPriorityLaunchOutcome()

    data class RouteWebsite(
        val website: WebsiteTarget
    ) : HighPriorityLaunchOutcome()

    data class DisambiguationRequired(
        val query: String,
        val candidates: List<InstalledAppRecord>,
        val promptMessage: String
    ) : HighPriorityLaunchOutcome()

    data class NotInstalled(
        val prompt: PendingNotInstalledPrompt
    ) : HighPriorityLaunchOutcome()

    data class Failed(
        val query: String,
        val reason: String
    ) : HighPriorityLaunchOutcome()
}

data class HighPriorityLaunchRequest(
    val query: String,
    val rawUserInput: String = query,
    val appNumber: Int? = null,
    val nowMs: Long = System.currentTimeMillis(),
    val completion: CompletableDeferred<HighPriorityLaunchOutcome> = CompletableDeferred()
)

/**
 * Dedicated urgent-priority app launch queue that bypasses LLM inference delays,
 * Accessibility polling stalls, and heavy CommandExecutor pipelines to invoke startActivity
 * immediately upon receiving an app-launch trigger.
 */
class HighPriorityAppLaunchQueue(
    private val router: AppFirstExecutionRouter,
    private val directLauncher: DirectAppLauncher,
    private val contextManager: ConversationContextManager? = null,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val dedupWindowMs: Long = 700L,
    private val timeProvider: () -> Long = { System.currentTimeMillis() },
    private val onAppLaunched: ((InstalledAppRecord) -> Unit)? = null,
    private val onWebsiteFallback: (suspend (WebsiteTarget) -> Boolean)? = null,
    private val onMissingAppPrompt: ((PendingNotInstalledPrompt) -> Unit)? = null
) {
    companion object {
        private const val TAG = "HighPriorityLaunchQueue"
    }

    private val queue = Channel<HighPriorityLaunchRequest>(Channel.UNLIMITED)

    @Volatile
    private var lastLaunchedNormalizedQuery: String = ""

    @Volatile
    private var lastLaunchedRecord: InstalledAppRecord? = null

    @Volatile
    private var lastLaunchedAtMs: Long = 0L

    init {
        scope.launch {
            runCatching {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
            }
            for (request in queue) {
                val outcome = try {
                    processUrgentLaunch(request)
                } catch (t: Throwable) {
                    runCatching { Log.e(TAG, "Urgent app launch crashed: ${t.message}", t) }
                    HighPriorityLaunchOutcome.Failed(
                        query = request.query,
                        reason = t.message ?: "Unexpected launch failure"
                    )
                }
                request.completion.complete(outcome)
            }
        }
    }

    /**
     * Enqueues an urgent launch asynchronously without blocking the caller or waiting for LLM thoughts.
     */
    fun enqueue(
        query: String,
        appNumber: Int? = null,
        rawUserInput: String = query
    ): CompletableDeferred<HighPriorityLaunchOutcome> {
        val deferred = CompletableDeferred<HighPriorityLaunchOutcome>()
        val clean = query.trim()
        if (clean.isEmpty()) {
            deferred.complete(HighPriorityLaunchOutcome.Failed(query, "Empty app name"))
            return deferred
        }
        val req = HighPriorityLaunchRequest(
            query = clean,
            rawUserInput = rawUserInput.ifBlank { clean },
            appNumber = appNumber,
            nowMs = timeProvider(),
            completion = deferred
        )
        queue.trySend(req)
        return deferred
    }

    suspend fun enqueueAndAwait(
        query: String,
        appNumber: Int? = null,
        rawUserInput: String = query
    ): HighPriorityLaunchOutcome {
        return enqueue(query = query, appNumber = appNumber, rawUserInput = rawUserInput).await()
    }

    /**
     * Quick check used by wake/VAD boundary interceptors before dispatching.
     */
    fun canResolveOrKnown(query: String): Boolean {
        val clean = query.trim()
        if (clean.isEmpty()) return false
        val decision = router.route(
            ExecutionRouteRequest(
                rawUserInput = clean,
                targetQuery = clean
            )
        )
        return decision is ExecutionRouteDecision.RouteInstalledApp ||
            decision is ExecutionRouteDecision.DisambiguateApp
    }

    private suspend fun processUrgentLaunch(request: HighPriorityLaunchRequest): HighPriorityLaunchOutcome {
        val normalized = request.query.lowercase(Locale.ROOT).trim()
        val now = request.nowMs
        val cachedRecord = lastLaunchedRecord
        if (cachedRecord != null &&
            normalized == lastLaunchedNormalizedQuery &&
            (now - lastLaunchedAtMs) in 0L..dedupWindowMs
        ) {
            return HighPriorityLaunchOutcome.Launched(
                app = cachedRecord,
                launchTimeMs = 0L,
                deduplicated = true
            )
        }

        val routeStartNs = System.nanoTime()
        val routeDecision = router.route(
            ExecutionRouteRequest(
                rawUserInput = request.rawUserInput,
                targetQuery = request.query
            )
        )
        val routeTimeNs = (System.nanoTime() - routeStartNs).coerceAtLeast(0L)

        return when (routeDecision) {
            is ExecutionRouteDecision.RouteInstalledApp -> {
                val res = directLauncher.launchExactRecord(routeDecision.app, request.appNumber, routeTimeNs)
                when (res) {
                    is DirectLaunchResult.Launched -> {
                        lastLaunchedNormalizedQuery = normalized
                        lastLaunchedRecord = res.app
                        lastLaunchedAtMs = timeProvider()
                        contextManager?.setActiveTarget(res.app.appName, res.app.packageName)
                        contextManager?.recordTaskStarted("open:${res.app.packageName}")
                        onAppLaunched?.invoke(res.app)
                        HighPriorityLaunchOutcome.Launched(
                            app = res.app,
                            launchTimeMs = res.launchTimeMs,
                            deduplicated = false,
                            resolutionTimeMs = res.resolutionTimeMs
                        )
                    }
                    is DirectLaunchResult.DisabledApp -> {
                        HighPriorityLaunchOutcome.DisabledApp(res.app, res.promptMessage)
                    }
                    is DirectLaunchResult.Failed -> {
                        HighPriorityLaunchOutcome.Failed(request.query, res.reason)
                    }
                    is DirectLaunchResult.DisambiguationRequired -> {
                        contextManager?.setPendingDisambiguation(res.candidates)
                        HighPriorityLaunchOutcome.DisambiguationRequired(
                            query = res.query,
                            candidates = res.candidates,
                            promptMessage = res.promptMessage
                        )
                    }
                    is DirectLaunchResult.NotInstalled -> {
                        onMissingAppPrompt?.invoke(res.prompt)
                        HighPriorityLaunchOutcome.NotInstalled(res.prompt)
                    }
                }
            }
            is ExecutionRouteDecision.DisabledApp -> {
                HighPriorityLaunchOutcome.DisabledApp(routeDecision.app, routeDecision.promptMessage)
            }
            is ExecutionRouteDecision.RouteWebsite -> {
                val opened = onWebsiteFallback?.invoke(routeDecision.website) ?: false
                if (opened) {
                    contextManager?.setActiveTarget(routeDecision.website.title, websiteUrl = routeDecision.website.url)
                    HighPriorityLaunchOutcome.RouteWebsite(routeDecision.website)
                } else {
                    HighPriorityLaunchOutcome.Failed(request.query, "Failed to open website ${routeDecision.website.url}")
                }
            }
            is ExecutionRouteDecision.DisambiguateApp -> {
                contextManager?.setPendingDisambiguation(routeDecision.candidates)
                HighPriorityLaunchOutcome.DisambiguationRequired(
                    query = routeDecision.query,
                    candidates = routeDecision.candidates,
                    promptMessage = routeDecision.promptMessage
                )
            }
            is ExecutionRouteDecision.AskMissingApp -> {
                onMissingAppPrompt?.invoke(routeDecision.prompt)
                HighPriorityLaunchOutcome.NotInstalled(routeDecision.prompt)
            }
            else -> HighPriorityLaunchOutcome.Failed(
                query = request.query,
                reason = "Could not find or open ${request.query}."
            )
        }
    }
}
