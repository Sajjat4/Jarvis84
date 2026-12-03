package com.jarvis.assistant.data.repository

import com.jarvis.assistant.data.memory.ConversationTurnEntity
import com.jarvis.assistant.data.model.ChatTurn
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class ChatRepositoryTest {

    private lateinit var executor: ExecutorService
    private lateinit var store: FakeSqlConversationHistoryStore

    @Before
    fun setUp() {
        executor = Executors.newSingleThreadExecutor()
        store = FakeSqlConversationHistoryStore()
    }

    @After
    fun tearDown() {
        executor.shutdownNow()
    }

    private fun createRepository(): ChatRepository {
        return ChatRepository(
            preferences = null,
            historyStore = store,
            ioDispatcher = executor.asCoroutineDispatcher()
        )
    }

    @Test
    fun `raw multiline transcripts and formatting are preserved verbatim`() = runBlocking {
        val repo = createRepository()
        repo.awaitInitialLoad()

        val rawUser = "Line 1: Check status\nLine 2:   Keep indent & newlines!"
        val rawAssistant = "Step A: Done\n- Item 1\n- Item 2"

        val turnId = repo.upsertVoiceTurn(
            turnId = null,
            userText = rawUser,
            jarvisText = "",
            source = ChatTurn.SOURCE_TEXT,
            sessionId = "sess_01"
        )

        // Streamed reply updates the same turn and preserves SOURCE_TEXT and raw newlines
        val updatedId = repo.upsertVoiceTurn(
            turnId = turnId,
            userText = rawUser,
            jarvisText = rawAssistant,
            source = ChatTurn.SOURCE_VOICE,
            sessionId = "sess_01"
        )

        repo.awaitIdle()

        assertEquals(turnId, updatedId)
        val persisted = store.getAllTurns()
        assertEquals(1, persisted.size)
        assertEquals(rawUser, persisted.first().userTranscript)
        assertEquals(rawAssistant, persisted.first().jarvisResponse)
        assertEquals(ChatTurn.SOURCE_TEXT, persisted.first().source)
        assertEquals("sess_01", persisted.first().sessionId)
    }

    @Test
    fun `persists beyond 100 turn legacy cap and hydrates cleanly across repository restart`() = runBlocking {
        val repo1 = createRepository()
        repo1.awaitInitialLoad()

        for (i in 1..150) {
            repo1.addTurn(
                userText = "User message #$i",
                jarvisText = "Assistant reply #$i",
                source = if (i % 2 == 0) ChatTurn.SOURCE_TEXT else ChatTurn.SOURCE_VOICE,
                sessionId = "sess_bulk"
            )
        }
        repo1.awaitIdle()

        assertEquals(150, repo1.turns.value.size)
        assertEquals(150, store.getTurnCount())

        // Simulate app restart with a fresh ChatRepository reading from SQLite store
        val repo2 = createRepository()
        repo2.awaitInitialLoad()

        assertEquals(150, repo2.turns.value.size)
        assertEquals("User message #1", repo2.turns.value.first().userTranscript)
        assertEquals("User message #150", repo2.turns.value.last().userTranscript)
    }

    @Test
    fun `sqlite store search matches case-insensitively across user and assistant transcripts`() = runBlocking {
        val repo = createRepository()
        repo.awaitInitialLoad()

        repo.addTurn("Open WhatsApp and message Rahim", "Opening WhatsApp now.", ChatTurn.SOURCE_VOICE)
        repo.addTurn("What is 50% of 200?", "50% of 200 is 100.", ChatTurn.SOURCE_TEXT)
        repo.addTurn("Check battery_level please", "Battery is at 84 percent.", ChatTurn.SOURCE_VOICE)
        repo.awaitIdle()

        val whatsappMatches = repo.searchTurnsFlow("rahim").first()
        assertEquals(1, whatsappMatches.size)
        assertEquals("Opening WhatsApp now.", whatsappMatches.first().jarvisResponse)

        // Percent wildcard in query should match literal '50%', not all rows
        val percentMatches = repo.searchTurnsOnce("50%")
        assertEquals(1, percentMatches.size)
        assertTrue(percentMatches.first().userTranscript.contains("50%"))

        // Underscore wildcard in query should match literal 'battery_level', not arbitrary chars
        val underscoreMatches = repo.searchTurnsOnce("battery_level")
        assertEquals(1, underscoreMatches.size)

        // Blank search restores full conversation
        val all = repo.searchTurnsFlow("   ").first()
        assertEquals(3, all.size)
    }

    @Test
    fun `deleteTurn and clearHistory remove records from both memory and store`() = runBlocking {
        val repo = createRepository()
        repo.awaitInitialLoad()

        val id1 = repo.addTurn("First question", "First answer")
        val id2 = repo.addTurn("Second question", "Second answer")
        repo.awaitIdle()

        assertEquals(2, store.getTurnCount())

        repo.deleteTurn(id1)
        repo.awaitIdle()

        assertEquals(1, repo.turns.value.size)
        assertEquals(id2, repo.turns.value.first().id)
        assertEquals(1, store.getTurnCount())

        repo.clearHistory()
        repo.awaitIdle()

        assertTrue(repo.turns.value.isEmpty())
        assertEquals(0, store.getTurnCount())
    }

    @Test
    fun `recordSystemOrAnnouncementTurn avoids immediate duplicates and records distinct announcements`() = runBlocking {
        val repo = createRepository()
        repo.awaitInitialLoad()

        val firstId = repo.recordSystemOrAnnouncementTurn("Automation stopped.", source = ChatTurn.SOURCE_TTS)
        val duplicateId = repo.recordSystemOrAnnouncementTurn("Automation stopped.", source = ChatTurn.SOURCE_TTS)
        val secondId = repo.recordSystemOrAnnouncementTurn("Standing by for wake word.", source = ChatTurn.SOURCE_TTS)
        repo.awaitIdle()

        assertEquals(firstId, duplicateId)
        assertNotEquals(firstId, secondId)
        assertEquals(2, store.getTurnCount())
        assertEquals(ChatTurn.SOURCE_TTS, store.getAllTurns().first().source)
    }

    @Test
    fun `buildRawTranscriptText exports complete formatted multi-turn transcript`() = runBlocking {
        val repo = createRepository()
        repo.awaitInitialLoad()

        repo.addTurn("First line\nSecond line", "Reply line 1\nReply line 2", source = ChatTurn.SOURCE_TEXT)
        repo.recordSystemOrAnnouncementTurn("System alert", source = ChatTurn.SOURCE_SYSTEM)
        repo.awaitIdle()

        val exported = repo.buildRawTranscriptText()
        assertTrue(exported.contains("TEXT"))
        assertTrue(exported.contains("SYSTEM"))
        assertTrue(exported.contains("You:\nFirst line\nSecond line"))
        assertTrue(exported.contains("JARVIS:\nReply line 1\nReply line 2"))
        assertTrue(exported.contains("JARVIS:\nSystem alert"))
        assertFalse(exported.startsWith("\n"))
    }

    @Test
    fun `entity mapping and LIKE escaping preserve all fields`() {
        val turn = ChatTurn(
            id = "turn-42",
            userTranscript = "Hello\nWorld",
            jarvisResponse = "Hi!\nReady.",
            timestamp = 1700000000000L,
            source = ChatTurn.SOURCE_TEXT,
            sessionId = "session-9",
            updatedAtMs = 1700000001234L
        )
        val entity = ConversationTurnEntity.fromDomain(turn)
        val roundTrip = entity.toDomain()
        assertEquals(turn, roundTrip)

        assertEquals("100\\%\\_test\\\\path", ConversationHistoryStore.escapeLikeQuery("100%_test\\path"))
    }

    private class FakeSqlConversationHistoryStore : ConversationHistoryStore {
        private val table = LinkedHashMap<String, ConversationTurnEntity>()
        private val stateFlow = MutableStateFlow<List<ConversationTurnEntity>>(emptyList())

        private fun publish() {
            stateFlow.value = synchronized(this) {
                table.values.sortedWith(
                    compareBy<ConversationTurnEntity> { it.timestampMs }.thenBy { it.updatedAtMs }
                )
            }
        }

        override fun observeAllTurns(): Flow<List<ChatTurn>> =
            stateFlow.map { rows -> rows.map { it.toDomain() } }

        override suspend fun getAllTurns(): List<ChatTurn> = synchronized(this) {
            stateFlow.value.map { it.toDomain() }
        }

        override fun searchTurnsFlow(query: String): Flow<List<ChatTurn>> {
            val clean = query.trim().lowercase(Locale.ROOT)
            if (clean.isEmpty()) return observeAllTurns()
            return stateFlow.map { rows ->
                rows.filter { row ->
                    row.rawUserTranscript.lowercase(Locale.ROOT).contains(clean) ||
                        row.rawAssistantTranscript.lowercase(Locale.ROOT).contains(clean) ||
                        row.source.lowercase(Locale.ROOT).contains(clean)
                }.map { it.toDomain() }
            }
        }

        override suspend fun searchTurns(query: String): List<ChatTurn> = synchronized(this) {
            val clean = query.trim().lowercase(Locale.ROOT)
            if (clean.isEmpty()) return@synchronized stateFlow.value.map { it.toDomain() }
            stateFlow.value.filter { row ->
                row.rawUserTranscript.lowercase(Locale.ROOT).contains(clean) ||
                    row.rawAssistantTranscript.lowercase(Locale.ROOT).contains(clean) ||
                    row.source.lowercase(Locale.ROOT).contains(clean)
            }.map { it.toDomain() }
        }

        override suspend fun getTurnCount(): Int = synchronized(this) { table.size }

        override suspend fun upsertTurn(turn: ChatTurn) {
            synchronized(this) {
                table[turn.id] = ConversationTurnEntity.fromDomain(turn)
            }
            publish()
        }

        override suspend fun insertAllIfAbsent(turns: List<ChatTurn>) {
            synchronized(this) {
                turns.forEach { t ->
                    if (!table.containsKey(t.id)) {
                        table[t.id] = ConversationTurnEntity.fromDomain(t)
                    }
                }
            }
            publish()
        }

        override suspend fun deleteTurnById(id: String) {
            synchronized(this) {
                table.remove(id)
            }
            publish()
        }

        override suspend fun clearAllTurns() {
            synchronized(this) {
                table.clear()
            }
            publish()
        }
    }
}
