package com.jarvis.assistant.automation.knowledge

import com.jarvis.assistant.automation.state.CentralTaskState
import com.jarvis.assistant.data.memory.MemoryEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.min

/**
 * Authoritative, thread-safe coordinator for JARVIS's Visual Knowledge Graph & Living Orb sources.
 * Deduplicates nodes by canonical ID, ranks relevance against live user queries, tracks real tool/search/asset
 * lifecycles, and handles instant stale-source cleanup on voice interruptions.
 */
object KnowledgeGraphManager {

    private const val MAX_PROMINENT_ACTIVE = 4
    private const val MAX_ORBITAL_INDEXED = 8
    private const val MAX_RETAINED_TRANSIENT = 16
    private const val DONE_DISPLAY_WINDOW_MS = 3_200L
    private const val QUERY_DEBOUNCE_MIN_LENGTH = 3

    private val lock = Any()
    private val nodesById = LinkedHashMap<String, KnowledgeSourceNode>()

    private var nowProvider: () -> Long = { System.currentTimeMillis() }
    private var currentOrbState: LivingOrbState = LivingOrbState.IDLE
    private var currentQuery: String = ""
    private var currentStatusMessage: String = ""
    private var lastQueryEvalAtMs: Long = 0L
    private var lastEvaluatedQuery: String = ""
    private var interruptionSeq: Long = 0L
    private val settleScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var settleJob: Job? = null

    private val _snapshot = MutableStateFlow(KnowledgeGraphSnapshot())
    val snapshot: StateFlow<KnowledgeGraphSnapshot> = _snapshot.asStateFlow()

    private val _interruptionEvents = MutableSharedFlow<InterruptionSignal>(extraBufferCapacity = 8)
    val interruptionEvents: SharedFlow<InterruptionSignal> = _interruptionEvents.asSharedFlow()

    internal fun setClockForTests(provider: () -> Long) {
        synchronized(lock) {
            nowProvider = provider
        }
    }

    internal fun resetForTests() {
        synchronized(lock) {
            nodesById.clear()
            currentOrbState = LivingOrbState.IDLE
            currentQuery = ""
            currentStatusMessage = ""
            lastQueryEvalAtMs = 0L
            lastEvaluatedQuery = ""
            interruptionSeq = 0L
            settleJob?.cancel()
            settleJob = null
            nowProvider = { System.currentTimeMillis() }
            _snapshot.value = KnowledgeGraphSnapshot()
            KnowledgeGraphController.resetForTests()
        }
    }

    /**
     * Synchronizes real indexed user memories, conversation log stats, profile context, and active Gemini model.
     */
    fun syncIndexedContext(
        memories: List<MemoryEntity>,
        chatTurnCount: Int,
        userName: String,
        userLocation: String,
        language: String,
        aiModel: String
    ) {
        synchronized(lock) {
            val now = nowProvider()

            // Remove previously synced memory/context nodes whose underlying records no longer exist
            val validIds = HashSet<String>()

            val modelLabel = aiModel.trim().ifBlank { "gemini-live" }
            val modelId = "model:gemini_live"
            validIds.add(modelId)
            val existingModel = nodesById[modelId]
            nodesById[modelId] = KnowledgeSourceNode(
                id = modelId,
                type = SourceType.AI_MODEL,
                title = formatModelTitle(modelLabel),
                subtitle = "Live Multimodal Engine",
                status = existingModel?.status ?: SourceStatus.INDEXED,
                relevanceScore = existingModel?.relevanceScore ?: 0.72f,
                timestampMs = now,
                detail = "Active model: $modelLabel"
            )

            val cleanName = userName.trim()
            val cleanLocation = userLocation.trim()
            if (cleanName.isNotEmpty() || cleanLocation.isNotEmpty() || language.isNotBlank()) {
                val profileId = "file:user_profile"
                validIds.add(profileId)
                val existing = nodesById[profileId]
                val parts = listOfNotNull(
                    cleanName.takeIf { it.isNotEmpty() },
                    cleanLocation.takeIf { it.isNotEmpty() },
                    language.takeIf { it.isNotBlank() }?.let { "Lang: $it" }
                )
                nodesById[profileId] = KnowledgeSourceNode(
                    id = profileId,
                    type = SourceType.LOCAL_FILE,
                    title = "user-profile.ctx",
                    subtitle = parts.joinToString(" • ").take(56),
                    status = existing?.status ?: SourceStatus.INDEXED,
                    relevanceScore = existing?.relevanceScore ?: 0.65f,
                    timestampMs = now,
                    detail = parts.joinToString(" | ")
                )
            }

            if (chatTurnCount > 0) {
                val chatId = "file:conversation_history"
                validIds.add(chatId)
                val existing = nodesById[chatId]
                nodesById[chatId] = KnowledgeSourceNode(
                    id = chatId,
                    type = SourceType.LOCAL_FILE,
                    title = "session-context.log",
                    subtitle = "$chatTurnCount recent turns",
                    status = existing?.status ?: SourceStatus.INDEXED,
                    relevanceScore = existing?.relevanceScore ?: 0.60f,
                    timestampMs = now,
                    detail = "Sliding conversation context window ($chatTurnCount turns)"
                )
            }

            // Group memories by real category + retain newest individual entries for fine-grained matching
            val byCategory = memories.groupBy { it.category.ifBlank { MemoryEntity.CATEGORY_NOTES } }
            byCategory.forEach { (category, entries) ->
                val catId = "mem_cat:${category.lowercase(Locale.ROOT)}"
                validIds.add(catId)
                val existing = nodesById[catId]
                val preview = entries.take(2).joinToString(" · ") { it.key.ifBlank { it.value }.take(22) }
                nodesById[catId] = KnowledgeSourceNode(
                    id = catId,
                    type = SourceType.CONVERSATION_MEMORY,
                    title = "${category.lowercase(Locale.ROOT)}.mem",
                    subtitle = "${entries.size} saved • $preview".take(56),
                    status = existing?.status ?: SourceStatus.INDEXED,
                    relevanceScore = existing?.relevanceScore ?: 0.58f,
                    timestampMs = entries.maxOfOrNull { it.timestamp } ?: now,
                    detail = entries.take(4).joinToString("\n") { "• ${it.key}: ${it.value}" }
                )
            }

            memories.sortedByDescending { it.timestamp }.take(8).forEach { mem ->
                val memId = "mem:${mem.id}"
                validIds.add(memId)
                val existing = nodesById[memId]
                nodesById[memId] = KnowledgeSourceNode(
                    id = memId,
                    type = SourceType.CONVERSATION_MEMORY,
                    title = mem.key.ifBlank { mem.category }.take(28),
                    subtitle = mem.value.take(56),
                    status = existing?.status ?: SourceStatus.INDEXED,
                    relevanceScore = existing?.relevanceScore ?: 0.55f,
                    timestampMs = mem.timestamp,
                    detail = "${mem.category}: ${mem.rawText}"
                )
            }

            // Prune deleted memory/context nodes while keeping runtime WEB/TOOL/ASSET nodes intact
            val iterator = nodesById.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                val key = entry.key
                val isSyncedContextKey = key.startsWith("mem:") ||
                    key.startsWith("mem_cat:") ||
                    key == "file:user_profile" ||
                    key == "file:conversation_history" ||
                    key == "model:gemini_live"
                if (isSyncedContextKey && key !in validIds) {
                    iterator.remove()
                }
            }

            emitSnapshotLocked(now)
        }
    }

    /**
     * Upserts or updates any node cleanly with ID-based deduplication.
     */
    fun upsertSource(node: KnowledgeSourceNode) {
        synchronized(lock) {
            val now = nowProvider()
            upsertLocked(node, now)
            emitSnapshotLocked(now)
        }
    }

    /**
     * Convenience hook when a tool, search, or asset fetch begins.
     */
    fun onSourceFetching(
        id: String,
        type: SourceType,
        title: String,
        subtitle: String = "Fetching...",
        detail: String = "",
        relevanceScore: Float = 0.94f,
        iconKey: String = "",
        iconDataUri: String = "",
        domain: String = ""
    ) {
        synchronized(lock) {
            val now = nowProvider()
            val existing = nodesById[id]
            upsertLocked(
                KnowledgeSourceNode(
                    id = id,
                    type = type,
                    title = title,
                    subtitle = subtitle,
                    status = SourceStatus.FETCHING,
                    relevanceScore = relevanceScore.coerceIn(0f, 1f),
                    timestampMs = now,
                    detail = detail,
                    iconKey = iconKey.ifBlank { existing?.iconKey.orEmpty() },
                    iconDataUri = iconDataUri.ifBlank { existing?.iconDataUri.orEmpty() },
                    domain = domain.ifBlank { existing?.domain.orEmpty() }
                ),
                now
            )
            emitSnapshotLocked(now)
        }
    }

    /**
     * Marks a source actively engaged in reasoning or execution.
     */
    fun onSourceActive(
        id: String,
        type: SourceType,
        title: String,
        subtitle: String = "",
        detail: String = "",
        relevanceScore: Float = 0.90f,
        iconKey: String = "",
        iconDataUri: String = "",
        domain: String = ""
    ) {
        synchronized(lock) {
            val now = nowProvider()
            val existing = nodesById[id]
            upsertLocked(
                KnowledgeSourceNode(
                    id = id,
                    type = type,
                    title = title,
                    subtitle = subtitle,
                    status = SourceStatus.ACTIVE,
                    relevanceScore = relevanceScore.coerceIn(0f, 1f),
                    timestampMs = now,
                    detail = detail,
                    iconKey = iconKey.ifBlank { existing?.iconKey.orEmpty() },
                    iconDataUri = iconDataUri.ifBlank { existing?.iconDataUri.orEmpty() },
                    domain = domain.ifBlank { existing?.domain.orEmpty() }
                ),
                now
            )
            emitSnapshotLocked(now)
        }
    }

    /**
     * Marks a known source completed with optional summary subtitle and resolved icon metadata.
     */
    fun onSourceDone(
        id: String,
        summarySubtitle: String? = null,
        type: SourceType = SourceType.CONNECTED_TOOL,
        title: String = id.substringAfter(':').ifBlank { id },
        iconKey: String = "",
        iconDataUri: String = "",
        domain: String = "",
        overrideTitle: String? = null
    ) {
        synchronized(lock) {
            val now = nowProvider()
            val existing = nodesById[id]
            val base = existing ?: KnowledgeSourceNode(
                id = id,
                type = type,
                title = title,
                relevanceScore = 0.86f,
                iconKey = iconKey,
                iconDataUri = iconDataUri,
                domain = domain
            )
            nodesById[id] = base.copy(
                title = overrideTitle?.takeIf { it.isNotBlank() }?.take(40) ?: base.title,
                status = SourceStatus.DONE,
                subtitle = summarySubtitle?.takeIf { it.isNotBlank() }?.take(64) ?: base.subtitle,
                iconKey = iconKey.ifBlank { base.iconKey },
                iconDataUri = iconDataUri.ifBlank { base.iconDataUri },
                domain = domain.ifBlank { base.domain },
                timestampMs = now
            )
            emitSnapshotLocked(now)
        }
    }

    /**
     * Updates only a node's resolved iconDataUri (e.g. after background favicon fetch) without altering status.
     */
    fun updateNodeIconDataUri(nodeId: String, iconDataUri: String, domain: String = "") {
        if (iconDataUri.isBlank()) return
        synchronized(lock) {
            val existing = nodesById[nodeId] ?: return
            if (existing.iconDataUri == iconDataUri) return
            nodesById[nodeId] = existing.copy(
                iconDataUri = iconDataUri,
                domain = domain.ifBlank { existing.domain }
            )
            emitSnapshotLocked(nowProvider())
        }
    }

    /**
     * Creates or updates a live `.md` command/task note immediately when the user speaks a request,
     * keeping the note visible while working and settling cleanly when done.
     */
    fun upsertCommandNote(
        commandText: String,
        status: SourceStatus = SourceStatus.ACTIVE,
        summarySubtitle: String? = null
    ) {
        val clean = commandText.trim()
        if (clean.length < 3) return
        val tokens = tokenize(clean).take(2)
        val slug = if (tokens.isNotEmpty()) tokens.joinToString("_").take(20) else "command"
        val noteTitle = "${slug}.md"
        val sub = (summarySubtitle?.takeIf { it.isNotBlank() } ?: clean)
            .replace(Regex("https?://\\S+"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(58)
            .ifBlank { "Task active" }

        synchronized(lock) {
            val now = nowProvider()
            upsertLocked(
                KnowledgeSourceNode(
                    id = "note:live_command",
                    type = SourceType.LOCAL_FILE,
                    title = noteTitle,
                    subtitle = sub,
                    status = status,
                    relevanceScore = if (status == SourceStatus.ACTIVE || status == SourceStatus.FETCHING) 0.96f else 0.88f,
                    timestampMs = now,
                    detail = clean.take(180),
                    iconKey = "note"
                ),
                now
            )
            emitSnapshotLocked(now)
        }
    }

    /**
     * Marks a known (or ad-hoc) source as errored.
     */
    fun onSourceError(
        id: String,
        errorSubtitle: String,
        type: SourceType = SourceType.CONNECTED_TOOL,
        title: String = id,
        iconKey: String = "",
        iconDataUri: String = "",
        domain: String = ""
    ) {
        synchronized(lock) {
            val now = nowProvider()
            val existing = nodesById[id]
            val base = existing ?: KnowledgeSourceNode(
                id = id,
                type = type,
                title = title,
                relevanceScore = 0.85f,
                iconKey = iconKey,
                iconDataUri = iconDataUri,
                domain = domain
            )
            nodesById[id] = base.copy(
                status = SourceStatus.ERROR,
                subtitle = errorSubtitle.take(64),
                iconKey = iconKey.ifBlank { base.iconKey },
                iconDataUri = iconDataUri.ifBlank { base.iconDataUri },
                domain = domain.ifBlank { base.domain },
                timestampMs = now
            )
            emitSnapshotLocked(now)
        }
    }

    /**
     * Scores existing indexed nodes against live user query text and activates top relevant matches.
     * Enforces lightweight length/time throttling so streaming STT chunks don't spam updates.
     */
    fun activateForUserQuery(query: String, force: Boolean = false) {
        val cleanQuery = query.trim()
        if (cleanQuery.length < QUERY_DEBOUNCE_MIN_LENGTH && !force) return

        synchronized(lock) {
            val now = nowProvider()
            if (!force && cleanQuery.equals(lastEvaluatedQuery, ignoreCase = true) && (now - lastQueryEvalAtMs) < 65L) {
                return
            }
            lastEvaluatedQuery = cleanQuery
            lastQueryEvalAtMs = now
            currentQuery = cleanQuery

            val queryTokens = tokenize(cleanQuery)
            // Keep AI engine active while processing user intent
            nodesById["model:gemini_live"]?.let { modelNode ->
                nodesById["model:gemini_live"] = modelNode.copy(
                    status = SourceStatus.ACTIVE,
                    relevanceScore = 0.96f,
                    timestampMs = now
                )
            }

            if (queryTokens.isNotEmpty()) {
                val scored = mutableListOf<Pair<String, Float>>()
                nodesById.forEach { (id, node) ->
                    if (id == "model:gemini_live") return@forEach
                    if (node.status == SourceStatus.FETCHING || node.status == SourceStatus.ERROR) return@forEach

                    val score = computeRelevance(queryTokens, node, now)
                    scored.add(id to score)
                }

                // Activate top matching memories/context nodes above threshold; demote non-matching ACTIVE synced nodes
                val topMatches = scored
                    .filter { it.second >= 0.30f }
                    .sortedByDescending { it.second }
                    .take(3)
                    .toMap()

                scored.forEach { (id, score) ->
                    val current = nodesById[id] ?: return@forEach
                    val isSyncedMemoryOrFile = id.startsWith("mem:") || id.startsWith("mem_cat:") || id.startsWith("file:")
                    if (id in topMatches) {
                        nodesById[id] = current.copy(
                            status = SourceStatus.ACTIVE,
                            relevanceScore = topMatches[id] ?: score
                        )
                    } else if (isSyncedMemoryOrFile && current.status == SourceStatus.ACTIVE) {
                        nodesById[id] = current.copy(
                            status = SourceStatus.INDEXED,
                            relevanceScore = score.coerceAtLeast(0.35f)
                        )
                    } else {
                        nodesById[id] = current.copy(
                            relevanceScore = maxOf(score, if (isSyncedMemoryOrFile) 0.35f else current.relevanceScore * 0.9f)
                        )
                    }
                }
            }

            emitSnapshotLocked(now)
        }
    }

    /**
     * Reflects running background tasks from [CentralTaskStateManager] as live asset/tool nodes.
     */
    fun syncActiveCentralTask(task: CentralTaskState?) {
        synchronized(lock) {
            val now = nowProvider()
            if (task == null) {
                // Demote stale fetching central-task nodes if they vanished without explicit completion
                nodesById.entries.forEach { entry ->
                    if (entry.key.startsWith("task:") && entry.value.status == SourceStatus.FETCHING) {
                        entry.setValue(entry.value.copy(status = SourceStatus.DONE, timestampMs = now))
                    }
                }
                emitSnapshotLocked(now)
                return
            }

            val id = "task:${task.taskId}"
            val type = if (task.intent.contains("VIDEO", ignoreCase = true) || task.intent.contains("WEBSITE", ignoreCase = true)) {
                SourceType.GENERATED_ASSET
            } else {
                SourceType.CONNECTED_TOOL
            }
            val status = when {
                task.state.isActiveWork -> SourceStatus.FETCHING
                task.state.name == "SUCCESS" -> SourceStatus.DONE
                task.state.name == "FAILED" -> SourceStatus.ERROR
                else -> SourceStatus.INDEXED
            }
            upsertLocked(
                KnowledgeSourceNode(
                    id = id,
                    type = type,
                    title = task.command.take(32).ifBlank { task.intent.lowercase(Locale.ROOT) },
                    subtitle = "${task.progressPercent}% • ${task.currentStep}".take(60),
                    status = status,
                    relevanceScore = if (task.state.isActiveWork) 0.98f else 0.72f,
                    timestampMs = task.updatedAtMs.takeIf { it > 0L } ?: now,
                    detail = "${task.intent}: ${task.command}"
                ),
                now
            )
            emitSnapshotLocked(now)
        }
    }

    /**
     * Updates the current Living Orb visual state cleanly.
     */
    fun setOrbState(state: LivingOrbState, statusMessage: String = "") {
        synchronized(lock) {
            val now = nowProvider()
            currentOrbState = state
            if (statusMessage.isNotBlank() || state == LivingOrbState.IDLE || state == LivingOrbState.LISTENING) {
                currentStatusMessage = statusMessage
            }
            if (state == LivingOrbState.ERROR) {
                nodesById["model:gemini_live"]?.let { model ->
                    nodesById["model:gemini_live"] = model.copy(
                        status = SourceStatus.ERROR,
                        subtitle = statusMessage.ifBlank { "Connection interrupted" }.take(56),
                        timestampMs = now
                    )
                }
            } else if (state == LivingOrbState.LISTENING || state == LivingOrbState.IDLE) {
                nodesById["model:gemini_live"]?.let { model ->
                    if (model.status == SourceStatus.ERROR) {
                        nodesById["model:gemini_live"] = model.copy(
                            status = SourceStatus.INDEXED,
                            subtitle = "Live Multimodal Engine",
                            timestampMs = now
                        )
                    }
                }
            }
            emitSnapshotLocked(now)
        }
    }

    /**
     * Handles voice barge-in or server interruption: cancels stale FETCHING/ACTIVE sources immediately
     * so no outdated tool/search clutter lingers across user turns, and emits an interruption ripple signal.
     */
    fun onInterrupted(reason: String = "User interrupted") {
        val signal: InterruptionSignal
        synchronized(lock) {
            val now = nowProvider()
            currentOrbState = LivingOrbState.INTERRUPTED
            currentStatusMessage = reason.take(64)
            currentQuery = ""
            lastEvaluatedQuery = ""

            nodesById.entries.forEach { entry ->
                val node = entry.value
                when {
                    node.id == "model:gemini_live" -> {
                        entry.setValue(node.copy(status = SourceStatus.INDEXED, timestampMs = now))
                    }
                    node.status == SourceStatus.FETCHING -> {
                        // Cancel in-flight fetch cleanly so orb reflects immediate readiness for new speech
                        entry.setValue(
                            node.copy(
                                status = SourceStatus.INDEXED,
                                subtitle = "Interrupted • Cancelled",
                                timestampMs = now
                            )
                        )
                    }
                    node.status == SourceStatus.ACTIVE -> {
                        entry.setValue(node.copy(status = SourceStatus.INDEXED, timestampMs = now))
                    }
                }
            }

            interruptionSeq++
            signal = InterruptionSignal(
                reason = reason,
                timestampMs = now,
                sequence = interruptionSeq
            )
            emitSnapshotLocked(now)
        }
        _interruptionEvents.tryEmit(signal)
    }

    /**
     * Settles transient active sources back to INDEXED at the end of a turn while keeping recent DONE
     * nodes inspectable inside the bottom sheet.
     */
    fun onTurnFinished() {
        synchronized(lock) {
            val now = nowProvider()
            currentQuery = ""
            lastEvaluatedQuery = ""
            nodesById.entries.forEach { entry ->
                val node = entry.value
                when {
                    node.status == SourceStatus.ACTIVE -> {
                        entry.setValue(node.copy(status = SourceStatus.INDEXED))
                    }
                    node.status == SourceStatus.FETCHING && !node.id.startsWith("task:") -> {
                        entry.setValue(node.copy(status = SourceStatus.INDEXED))
                    }
                    node.status == SourceStatus.DONE && (now - node.timestampMs) > DONE_DISPLAY_WINDOW_MS -> {
                        entry.setValue(node.copy(status = SourceStatus.INDEXED))
                    }
                    node.status == SourceStatus.ERROR && (now - node.timestampMs) > DONE_DISPLAY_WINDOW_MS * 2 -> {
                        entry.setValue(node.copy(status = SourceStatus.INDEXED))
                    }
                }
            }
            emitSnapshotLocked(now)
        }
    }

    /**
     * Automatically generates and connects a contextual `.md` note node from a live conversation turn
     * so relevant notes appear dynamically when discussed and stay hidden/indexed when idle.
     */
    fun recordAutoGeneratedTurnNote(
        userText: String,
        assistantText: String,
        preferredIconKey: String = "note"
    ): KnowledgeSourceNode? {
        val cleanUser = userText.trim()
        val cleanReply = assistantText.trim()
        if (cleanUser.length < 4 && cleanReply.length < 8) return null

        val combined = "$cleanUser $cleanReply".trim()
        val lower = combined.lowercase(Locale.ROOT)
        val trivialSet = setOf("hi", "hello", "hey", "hey jarvis", "jarvis", "ok", "okay", "thanks", "thank you", "yes", "no")
        if (cleanUser.lowercase(Locale.ROOT) in trivialSet && cleanReply.length < 24) return null

        val topicTokens = tokenize(cleanUser.ifBlank { cleanReply }).take(2)
        val slug = if (topicTokens.isNotEmpty()) {
            topicTokens.joinToString("_").take(22)
        } else {
            "turn_context"
        }
        val title = "${slug}.md"
        val summary = cleanReply.ifBlank { cleanUser }.replace(Regex("\\s+"), " ").take(60)
        val detailText = buildString {
            if (cleanUser.isNotBlank()) append("User: ").append(cleanUser.take(140)).append('\n')
            if (cleanReply.isNotBlank()) append("JARVIS: ").append(cleanReply.take(220))
        }.trim()

        val inferredIcon = when {
            preferredIconKey != "note" && preferredIconKey.isNotBlank() -> preferredIconKey
            lower.contains("weather") || lower.contains("temperature") || lower.contains("rain") -> "weather"
            lower.contains("youtube") || lower.contains("video") -> "youtube"
            lower.contains("whatsapp") || lower.contains("message") -> "whatsapp"
            lower.contains("meeting") || lower.contains("schedule") || lower.contains("calendar") || lower.contains("alarm") -> "calendar"
            lower.contains("search") || lower.contains("news") || lower.contains("price") -> "web"
            else -> "note"
        }

        val node = synchronized(lock) {
            val now = nowProvider()
            val noteNode = KnowledgeSourceNode(
                id = "note:$slug",
                type = SourceType.LOCAL_FILE,
                title = title,
                subtitle = summary,
                status = SourceStatus.DONE,
                relevanceScore = 0.88f,
                timestampMs = now,
                detail = detailText,
                iconKey = inferredIcon
            )
            upsertLocked(noteNode, now)
            emitSnapshotLocked(now)
            noteNode
        }
        return node
    }

    fun getAllSources(): List<KnowledgeSourceNode> {
        synchronized(lock) {
            return nodesById.values
                .sortedWith(
                    compareByDescending<KnowledgeSourceNode> { it.status.priorityOrder }
                        .thenByDescending { it.relevanceScore }
                        .thenByDescending { it.timestampMs }
                )
        }
    }

    fun toJson(): String = _snapshot.value.toJsonString()

    private fun sanitizeNodeField(raw: String, fallbackDomain: String): String {
        if (raw.isBlank()) return ""
        val cleanDomain = fallbackDomain.trim().removePrefix("www.")
        val urlRegex = Regex("https?://[^\\s]+", RegexOption.IGNORE_CASE)
        if (!urlRegex.containsMatchIn(raw)) return raw.trim()
        val stripped = raw
            .replace(urlRegex, cleanDomain)
            .replace(Regex(" {2,}"), " ")
            .trim()
        return if (stripped.isBlank() && cleanDomain.isNotEmpty()) cleanDomain else stripped
    }

    private fun upsertLocked(node: KnowledgeSourceNode, now: Long) {
        val normalizedId = node.id.trim().ifBlank {
            "${node.type.name.lowercase(Locale.ROOT)}:${node.title.lowercase(Locale.ROOT)}"
        }
        val cleanTitle = sanitizeNodeField(node.title, node.domain).ifBlank { node.type.displayName }.take(40)
        val cleanSub = sanitizeNodeField(node.subtitle, node.domain).take(64)
        val cleanNode = node.copy(
            id = normalizedId,
            title = cleanTitle,
            subtitle = cleanSub,
            relevanceScore = node.relevanceScore.coerceIn(0f, 1f),
            timestampMs = node.timestampMs.takeIf { it > 0L } ?: now
        )
        nodesById[normalizedId] = cleanNode
        pruneTransientLocked()
    }

    private fun pruneTransientLocked() {
        val transient = nodesById.values.filter {
            it.type == SourceType.WEB_SEARCH ||
                it.type == SourceType.CONNECTED_TOOL ||
                it.type == SourceType.GENERATED_ASSET
        }
        if (transient.size <= MAX_RETAINED_TRANSIENT) return

        val toRemove = transient
            .filter { it.status != SourceStatus.FETCHING && it.status != SourceStatus.ACTIVE }
            .sortedBy { it.timestampMs }
            .take(transient.size - MAX_RETAINED_TRANSIENT)
        toRemove.forEach { nodesById.remove(it.id) }
    }

    private fun emitSnapshotLocked(now: Long) {
        val allNodes = nodesById.values.toList()

        val active = allNodes
            .filter {
                it.status == SourceStatus.FETCHING ||
                    it.status == SourceStatus.ACTIVE ||
                    it.status == SourceStatus.ERROR ||
                    (it.status == SourceStatus.DONE && (now - it.timestampMs) <= DONE_DISPLAY_WINDOW_MS)
            }
            .sortedWith(
                compareByDescending<KnowledgeSourceNode> { it.status.priorityOrder }
                    .thenByDescending { it.relevanceScore }
                    .thenByDescending { it.timestampMs }
            )
            .take(MAX_PROMINENT_ACTIVE)

        val activeIds = active.map { it.id }.toSet()

        val indexed = allNodes
            .filter { it.id !in activeIds }
            .sortedWith(
                compareByDescending<KnowledgeSourceNode> { it.relevanceScore }
                    .thenByDescending { it.timestampMs }
            )
            .take(MAX_ORBITAL_INDEXED)

        val nextSnapshot = KnowledgeGraphSnapshot(
            orbState = currentOrbState,
            activeSources = active,
            indexedSources = indexed,
            totalLayerCount = allNodes.size,
            activeQuery = currentQuery,
            statusMessage = currentStatusMessage,
            updatedAtMs = now
        )
        _snapshot.value = nextSnapshot
        KnowledgeGraphController.syncFromManagerSnapshot(nextSnapshot)

        val hasEphemeralDoneOrErr = active.any { it.status == SourceStatus.DONE || it.status == SourceStatus.ERROR }
        if (hasEphemeralDoneOrErr) {
            settleJob?.cancel()
            settleJob = settleScope.launch {
                delay(DONE_DISPLAY_WINDOW_MS + 150L)
                onTurnFinished()
            }
        }
    }

    private fun tokenize(text: String): Set<String> {
        val stopWords = setOf(
            "the", "and", "for", "with", "that", "this", "what", "when", "where",
            "who", "how", "can", "you", "please", "jarvis", "hey", "are", "was",
            "from", "about", "into", "your", "have", "has", "will"
        )
        return text.lowercase(Locale.ROOT)
            .split(Regex("[^\\p{L}\\p{N}]+"))
            .asSequence()
            .map { it.trim() }
            .filter { it.length >= 3 && it !in stopWords }
            .toSet()
    }

    private fun computeRelevance(queryTokens: Set<String>, node: KnowledgeSourceNode, now: Long): Float {
        val haystack = "${node.title} ${node.subtitle} ${node.detail} ${node.type.displayName}".lowercase(Locale.ROOT)
        var hits = 0
        for (token in queryTokens) {
            if (haystack.contains(token)) {
                hits++
            }
        }
        val overlap = if (queryTokens.isEmpty()) 0f else hits.toFloat() / min(queryTokens.size, 3).toFloat()
        val ageMs = (now - node.timestampMs).coerceAtLeast(0L)
        val recencyBoost = when {
            ageMs < 60_000L -> 0.16f
            ageMs < 3_600_000L -> 0.08f
            else -> 0.02f
        }
        return (overlap.coerceIn(0f, 0.84f) + if (hits > 0) recencyBoost else 0f).coerceIn(0f, 1f)
    }

    private fun formatModelTitle(rawModel: String): String {
        val clean = rawModel.substringAfterLast('/')
        return clean.take(26).ifBlank { "gemini-live" }
    }
}
