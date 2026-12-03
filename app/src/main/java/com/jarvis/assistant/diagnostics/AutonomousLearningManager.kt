package com.jarvis.assistant.diagnostics

import android.content.Context
import android.util.Log
import com.google.gson.GsonBuilder
import com.jarvis.assistant.data.memory.LearnedInstructionDao
import com.jarvis.assistant.data.memory.LearnedInstructionEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class LearnedPatternEntry(
    val id: String,
    val triggerPattern: String,
    val intentCategory: String,
    val appOrDomain: String,
    val resolvedMethod: String,
    val source: String,
    val summarySnippet: String,
    val staticRuleSnippet: String,
    val successCount: Int = 1,
    val firstLearnedAtMs: Long = System.currentTimeMillis(),
    val lastVerifiedAtMs: Long = System.currentTimeMillis()
)

data class DiagnosticsLearningDocument(
    val schemaVersion: Int = 1,
    val updatedAtMs: Long,
    val updatedAtIso: String,
    val totalPatterns: Int,
    val patterns: List<LearnedPatternEntry>
)

/**
 * Autonomous Web Learning & Diagnostics Memory System.
 *
 * Persists newly discovered web lookups, automation recovery paths, and app/URL
 * resolution methods to local `diagnostics.json` (inside `filesDir/jarvis_diagnostics/`)
 * and mirrors them into Room (`learned_instructions` table). Generates copy-ready static
 * Kotlin rule snippets so the developer can 1-click copy from DiagnosticsActivity and
 * integrate permanently into JARVIS workflows.
 */
object AutonomousLearningManager {

    private const val TAG = "AutonomousLearning"
    private const val DIR_NAME = "jarvis_diagnostics"
    private const val FILE_NAME = "diagnostics.json"
    private const val MAX_PATTERNS = 250

    private val prettyGson get() = com.jarvis.assistant.util.GsonProvider.prettyNoHtmlEscape
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val isoFmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var learnedDao: LearnedInstructionDao? = null

    @Volatile
    private var customFileForTest: File? = null

    private val patterns = LinkedHashMap<String, LearnedPatternEntry>()
    private val _patternsFlow = MutableStateFlow<List<LearnedPatternEntry>>(emptyList())
    val patternsFlow: StateFlow<List<LearnedPatternEntry>> = _patternsFlow.asStateFlow()

    fun initialize(context: Context, learnedInstructionDao: LearnedInstructionDao? = null) {
        val ctx = context.applicationContext
        val shouldLoad: Boolean
        synchronized(lock) {
            shouldLoad = appContext == null
            appContext = ctx
            if (learnedInstructionDao != null) {
                learnedDao = learnedInstructionDao
            }
        }
        if (shouldLoad) {
            ioScope.launch {
                loadFromDiskAndRoom()
            }
        } else if (learnedInstructionDao != null) {
            // Re-sync existing in-memory patterns if Room DAO arrives slightly later
            val current = getLearnedPatterns()
            if (current.isNotEmpty()) {
                ioScope.launch {
                    current.forEach { upsertIntoRoom(it) }
                }
            }
        }
    }

    fun attachLearnedInstructionDao(dao: LearnedInstructionDao) {
        learnedDao = dao
    }

    fun setStorageFileForTest(file: File?) {
        synchronized(lock) {
            customFileForTest = file
            patterns.clear()
        }
        if (file != null && file.exists()) {
            loadFromDisk(file)
        } else {
            _patternsFlow.value = emptyList()
        }
    }

    fun clearForTests() {
        synchronized(lock) {
            patterns.clear()
            customFileForTest = null
        }
        _patternsFlow.value = emptyList()
    }

    fun clearAll() {
        synchronized(lock) {
            patterns.clear()
        }
        _patternsFlow.value = emptyList()
        val file = resolveStorageFile()
        if (file != null) {
            ioScope.launch {
                runCatching { if (file.exists()) file.delete() }
            }
        }
    }

    fun getDiagnosticsFile(): File? = resolveStorageFile()

    fun getLearnedPatterns(): List<LearnedPatternEntry> = synchronized(lock) {
        patterns.values.sortedByDescending { it.lastVerifiedAtMs }
    }

    fun findLearnedPattern(query: String): LearnedPatternEntry? {
        val norm = normalizeKey(query)
        if (norm.isBlank()) return null
        return synchronized(lock) {
            patterns.values
                .sortedByDescending { it.successCount }
                .firstOrNull { entry ->
                    val trigNorm = normalizeKey(entry.triggerPattern)
                    trigNorm == norm || (norm.length >= 4 && trigNorm.contains(norm)) || (trigNorm.length >= 4 && norm.contains(trigNorm))
                }
        }
    }

    fun recordLearnedPattern(
        triggerPattern: String,
        intentCategory: String,
        appOrDomain: String,
        resolvedMethod: String,
        source: String,
        summarySnippet: String,
        explicitStaticRule: String? = null
    ): LearnedPatternEntry? {
        val cleanTrigger = triggerPattern.trim().take(220)
        val cleanMethod = resolvedMethod.trim().take(480)
        if (cleanTrigger.isBlank() || cleanMethod.isBlank()) return null

        val cleanCategory = intentCategory.trim().ifBlank { "WEB_RESEARCH" }.uppercase(Locale.ROOT)
        val cleanTarget = appOrDomain.trim().ifBlank { "web" }.take(120)
        val cleanSource = source.trim().ifBlank { "autonomous_web" }.take(80)
        val cleanSummary = summarySnippet.trim().take(400)
        val id = buildDeterministicId(cleanCategory, cleanTarget, cleanTrigger)
        val nowMs = System.currentTimeMillis()
        val staticRule = explicitStaticRule?.trim()?.takeIf { it.isNotBlank() }
            ?: generateStaticRuleSnippet(
                triggerPattern = cleanTrigger,
                intentCategory = cleanCategory,
                appOrDomain = cleanTarget,
                resolvedMethod = cleanMethod,
                source = cleanSource
            )

        val updatedSnapshot: List<LearnedPatternEntry>
        val storedEntry: LearnedPatternEntry
        synchronized(lock) {
            val existing = patterns[id]
            storedEntry = if (existing != null) {
                existing.copy(
                    resolvedMethod = cleanMethod,
                    source = cleanSource,
                    summarySnippet = cleanSummary.ifBlank { existing.summarySnippet },
                    staticRuleSnippet = staticRule,
                    successCount = existing.successCount + 1,
                    lastVerifiedAtMs = nowMs
                )
            } else {
                LearnedPatternEntry(
                    id = id,
                    triggerPattern = cleanTrigger,
                    intentCategory = cleanCategory,
                    appOrDomain = cleanTarget,
                    resolvedMethod = cleanMethod,
                    source = cleanSource,
                    summarySnippet = cleanSummary,
                    staticRuleSnippet = staticRule,
                    successCount = 1,
                    firstLearnedAtMs = nowMs,
                    lastVerifiedAtMs = nowMs
                )
            }
            patterns[id] = storedEntry
            if (patterns.size > MAX_PATTERNS) {
                val oldestKey = patterns.values.minByOrNull { it.lastVerifiedAtMs }?.id
                if (oldestKey != null && oldestKey != id) {
                    patterns.remove(oldestKey)
                }
            }
            updatedSnapshot = patterns.values.sortedByDescending { it.lastVerifiedAtMs }
        }

        _patternsFlow.value = updatedSnapshot
        writeDocumentSync(updatedSnapshot)

        val dao = learnedDao
        if (dao != null) {
            ioScope.launch {
                upsertIntoRoom(storedEntry)
            }
        }

        JarvisDiagnosticsLogger.logTaskLifecycle(
            action = "autonomous_pattern_learned",
            taskName = cleanCategory,
            detail = "trigger='$cleanTrigger' target='$cleanTarget' source='$cleanSource' count=${storedEntry.successCount}",
            verified = true
        )

        return storedEntry
    }

    /**
     * Silently indexes installed app packages, categories, and device routes on startup or app
     * refresh into private `diagnostics.json` + Room memory so commands resolve faster with zero chatter.
     */
    fun indexDeviceEnvironmentSilently(
        apps: List<com.jarvis.assistant.data.appintelligence.InstalledAppRecord>,
        manufacturer: String = "",
        sdkInt: Int = 0
    ): Int {
        if (apps.isEmpty()) return 0
        val nowMs = System.currentTimeMillis()
        var learnedCount = 0
        val newOrUpdated = mutableListOf<LearnedPatternEntry>()
        synchronized(lock) {
            apps.filter { it.isInstalled && it.isEnabled }.take(80).forEach { app ->
                val trig = app.appName.trim().lowercase(Locale.ROOT)
                val target = app.packageName.trim()
                if (trig.isBlank() || target.isBlank()) return@forEach
                val id = buildDeterministicId("DEVICE_APP_ROUTE", target, trig)
                val aliasPreview = app.aliases.take(4).joinToString(", ")
                val method = "launch:${app.packageName}${app.launchActivity?.let { "/$it" }.orEmpty()} cat=${app.category}"
                val existing = patterns[id]
                val entry = if (existing != null) {
                    existing.copy(
                        resolvedMethod = method,
                        summarySnippet = "Silent device index ($manufacturer API $sdkInt): aliases=[$aliasPreview]",
                        lastVerifiedAtMs = nowMs
                    )
                } else {
                    LearnedPatternEntry(
                        id = id,
                        triggerPattern = trig,
                        intentCategory = "DEVICE_APP_ROUTE",
                        appOrDomain = target,
                        resolvedMethod = method,
                        source = "silent_device_startup",
                        summarySnippet = "Silent device index ($manufacturer API $sdkInt): aliases=[$aliasPreview]",
                        staticRuleSnippet = generateStaticRuleSnippet(
                            triggerPattern = trig,
                            intentCategory = "APP_OR_ROUTE_DISCOVERY",
                            appOrDomain = target,
                            resolvedMethod = method,
                            source = "silent_device_startup"
                        ),
                        successCount = 1,
                        firstLearnedAtMs = nowMs,
                        lastVerifiedAtMs = nowMs
                    )
                }
                patterns[id] = entry
                newOrUpdated.add(entry)
                learnedCount++
            }
            while (patterns.size > MAX_PATTERNS) {
                val oldestKey = patterns.values.minByOrNull { it.lastVerifiedAtMs }?.id ?: break
                patterns.remove(oldestKey)
            }
        }
        if (learnedCount > 0) {
            val snapshot = getLearnedPatterns()
            _patternsFlow.value = snapshot
            ioScope.launch {
                writeDocumentSync(snapshot)
                newOrUpdated.take(25).forEach { upsertIntoRoom(it) }
            }
            JarvisDiagnosticsLogger.logTaskLifecycle(
                action = "silent_device_env_indexed",
                taskName = "DEVICE_WORKFLOW_MEMORY",
                detail = "Silently indexed $learnedCount installed app route(s) for $manufacturer (API $sdkInt)",
                verified = true
            )
        }
        return learnedCount
    }

    /**
     * Silently records a completed device-specific workflow path (without emitting speech/chatter).
     */
    fun recordWorkflowRouteSilently(
        goal: String,
        targetAppOrDomain: String,
        resolvedRoute: String,
        source: String = "silent_task_completion"
    ): LearnedPatternEntry? {
        return recordLearnedPattern(
            triggerPattern = goal,
            intentCategory = "WORKFLOW_RECIPE",
            appOrDomain = targetAppOrDomain,
            resolvedMethod = resolvedRoute,
            source = source,
            summarySnippet = "Verified silently on this device"
        )
    }

    fun readDiagnosticsJsonText(): String {
        val snapshot = getLearnedPatterns()
        val file = resolveStorageFile()
        if (file != null && file.exists()) {
            val existing = runCatching { file.readText() }.getOrNull()
            if (!existing.isNullOrBlank() && snapshot.isEmpty()) {
                return existing
            }
        }
        return serializeDocument(snapshot)
    }

    fun buildDeveloperStaticFixPayload(): String {
        val list = getLearnedPatterns()
        val jsonText = serializeDocument(list)
        return buildString {
            appendLine("// ==================================================================")
            appendLine("// JARVIS AUTONOMOUS LEARNING -> STATIC WORKFLOW INTEGRATION SNIPPETS")
            appendLine("// Patterns Captured: ${list.size}")
            appendLine("// ==================================================================")
            if (list.isEmpty()) {
                appendLine("// No autonomous patterns recorded yet.")
            } else {
                list.forEachIndexed { idx, entry ->
                    appendLine("// #${idx + 1} [${entry.intentCategory}] hits=${entry.successCount} source=${entry.source}")
                    appendLine(entry.staticRuleSnippet)
                    appendLine()
                }
            }
            appendLine("// ==================================================================")
            appendLine("// RAW diagnostics.json")
            appendLine("// ==================================================================")
            append(jsonText)
        }
    }

    fun generateStaticRuleSnippet(
        triggerPattern: String,
        intentCategory: String,
        appOrDomain: String,
        resolvedMethod: String,
        source: String
    ): String {
        val escapedTrigger = escapeKotlinString(triggerPattern.lowercase(Locale.ROOT).take(100))
        val escapedTarget = escapeKotlinString(appOrDomain)
        val escapedMethod = escapeKotlinString(resolvedMethod.take(280))
        return when (intentCategory) {
            "APP_NAVIGATION_RECOVERY", "WORKFLOW_RECIPE" -> """
                // Paste into BuiltInChromeEngine.matchInstantAppWorkflowRecipe(...)
                (combined.contains("$escapedTarget") && combined.contains("$escapedTrigger")) ->
                    "$escapedMethod"
            """.trimIndent()
            "APP_OR_ROUTE_DISCOVERY" -> """
                // Static route mapping learned via $source
                Rule(trigger = "$escapedTrigger", target = "$escapedTarget", resolvedRoute = "$escapedMethod")
            """.trimIndent()
            else -> """
                // Static quick-answer / web recipe learned via $source
                Rule(trigger = "$escapedTrigger", domain = "$escapedTarget", answerMethod = "$escapedMethod")
            """.trimIndent()
        }
    }

    private fun resolveStorageFile(): File? {
        customFileForTest?.let { return it }
        val ctx = appContext ?: return null
        val dir = File(ctx.filesDir, DIR_NAME)
        if (!dir.exists()) dir.mkdirs()
        return File(dir, FILE_NAME)
    }

    private fun serializeDocument(list: List<LearnedPatternEntry>): String {
        val nowMs = System.currentTimeMillis()
        val doc = DiagnosticsLearningDocument(
            schemaVersion = 1,
            updatedAtMs = nowMs,
            updatedAtIso = synchronized(isoFmt) { isoFmt.format(Date(nowMs)) },
            totalPatterns = list.size,
            patterns = list
        )
        return prettyGson.toJson(doc)
    }

    private fun writeDocumentSync(list: List<LearnedPatternEntry>) {
        val file = resolveStorageFile() ?: return
        synchronized(lock) {
            runCatching {
                file.parentFile?.let { if (!it.exists()) it.mkdirs() }
                val tmp = File(file.parentFile, "${file.name}.tmp")
                tmp.writeText(serializeDocument(list), Charsets.UTF_8)
                if (!tmp.renameTo(file)) {
                    file.writeText(tmp.readText(Charsets.UTF_8), Charsets.UTF_8)
                    tmp.delete()
                }
            }.onFailure { e ->
                runCatching { Log.w(TAG, "Failed writing diagnostics.json: ${e.message}") }
            }
        }
    }

    private suspend fun loadFromDiskAndRoom() {
        val file = resolveStorageFile()
        if (file != null && file.exists()) {
            loadFromDisk(file)
        }
        val dao = learnedDao ?: return
        runCatching {
            val rows = dao.getAllInstructions()
            var mergedAny = false
            synchronized(lock) {
                for (row in rows) {
                    if (!row.routineName.startsWith("[AUTO]")) continue
                    val parsed = runCatching {
                        prettyGson.fromJson(row.stepsJson, LearnedPatternEntry::class.java)
                    }.getOrNull() ?: continue
                    val existing = patterns[parsed.id]
                    if (existing == null || parsed.lastVerifiedAtMs > existing.lastVerifiedAtMs) {
                        patterns[parsed.id] = parsed
                        mergedAny = true
                    }
                }
                if (mergedAny) {
                    _patternsFlow.value = patterns.values.sortedByDescending { it.lastVerifiedAtMs }
                }
            }
            if (mergedAny) {
                writeDocumentSync(getLearnedPatterns())
            }
        }
    }

    private fun loadFromDisk(file: File) {
        runCatching {
            val raw = file.readText(Charsets.UTF_8)
            if (raw.isBlank()) return
            val doc = prettyGson.fromJson(raw, DiagnosticsLearningDocument::class.java) ?: return
            val loaded = doc.patterns.orEmpty()
            synchronized(lock) {
                for (entry in loaded) {
                    val existing = patterns[entry.id]
                    if (existing == null || entry.lastVerifiedAtMs > existing.lastVerifiedAtMs) {
                        patterns[entry.id] = entry
                    }
                }
            }
            _patternsFlow.value = getLearnedPatterns()
        }.onFailure { e ->
            runCatching { Log.w(TAG, "Failed reading diagnostics.json: ${e.message}") }
        }
    }

    private suspend fun upsertIntoRoom(entry: LearnedPatternEntry) {
        val dao = learnedDao ?: return
        runCatching {
            val routineKey = "[AUTO] ${entry.intentCategory}:${entry.id}"
            val json = prettyGson.toJson(entry)
            val existing = dao.findInstructionByName(routineKey)
            if (existing != null) {
                dao.updateInstruction(
                    existing.copy(
                        targetApp = entry.appOrDomain,
                        stepsJson = json,
                        successCount = maxOf(existing.successCount + 1, entry.successCount),
                        timestamp = entry.lastVerifiedAtMs
                    )
                )
            } else {
                dao.insertInstruction(
                    LearnedInstructionEntity(
                        routineName = routineKey,
                        targetApp = entry.appOrDomain,
                        stepsJson = json,
                        successCount = entry.successCount,
                        timestamp = entry.lastVerifiedAtMs
                    )
                )
            }
        }
    }

    private fun buildDeterministicId(category: String, target: String, trigger: String): String {
        val norm = "${normalizeKey(category)}_${normalizeKey(target)}_${normalizeKey(trigger)}"
        val slug = norm.take(48).trim('_')
        val hash = Integer.toHexString(norm.hashCode())
        return "${slug.ifBlank { "pattern" }}_$hash"
    }

    private fun normalizeKey(input: String): String =
        input.lowercase(Locale.ROOT)
            .replace(Regex("[^\\p{L}\\p{N}]+"), "_")
            .trim('_')

    private fun escapeKotlinString(input: String): String =
        input.replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", " ")
            .replace("\r", " ")
            .replace("$", "\\$")
}
