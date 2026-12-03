package com.jarvis.assistant.offline

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.automation.agent.AgentTaskEngine
import com.jarvis.assistant.automation.network.NetworkRecoveryManager
import com.jarvis.assistant.automation.network.NetworkStatus
import com.jarvis.assistant.automation.state.CentralTaskState
import com.jarvis.assistant.automation.state.TaskExecutionState
import com.jarvis.assistant.background.VoiceSessionService
import com.jarvis.assistant.offline.audio.StreamingClauseChunker
import com.jarvis.assistant.offline.llm.OfflineScreenSnapshot
import com.jarvis.assistant.offline.llm.OfflineToolBridge
import com.jarvis.assistant.ui.agent.DynamicIslandVisualPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OfflineAiSystemTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        OfflineBrainRouter.clearPendingPrompts()
        AgentTaskEngine.resetForSession()
        NetworkRecoveryManager.resetForTests()
        (context as? JarvisApp)?.preferences?.apply {
            aiRoutingMode = AiRoutingMode.AUTO.storageKey
            pausedAutomationCheckpointJson = ""
        }
    }

    @After
    fun tearDown() {
        OfflineBrainRouter.clearPendingPrompts()
        AgentTaskEngine.resetForSession()
        NetworkRecoveryManager.resetForTests()
    }

    @Test
    fun `streaming clause chunker emits bilingual clauses fast and suppresses hidden tags`() {
        val chunker = StreamingClauseChunker(firstClauseMaxWords = 6)
        val emitted = mutableListOf<String>()

        emitted += chunker.feedToken("আমি এখন ")
        emitted += chunker.feedToken("ক্রোম খুলছি। ")
        emitted += chunker.feedToken("<think>secret reasoning step ")
        emitted += chunker.feedToken("ignored internally</think>")
        emitted += chunker.feedToken("<tool_call>{\"name\":\"open_app\",")
        emitted += chunker.feedToken("\"arguments\":{\"app_name\":\"Chrome\"}}</tool_call>")
        emitted += chunker.feedToken("**ব্যাটারি** এখন ৭৮.৫ শতাংশ ")
        emitted += chunker.feedToken("আছে।")
        emitted += chunker.finish()

        assertTrue("Expected at least two spoken clauses", emitted.size >= 2)
        assertEquals("আমি এখন ক্রোম খুলছি।", emitted.first())
        val joined = emitted.joinToString(" ")
        assertFalse("Must never speak <think> internals", joined.contains("secret reasoning"))
        assertFalse("Must never speak <tool_call> JSON", joined.contains("open_app"))
        assertTrue("Must preserve decimal numbers cleanly", joined.contains("৭৮.৫"))
        assertFalse("Must strip markdown asterisks", joined.contains("**"))
    }

    @Test
    fun `offline tool bridge parses calls and normalizes legacy aliases to canonical jarvis tools`() {
        val raw = """
            ঠিক আছে, কাজটা করছি।
            <tool_call>{"name":"make_phone_call","arguments":{"name":"রহিম"}}</tool_call>
            <tool_call>{"name":"play_youtube_video","arguments":{"song":"lofi focus"}}</tool_call>
            <tool_call>{"name":"show_teaching_pointer","arguments":{"target_text":"Send button","caption":"এখানে ক্লিক করুন"}}</tool_call>
            <tool_call>{"name":"control_phone","arguments":{"action":"flashlight_on"}}</tool_call>
            <tool_call>{"name":"open_website","arguments":{"url":"https://example.com"}}</tool_call>
        """.trimIndent()

        val calls = OfflineToolBridge.extractToolCalls(raw)
        assertEquals(5, calls.size)

        assertEquals("call_contact", calls[0].name)
        assertEquals("রহিম", calls[0].args.getString("contact_name"))

        assertEquals("search_and_play_youtube", calls[1].name)
        assertEquals("lofi focus", calls[1].args.getString("query"))

        assertEquals("focus_target", calls[2].name)
        assertEquals("Send button", calls[2].args.getString("query_text"))

        assertEquals("set_flashlight", calls[3].name)
        assertTrue(calls[3].args.getBoolean("turn_on"))

        assertEquals("open_website", calls[4].name)
        assertEquals("https://example.com", calls[4].args.getJSONArray("urls").getString(0))

        val stripped = OfflineToolBridge.stripToolTags(raw)
        assertEquals("ঠিক আছে, কাজটা করছি।", stripped)
    }

    @Test
    fun `offline tool bridge extracts trailing unclosed tool call and includes screen share context`() {
        val unclosed = "<tool_call>{\"name\":\"set_volume\",\"arguments\":{\"level_percent\":40}}"
        val calls = OfflineToolBridge.extractToolCalls(unclosed)
        assertEquals(1, calls.size)
        assertEquals("set_volume", calls[0].name)
        assertEquals(40, calls[0].args.getInt("level_percent"))

        val prompt = OfflineToolBridge.buildOfflineSystemPrompt(
            userName = "সাজ্জাদ",
            personality = "বুদ্ধিমান ও দ্রুত",
            screenContext = OfflineScreenSnapshot(
                jpegBytes = null,
                uiSummaryText = "- Send [button] (x=90%, y=92%)",
                isScreenShareActive = true
            )
        )
        assertTrue(prompt.contains("Live Screen Share is ACTIVE"))
        assertTrue(prompt.contains("Send [button]"))
        assertTrue(prompt.contains("save_memory"))
        assertTrue(prompt.contains("recall_memories"))
    }

    @Test
    fun `offline model catalog covers both ram tiers gemma qwen whisper and bilingual neural tts`() {
        val models = OfflineModelCatalog.allModels
        assertTrue(models.any { it.family == "Gemma" && it.ramTier == DeviceRamTier.TIER_4GB })
        assertTrue(models.any { it.family == "Gemma" && it.ramTier == DeviceRamTier.TIER_8GB_PLUS && it.supportsVision })
        assertTrue(models.any { it.family == "Qwen" && it.ramTier == DeviceRamTier.TIER_4GB })
        assertTrue(models.any { it.family == "Qwen" && it.ramTier == DeviceRamTier.TIER_8GB_PLUS })
        assertTrue(models.any { it.category == OfflineAssetCategory.STT_WHISPER && it.languageTag == "multilingual" })
        assertTrue(models.any { it.category == OfflineAssetCategory.TTS_NEURAL && it.languageTag == "bn" })
        assertTrue(models.any { it.category == OfflineAssetCategory.TTS_NEURAL && it.languageTag == "en" })

        assertEquals(OfflineBackendType.LITERT_LM, OfflineModelCatalog.inferBackendFromFileName("gemma-4.litertlm"))
        assertEquals(OfflineBackendType.MEDIAPIPE_TASK, OfflineModelCatalog.inferBackendFromFileName("gemma3.task"))
        assertEquals(OfflineBackendType.GGUF_LLAMA, OfflineModelCatalog.inferBackendFromFileName("qwen2.5.gguf"))
    }

    @Test
    fun `offline brain router queues deduplicates and switches 3-state routing mode`() {
        assertEquals(AiRoutingMode.AUTO, AiRoutingMode.fromKey(null))
        assertEquals(AiRoutingMode.FORCE_OFFLINE, AiRoutingMode.fromKey("FORCE_OFFLINE"))
        assertEquals(AiRoutingMode.FORCE_ONLINE, AiRoutingMode.fromKey("force_online"))

        OfflineBrainRouter.enqueueUnansweredPrompt("হ্যালো জারভিস, সময় কত?", screenShareWasActive = true)
        OfflineBrainRouter.enqueueUnansweredPrompt("হ্যালো জারভিস, সময় কত?", screenShareWasActive = true)
        OfflineBrainRouter.enqueueUnansweredPrompt("ব্যাটারি কত শতাংশ?")

        val drained = OfflineBrainRouter.drainFreshPendingPrompts()
        assertEquals(2, drained.size)
        assertTrue(drained[0].screenShareWasActive)
        assertTrue(OfflineBrainRouter.drainFreshPendingPrompts().isEmpty())

        val forcedOffline = OfflineBrainRouter.setRoutingMode(context, AiRoutingMode.FORCE_OFFLINE)
        assertTrue(forcedOffline.effectiveOfflineActive)
        assertEquals("OFFLINE", forcedOffline.statusBadgeText)

        val forcedOnline = OfflineBrainRouter.setRoutingMode(context, AiRoutingMode.FORCE_ONLINE)
        assertFalse(forcedOnline.effectiveOfflineActive)
    }

    @Test
    fun `hangup standby hides dynamic island unless screen share or active work continues`() {
        val hiddenStandby = VoiceSessionService.shouldShowDynamicIsland(
            sessionOn = false,
            isForeground = false,
            isDynamicIslandEnabled = true,
            isFloatingVoiceControlEnabled = true,
            activeTask = null,
            isScreenSharing = false,
            isStandby = true
        )
        assertFalse("Standby hangup must hide floating Dynamic Island capsule", hiddenStandby)

        val screenShareInBackground = VoiceSessionService.shouldShowDynamicIsland(
            sessionOn = false,
            isForeground = false,
            isDynamicIslandEnabled = true,
            isFloatingVoiceControlEnabled = true,
            activeTask = null,
            isScreenSharing = true,
            isStandby = true
        )
        assertTrue("Background screen share keeps compact capsule visible", screenShareInBackground)

        val activeTaskRunning = VoiceSessionService.shouldShowDynamicIsland(
            sessionOn = false,
            isForeground = false,
            isDynamicIslandEnabled = true,
            isFloatingVoiceControlEnabled = true,
            activeTask = CentralTaskState(
                taskId = "task-1",
                command = "Send WhatsApp message",
                intent = "send_whatsapp_message",
                state = TaskExecutionState.EXECUTING,
                currentStep = "Running"
            ),
            isScreenSharing = false,
            isStandby = true
        )
        assertTrue("Ongoing background automation keeps Dynamic Island visible", activeTaskRunning)
    }

    @Test
    fun `agent task engine prevents automatic lifo auto-bounce unless explicitly requested and persists checkpoint`() {
        AgentTaskEngine.begin("Open Instagram and unlike all liked reels", "gemini-live-tools", forceNew = true)
        val pushed = AgentTaskEngine.pushActiveTask(reason = "User asked quick question")
        assertTrue("Multi-step active task should be saved on LIFO stack", pushed != null)

        assertFalse(
            "Default auto-resume must stay disabled to prevent unexpected app bounces",
            AgentTaskEngine.canAutoResumePausedTask(explicitUserResume = false)
        )
        assertTrue(
            "Explicit user resume phrase must allow resuming the paused task",
            AgentTaskEngine.canAutoResumePausedTask(explicitUserResume = true)
        )

        val prefs = (context as JarvisApp).preferences
        AgentTaskEngine.persistTopCheckpoint(prefs)
        assertTrue(prefs.pausedAutomationCheckpointJson.contains("Open Instagram"))
        AgentTaskEngine.clearPersistedCheckpoint(prefs)
        assertEquals("", prefs.pausedAutomationCheckpointJson)
    }

    @Test
    fun `dynamic island visual policy uses crisp cyan surface when offline brain is active`() {
        val style = DynamicIslandVisualPolicy.resolveStyle(
            networkStatus = NetworkStatus.OFFLINE,
            connectionStatus = "OFFLINE",
            taskState = null,
            defaultBorderColor = 0xFF38BDF8.toInt(),
            isOfflineBrainActive = true,
            activeOfflineModelLabel = "Gemma 4 E2B"
        )
        assertTrue(style.isOfflineBrain)
        assertFalse(style.isNetworkError)
        assertEquals(DynamicIslandVisualPolicy.COLOR_OFFLINE_BRAIN_BG, style.backgroundColor)
        assertEquals(DynamicIslandVisualPolicy.COLOR_OFFLINE_BRAIN_RIM, style.borderColor)
        assertEquals("অফলাইন • Gemma 4 E2B", style.statusHint)
    }

    @Test
    fun `bilingual speech span splitter isolates bangla and english runs without splitting decimals`() {
        val mixed = StreamingClauseChunker.splitBilingualSpeechSpans(
            "আমি এখন Chrome ওপেন করছি এবং ব্যাটারি ৭৮.৫% আছে!"
        )
        assertEquals(3, mixed.size)
        assertEquals("আমি এখন", mixed[0].text)
        assertTrue(mixed[0].isBengali)
        assertEquals("Chrome", mixed[1].text)
        assertFalse(mixed[1].isBengali)
        assertEquals("ওপেন করছি এবং ব্যাটারি ৭৮.৫% আছে!", mixed[2].text)
        assertTrue(mixed[2].isBengali)

        val enOnly = StreamingClauseChunker.splitBilingualSpeechSpans("Opening WhatsApp settings 2.0.")
        assertEquals(1, enOnly.size)
        assertFalse(enOnly[0].isBengali)
    }

    @Test
    fun `offline model repository reconciles unregistered model files from disk and router reads key pool`() {
        val prefs = (context as JarvisApp).preferences
        val prevPool = prefs.rawApiKeyPoolJson
        val prevLegacy = prefs.rawLegacyApiKey
        val prevInstalled = prefs.installedOfflineAssetsJson
        val prevActiveLlm = prefs.activeOfflineLlmId
        val root = OfflineModelRepository.getRootDir(context)
        val llmsDir = java.io.File(root, "llms").apply { mkdirs() }
        val dummyModel = java.io.File(llmsDir, "Qwen3-0.6B.litertlm")
        try {
            // 1. Write a valid-sized model file directly on disk with empty prefs JSON
            dummyModel.writeBytes(ByteArray(1_100_000) { 0x2A })
            prefs.installedOfflineAssetsJson = "[]"
            prefs.activeOfflineLlmId = ""

            val reconciled = OfflineModelRepository.reloadFromStorage(context)
            assertTrue(
                "Disk reconciliation must recover Qwen3-0.6B.litertlm",
                reconciled.any { it.id == "qwen3-0.6b-litert" && it.localPath == dummyModel.absolutePath }
            )

            // 2. Verify router recognizes key added in GeminiApiKeyManager pool even if legacy key is blank
            prefs.rawLegacyApiKey = ""
            com.jarvis.assistant.data.preferences.GeminiApiKeyManager.getPool(prefs)
                .addOrActivateKey("AIzaSyTestPoolKey1234567890", customLabel = "Pool Test", makeActive = true)
            val status = OfflineBrainRouter.refreshStatus(context)
            assertTrue("Router must detect key from GeminiApiKeyManager pool", status.hasCloudApiKey)
        } finally {
            dummyModel.delete()
            prefs.installedOfflineAssetsJson = prevInstalled
            prefs.activeOfflineLlmId = prevActiveLlm
            prefs.rawApiKeyPoolJson = prevPool
            prefs.rawLegacyApiKey = prevLegacy
            com.jarvis.assistant.data.preferences.GeminiApiKeyManager.getPool(prefs).reloadFromStorage()
            OfflineModelRepository.reloadFromStorage(context)
        }
    }
}
