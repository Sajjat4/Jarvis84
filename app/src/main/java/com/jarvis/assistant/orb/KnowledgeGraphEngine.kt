package com.jarvis.assistant.orb

/**
 * Real-time Source Registry and Knowledge Graph Engine.
 * Tracks only verified real application events (memory recalls, live conversation turns,
 * web searches, tool executions, local files, AI model sessions, generated assets, and active tasks).
 * Never fabricates or mocks source nodes.
 */
class KnowledgeGraphEngine(
    private val maxRetainedSources: Int = 24
) {
    private val lock = Any()
    private val sourcesByCanonical = LinkedHashMap<String, KnowledgeSourceNode>()

    /**
     * Upserts a real knowledge source into the graph with automatic deduplication by canonical key.
     * Existing sources keep their identity and smoothly update status, connection type, and metadata.
     */
    fun upsertSource(
        name: String,
        type: SourceType,
        status: SourceStatus,
        connectionType: ConnectionType,
        connectionSummary: String,
        relatedTask: String = "",
        originMetadata: String = "",
        explicitCanonicalKey: String? = null,
        nowMs: Long = System.currentTimeMillis()
    ): KnowledgeSourceNode {
        val cleanName = name.trim().ifBlank { type.displayName }
        val canonicalKey = explicitCanonicalKey?.toCanonicalKey()
            ?: "${type.id}:${cleanName.toCanonicalKey()}"

        synchronized(lock) {
            val existing = sourcesByCanonical[canonicalKey]
            val node = if (existing != null) {
                existing.copy(
                    name = cleanName,
                    status = status,
                    connectionType = connectionType,
                    connectionSummary = connectionSummary.ifBlank { existing.connectionSummary },
                    relatedTask = relatedTask.ifBlank { existing.relatedTask },
                    originMetadata = originMetadata.ifBlank { existing.originMetadata },
                    updatedAtMs = nowMs
                )
            } else {
                KnowledgeSourceNode(
                    sourceId = "src_${canonicalKey.hashCode().toUInt().toString(16)}",
                    canonicalKey = canonicalKey,
                    name = cleanName,
                    type = type,
                    status = status,
                    connectionType = connectionType,
                    connectionSummary = connectionSummary.ifBlank { "Connected to Main Core" },
                    relatedTask = relatedTask,
                    originMetadata = originMetadata,
                    timestampMs = nowMs,
                    updatedAtMs = nowMs
                )
            }
            sourcesByCanonical.remove(canonicalKey)
            sourcesByCanonical[canonicalKey] = node
            trimOldestTerminalLocked()
            return node
        }
    }

    fun updateStatusByCanonicalKey(
        canonicalKey: String,
        newStatus: SourceStatus,
        connectionType: ConnectionType? = null,
        summary: String? = null,
        nowMs: Long = System.currentTimeMillis()
    ): KnowledgeSourceNode? {
        val norm = canonicalKey.toCanonicalKey()
        synchronized(lock) {
            val existing = sourcesByCanonical[norm] ?: return null
            val updated = existing.copy(
                status = newStatus,
                connectionType = connectionType ?: existing.connectionType,
                connectionSummary = summary?.takeIf { it.isNotBlank() } ?: existing.connectionSummary,
                updatedAtMs = nowMs
            )
            sourcesByCanonical[norm] = updated
            return updated
        }
    }

    fun getSourceById(sourceId: String): KnowledgeSourceNode? = synchronized(lock) {
        sourcesByCanonical.values.firstOrNull { it.sourceId == sourceId }
    }

    fun getAllSources(): List<KnowledgeSourceNode> = synchronized(lock) {
        sourcesByCanonical.values
            .sortedWith(
                compareBy<KnowledgeSourceNode> { it.status.isTerminal }
                    .thenByDescending { it.updatedAtMs }
            )
    }

    /**
     * Returns active + recent visible sources capped cleanly so the canvas never overcrowds,
     * plus the overflow count of additional hidden nodes.
     */
    fun getVisibleGraphSlice(maxVisibleNodes: Int = 5, nowMs: Long = System.currentTimeMillis()): Pair<List<KnowledgeSourceNode>, Int> {
        synchronized(lock) {
            pruneExpiredTerminalLocked(nowMs)
            val ordered = sourcesByCanonical.values
                .sortedWith(
                    compareBy<KnowledgeSourceNode> { it.status.isTerminal }
                        .thenByDescending { it.updatedAtMs }
                )
            val visible = ordered.take(maxVisibleNodes.coerceAtLeast(1))
            val overflow = (ordered.size - visible.size).coerceAtLeast(0)
            return visible to overflow
        }
    }

    fun pruneTerminalSources() {
        synchronized(lock) {
            val iter = sourcesByCanonical.entries.iterator()
            while (iter.hasNext()) {
                if (iter.next().value.status.isTerminal) {
                    iter.remove()
                }
            }
        }
    }

    fun clearAll() {
        synchronized(lock) {
            sourcesByCanonical.clear()
        }
    }

    private fun pruneExpiredTerminalLocked(nowMs: Long) {
        val terminalTtlMs = 28_000L
        val iter = sourcesByCanonical.entries.iterator()
        while (iter.hasNext()) {
            val item = iter.next().value
            if (item.status.isTerminal && (nowMs - item.updatedAtMs) > terminalTtlMs) {
                iter.remove()
            }
        }
    }

    private fun trimOldestTerminalLocked() {
        while (sourcesByCanonical.size > maxRetainedSources) {
            val oldestTerminal = sourcesByCanonical.entries
                .filter { it.value.status.isTerminal }
                .minByOrNull { it.value.updatedAtMs }
            if (oldestTerminal != null) {
                sourcesByCanonical.remove(oldestTerminal.key)
            } else {
                val oldestKey = sourcesByCanonical.keys.firstOrNull() ?: break
                sourcesByCanonical.remove(oldestKey)
            }
        }
    }
}
