package com.jarvis.assistant.automation.knowledge

import com.jarvis.assistant.data.memory.MemoryEntity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class KnowledgeGraphControllerTest {

    @Before
    fun setUp() {
        KnowledgeGraphController.resetForTests()
    }

    @After
    fun tearDown() {
        KnowledgeGraphController.resetForTests()
    }

    @Test
    fun enforcesMaxTwelveActiveNodesWhenMoreSourcesAdded() {
        val batch = (1..20).map { i ->
            val category = when (i % 3) {
                0 -> SourceNodeCategory.WEB_RESULT
                1 -> SourceNodeCategory.LOCAL_NOTE
                else -> SourceNodeCategory.MEMORY
            }
            SourceNode(
                id = "src:$i",
                category = category,
                title = "Context Node $i",
                subtitle = "Preview $i",
                status = if (i <= 5) SourceStatus.ACTIVE else SourceStatus.INDEXED,
                relevance = (i / 20f).coerceIn(0.1f, 1f),
                orbitLayer = if (i <= 4) 0 else 1,
                timestampMs = 1_700_000_000_000L + i * 100L
            )
        }

        KnowledgeGraphController.addOrUpdateNodes(batch)

        val nodes = KnowledgeGraphController.activeNodes.value
        assertEquals(KnowledgeGraphController.MAX_ACTIVE_NODES, nodes.size)
        assertEquals(KnowledgeGraphController.MAX_ACTIVE_NODES, KnowledgeGraphController.activeCount.value)

        val featuredCount = nodes.count { it.orbitLayer == 0 }
        assertTrue(featuredCount <= KnowledgeGraphController.MAX_FEATURED_NODES)
        assertEquals(KnowledgeGraphController.MAX_FEATURED_NODES, featuredCount)
    }

    @Test
    fun prioritizesFetchingAndActiveSourcesOverIndexedOnEviction() {
        val indexedBatch = (1..12).map { i ->
            SourceNode(
                id = "mem:$i",
                category = SourceNodeCategory.MEMORY,
                title = "Memory $i",
                subtitle = "Stored detail $i",
                status = SourceStatus.INDEXED,
                relevance = 0.2f + i * 0.03f,
                orbitLayer = 1,
                timestampMs = 1_700_000_000_000L + i * 10L
            )
        }
        KnowledgeGraphController.addOrUpdateNodes(indexedBatch)
        assertEquals(12, KnowledgeGraphController.activeCount.value)

        KnowledgeGraphController.addOrUpdateNode(
            SourceNode(
                id = "web:live_search",
                category = SourceNodeCategory.WEB_RESULT,
                title = "Live Search",
                subtitle = "Querying weather",
                status = SourceStatus.FETCHING,
                relevance = 0.96f,
                orbitLayer = 0,
                timestampMs = 1_700_000_050_000L
            )
        )
        KnowledgeGraphController.addOrUpdateNode(
            SourceNode(
                id = "note:roadmap_md",
                category = SourceNodeCategory.LOCAL_NOTE,
                title = "roadmap.md",
                subtitle = "Q4 launch notes",
                status = SourceStatus.ACTIVE,
                relevance = 0.90f,
                orbitLayer = 0,
                timestampMs = 1_700_000_050_100L
            )
        )

        val nodes = KnowledgeGraphController.activeNodes.value
        assertEquals(12, nodes.size)
        val ids = nodes.map { it.id }.toSet()
        assertTrue("web:live_search" in ids)
        assertTrue("note:roadmap_md" in ids)
        // Lowest relevance indexed nodes should be evicted first
        assertFalse("mem:1" in ids)
        assertFalse("mem:2" in ids)

        val webNode = nodes.first { it.id == "web:live_search" }
        assertEquals(0, webNode.orbitLayer)
    }

    @Test
    fun bindActiveAiContextMergesRealSourcesAndSerializesJson() {
        val memories = (1..10).map { i ->
            MemoryEntity(
                id = i.toLong(),
                category = MemoryEntity.CATEGORY_NOTES,
                key = "Note_$i",
                value = "Content $i",
                rawText = "Raw note $i",
                timestamp = 1_700_000_000_000L + i
            )
        }
        val localNotes = listOf(
            "jarvis_brief.md" to "System prompt & tone",
            "tasks.md" to "Pending automations",
            "profile.md" to "Preferences"
        )
        val webResults = listOf(
            "Apple Design Tokens" to "Frosted glass & sapphire glow",
            "Live Weather" to "28C Sunny"
        )

        KnowledgeGraphController.bindActiveAiContext(
            memories = memories,
            localNotes = localNotes,
            webResults = webResults
        )

        val active = KnowledgeGraphController.activeNodes.value
        assertEquals(12, active.size)
        assertTrue(active.any { it.category == SourceNodeCategory.WEB_RESULT })
        assertTrue(active.any { it.category == SourceNodeCategory.LOCAL_NOTE })
        assertTrue(active.any { it.category == SourceNodeCategory.MEMORY })

        val json = KnowledgeGraphController.toJsonArrayString()
        assertTrue(json.startsWith("[") && json.endsWith("]"))
        assertTrue(json.contains("\"category\":\"WEB_RESULT\""))
        assertTrue(json.contains("\"category\":\"LOCAL_NOTE\""))
    }

    @Test
    fun onInterruptedDemotesInFlightNodesToIndexedLayer() {
        KnowledgeGraphController.addOrUpdateNodes(
            listOf(
                SourceNode(
                    id = "web:1",
                    category = SourceNodeCategory.WEB_RESULT,
                    title = "Web Query",
                    subtitle = "Fetching...",
                    status = SourceStatus.FETCHING,
                    orbitLayer = 0
                ),
                SourceNode(
                    id = "note:1",
                    category = SourceNodeCategory.LOCAL_NOTE,
                    title = "spec.md",
                    subtitle = "Active context",
                    status = SourceStatus.ACTIVE,
                    orbitLayer = 0
                )
            )
        )

        KnowledgeGraphController.onInterrupted()

        val settled = KnowledgeGraphController.activeNodes.value
        assertEquals(2, settled.size)
        assertTrue(settled.all { it.status == SourceStatus.INDEXED })
        assertTrue(settled.all { it.orbitLayer == 1 })
    }
}
