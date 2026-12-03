package com.jarvis.assistant

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.jarvis.assistant.audio.CalmStatusLanguage
import com.jarvis.assistant.audio.CalmStatusPhase
import com.jarvis.assistant.audio.CalmStatusPolicy
import com.jarvis.assistant.automation.voice.VoiceResponseEvent
import com.jarvis.assistant.automation.voice.VoiceResponseManager
import com.jarvis.assistant.automation.voice.VoiceResponseType
import com.jarvis.assistant.data.memory.MemoryDatabase
import com.jarvis.assistant.data.memory.MemoryManager
import com.jarvis.assistant.data.memory.MemoryRepository
import com.jarvis.assistant.data.model.ChatTurn
import com.jarvis.assistant.data.preferences.AppPreferences
import com.jarvis.assistant.data.preferences.YouTubePreferences
import com.jarvis.assistant.data.repository.ChatRepository
import com.jarvis.assistant.data.repository.ConversationHistoryStore
import com.jarvis.assistant.diagnostics.DiagnosticCategory
import com.jarvis.assistant.diagnostics.DiagnosticsReportFormatter
import com.jarvis.assistant.diagnostics.JarvisDiagnosticEntry
import com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger
import com.jarvis.assistant.offline.audio.streamClausesForTts
import com.jarvis.assistant.vision.camera.GeminiVisionRestClient
import com.jarvis.assistant.vision.camera.VisionCameraCoordinator
import com.jarvis.assistant.vision.camera.VisionObjectType
import com.jarvis.assistant.vision.camera.VisionShapeKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class JarvisImprovementsTest {

    private lateinit var context: Application
    private lateinit var memoryDb: MemoryDatabase

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        VoiceResponseManager.resetForTests()
        VisionCameraCoordinator.clearMarks()
        memoryDb = Room.inMemoryDatabaseBuilder(context, MemoryDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        VisionCameraCoordinator.clearMarks()
        VoiceResponseManager.resetForTests()
        memoryDb.close()
    }

    @Test
    fun `cold start preferences construct fast without main-thread KeyStore stall and step status toggle persists`() = runBlocking {
        val startNs = System.nanoTime()
        val ytPrefs = YouTubePreferences(context)
        val appPrefs = AppPreferences(context)
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L

        assertTrue("Expected fast cold preferences initialization (<500ms), got ${elapsedMs}ms", elapsedMs < 500L)
        ytPrefs.awaitSecureReady()
        appPrefs.awaitSecurePrefsReady()

        assertFalse(appPrefs.isStepByStepStatusEnabled)
        appPrefs.isStepByStepStatusEnabled = true
        assertTrue(appPrefs.isStepByStepStatusEnabled)
        appPrefs.isStepByStepStatusEnabled = false
        assertFalse(appPrefs.isStepByStepStatusEnabled)
    }

    @Test
    fun `camera vision parses multi-target adaptive shapes and handles self-correction replacement`() {
        val jsonPayload = """
            {
              "summary": "পাঁচটি আঙুল, একটি বই ও টেবিল শনাক্ত হয়েছে",
              "objects": [
                {"id": "f1", "type": "finger_tip", "label": "আঙুল ১", "left": 0.12, "top": 0.25, "right": 0.18, "bottom": 0.31},
                {"id": "f2", "type": "finger_tip", "label": "আঙুল ২", "left": 0.24, "top": 0.20, "right": 0.30, "bottom": 0.26},
                {"id": "f3", "type": "finger_tip", "label": "আঙুল ৩", "left": 0.38, "top": 0.18, "right": 0.44, "bottom": 0.24},
                {"id": "f4", "type": "finger_tip", "label": "আঙুল ৪", "left": 0.52, "top": 0.22, "right": 0.58, "bottom": 0.28},
                {"id": "f5", "type": "finger_tip", "label": "আঙুল ৫", "left": 0.66, "top": 0.32, "right": 0.72, "bottom": 0.38},
                {"id": "b1", "type": "book", "label": "বই", "left": 0.20, "top": 0.45, "right": 0.80, "bottom": 0.85},
                {"id": "t1", "type": "table", "label": "টেবিল", "left": 0.05, "top": 0.40, "right": 0.95, "bottom": 0.95},
                {"id": "w1", "type": "word", "label": "অধ্যায়", "left": 0.30, "top": 0.50, "right": 0.46, "bottom": 0.55},
                {"id": "l1", "type": "line", "label": "প্রথম লাইন", "left": 0.28, "top": 0.60, "right": 0.72, "bottom": 0.64}
              ],
              "math_steps": []
            }
        """.trimIndent()

        val parsed = GeminiVisionRestClient.parseStructuredJsonText(jsonPayload)
        assertNotNull(parsed)
        val marks = parsed!!.marks
        assertEquals(9, marks.size)

        val fingerMarks = marks.filter { it.type == VisionObjectType.FINGER_TIP }
        assertEquals(5, fingerMarks.size)
        assertTrue(fingerMarks.all { it.shape == VisionShapeKind.DOT_WITH_RING })
        assertEquals(VisionShapeKind.ROUNDED_RECT, marks.first { it.id == "b1" }.shape)
        assertEquals(VisionShapeKind.ROUNDED_RECT, marks.first { it.id == "t1" }.shape)
        assertEquals(VisionShapeKind.CIRCLE, marks.first { it.id == "w1" }.shape)
        assertEquals(VisionShapeKind.LINE_HIGHLIGHT, marks.first { it.id == "l1" }.shape)

        VisionCameraCoordinator.updateMarksFromModel(incoming = marks, replaceExisting = true, summary = parsed.summary)
        assertEquals(9, VisionCameraCoordinator.marks.value.size)

        // Now self-correct book rectangle "b1" without dropping other marks
        val correctedJson = """
            {
              "summary": "বইয়ের সীমা সংশোধিত হয়েছে",
              "objects": [
                {"id": "b1_fixed", "type": "book", "correction_of_id": "b1", "label": "বই (সঠিক)", "left": 0.22, "top": 0.47, "right": 0.78, "bottom": 0.83}
              ]
            }
        """.trimIndent()
        val correctionParsed = GeminiVisionRestClient.parseStructuredJsonText(correctedJson)!!
        VisionCameraCoordinator.updateMarksFromModel(
            incoming = correctionParsed.marks,
            replaceExisting = false,
            summary = correctionParsed.summary
        )

        val afterMarks = VisionCameraCoordinator.marks.value
        assertEquals(9, afterMarks.size)
        assertFalse(afterMarks.any { it.id == "b1" })
        val fixed = afterMarks.firstOrNull { it.id == "b1_fixed" }
        assertNotNull(fixed)
        assertEquals(0.22f, fixed!!.leftNorm, 0.001f)
    }

    @Test
    fun `calm status delay notice approves Bengali phrasing even during live connection when quiet`() {
        val policy = CalmStatusPolicy()
        val decision = policy.evaluate(
            phase = CalmStatusPhase.DELAY_NOTICE,
            audioFeedbackEnabled = true,
            silentExecutionMode = false,
            isLiveSpeakerActive = false,
            isTtsSpeaking = false,
            isUserSpeaking = false,
            preferredLanguage = "Bengali",
            nowMs = 10_000L,
            isLiveVoiceSessionConnected = true
        )
        assertTrue(decision.shouldSpeak)
        assertEquals(CalmStatusLanguage.BENGALI, decision.language)
        assertTrue(decision.phrase.contains("সময়"))

        val spokenEvents = mutableListOf<VoiceResponseEvent>()
        VoiceResponseManager.attachBackend(object : VoiceResponseManager.SpeakerBackend {
            override fun isLiveAudioPreferred(): Boolean = true
            override fun speakText(event: VoiceResponseEvent) {
                spokenEvents.add(event)
            }
            override fun emitUiMessage(message: String) = Unit
            override fun stopAll() = Unit
        })

        val res = VoiceResponseManager.enqueue(
            taskId = "step_1",
            sessionId = "s_test",
            text = "ধাপ ১: অ্যাপ ওপেন করা সম্পন্ন, পরের ধাপে এগোচ্ছি।",
            type = VoiceResponseType.PROGRESS
        )
        assertTrue(res.accepted)
    }

    @Test
    fun `diagnostics logger and report formatter expose where stage and why waitReason bottlenecks`() {
        JarvisDiagnosticsLogger.logProcessingStage(
            stage = "gemini_live_ttft_wait",
            waitReason = "waiting_for_first_audio_or_tool_call",
            action = "delay_watchdog_1800ms",
            durationMs = 1850L,
            modelOrProvider = "gemini-2.5-flash",
            detail = "Slow response checkpoint",
            verified = true,
            taskName = "Diagnostics Stage Check"
        )
        val sample = listOf(
            JarvisDiagnosticEntry(
                id = "diag_stage_1",
                timestampMs = 1_000_000L,
                category = DiagnosticCategory.PROCESSING,
                taskName = "Diagnostics Stage Check",
                action = "delay_watchdog_1800ms",
                stage = "gemini_live_ttft_wait",
                waitReason = "waiting_for_first_audio_or_tool_call",
                durationMs = 1850L,
                modelOrProvider = "gemini-2.5-flash",
                verified = true
            )
        )

        val filtered = DiagnosticsReportFormatter.filterEvents(sample, query = "waiting_for_first_audio")
        assertEquals(1, filtered.size)

        val report = DiagnosticsReportFormatter.buildDeveloperReport(sample)
        assertTrue(report.contains("WHERE & WHY TIME WAS SPENT"))
        assertTrue(report.contains("gemini_live_ttft_wait"))
        assertTrue(report.contains("waiting_for_first_audio_or_tool_call"))
        assertTrue(report.contains("BOTTLENECK STAGE [gemini_live_ttft_wait (waiting_for_first_audio_or_tool_call)]"))
    }

    @Test
    fun `hot topic recall answers quickly and clause chunker emits fast opening clauses`() = runBlocking {
        val repo = MemoryRepository(memoryDb.memoryDao())
        repo.saveMemory(
            rawText = "User prefers Kotlin and Jetpack Compose for Android apps.",
            category = "PREFERENCES",
            key = "tech_stack",
            value = "Kotlin Jetpack Compose"
        )
        val memCache = repo.getAllMemoriesFast()
        assertEquals(1, memCache.size)

        val chatRepo = ChatRepository(
            preferences = null,
            historyStore = InMemoryHistoryStore(),
            ioDispatcher = Dispatchers.Unconfined
        )
        chatRepo.awaitInitialLoad()
        val tid = chatRepo.upsertVoiceTurn(
            turnId = null,
            userText = "জারভিস ক্যামেরা সিস্টেম নিয়ে আলোচনা হচ্ছিল",
            jarvisText = "হ্যাঁ, আঙুল বই ও টেবিলের জন্য আলাদা শেপ সেট করা হয়েছে।",
            source = ChatTurn.SOURCE_VOICE,
            sessionId = "s_mem"
        )
        assertNotNull(tid)

        val prefs = AppPreferences(context)
        val manager = MemoryManager(
            repository = repo,
            preferences = prefs,
            chatRepository = chatRepo,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        )
        manager.addShortTermTurn(
            userText = "আগে যে ডায়াগনস্টিকস নিয়ে বলেছিলাম সেটা মনে আছে?",
            jarvisText = "হ্যাঁ স্যার, কোথায় এবং কেন দেরি হচ্ছে তা লগ করা হচ্ছে।"
        )

        val startMs = System.currentTimeMillis()
        val recalled = manager.recallByTopicFast("ক্যামেরা বই")
        val elapsedMs = System.currentTimeMillis() - startMs

        assertTrue("Expected fast topic recall (<250ms), got ${elapsedMs}ms", elapsedMs < 250L)
        assertTrue(recalled.contains("ক্যামেরা") || recalled.contains("বই"))

        val streamedClauses = flowOf(
            "অবশ্যই ", "স্যার, ", "আমি ", "এখনই ", "আপনার ", "আগের ", "তথ্য ", "খুঁজে ",
            "দিচ্ছি ", "এবং ", "সাথে ", "সাথে ", "বলছি।"
        ).streamClausesForTts().toList()
        assertTrue("Expected >= 2 clauses for early speech dispatch, got $streamedClauses", streamedClauses.size >= 2)
    }

    private class InMemoryHistoryStore : ConversationHistoryStore {
        private val state = MutableStateFlow<List<ChatTurn>>(emptyList())
        override suspend fun getAllTurns(): List<ChatTurn> = state.value
        override fun observeAllTurns(): Flow<List<ChatTurn>> = state
        override fun searchTurnsFlow(query: String): Flow<List<ChatTurn>> = flowOf(emptyList())
        override suspend fun searchTurns(query: String): List<ChatTurn> =
            state.value.filter { it.userTranscript.contains(query, true) || it.jarvisResponse.contains(query, true) }
        override suspend fun getTurnCount(): Int = state.value.size
        override suspend fun upsertTurn(turn: ChatTurn) {
            state.value = state.value.filterNot { it.id == turn.id } + turn
        }
        override suspend fun insertAllIfAbsent(turns: List<ChatTurn>) {
            val existing = state.value.map { it.id }.toSet()
            state.value = state.value + turns.filter { it.id !in existing }
        }
        override suspend fun deleteTurnById(id: String) {
            state.value = state.value.filterNot { it.id == id }
        }
        override suspend fun clearAllTurns() {
            state.value = emptyList()
        }
    }
}
