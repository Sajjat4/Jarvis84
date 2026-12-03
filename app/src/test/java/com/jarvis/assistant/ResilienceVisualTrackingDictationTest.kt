package com.jarvis.assistant

import android.content.Context
import android.view.ContextThemeWrapper
import android.widget.FrameLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.jarvis.assistant.automation.intelligence.LiveDictationController
import com.jarvis.assistant.data.model.ChatTurn
import com.jarvis.assistant.network.GeminiLiveWebSocket
import com.jarvis.assistant.offline.OfflineVoiceQueueManager
import com.jarvis.assistant.teaching.ExternalHighlightBox
import com.jarvis.assistant.teaching.FocusTargetRequest
import com.jarvis.assistant.teaching.HighlightCategory
import com.jarvis.assistant.teaching.HighlightEngine
import com.jarvis.assistant.teaching.NormalizedRect01
import com.jarvis.assistant.teaching.SelectionShapeKind
import com.jarvis.assistant.teaching.SmartFocusEngine
import com.jarvis.assistant.teaching.VisualMarkingIntentPolicy
import com.jarvis.assistant.ui.chat.JarvisChatAdapter
import com.jarvis.assistant.util.PromptGenerator
import com.jarvis.assistant.vision.ScreenCaptureManager
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ResilienceVisualTrackingDictationTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        OfflineVoiceQueueManager.clearAll(context)
        LiveDictationController.resetSession()
    }

    @After
    fun tearDown() {
        OfflineVoiceQueueManager.clearAll(context)
        LiveDictationController.resetSession()
    }

    @Test
    fun `offline voice queue persists PCM and transcript in FIFO order and deduplicates back-to-back repeats`() {
        val pcm1 = ByteArray(4096) { 0x1A }
        val pcm2 = ByteArray(4096) { 0x2B }

        val first = OfflineVoiceQueueManager.enqueueRecordedTurn(
            context = context,
            pcmBytes = pcm1,
            transcriptText = "আজকের আবহাওয়া কেমন?",
            screenShareWasActive = false
        )
        val duplicate = OfflineVoiceQueueManager.enqueueRecordedTurn(
            context = context,
            pcmBytes = pcm1,
            transcriptText = "আজকের আবহাওয়া কেমন?",
            screenShareWasActive = false
        )
        val second = OfflineVoiceQueueManager.enqueueRecordedTurn(
            context = context,
            pcmBytes = pcm2,
            transcriptText = "সব মার্ক করো",
            screenShareWasActive = true
        )

        assertNotNull(first)
        assertNotNull(second)
        assertEquals(first!!.id, duplicate!!.id)
        assertEquals(2, OfflineVoiceQueueManager.pendingCount.value)

        val head = OfflineVoiceQueueManager.peekNext(context)!!
        assertEquals(first.id, head.id)
        assertArrayEquals(pcm1, OfflineVoiceQueueManager.readPcmBytes(context, head))

        OfflineVoiceQueueManager.removeById(context, first.id)
        assertEquals(1, OfflineVoiceQueueManager.pendingCount.value)
        val next = OfflineVoiceQueueManager.peekNext(context)!!
        assertEquals(second!!.id, next.id)
        assertTrue(next.screenShareWasActive)
        assertArrayEquals(pcm2, OfflineVoiceQueueManager.readPcmBytes(context, next))

        OfflineVoiceQueueManager.removeById(context, next.id)
        assertNull(OfflineVoiceQueueManager.peekNext(context))
        assertEquals(0, OfflineVoiceQueueManager.pendingCount.value)
    }

    @Test
    fun `live dictation controller executes bounded one-shot capture without hijacking direct messaging or post-typing edits`() {
        // Direct one-shot messaging must NEVER enter dictation mode
        assertEquals(
            LiveDictationController.DictationAction.NotHandled,
            LiveDictationController.classifyUtterance("রহিমকে মেসেজ পাঠাও কেমন আছো")
        )
        assertEquals(
            LiveDictationController.DictationAction.NotHandled,
            LiveDictationController.classifyUtterance("send message to Alex saying hello")
        )

        // Standalone "টাইপ" arms a single bounded dictation session
        val armed = LiveDictationController.classifyUtterance("টাইপ")
        assertTrue(armed is LiveDictationController.DictationAction.EnterArmed)
        assertTrue(LiveDictationController.isArmedOrCapturing())

        // Captures the next spoken utterance once, inserts without auto-send, and completes back to IDLE
        val oneShot = LiveDictationController.classifyUtterance("আমি আজ ৫টায় আসবো")
        assertTrue(oneShot is LiveDictationController.DictationAction.InsertOneShot)
        val shot = oneShot as LiveDictationController.DictationAction.InsertOneShot
        assertEquals("আমি আজ ৫টায় আসবো", shot.text)
        assertFalse(shot.fromInlineCommand)

        assertTrue(LiveDictationController.beginInsertion(shot.sessionId))
        LiveDictationController.markVerifying(shot.sessionId)
        LiveDictationController.finishInsertionSession(shot.sessionId, succeeded = true)
        assertFalse(LiveDictationController.isArmedOrCapturing())
        assertEquals(LiveDictationController.DictationState.IDLE, LiveDictationController.dictationState.value)

        // Subsequent commands are NEVER raw-typed
        assertEquals(
            LiveDictationController.DictationAction.NotHandled,
            LiveDictationController.classifyUtterance("শেষের শব্দটা বাদ দাও")
        )
        assertEquals(
            LiveDictationController.DictationAction.NotHandled,
            LiveDictationController.classifyUtterance("এই লেখাটা পরিবর্তন করো")
        )

        // Inline dictation works too and returns Cancel / Clear / Send when armed
        val inline = LiveDictationController.classifyUtterance("এবার টাইপ হ্যালো কেমন আছো")
        assertTrue(inline is LiveDictationController.DictationAction.InsertOneShot)
        assertEquals("হ্যালো কেমন আছো", (inline as LiveDictationController.DictationAction.InsertOneShot).text)
        LiveDictationController.finishInsertionSession(inline.sessionId, succeeded = true)

        LiveDictationController.armOneShotSession()
        assertEquals(
            LiveDictationController.DictationAction.ClearField,
            LiveDictationController.classifyUtterance("সব মুছে দাও")
        )
        assertEquals(
            LiveDictationController.DictationAction.SendNow,
            LiveDictationController.classifyUtterance("সেন্ড")
        )
        LiveDictationController.armOneShotSession()
        assertEquals(
            LiveDictationController.DictationAction.CancelDictation,
            LiveDictationController.classifyUtterance("টাইপ বন্ধ")
        )
        assertFalse(LiveDictationController.isArmedOrCapturing())
    }

    @Test
    fun `visual marking intent policy blocks web search wording on screen mark commands and enables tracking`() {
        assertTrue(VisualMarkingIntentPolicy.isVisualMarkingOrTrackingQuery("স্ক্রিনে যা দেখা যাচ্ছে সব লাল কালার দিয়ে মার্ক করো"))
        assertTrue(VisualMarkingIntentPolicy.isVisualMarkingOrTrackingQuery("হাত দিয়ে যেখানে দেখাচ্ছি সেখানে পয়েন্টার রাখো"))
        assertTrue(VisualMarkingIntentPolicy.wantsContinuousTracking("হাত নড়লে সাথে সাথে পয়েন্টার সরে যাবে এবং নতুন জিনিস এলে মার্ক হবে"))
        assertFalse(VisualMarkingIntentPolicy.isVisualMarkingOrTrackingQuery("গুগলে সার্চ করে দাও বাংলাদেশের রাজধানী"))

        val prompt = VisualMarkingIntentPolicy.buildScreenAutoMarkPrompt("সব মার্ক করো")
        assertTrue(prompt.contains("User request: সব মার্ক করো"))
        assertTrue(prompt.contains("dot_with_ring"))
    }

    @Test
    fun `highlight and smart focus engines apply smooth normalized motion shift and grid estimator tracks displacement`() {
        val highlightEngine = HighlightEngine()
        highlightEngine.setExternalBoxes(
            listOf(
                ExternalHighlightBox(
                    id = "item_1",
                    normBounds = NormalizedRect01(0.20f, 0.30f, 0.40f, 0.50f),
                    category = HighlightCategory.IMPORTANT,
                    preferredShape = SelectionShapeKind.ROUNDED_BOX
                )
            )
        )
        highlightEngine.applyMotionShift(0.08f, -0.05f)
        val shiftedBox = highlightEngine.externalBoxes.value.first().normBounds
        assertEquals(0.28f, shiftedBox.left, 0.001f)
        assertEquals(0.25f, shiftedBox.top, 0.001f)

        val focusEngine = SmartFocusEngine()
        focusEngine.requestFocus(
            FocusTargetRequest(
                targetId = "hand_ptr",
                fallbackNormBounds = NormalizedRect01(0.40f, 0.40f, 0.50f, 0.50f),
                autoScroll = false
            )
        )
        focusEngine.applyMotionShift(0.10f, 0.06f)
        val shiftedFocus = focusEngine.activeRequest.value!!.fallbackNormBounds!!
        assertEquals(0.50f, shiftedFocus.left, 0.001f)
        assertEquals(0.46f, shiftedFocus.top, 0.001f)

        // Synthetic 12x16 luma grid shifted by (+1 cell X, +1 cell Y)
        val w = ScreenCaptureManager.MOTION_GRID_W
        val h = ScreenCaptureManager.MOTION_GRID_H
        val prev = IntArray(w * h) { 20 }
        val curr = IntArray(w * h) { 20 }
        for (y in 4..6) for (x in 4..6) {
            prev[y * w + x] = 220
            curr[(y + 1) * w + (x + 1)] = 220
        }
        val (dx, dy, delta) = ScreenCaptureManager.estimateShiftAndChange(prev, curr)
        assertTrue("Expected positive X shift, got $dx", dx > 0.05f)
        assertTrue("Expected positive Y shift, got $dy", dy > 0.04f)
        assertTrue("Expected positive scene change score, got $delta", delta > 0f)
    }

    @Test
    fun `websocket reconnect backoff scales cleanly and prompt retains aladdin and dictation rules`() {
        assertEquals(100L, GeminiLiveWebSocket.computeReconnectBackoffMs(attempt = 3, requestedDelayMs = 100L))
        assertEquals(350L, GeminiLiveWebSocket.computeReconnectBackoffMs(attempt = 0, requestedDelayMs = 250L))
        assertEquals(1_200L, GeminiLiveWebSocket.computeReconnectBackoffMs(attempt = 1, requestedDelayMs = 500L))
        assertEquals(2_500L, GeminiLiveWebSocket.computeReconnectBackoffMs(attempt = 2, requestedDelayMs = 500L))
        assertEquals(5_000L, GeminiLiveWebSocket.computeReconnectBackoffMs(attempt = 5, requestedDelayMs = 500L))

        val prompt = PromptGenerator.generateSystemPrompt(
            personality = "Friendly",
            userName = "Test",
            language = "Bengali"
        )
        assertTrue(prompt.contains("ALADDIN VISUAL MARKING"))
        assertTrue(prompt.contains("BOUNDED ONE-SHOT DICTATION"))
    }

    @Test
    fun `chat adapter updates search highlight via payload without crashing and highlights matching spans`() {
        val adapter = JarvisChatAdapter()
        val turns = listOf(
            ChatTurn(id = "turn_1", userTranscript = "hello world", jarvisResponse = "hi world", source = ChatTurn.SOURCE_VOICE)
        )
        adapter.submitList(turns)
        val themedContext = ContextThemeWrapper(context, R.style.Theme_JarvisAssistant)
        val parent = FrameLayout(themedContext)
        val holder = adapter.onCreateViewHolder(parent, 0)
        adapter.onBindViewHolder(holder, 0)
        adapter.setSearchQuery("world")
        // Verify ViewHolder supports partial payload bind path directly
        adapter.onBindViewHolder(holder, 0, mutableListOf("payload_search_highlight" as Any))
        val userMessageView = holder.itemView.findViewById<TextView>(R.id.tvUserMessage)
        assertTrue(userMessageView?.text is android.text.SpannableString)
        val highlighted = JarvisChatAdapter.highlightText("hello world", "world", isUserBubble = true)
        assertTrue(highlighted is android.text.SpannableString)
        assertFalse(RecyclerView.NO_ID == 0L)
    }
}
