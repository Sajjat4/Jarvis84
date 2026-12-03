package com.jarvis.assistant.automation.agent

import com.jarvis.assistant.audio.AudioFrequencyData
import com.jarvis.assistant.audio.VoiceActivityDetector
import com.jarvis.assistant.automation.command.StandbyAndCloseCommandMatcher
import com.jarvis.assistant.automation.intelligence.DeepLinkResolver
import com.jarvis.assistant.automation.state.CentralTaskStateManager
import com.jarvis.assistant.automation.state.TaskExecutionState
import com.jarvis.assistant.automation.state.VerificationOutcome
import com.jarvis.assistant.background.VoiceSessionService
import com.jarvis.assistant.vision.HighlightGeometryPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class Diagnostic2026FixesTest {

    @Before
    fun setUp() {
        AgentTaskEngine.resetForSession()
        CentralTaskStateManager.resetForTests()
    }

    @After
    fun tearDown() {
        AgentTaskEngine.resetForSession()
        CentralTaskStateManager.resetForTests()
    }

    @Test
    fun standbyMatcherRecognizesSelfStandbyAndCancelUtterances() {
        assertTrue(StandbyAndCloseCommandMatcher.isExplicitStandbyOrMinimizeCommand("JARVIS go to background now"))
        assertTrue(StandbyAndCloseCommandMatcher.isExplicitStandbyOrMinimizeCommand("ব্যাকগ্রাউন্ডে চলে যাও"))
        assertTrue(StandbyAndCloseCommandMatcher.isExplicitStandbyOrMinimizeCommand("নিজেকে বন্ধ করে দাও"))
        assertTrue(StandbyAndCloseCommandMatcher.isStopOrCancelAutomationUtterance("সব বন্ধ করো"))
        assertTrue(StandbyAndCloseCommandMatcher.isStopOrCancelAutomationUtterance("stop automation right now"))
        assertFalse(StandbyAndCloseCommandMatcher.isExplicitStandbyOrMinimizeCommand("do not go to background"))
        assertFalse(StandbyAndCloseCommandMatcher.isStopOrCancelAutomationUtterance("Open ChatGPT and ask a question"))
    }

    @Test
    fun agentTaskEngineExcludesStopAndTrivialGoalsFromPausedStack() {
        AgentTaskEngine.begin("সব বন্ধ করো", scope = "gemini-live-tools", forceNew = true)
        val pushedStop = AgentTaskEngine.pushActiveTask("Interrupted")
        assertNull(pushedStop)
        assertFalse(AgentTaskEngine.hasPausedTasks())

        AgentTaskEngine.begin("Open WhatsApp", scope = "gemini-live-tools", forceNew = true)
        val pushedTrivial = AgentTaskEngine.pushActiveTask("Interrupted")
        assertNull(pushedTrivial)
        assertFalse(AgentTaskEngine.hasPausedTasks())

        val multiStep = AgentTaskEngine.begin("Open ChatGPT ask for a caption and copy it to Gemini", forceNew = true)
        assertEquals("Open ChatGPT ask for a caption and copy it to Gemini", multiStep.originalGoal)
        val pushedReal = AgentTaskEngine.pushActiveTask("Interrupted by quick question")
        assertNotNull(pushedReal)
        assertTrue(AgentTaskEngine.hasPausedTasks())
    }

    @Test
    fun vadFiltersLoudspeakerBackgroundMediaWhileKeepingOwnerAndQuestions() {
        val vad = VoiceActivityDetector()

        val mediaClip = vad.classifyUtteranceSource(
            transcript = "Subscribe now",
            isAssistantSpeaking = false,
            externalMediaPlaying = true,
            hasHeadset = false,
            ownerVoiceConfigured = true,
            ownerVoiceVerified = false,
            explicitWakeOrQuestionCue = false
        )
        assertEquals(VoiceActivityDetector.SpeechSource.BACKGROUND_MEDIA, mediaClip)

        val ownerQuestion = vad.classifyUtteranceSource(
            transcript = "Hey Jarvis explain what is on screen?",
            isAssistantSpeaking = false,
            externalMediaPlaying = true,
            hasHeadset = false,
            ownerVoiceConfigured = true,
            ownerVoiceVerified = false,
            explicitWakeOrQuestionCue = true
        )
        assertEquals(VoiceActivityDetector.SpeechSource.USER_SPEECH, ownerQuestion)

        val freq = AudioFrequencyData(
            amplitude = 0.25f,
            bass = 0.10f,
            mid = 0.16f,
            high = 0.08f,
            zcr = 0.12f,
            crestFactor = 2.4f,
            pitchHz = 180f
        )
        repeat(2) { idx ->
            val decision = vad.processFrame(
                amplitude = 0.25f,
                frequencyData = freq,
                nowMs = 10_000L + idx * 20L,
                isAssistantSpeaking = true,
                hasHeadset = false,
                externalMediaPlaying = true,
                lastPlaybackEndTimeMs = 0L,
                bargeInEnabled = true
            )
            assertFalse(decision.shouldBargeIn)
        }
    }

    @Test
    fun actionVerifierRecognizesInPlaceControlsCopyAndAiSend() {
        assertTrue(ActionVerifier.isNonNavigatingInPlaceControl("Copy", "কপি করুন", null, "com.openai.chatgpt"))
        assertTrue(ActionVerifier.isNonNavigatingInPlaceControl("Unmute", "Unmute video", null, "com.google.android.youtube"))
        assertTrue(ActionVerifier.isNonNavigatingInPlaceControl("Send", "পাঠান", null, "com.google.android.apps.bard"))
        assertFalse(ActionVerifier.isNonNavigatingInPlaceControl("Settings", "Settings", null, "com.android.settings"))

        assertTrue(ActionVerifier.isCopyIntentControl("Copy", "কপি করুন"))
        assertTrue(ActionVerifier.isSendOrSubmitAiPromptControl("Send", "Send prompt", null, "com.openai.chatgpt"))
        assertFalse(ActionVerifier.isSendOrSubmitAiPromptControl("Send", "Send", null, "com.whatsapp"))
    }

    @Test
    fun deepLinkResolverOrdersFacebookDyiLinksFirst() {
        val links = DeepLinkResolver.buildFacebookDataDownloadLinks()
        assertTrue(links.size >= 3)
        assertTrue(links.first().uriString.startsWith("fb://"))
        assertEquals("com.facebook.katana", links.first().targetPackage)
        assertTrue(links.any { it.uriString.contains("accountscenter.facebook.com") })
    }

    @Test
    fun dynamicIslandHidesTerminalStateInForegroundHome() {
        var now = 2_000_000L
        CentralTaskStateManager.setClockForTests { now }
        val started = CentralTaskStateManager.startTask("Open YouTube", "OPEN_APP", taskId = "t_fg_1")
        CentralTaskStateManager.updateState(started.taskId, TaskExecutionState.EXECUTING, progressPercent = 50)
        val runningTask = CentralTaskStateManager.activeTask.value

        assertTrue(
            VoiceSessionService.shouldShowDynamicIsland(
                sessionOn = true,
                isForeground = true,
                isDynamicIslandEnabled = true,
                isFloatingVoiceControlEnabled = true,
                activeTask = runningTask,
                nowMs = now
            )
        )

        val terminalTask = CentralTaskStateManager.completeWithVerification(
            taskId = started.taskId,
            outcome = VerificationOutcome.VERIFIED_SUCCESS,
            summary = "Opened"
        )
        now += 500L
        assertFalse(
            VoiceSessionService.shouldShowDynamicIsland(
                sessionOn = false,
                isForeground = true,
                isDynamicIslandEnabled = true,
                isFloatingVoiceControlEnabled = true,
                activeTask = terminalTask,
                nowMs = now
            )
        )
        assertTrue(
            VoiceSessionService.shouldShowDynamicIsland(
                sessionOn = false,
                isForeground = false,
                isDynamicIslandEnabled = true,
                isFloatingVoiceControlEnabled = true,
                activeTask = terminalTask,
                nowMs = now
            )
        )
    }

    @Test
    fun highlightGeometryPlanIncludesOrbTetherDefaults() {
        val plan = HighlightGeometryPolicy.buildHighlightPlan(
            rawLines = listOf(HighlightGeometryPolicy.RawLineInput(120, 400, 680, 400, label = "Formula")),
            caption = "Step 1"
        )
        assertNotNull(plan)
        assertEquals(500f, plan!!.orbOriginXNorm, 0.01f)
        assertEquals(44f, plan.orbOriginYNorm, 0.01f)
        assertTrue(plan.showOrbTether)
        assertTrue(plan.showPointerCursor)
    }
}
