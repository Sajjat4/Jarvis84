package com.jarvis.assistant.automation.knowledge

import com.jarvis.assistant.data.memory.MemoryEntity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

/**
 * Canonical categories for [SourceNode] objects orbiting the 3D Living Orb.
 */
enum class SourceNodeCategory(
    val wireTag: String,
    val displayName: String,
    val accentHex: String
) {
    LOCAL_NOTE("md", "Local Note", "#38BDF8"),
    WEB_RESULT("web", "Web Result", "#60A5FA"),
    MEMORY("mem", "Memory", "#A78BFA"),
    CONNECTED_TOOL("tool", "Tool", "#34D399"),
    AI_MODEL("ai", "AI Core", "#FBBF24"),
    GENERATED_ASSET("asset", "Asset", "#F472B6");

    companion object {
        fun fromSourceType(type: SourceType): SourceNodeCategory = when (type) {
            SourceType.LOCAL_FILE -> LOCAL_NOTE
            SourceType.WEB_SEARCH -> WEB_RESULT
            SourceType.CONVERSATION_MEMORY -> MEMORY
            SourceType.CONNECTED_TOOL -> CONNECTED_TOOL
            SourceType.AI_MODEL -> AI_MODEL
            SourceType.GENERATED_ASSET -> GENERATED_ASSET
        }
    }
}

/**
 * Data-driven orbital source node rendered around JARVIS's 3D Living Orb.
 */
data class SourceNode(
    val id: String,
    val category: SourceNodeCategory,
    val title: String,
    val subtitle: String = "",
    val status: SourceStatus = SourceStatus.INDEXED,
    val relevance: Float = 0.5f,
    val orbitLayer: Int = 1, // 0 = prominent satellite card + mini-orb, 1 = orbital drifting context label
    val timestampMs: Long = System.currentTimeMillis(),
    val detail: String = "",
    val iconKey: String = "",
    val iconDataUri: String = "",
    val domain: String = ""
) {
    fun toKnowledgeSourceNode(): KnowledgeSourceNode {
        val mappedType = when (category) {
            SourceNodeCategory.LOCAL_NOTE -> SourceType.LOCAL_FILE
            SourceNodeCategory.WEB_RESULT -> SourceType.WEB_SEARCH
            SourceNodeCategory.MEMORY -> SourceType.CONVERSATION_MEMORY
            SourceNodeCategory.CONNECTED_TOOL -> SourceType.CONNECTED_TOOL
            SourceNodeCategory.AI_MODEL -> SourceType.AI_MODEL
            SourceNodeCategory.GENERATED_ASSET -> SourceType.GENERATED_ASSET
        }
        return KnowledgeSourceNode(
            id = id,
            type = mappedType,
            title = title,
            subtitle = subtitle,
            status = status,
            relevanceScore = relevance,
            timestampMs = timestampMs,
            detail = detail,
            iconKey = iconKey,
            iconDataUri = iconDataUri,
            domain = domain
        )
    }

    fun toJsonString(): String {
        val resolvedIcon = toKnowledgeSourceNode().resolvedIconKey()
        return buildString {
            append('{')
            append("\"id\":\"").append(escapeJson(id)).append("\",")
            append("\"category\":\"").append(category.name).append("\",")
            append("\"tag\":\"").append(escapeJson(category.wireTag)).append("\",")
            append("\"icon\":\"").append(escapeJson(resolvedIcon)).append("\",")
            if (iconDataUri.isNotBlank()) {
                append("\"iconUri\":\"").append(escapeJson(iconDataUri)).append("\",")
            }
            if (domain.isNotBlank()) {
                append("\"domain\":\"").append(escapeJson(domain)).append("\",")
            }
            append("\"title\":\"").append(escapeJson(title)).append("\",")
            append("\"subtitle\":\"").append(escapeJson(subtitle)).append("\",")
            append("\"status\":\"").append(status.wireKey).append("\",")
            append("\"relevance\":").append(String.format(Locale.US, "%.2f", relevance.coerceIn(0f, 1f))).append(',')
            append("\"orbitLayer\":").append(orbitLayer).append(',')
            append("\"accent\":\"").append(category.accentHex).append("\",")
            append("\"ts\":").append(timestampMs)
            append('}')
        }
    }

    companion object {
        fun fromKnowledgeSourceNode(node: KnowledgeSourceNode, orbitLayer: Int): SourceNode {
            return SourceNode(
                id = node.id,
                category = SourceNodeCategory.fromSourceType(node.type),
                title = node.title,
                subtitle = node.subtitle,
                status = node.status,
                relevance = node.relevanceScore,
                orbitLayer = orbitLayer,
                timestampMs = node.timestampMs,
                detail = node.detail,
                iconKey = node.resolvedIconKey(),
                iconDataUri = node.iconDataUri,
                domain = node.domain
            )
        }
    }
}

/**
 * Data-driven KnowledgeGraphController for JARVIS.
 * Dynamically maintains up to [MAX_ACTIVE_NODES] (12) active [SourceNode] objects
 * representing local notes, web results, memories, tools, and AI context around the 3D Orb.
 */
object KnowledgeGraphController {

    const val MAX_ACTIVE_NODES = 12
    const val MAX_FEATURED_NODES = 4

    private val lock = Any()
    private val nodePool = LinkedHashMap<String, SourceNode>()

    private val _activeNodes = MutableStateFlow<List<SourceNode>>(emptyList())
    val activeNodes: StateFlow<List<SourceNode>> = _activeNodes.asStateFlow()

    private val _activeCount = MutableStateFlow(0)
    val activeCount: StateFlow<Int> = _activeCount.asStateFlow()

    fun addOrUpdateNode(node: SourceNode) {
        synchronized(lock) {
            upsertLocked(node)
            enforceMaxNodesLocked()
            publishLocked()
        }
    }

    fun addOrUpdateNodes(nodes: Collection<SourceNode>) {
        synchronized(lock) {
            nodes.forEach { upsertLocked(it) }
            enforceMaxNodesLocked()
            publishLocked()
        }
    }

    fun updateNodeStatus(id: String, status: SourceStatus, subtitle: String? = null) {
        synchronized(lock) {
            val existing = nodePool[id] ?: return
            nodePool[id] = existing.copy(
                status = status,
                subtitle = subtitle?.take(64) ?: existing.subtitle,
                timestampMs = System.currentTimeMillis()
            )
            publishLocked()
        }
    }

    fun removeNode(id: String) {
        synchronized(lock) {
            if (nodePool.remove(id) != null) {
                publishLocked()
            }
        }
    }

    /**
     * Synchronizes verified real context (local notes/files, web results, memories, tools)
     * from [KnowledgeGraphManager] while enforcing a strict maximum of [MAX_ACTIVE_NODES] (12).
     */
    fun syncFromManagerSnapshot(snapshot: KnowledgeGraphSnapshot) {
        synchronized(lock) {
            nodePool.clear()
            snapshot.activeSources.take(MAX_FEATURED_NODES).forEach { src ->
                upsertLocked(SourceNode.fromKnowledgeSourceNode(src, orbitLayer = 0))
            }
            val remaining = (MAX_ACTIVE_NODES - nodePool.size).coerceAtLeast(0)
            snapshot.indexedSources.take(remaining).forEach { src ->
                upsertLocked(SourceNode.fromKnowledgeSourceNode(src, orbitLayer = 1))
            }
            enforceMaxNodesLocked()
            publishLocked()
        }
    }

    /**
     * Convenience helper for binding local notes, memories, and web/tool results directly
     * into the 12-node active orbital ring.
     */
    fun bindActiveAiContext(
        memories: List<MemoryEntity>,
        localNotes: List<Pair<String, String>> = emptyList(),
        webResults: List<Pair<String, String>> = emptyList()
    ) {
        val batch = ArrayList<SourceNode>(MAX_ACTIVE_NODES)
        webResults.forEachIndexed { idx, (title, summary) ->
            batch.add(
                SourceNode(
                    id = "web:${title.lowercase(Locale.ROOT).take(24)}_$idx",
                    category = SourceNodeCategory.WEB_RESULT,
                    title = title,
                    subtitle = summary,
                    status = SourceStatus.ACTIVE,
                    relevance = 0.92f,
                    orbitLayer = 0
                )
            )
        }
        localNotes.forEachIndexed { idx, (fileName, preview) ->
            batch.add(
                SourceNode(
                    id = "note:${fileName.lowercase(Locale.ROOT).take(24)}_$idx",
                    category = SourceNodeCategory.LOCAL_NOTE,
                    title = fileName,
                    subtitle = preview,
                    status = SourceStatus.ACTIVE,
                    relevance = 0.85f,
                    orbitLayer = if (batch.size < MAX_FEATURED_NODES) 0 else 1
                )
            )
        }
        memories.forEach { mem ->
            batch.add(
                SourceNode(
                    id = "mem:${mem.id}",
                    category = SourceNodeCategory.MEMORY,
                    title = mem.key.ifBlank { mem.category },
                    subtitle = mem.value,
                    status = SourceStatus.INDEXED,
                    relevance = 0.72f,
                    orbitLayer = 1,
                    timestampMs = mem.timestamp,
                    detail = mem.rawText
                )
            )
        }
        addOrUpdateNodes(batch)
    }

    fun onInterrupted() {
        synchronized(lock) {
            nodePool.entries.forEach { entry ->
                val current = entry.value
                if (current.status == SourceStatus.FETCHING || current.status == SourceStatus.ACTIVE) {
                    entry.setValue(
                        current.copy(
                            status = SourceStatus.INDEXED,
                            orbitLayer = 1
                        )
                    )
                }
            }
            publishLocked()
        }
    }

    fun toJsonArrayString(): String {
        synchronized(lock) {
            val ordered = orderedNodesLocked()
            return buildString {
                append('[')
                ordered.forEachIndexed { index, node ->
                    if (index > 0) append(',')
                    append(node.toJsonString())
                }
                append(']')
            }
        }
    }

    fun resetForTests() {
        synchronized(lock) {
            nodePool.clear()
            _activeNodes.value = emptyList()
            _activeCount.value = 0
        }
    }

    private fun upsertLocked(node: SourceNode) {
        val cleanId = node.id.trim().ifBlank { "${node.category.wireTag}:${node.title.lowercase(Locale.ROOT)}" }
        nodePool[cleanId] = node.copy(
            id = cleanId,
            title = node.title.trim().ifBlank { node.category.displayName }.take(40),
            subtitle = node.subtitle.trim().take(64),
            relevance = node.relevance.coerceIn(0f, 1f)
        )
    }

    private fun enforceMaxNodesLocked() {
        if (nodePool.size <= MAX_ACTIVE_NODES) return
        val ranked = orderedNodesLocked()
        val keepIds = ranked.take(MAX_ACTIVE_NODES).mapTo(HashSet()) { it.id }
        val iter = nodePool.keys.iterator()
        while (iter.hasNext()) {
            if (iter.next() !in keepIds) {
                iter.remove()
            }
        }
    }

    private fun orderedNodesLocked(): List<SourceNode> {
        return nodePool.values.sortedWith(
            compareByDescending<SourceNode> { it.status.priorityOrder }
                .thenBy { it.orbitLayer }
                .thenByDescending { it.relevance }
                .thenByDescending { it.timestampMs }
        )
    }

    private fun publishLocked() {
        val ordered = orderedNodesLocked().take(MAX_ACTIVE_NODES)
        // Promote top featured active/fetching/done/error slots to orbitLayer 0 cleanly
        var featuredAssigned = 0
        val normalized = ordered.map { node ->
            val isElevated = node.status == SourceStatus.FETCHING ||
                node.status == SourceStatus.ACTIVE ||
                node.status == SourceStatus.ERROR ||
                node.status == SourceStatus.DONE
            val layer = if (isElevated && featuredAssigned < MAX_FEATURED_NODES) {
                featuredAssigned++
                0
            } else {
                1
            }
            if (node.orbitLayer == layer) node else node.copy(orbitLayer = layer)
        }
        _activeNodes.value = normalized
        _activeCount.value = normalized.size
    }
}
