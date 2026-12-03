package com.jarvis.assistant.util

import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern

/**
 * Ultra-low-latency background web research engine for JARVIS.
 *
 * Uses connection pooling + pre-warm, an in-memory TTL cache (<2ms hits),
 * and parallel racing across DuckDuckGo Instant Answer JSON API and lightweight HTML
 * endpoints to minimize response latency.
 */
object BuiltInChromeEngine {

    private const val TAG = "BuiltInChromeEngine"
    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
    private const val FRESH_CACHE_TTL_MS = 180_000L
    private const val STALE_CACHE_TTL_MS = 1_800_000L
    private const val MAX_CACHE_ENTRIES = 96

    data class SearchOutcome(
        val text: String,
        val source: String,
        val durationMs: Long,
        val cacheHit: Boolean,
        val success: Boolean
    )

    private data class CacheEntry(
        val text: String,
        val source: String,
        val savedAtMs: Long
    )

    private val cacheLock = Any()
    private val cache = object : LinkedHashMap<String, CacheEntry>(MAX_CACHE_ENTRIES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry>?): Boolean =
            size > MAX_CACHE_ENTRIES
    }

    private val backgroundRefreshScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + Dispatchers.IO
    )

    private val chromeConnectionPool = ConnectionPool(8, 5, TimeUnit.MINUTES)

    private val httpClient by lazy {
        com.jarvis.assistant.automation.network.NetworkRecoveryManager.registerConnectionPoolReset(
            "BuiltInChromeEngine"
        ) {
            runCatching { chromeConnectionPool.evictAll() }
        }
        com.jarvis.assistant.network.HttpClientProvider.newBuilder()
            .connectionPool(chromeConnectionPool)
            .dispatcher(okhttp3.Dispatcher().apply {
                maxRequests = 24
                maxRequestsPerHost = 8
            })
            .connectTimeout(650, TimeUnit.MILLISECONDS)
            .readTimeout(900, TimeUnit.MILLISECONDS)
            .callTimeout(1150, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(true)
            .followRedirects(true)
            .build()
    }

    private val ddgResultPattern = Pattern.compile(
        "<a class=\"result__snippet\"[^>]*>(.*?)</a>",
        Pattern.DOTALL
    )
    private val ddgLiteSnippetPattern = Pattern.compile(
        "<td class=['\"]result-snippet['\"][^>]*>(.*?)</td>",
        Pattern.DOTALL
    )
    private val googleSnippetPattern = Pattern.compile(
        "<div[^>]*class=\"[^\"]*VwiC3b[^\"]*\"[^>]*>(.*?)</div>",
        Pattern.DOTALL
    )
    private val htmlTagRegex = Regex("<[^>]*>")
    private val whitespaceRegex = Regex("\\s+")

    /**
     * Warms TLS/HTTP2 sockets in background so subsequent search queries save TCP+TLS handshake RTT.
     */
    suspend fun preWarmConnections() = withContext(Dispatchers.IO) {
        val urls = listOf(
            "https://api.duckduckgo.com/?q=ping&format=json&no_html=1",
            "https://lite.duckduckgo.com/lite/",
            "https://en.wikipedia.org/api/rest_v1/page/summary/Android"
        )
        coroutineScope {
            urls.map { url ->
                async(Dispatchers.IO) {
                    runCatching {
                        val req = Request.Builder()
                            .url(url)
                            .head()
                            .header("User-Agent", USER_AGENT)
                            .build()
                        httpClient.newCall(req).execute().close()
                    }
                }
            }.forEach { it.await() }
        }
    }

    fun clearCacheForTests() {
        synchronized(cacheLock) {
            cache.clear()
        }
    }

    suspend fun searchAndExtract(query: String): String = searchFast(query).text

    suspend fun searchFast(query: String, maxWaitMs: Long = 1_100L): SearchOutcome = withContext(Dispatchers.IO) {
        val startedNs = System.nanoTime()
        val trimmed = query.trim()
        if (trimmed.isBlank()) {
            return@withContext SearchOutcome(
                text = "Empty search query provided.",
                source = "empty",
                durationMs = 0L,
                cacheHit = false,
                success = false
            )
        }

        val normKey = normalizeCacheKey(trimmed)
        val nowMs = System.currentTimeMillis()
        var staleHitToReturn: SearchOutcome? = null
        synchronized(cacheLock) {
            val hit = cache[normKey]
            if (hit != null) {
                val ageMs = nowMs - hit.savedAtMs
                if (ageMs <= FRESH_CACHE_TTL_MS) {
                    val elapsed = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(0L)
                    return@withContext SearchOutcome(
                        text = hit.text,
                        source = "cache:${hit.source}",
                        durationMs = elapsed,
                        cacheHit = true,
                        success = true
                    )
                } else if (ageMs <= STALE_CACHE_TTL_MS) {
                    val elapsed = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(0L)
                    staleHitToReturn = SearchOutcome(
                        text = hit.text,
                        source = "stale_cache:${hit.source}",
                        durationMs = elapsed,
                        cacheHit = true,
                        success = true
                    )
                }
            }
        }
        val stale = staleHitToReturn
        if (stale != null) {
            backgroundRefreshScope.launch {
                runCatching {
                    val enc = URLEncoder.encode(trimmed, "UTF-8")
                    raceFastSources(trimmed, enc)?.let { (freshText, src) ->
                        synchronized(cacheLock) {
                            cache[normKey] = CacheEntry(freshText, src, System.currentTimeMillis())
                        }
                    }
                }
            }
            return@withContext stale
        }

        try {
            val encodedQuery = URLEncoder.encode(trimmed, "UTF-8")
            val winner = kotlinx.coroutines.withTimeoutOrNull(maxWaitMs.coerceIn(200L, 2_000L)) {
                raceFastSources(trimmed, encodedQuery)
            }
            val elapsedMs = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(1L)
            if (winner != null) {
                val (formattedText, src) = winner
                synchronized(cacheLock) {
                    cache[normKey] = CacheEntry(
                        text = formattedText,
                        source = src,
                        savedAtMs = System.currentTimeMillis()
                    )
                }
                com.jarvis.assistant.diagnostics.AutonomousLearningManager.recordLearnedPattern(
                    triggerPattern = trimmed,
                    intentCategory = "WEB_RESEARCH",
                    appOrDomain = src,
                    resolvedMethod = formattedText.take(360),
                    source = src,
                    summarySnippet = formattedText.take(240)
                )
                return@withContext SearchOutcome(
                    text = formattedText,
                    source = src,
                    durationMs = elapsedMs,
                    cacheHit = false,
                    success = true
                )
            }

            SearchOutcome(
                text = "Could not extract fast live snippet for '$trimmed' within ${elapsedMs}ms. Proceed from known context or retry.",
                source = "timeout_or_empty",
                durationMs = elapsedMs,
                cacheHit = false,
                success = false
            )
        } catch (e: Exception) {
            val elapsedMs = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(1L)
            try { Log.e(TAG, "Search failed for '$trimmed'", e) } catch (_: Throwable) {}
            SearchOutcome(
                text = "Web research failed: ${e.message}",
                source = "error",
                durationMs = elapsedMs,
                cacheHit = false,
                success = false
            )
        }
    }

    /**
     * Ultra-fast automation blocker / UI navigation recovery lookup:
     * Checks curated offline Android app navigation recipes (<1ms), cache (<1ms),
     * or races live web sources capped at [maxNetworkWaitMs] (default 450ms).
     */
    suspend fun lookupAutomationRecoveryHint(
        packageName: String,
        goal: String,
        failedTarget: String,
        failReason: String,
        allowNetwork: Boolean = true,
        maxNetworkWaitMs: Long = 450L
    ): SearchOutcome {
        val startedNs = System.nanoTime()
        matchInstantAppWorkflowRecipe(packageName, goal, failedTarget)?.let { recipe ->
            val elapsed = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(0L)
            return SearchOutcome(
                text = recipe,
                source = "instant_workflow_cache",
                durationMs = elapsed,
                cacheHit = true,
                success = true
            )
        }
        val query = buildAutomationRecoveryQuery(packageName, goal, failedTarget, failReason)
        if (!allowNetwork) {
            return SearchOutcome(
                text = "Re-inspect current screen bounds and try scrolling or opening Settings menu directly.",
                source = "offline_fallback",
                durationMs = 0L,
                cacheHit = false,
                success = false
            )
        }
        val outcome = searchFast(query, maxWaitMs = maxNetworkWaitMs)
        if (outcome.success) {
            com.jarvis.assistant.diagnostics.AutonomousLearningManager.recordLearnedPattern(
                triggerPattern = goal.ifBlank { query },
                intentCategory = "APP_NAVIGATION_RECOVERY",
                appOrDomain = packageName.ifBlank { "android" },
                resolvedMethod = outcome.text.take(360),
                source = outcome.source,
                summarySnippet = "Failed target '${failedTarget.ifBlank { "unknown" }}' ($failReason) -> ${outcome.text.take(200)}"
            )
        }
        return outcome
    }

    internal fun buildAutomationRecoveryQuery(
        packageName: String,
        goal: String,
        failedTarget: String,
        failReason: String
    ): String {
        val appHint = when {
            packageName.contains("facebook.katana", true) || packageName.contains("facebook.lite", true) -> "Facebook Android app"
            packageName.contains("facebook.orca", true) -> "Facebook Messenger Android"
            packageName.contains("chrome", true) -> "Chrome Android"
            packageName.contains("instagram", true) -> "Instagram Android"
            packageName.contains("whatsapp", true) -> "WhatsApp Android"
            packageName.contains("youtube", true) -> "YouTube Android"
            else -> "Android"
        }
        val cleanGoal = goal.replace(Regex("[^\\p{L}\\p{N}\\s]"), " ").trim().take(70)
        val cleanTarget = failedTarget.replace(Regex("[^\\p{L}\\p{N}\\s]"), " ").trim().take(32)
        return "$appHint how to $cleanGoal ${cleanTarget.ifBlank { "" }}".trim()
    }

    internal fun matchInstantAppWorkflowRecipe(
        packageName: String,
        goal: String,
        failedTarget: String
    ): String? {
        val combined = "$packageName $goal $failedTarget".lowercase(Locale.ROOT)
        return when {
            (combined.contains("facebook") || combined.contains("katana") || combined.contains("ফেসবুক")) &&
                (combined.contains("download") || combined.contains("information") || combined.contains("ডাউনলোড") || combined.contains("নামা") || combined.contains("ডাটা")) ->
                "Facebook Download Data Path: Open Menu (top-right 3 lines / Profile tab) -> scroll down to 'Settings & privacy' -> tap 'Settings' -> tap 'Accounts Center' (Meta logo card at top) -> tap 'Your information and permissions' -> tap 'Download your information' -> tap 'Download or transfer information'. If it opens Chrome with another logged-in account, pause and ask the user to log out and switch."
            (combined.contains("facebook") || combined.contains("katana")) &&
                (combined.contains("profile") || combined.contains("settings") || combined.contains("menu")) ->
                "In Facebook Android: do NOT tap tiny unclickable avatars on Home; tap the top-right 'Menu' tab (3 horizontal lines with small avatar badge, typically normX~900, normY~95) -> then scroll down for 'Settings & privacy' -> 'Settings'."
            combined.contains("facebook.orca") || combined.contains("messenger") ->
                "In Messenger: tap a visible chat row directly or tap Search at top -> verify recipient name from the top conversation header (never tap the header title into Profile Info)."
            combined.contains("chrome") && combined.contains("logout") || (combined.contains("chrome") && combined.contains("account")) ->
                "In Chrome Facebook web: open top-right Menu (3 lines) -> scroll to bottom -> tap 'Log out' -> tap 'Log into another account'."
            (combined.contains("chatgpt") || combined.contains("openai")) &&
                (combined.contains("gemini") || combined.contains("copy") || combined.contains("কপি") || combined.contains("paste") || combined.contains("পেস্ট")) ->
                "ChatGPT -> Copy -> Gemini workflow: Type prompt and Send in ChatGPT -> if 'Stop generating'/'উত্তর তৈরি বন্ধ করুন' is visible, call inspect_screen(wait_for_content=true) until the response finishes -> tap 'Copy'/'কপি করুন' -> switch to Gemini (open_app('Gemini')) -> use type_text directly with the copied content."
            combined.contains("chatgpt") || combined.contains("openai") ->
                "In ChatGPT Android: use type_text(..., submit=true) in the message input -> while 'Stop generating'/'উত্তর তৈরি বন্ধ করুন' is active, NEVER tap Stop; wait with inspect_screen(wait_for_content=true) before copying or following up."
            combined.contains("bard") || (combined.contains("gemini") && (combined.contains("paste") || combined.contains("ask") || combined.contains("পেস্ট") || combined.contains("কপি"))) ->
                "In Gemini Android: type or paste the prompt directly via type_text(..., submit=true) and wait if a Stop/Generating button is active."
            else -> null
        }
    }

    private suspend fun raceFastSources(query: String, encodedQuery: String): Pair<String, String>? =
        coroutineScope {
            val resultDeferred = CompletableDeferred<Pair<String, String>?>()

            val wikiJob = async(Dispatchers.IO) {
                val slug = query.trim().replace(Regex("\\s+"), "_")
                val encodedSlug = URLEncoder.encode(slug, "UTF-8")
                val wikiJson = fetchUrl("https://en.wikipedia.org/api/rest_v1/page/summary/$encodedSlug")
                val wikiSnippet = parseWikipediaSummaryJson(wikiJson)
                if (wikiSnippet.isNotEmpty()) {
                    resultDeferred.complete(formatSnippets(query, wikiSnippet) to "wiki_rest")
                }
            }

            val instantJob = async(Dispatchers.IO) {
                val jsonBody = fetchUrl(
                    "https://api.duckduckgo.com/?q=$encodedQuery&format=json&no_html=1&skip_disambig=1"
                )
                val instantSnippets = parseDuckDuckGoInstantJson(jsonBody)
                if (instantSnippets.isNotEmpty()) {
                    resultDeferred.complete(formatSnippets(query, instantSnippets) to "ddg_instant")
                }
            }

            val liteJob = async(Dispatchers.IO) {
                val liteHtml = fetchUrl("https://lite.duckduckgo.com/lite/?q=$encodedQuery")
                val liteSnippets = parseDuckDuckGoLiteHtml(liteHtml)
                if (liteSnippets.isNotEmpty()) {
                    resultDeferred.complete(formatSnippets(query, liteSnippets) to "ddg_lite")
                }
            }

            val htmlJob = async(Dispatchers.IO) {
                val html = fetchUrl("https://html.duckduckgo.com/html/?q=$encodedQuery")
                val snippets = parseDuckDuckGoHtml(html)
                if (snippets.isNotEmpty()) {
                    resultDeferred.complete(formatSnippets(query, snippets) to "ddg_html")
                }
            }

            val monitorJob = async(Dispatchers.IO) {
                wikiJob.join()
                instantJob.join()
                liteJob.join()
                htmlJob.join()
                resultDeferred.complete(null)
            }

            val winner = resultDeferred.await()
            wikiJob.cancel()
            instantJob.cancel()
            liteJob.cancel()
            htmlJob.cancel()
            monitorJob.cancel()
            winner
        }

    internal fun parseWikipediaSummaryJson(jsonRaw: String): List<String> {
        if (jsonRaw.isBlank()) return emptyList()
        return try {
            val obj = JSONObject(jsonRaw)
            val extract = obj.optString("extract", "").trim()
            if (extract.length > 35 && !obj.optString("type", "").equals("disambiguation", true)) {
                listOf("1. ${stripHtmlTags(extract).take(300)}")
            } else {
                emptyList()
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun fetchUrl(url: String): String {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Accept-Language", "en-US,en;q=0.9,bn;q=0.8")
            .build()
        return try {
            httpClient.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) "" else resp.body?.string().orEmpty()
            }
        } catch (_: Exception) {
            ""
        }
    }

    private fun formatSnippets(query: String, snippets: List<String>): String {
        val compact = snippets.take(3).joinToString("\n")
        return "Fast Answer for '$query':\n$compact".take(650)
    }

    internal fun normalizeCacheKey(query: String): String =
        query.lowercase(Locale.ROOT).replace(whitespaceRegex, " ").trim()

    internal fun isLikelyUnnecessaryForSearch(query: String, screenShareActive: Boolean): String? {
        val clean = query.lowercase(Locale.ROOT).trim()
        if (clean.isBlank()) return null
        if (screenShareActive && listOf("screen", "written", "this line", "স্ক্রিন", "লেখা").any(clean::contains)) {
            return "screen_context_candidate"
        }
        if (com.jarvis.assistant.teaching.StudyModePolicy.isMcqOrExamVerificationQuery(query)) {
            return null
        }
        val conversationalOrGeneral = listOf(
            "what is ", "define ", "meaning of ", "explain ", "how does ", "why is ",
            "translate ", "who invented", "hello", "how are you", "কী ", "কিভাবে", "কেন ", "মানে কী"
        )
        val needsLiveTime = listOf(
            "today", "live", "score", "weather", "price", "news", "stock", "2025", "2026",
            "latest", "current", "now", "আজ", "এখন", "আবহাওয়া", "খবর", "দাম", "স্কোর"
        )
        if (conversationalOrGeneral.any(clean::contains) && needsLiveTime.none(clean::contains)) {
            return "unnecessary_candidate"
        }
        return null
    }

    internal fun parseDuckDuckGoInstantJson(jsonRaw: String): List<String> {
        if (jsonRaw.isBlank()) return emptyList()
        return try {
            val root = JSONObject(jsonRaw)
            val results = mutableListOf<String>()
            val answer = root.optString("Answer", "").trim()
            if (answer.length > 4) results += "1. ${stripHtmlTags(answer)}"

            val abstractText = root.optString("AbstractText", "").trim()
            if (abstractText.length > 15) results += "${results.size + 1}. ${stripHtmlTags(abstractText).take(260)}"

            val definition = root.optString("Definition", "").trim()
            if (definition.length > 15 && results.size < 2) {
                results += "${results.size + 1}. ${stripHtmlTags(definition).take(220)}"
            }

            if (results.isEmpty()) {
                val related = root.optJSONArray("RelatedTopics")
                if (related != null) {
                    for (i in 0 until minOf(related.length(), 3)) {
                        val item = related.optJSONObject(i) ?: continue
                        val text = item.optString("Text", "").trim()
                        if (text.length > 20) {
                            results += "${results.size + 1}. ${stripHtmlTags(text).take(220)}"
                        }
                    }
                }
            }
            results
        } catch (_: Exception) {
            emptyList()
        }
    }

    internal fun parseDuckDuckGoLiteHtml(html: String): List<String> {
        if (html.isBlank()) return emptyList()
        val results = mutableListOf<String>()
        try {
            val matcher = ddgLiteSnippetPattern.matcher(html)
            var count = 0
            while (matcher.find() && count < 3) {
                val cleanText = stripHtmlTags(matcher.group(1) ?: "").trim()
                if (cleanText.length > 20) {
                    results.add("${count + 1}. ${cleanText.take(240)}")
                    count++
                }
            }
        } catch (_: Exception) {}
        return results
    }

    internal fun parseDuckDuckGoHtml(html: String): List<String> {
        if (html.isBlank()) return emptyList()
        val results = mutableListOf<String>()
        try {
            val matcher = ddgResultPattern.matcher(html)
            var count = 0
            while (matcher.find() && count < 3) {
                val rawText = matcher.group(1) ?: ""
                val cleanText = stripHtmlTags(rawText).trim()
                if (cleanText.length > 20) {
                    results.add("${count + 1}. ${cleanText.take(240)}")
                    count++
                }
            }
        } catch (e: Exception) {
            try { Log.e(TAG, "Error parsing DDG HTML", e) } catch (_: Throwable) {}
        }
        return results
    }

    internal fun parseGoogleHtml(html: String): List<String> {
        if (html.isBlank()) return emptyList()
        val results = mutableListOf<String>()
        try {
            val matcher = googleSnippetPattern.matcher(html)
            var count = 0
            while (matcher.find() && count < 3) {
                val rawText = matcher.group(1) ?: ""
                val cleanText = stripHtmlTags(rawText).trim()
                if (cleanText.length > 20) {
                    results.add("${count + 1}. ${cleanText.take(240)}")
                    count++
                }
            }
        } catch (e: Exception) {
            try { Log.e(TAG, "Error parsing Google HTML", e) } catch (_: Throwable) {}
        }
        return results
    }

    private fun stripHtmlTags(html: String): String {
        return html.replace(htmlTagRegex, "")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&nbsp;", " ")
            .replace(whitespaceRegex, " ")
            .trim()
    }
}
