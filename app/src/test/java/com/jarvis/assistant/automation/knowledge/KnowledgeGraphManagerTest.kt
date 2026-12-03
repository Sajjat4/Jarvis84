package com.jarvis.assistant.automation.knowledge

import com.jarvis.assistant.automation.state.CentralTaskState
import com.jarvis.assistant.automation.state.TaskExecutionState
import com.jarvis.assistant.data.memory.MemoryEntity
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class KnowledgeGraphManagerTest {

    private var fakeClockMs = 1_700_000_000_000L

    @Before
    fun setUp() {
        fakeClockMs = 1_700_000_000_000L
        KnowledgeGraphManager.resetForTests()
        KnowledgeGraphManager.setClockForTests { fakeClockMs }
    }

    @After
    fun tearDown() {
        KnowledgeGraphManager.resetForTests()
    }

    @Test
    fun idDeduplicationUpdatesExistingNodeWithoutDuplicating() {
        KnowledgeGraphManager.onSourceFetching(
            id = "web:weather_dhaka",
            type = SourceType.WEB_SEARCH,
            title = "Weather lookup",
            subtitle = "Fetching forecast..."
        )
        fakeClockMs += 500L
        KnowledgeGraphManager.onSourceDone(
            id = "web:weather_dhaka",
            summarySubtitle = "31C Clear Sky"
        )

        val all = KnowledgeGraphManager.getAllSources()
        assertEquals(1, all.size)
        val node = all.first()
        assertEquals("web:weather_dhaka", node.id)
        assertEquals(SourceStatus.DONE, node.status)
        assertEquals("31C Clear Sky", node.subtitle)
        assertEquals(1, KnowledgeGraphManager.snapshot.value.activeSources.size)
    }

    @Test
    fun syncIndexedContextPrunesDeletedMemoriesAndPreservesRuntimeNodes() {
        KnowledgeGraphManager.onSourceFetching(
            id = "tool:whatsapp",
            type = SourceType.CONNECTED_TOOL,
            title = "WhatsApp Dispatch",
            subtitle = "Sending message..."
        )

        val mem1 = MemoryEntity(
            id = 10L,
            category = MemoryEntity.CATEGORY_PREFERENCES,
            key = "Coffee Order",
            value = "Black iced americano no sugar",
            rawText = "I prefer black iced americano without sugar",
            timestamp = fakeClockMs - 2_000L
        )
        val mem2 = MemoryEntity(
            id = 11L,
            category = MemoryEntity.CATEGORY_ROUTINES,
            key = "Morning Standup",
            value = "Daily at 9:30 AM",
            rawText = "My standup is at 9:30 AM",
            timestamp = fakeClockMs - 1_000L
        )

        KnowledgeGraphManager.syncIndexedContext(
            memories = listOf(mem1, mem2),
            chatTurnCount = 6,
            userName = "Sajjat",
            userLocation = "Dhaka",
            language = "English",
            aiModel = "models/gemini-2.5-flash-native-audio-preview"
        )

        val idsAfterFirstSync = KnowledgeGraphManager.getAllSources().map { it.id }.toSet()
        assertTrue("mem:10" in idsAfterFirstSync)
        assertTrue("mem:11" in idsAfterFirstSync)
        assertTrue("file:conversation_history" in idsAfterFirstSync)
        assertTrue("file:user_profile" in idsAfterFirstSync)
        assertTrue("model:gemini_live" in idsAfterFirstSync)
        assertTrue("tool:whatsapp" in idsAfterFirstSync)

        // Delete mem1 and re-sync
        KnowledgeGraphManager.syncIndexedContext(
            memories = listOf(mem2),
            chatTurnCount = 6,
            userName = "Sajjat",
            userLocation = "Dhaka",
            language = "English",
            aiModel = "models/gemini-2.5-flash-native-audio-preview"
        )

        val idsAfterDelete = KnowledgeGraphManager.getAllSources().map { it.id }.toSet()
        assertFalse("mem:10" in idsAfterDelete)
        assertTrue("mem:11" in idsAfterDelete)
        assertTrue("tool:whatsapp" in idsAfterDelete)
    }

    @Test
    fun activateForUserQueryRanksRelevantMemoryAndDemotesUnrelatedPreviousMatch() {
        val coffeeMem = MemoryEntity(
            id = 20L,
            category = MemoryEntity.CATEGORY_PREFERENCES,
            key = "Espresso Preference",
            value = "Double shot espresso every morning",
            rawText = "I drink a double shot espresso every morning",
            timestamp = fakeClockMs - 10_000L
        )
        val flightMem = MemoryEntity(
            id = 21L,
            category = MemoryEntity.CATEGORY_NOTES,
            key = "Tokyo Flight",
            value = "ANA NH848 terminal 2 boarding pass",
            rawText = "My Tokyo flight ANA NH848 leaves from terminal 2",
            timestamp = fakeClockMs - 5_000L
        )

        KnowledgeGraphManager.syncIndexedContext(
            memories = listOf(coffeeMem, flightMem),
            chatTurnCount = 3,
            userName = "Sajjat",
            userLocation = "Dhaka",
            language = "Auto",
            aiModel = "gemini-live"
        )

        KnowledgeGraphManager.activateForUserQuery("What espresso coffee do I drink?", force = true)
        var snap = KnowledgeGraphManager.snapshot.value
        assertTrue(snap.activeSources.any { it.id == "mem:20" && it.status == SourceStatus.ACTIVE })
        assertTrue(snap.activeSources.any { it.id == "model:gemini_live" && it.status == SourceStatus.ACTIVE })

        fakeClockMs += 1_000L
        KnowledgeGraphManager.activateForUserQuery("Check Tokyo flight terminal boarding pass", force = true)
        snap = KnowledgeGraphManager.snapshot.value
        assertTrue(snap.activeSources.any { it.id == "mem:21" && it.status == SourceStatus.ACTIVE })
        val coffeeNode = KnowledgeGraphManager.getAllSources().firstOrNull { it.id == "mem:20" }
        assertNotNull(coffeeNode)
        assertEquals(SourceStatus.INDEXED, coffeeNode?.status)
    }

    @Test
    fun onInterruptedCancelsInFlightFetchingAndEmitsSignal() = runBlocking {
        KnowledgeGraphManager.onSourceFetching(
            id = "web:search_news",
            type = SourceType.WEB_SEARCH,
            title = "Live Web Search",
            subtitle = "Querying headlines..."
        )
        KnowledgeGraphManager.onSourceActive(
            id = "model:gemini_live",
            type = SourceType.AI_MODEL,
            title = "gemini-live",
            subtitle = "Streaming"
        )

        val signalDeferred = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            KnowledgeGraphManager.interruptionEvents.first()
        }
        fakeClockMs += 200L
        KnowledgeGraphManager.onInterrupted("User barge-in")

        val signal = signalDeferred.await()
        assertEquals("User barge-in", signal.reason)
        assertEquals(1L, signal.sequence)

        val snap = KnowledgeGraphManager.snapshot.value
        assertEquals(LivingOrbState.INTERRUPTED, snap.orbState)
        assertEquals("", snap.activeQuery)

        val cancelledWeb = KnowledgeGraphManager.getAllSources().first { it.id == "web:search_news" }
        assertEquals(SourceStatus.INDEXED, cancelledWeb.status)
        assertTrue(cancelledWeb.subtitle.contains("Cancelled"))
    }

    @Test
    fun onTurnFinishedSettlesActiveSourcesToIndexed() {
        KnowledgeGraphManager.onSourceActive(
            id = "mem:99",
            type = SourceType.CONVERSATION_MEMORY,
            title = "Home Wi-Fi",
            subtitle = "Guest network active"
        )
        KnowledgeGraphManager.onSourceDone(
            id = "tool:calendar",
            summarySubtitle = "Event scheduled"
        )

        fakeClockMs += 1_000L
        KnowledgeGraphManager.onTurnFinished()

        val all = KnowledgeGraphManager.getAllSources().associateBy { it.id }
        assertEquals(SourceStatus.INDEXED, all["mem:99"]?.status)
        assertEquals(SourceStatus.DONE, all["tool:calendar"]?.status)
    }

    @Test
    fun syncActiveCentralTaskReflectsGeneratedAssetAndFailure() {
        val activeVideoTask = CentralTaskState(
            taskId = "vid_42",
            command = "Create cybernetic showcase reel",
            intent = "VIDEO_STUDIO",
            state = TaskExecutionState.EXECUTING,
            progressPercent = 45,
            currentStep = "Rendering frames",
            updatedAtMs = fakeClockMs
        )

        KnowledgeGraphManager.syncActiveCentralTask(activeVideoTask)
        var node = KnowledgeGraphManager.getAllSources().first { it.id == "task:vid_42" }
        assertEquals(SourceType.GENERATED_ASSET, node.type)
        assertEquals(SourceStatus.FETCHING, node.status)
        assertTrue(node.subtitle.contains("45%"))

        KnowledgeGraphManager.syncActiveCentralTask(
            activeVideoTask.copy(
                state = TaskExecutionState.FAILED,
                progressPercent = 45,
                currentStep = "Encoder failed"
            )
        )
        node = KnowledgeGraphManager.getAllSources().first { it.id == "task:vid_42" }
        assertEquals(SourceStatus.ERROR, node.status)
    }

    @Test
    fun jsonSerializationEscapesSpecialCharactersDeterministically() {
        KnowledgeGraphManager.upsertSource(
            KnowledgeSourceNode(
                id = "note:escape",
                type = SourceType.LOCAL_FILE,
                title = "Quote \"Test\" \\ Path",
                subtitle = "Line1\nLine2\tTab",
                status = SourceStatus.ACTIVE,
                relevanceScore = 0.875f,
                timestampMs = fakeClockMs
            )
        )
        KnowledgeGraphManager.setOrbState(LivingOrbState.SEARCHING, "Query \"AI\"\nNext")

        val json = KnowledgeGraphManager.toJson()
        assertTrue(json.contains("\"orbState\":\"searching\""))
        assertTrue(json.contains("\\\"Test\\\""))
        assertTrue(json.contains("\\\\ Path"))
        assertTrue(json.contains("Line1\\nLine2\\tTab"))
        assertTrue(json.contains("\"relevance\":0.88"))
        assertTrue(json.contains("\"icon\":\"note\""))
    }

    @Test
    fun autoGeneratedTurnNoteCreatesContextualMdNoteAndSettlesCleanly() {
        val created = KnowledgeGraphManager.recordAutoGeneratedTurnNote(
            userText = "Check weather forecast in Dhaka today",
            assistantText = "It is 29C and sunny in Dhaka right now."
        )
        assertNotNull(created)
        assertTrue(created!!.title.endsWith(".md"))
        assertEquals("weather", created.resolvedIconKey())
        assertEquals(SourceStatus.DONE, created.status)

        var snap = KnowledgeGraphManager.snapshot.value
        assertTrue(snap.activeSources.any { it.id == created.id })

        // After the short 3.2s display window passes, onTurnFinished settles DONE -> INDEXED cleanly
        fakeClockMs += 5_000L
        KnowledgeGraphManager.onTurnFinished()
        snap = KnowledgeGraphManager.snapshot.value
        assertFalse(snap.activeSources.any { it.id == created.id })
        assertTrue(snap.indexedSources.any { it.id == created.id })
    }

    @Test
    fun appAndWebsiteMetadataSerializesIntoJson() {
        KnowledgeGraphManager.onSourceActive(
            id = "tool:app:spotify",
            type = SourceType.CONNECTED_TOOL,
            title = "Spotify",
            subtitle = "Opening Spotify",
            iconKey = "spotify",
            iconDataUri = "data:image/png;base64,ABC123=="
        )
        KnowledgeGraphManager.onSourceFetching(
            id = "web:wiki_ai",
            type = SourceType.WEB_SEARCH,
            title = "Wikipedia",
            subtitle = "en.wikipedia.org",
            iconKey = "wikipedia",
            domain = "en.wikipedia.org"
        )

        val json = KnowledgeGraphManager.toJson()
        assertTrue(json.contains("\"iconUri\":\"data:image/png;base64,ABC123==\""))
        assertTrue(json.contains("\"domain\":\"en.wikipedia.org\""))
        assertTrue(json.contains("\"icon\":\"wikipedia\""))
    }

    @Test
    fun appIconUriCacheExtractsDomainsAndBrandIcons() {
        assertEquals("en.wikipedia.org", AppIconUriCache.extractDomain("https://en.wikipedia.org/wiki/Iron_Man"))
        assertEquals("youtube.com", AppIconUriCache.extractDomain("www.youtube.com/watch?v=123"))
        assertEquals("wikipedia", AppIconUriCache.resolveWebsiteIconKey("https://en.wikipedia.org/wiki/AI", "en.wikipedia.org"))
        assertEquals("youtube", AppIconUriCache.resolveWebsiteIconKey("https://m.youtube.com", "m.youtube.com"))
        assertEquals("instagram", AppIconUriCache.resolveWebsiteIconKey("https://instagram.com/nasa", "instagram.com"))
        assertEquals("github", AppIconUriCache.resolveWebsiteIconKey("https://github.com/openai", "github.com"))
    }

    @Test
    fun upsertCommandNoteCreatesMdNoteStripsUrlsAndUpdateNodeIconUpdatesOnlyFavicon() {
        KnowledgeGraphManager.upsertCommandNote(
            commandText = "Open https://en.wikipedia.org/wiki/Iron_Man and read summary",
            status = SourceStatus.ACTIVE
        )
        val note = KnowledgeGraphManager.getAllSources().firstOrNull { it.id == "note:live_command" }
        assertNotNull(note)
        assertTrue(note!!.title.endsWith(".md"))
        assertFalse(note.subtitle.contains("https://"))
        assertEquals(SourceStatus.ACTIVE, note.status)

        KnowledgeGraphManager.onSourceFetching(
            id = "web:wiki_async",
            type = SourceType.WEB_SEARCH,
            title = "Wikipedia",
            subtitle = "Searching",
            domain = "en.wikipedia.org"
        )
        KnowledgeGraphManager.updateNodeIconDataUri(
            nodeId = "web:wiki_async",
            iconDataUri = "data:image/png;base64,FAVICON123==",
            domain = "en.wikipedia.org"
        )
        val updated = KnowledgeGraphManager.getAllSources().first { it.id == "web:wiki_async" }
        assertEquals(SourceStatus.FETCHING, updated.status)
        assertEquals("data:image/png;base64,FAVICON123==", updated.iconDataUri)
    }

    @Test
    fun upsertSourceStripsRawUrlsFromTitleAndSubtitleAndFallsBackToDomain() {
        KnowledgeGraphManager.onSourceFetching(
            id = "web:raw_url_check",
            type = SourceType.WEB_SEARCH,
            title = "https://news.ycombinator.com/item?id=12345",
            subtitle = "Reading https://news.ycombinator.com/news now",
            domain = "www.news.ycombinator.com"
        )
        val node = KnowledgeGraphManager.getAllSources().first { it.id == "web:raw_url_check" }
        assertFalse(node.title.contains("https://"))
        assertFalse(node.subtitle.contains("https://"))
        assertTrue(node.title.contains("news.ycombinator.com"))
        assertTrue(node.subtitle.contains("news.ycombinator.com"))
    }
}
