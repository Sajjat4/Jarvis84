package com.jarvis.assistant.automation.intelligence

import com.jarvis.assistant.data.appintelligence.InstalledAppRecord
import com.jarvis.assistant.data.appintelligence.InstalledAppRegistry
import java.util.Locale

data class ExecutionRouteRequest(
    val rawUserInput: String,
    val targetQuery: String,
    val actionHint: String = "open", // "open", "type", "send", "search_in_app", "open_website", "google_search"
    val payloadText: String? = null,
    val typingMode: TypingMode = TypingMode.TYPE_ONLY,
    val explicitWebRequested: Boolean = false,
    val explicitGoogleSearchRequested: Boolean = false
)

sealed class ExecutionRouteDecision {
    data class RouteInstalledApp(
        val app: InstalledAppRecord,
        val deepLink: DeepLinkSpec? = null,
        val payloadText: String? = null,
        val typingMode: TypingMode = TypingMode.TYPE_ONLY
    ) : ExecutionRouteDecision()

    data class RouteWebsite(
        val website: WebsiteTarget
    ) : ExecutionRouteDecision()

    data class RouteGoogleSearch(
        val query: String,
        val searchUrl: String
    ) : ExecutionRouteDecision()

    data class AskMissingApp(
        val prompt: PendingNotInstalledPrompt
    ) : ExecutionRouteDecision()

    data class DisabledApp(
        val app: InstalledAppRecord,
        val promptMessage: String
    ) : ExecutionRouteDecision()

    data class DisambiguateApp(
        val query: String,
        val candidates: List<InstalledAppRecord>,
        val promptMessage: String
    ) : ExecutionRouteDecision()

    data class ReportUnsupported(
        val reason: String
    ) : ExecutionRouteDecision()
}

/**
 * Enforces App-First Execution Priority:
 * 1. Installed app + deep link / direct launch / UI interaction
 * 2. Verified official website / explicit URL (ONLY if user asked for web/URL or confirmed fallback)
 * 3. Explicit Google Search (ONLY when search was requested)
 * 4. Structured 3-option Not-Installed prompt when a requested app isn't installed
 */
class AppFirstExecutionRouter(
    private val registry: InstalledAppRegistry,
    private val fallbackAppResolver: ((String) -> InstalledAppRecord?)? = null
) {

    fun route(request: ExecutionRouteRequest): ExecutionRouteDecision {
        val target = request.targetQuery.trim()
        val rawLower = request.rawUserInput.lowercase(Locale.ROOT)

        // 1. Explicit Google Search (only when user genuinely asked for web/Google search)
        if (request.explicitGoogleSearchRequested) {
            val cleanQuery = target.ifBlank { request.rawUserInput }
            return ExecutionRouteDecision.RouteGoogleSearch(
                query = cleanQuery,
                searchUrl = WebsiteResolver.buildGoogleSearchUrl(cleanQuery)
            )
        }

        // 2. If user explicitly gave a domain/URL ("vercel.com", "https://...", "open chatgpt website")
        val hasExplicitDomain = rawLower.contains("http://") ||
            rawLower.contains("https://") ||
            rawLower.contains("www.") ||
            Regex("\\b[a-zA-Z0-9-]+\\.(com|org|net|in|io|co|ai|edu|gov|app|dev|me)\\b").containsMatchIn(target) ||
            request.explicitWebRequested

        if (hasExplicitDomain) {
            val webTarget = WebsiteResolver.resolveExplicitWebsite(target)
                ?: WebsiteResolver.resolveExplicitWebsite(request.rawUserInput)
            if (webTarget != null) {
                return ExecutionRouteDecision.RouteWebsite(webTarget)
            }
        }

        // 3. App-First: resolve against installed app registry first!
        if (target.isNotBlank()) {
            when (val resolved = AppAliasResolver.resolveInstalled(target, registry.getInstalledApps())) {
                is AppResolutionResult.ExactMatch -> {
                    return buildInstalledAppRoute(resolved.record, request)
                }
                is AppResolutionResult.AliasMatch -> {
                    return buildInstalledAppRoute(resolved.record, request)
                }
                is AppResolutionResult.FuzzyMatch -> {
                    return buildInstalledAppRoute(resolved.record, request)
                }
                is AppResolutionResult.DisabledApp -> {
                    return ExecutionRouteDecision.DisabledApp(
                        app = resolved.record,
                        promptMessage = "${resolved.record.appName} is currently disabled on your device. Please enable it in App Info to open it."
                    )
                }
                is AppResolutionResult.DisambiguationRequired -> {
                    val options = resolved.candidates.take(4).mapIndexed { i, app -> "${i + 1}. ${app.appName}" }.joinToString(", ")
                    return ExecutionRouteDecision.DisambiguateApp(
                        query = resolved.query,
                        candidates = resolved.candidates,
                        promptMessage = "Multiple apps match '${resolved.query}': $options. Which one should I open?"
                    )
                }
                is AppResolutionResult.NotInstalled -> {
                    val fallbackRecord = fallbackAppResolver?.invoke(target)
                    if (fallbackRecord != null) {
                        return buildInstalledAppRoute(fallbackRecord, request)
                    }
                    // Check if target is purely a web-only platform (e.g. Google Flow, Vercel)
                    val webOnly = WebsiteResolver.resolveExplicitWebsite(target)
                    val catalogEntry = AppAliasResolver.lookupKnownCatalog(target)
                    if (catalogEntry == null && webOnly != null && webOnly.isVerifiedOfficial) {
                        return ExecutionRouteDecision.RouteWebsite(webOnly)
                    }

                    val displayName = resolved.canonicalName.ifBlank { target }
                    val promptMsg =
                        "I couldn't find $displayName installed on your device. Would you like to open its website or install the application?"
                    val options = buildList {
                        if (!resolved.verifiedWebsiteUrl.isNullOrBlank()) {
                            add(MissingAppOption(MissingAppAction.OPEN_WEBSITE, "Open Official Website", enabled = true))
                        } else {
                            add(MissingAppOption(MissingAppAction.OPEN_WEBSITE, "Website Unavailable", enabled = false))
                        }
                        add(MissingAppOption(MissingAppAction.OPEN_PLAY_STORE, "Install from Play Store", enabled = true))
                        add(MissingAppOption(MissingAppAction.CANCEL, "Cancel", enabled = true))
                    }
                    return ExecutionRouteDecision.AskMissingApp(
                        PendingNotInstalledPrompt(
                            appName = displayName,
                            knownPackageId = resolved.knownPackageId,
                            verifiedWebsiteUrl = resolved.verifiedWebsiteUrl,
                            promptMessage = promptMsg,
                            options = options,
                            originalTaskDescription = request.rawUserInput
                        )
                    )
                }
            }
        }

        return ExecutionRouteDecision.ReportUnsupported(
            "Could not identify a target app or valid website for '${request.rawUserInput}'."
        )
    }

    private fun buildInstalledAppRoute(
        app: InstalledAppRecord,
        request: ExecutionRouteRequest
    ): ExecutionRouteDecision.RouteInstalledApp {
        val deepLink: DeepLinkSpec? = when {
            request.actionHint == "search_in_app" && !request.payloadText.isNullOrBlank() &&
                app.packageName.contains("youtube", ignoreCase = true) -> {
                DeepLinkResolver.buildYouTubeSearchLink(request.payloadText)
            }
            request.actionHint == "navigate" && !request.payloadText.isNullOrBlank() &&
                app.packageName.contains("maps", ignoreCase = true) -> {
                DeepLinkResolver.buildMapsNavigationLink(request.payloadText)
            }
            else -> null
        }

        return ExecutionRouteDecision.RouteInstalledApp(
            app = app,
            deepLink = deepLink,
            payloadText = request.payloadText,
            typingMode = request.typingMode
        )
    }
}
