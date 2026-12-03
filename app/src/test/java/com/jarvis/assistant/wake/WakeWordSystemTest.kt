package com.jarvis.assistant.wake

import com.jarvis.assistant.automation.session.SessionStateManager
import com.jarvis.assistant.automation.session.VoiceSessionState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class WakeWordSystemTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Before
    fun setUp() {
        WakeWordDiagnostics.clearForTesting()
        SessionStateManager.updateState(VoiceSessionState.IDLE)
    }

    @Test
    fun offlineModelPersistence_validatesExistingEnInModelWithoutDuplication() {
        val rootDir = tempFolder.newFolder("files")
        val modelDir = File(rootDir, "vosk-model").apply { mkdirs() }
        File(modelDir, "am").mkdirs()
        File(modelDir, "conf").mkdirs()
        File(modelDir, "graph").mkdirs()

        // Create > 1 MB acoustic file + conf + graph matching existing Vosk structure
        File(modelDir, "am/final.mdl").writeBytes(ByteArray(1_200_000) { 1 })
        File(modelDir, "conf/model.conf").writeText("--beam=10.0\n")
        File(modelDir, "graph/Gr.fst").writeBytes(byteArrayOf(1, 2, 3, 4))

        val report = OfflineModelPersistenceManager.inspectDirectory(
            modelDir = modelDir,
            persistedModelId = "en-in-small",
            persistedModelTitle = "Banglish & South Asian English (Recommended)"
        )

        assertTrue(report.exists)
        assertTrue(report.isValid)
        assertEquals("en-in-small", report.modelId)
        assertEquals("Banglish & South Asian English (Recommended)", report.modelTitle)
        assertTrue(report.diskSizeMb > 1.0f)
        assertTrue(report.missingFiles.isEmpty())
        // Ensure inspection does not duplicate the model directory
        assertEquals(listOf("vosk-model"), rootDir.listFiles()?.map { it.name })
    }

    @Test
    fun offlineModelPersistence_detectsMissingAcousticMarkerOrAbsentDirectory() {
        val missingDir = File(tempFolder.root, "non_existent_vosk")
        val missingReport = OfflineModelPersistenceManager.inspectDirectory(missingDir)
        assertFalse(missingReport.exists)
        assertFalse(missingReport.isValid)
        assertTrue(missingReport.missingFiles.contains("am/final.mdl"))

        val partialDir = tempFolder.newFolder("partial-vosk-model")
        File(partialDir, "conf").mkdirs()
        File(partialDir, "conf/mfcc.conf").writeText("--sample-frequency=16000\n")
        val partialReport = OfflineModelPersistenceManager.inspectDirectory(partialDir)
        assertTrue(partialReport.exists)
        assertFalse(partialReport.isValid)
        assertTrue(partialReport.missingFiles.contains("am/final.mdl"))
        assertTrue(partialReport.missingFiles.contains("graph/*"))
    }

    @Test
    fun wakeAdapter_acceptsHeyJarvisAndBanglishVariants_andRejectsStandaloneJarvis() {
        val adapter = ExistingOfflineWakeWordAdapter(
            debounceWindowMs = 2000L,
            standbyCooldownMs = 800L
        )
        val heyJarvisJson = """
            {
              "text": "hey jarvis",
              "result": [
                {"word": "hey", "conf": 0.88},
                {"word": "jarvis", "conf": 0.91}
              ]
            }
        """.trimIndent()
        val singleJarvisJson = """
            {
              "text": "jarvis",
              "result": [
                {"word": "jarvis", "conf": 0.86}
              ]
            }
        """.trimIndent()
        val banglishJson = """
            {
              "text": "hey jarvish",
              "result": [
                {"word": "hey", "conf": 0.78},
                {"word": "jarvish", "conf": 0.74}
              ]
            }
        """.trimIndent()

        val r1 = adapter.evaluateHypothesisJson(heyJarvisJson, nowMs = 10_000L)
        assertTrue(r1.accepted)
        assertEquals("hey jarvis", r1.phrase)
        assertTrue(r1.confidence >= 0.89)

        val r2 = adapter.evaluateHypothesisJson(singleJarvisJson, nowMs = 13_000L)
        assertFalse(r2.accepted)
        assertEquals("not_wake_phrase", r2.rejectionReason)

        val r3 = adapter.evaluateHypothesisJson(banglishJson, nowMs = 16_000L)
        assertTrue(r3.accepted)
        assertEquals("hey jarvish", r3.phrase)
        assertEquals(2, WakeWordDiagnostics.getAcceptedWakeCount())
    }

    @Test
    fun wakeAdapter_rejectsUnknownLowConfidenceCallsAndDuplicates() {
        val adapter = ExistingOfflineWakeWordAdapter(
            debounceWindowMs = 2200L,
            standbyCooldownMs = 800L
        )

        assertFalse(adapter.evaluateHypothesisJson("""{"text":"[unk]"}""", nowMs = 1000L).accepted)
        assertFalse(adapter.evaluateHypothesisJson("", nowMs = 1000L).accepted)
        assertFalse(adapter.evaluateHypothesisJson("not-json", nowMs = 1000L).accepted)

        val nonWake = """{"text":"open youtube","result":[{"word":"open","conf":0.95},{"word":"youtube","conf":0.95}]}"""
        val nonWakeRes = adapter.evaluateHypothesisJson(nonWake, nowMs = 2000L)
        assertFalse(nonWakeRes.accepted)
        assertEquals("not_wake_phrase", nonWakeRes.rejectionReason)

        val singleRejected = """{"text":"jarvis","result":[{"word":"jarvis","conf":0.92}]}"""
        val singleRes = adapter.evaluateHypothesisJson(singleRejected, nowMs = 2300L)
        assertFalse(singleRes.accepted)
        assertEquals("not_wake_phrase", singleRes.rejectionReason)

        val lowConf = """{"text":"hey jarvis","result":[{"word":"hey","conf":0.22},{"word":"jarvis","conf":0.30}]}"""
        val lowConfRes = adapter.evaluateHypothesisJson(lowConf, nowMs = 2500L)
        assertFalse(lowConfRes.accepted)
        assertEquals("low_confidence", lowConfRes.rejectionReason)

        val valid = """{"text":"hey jarvis","result":[{"word":"hey","conf":0.90},{"word":"jarvis","conf":0.92}]}"""
        assertEquals(
            "phone_call_active",
            adapter.evaluateHypothesisJson(valid, nowMs = 3000L, isPhoneCallActive = true).rejectionReason
        )

        adapter.markStandbyActivated(nowMs = 4000L)
        assertEquals(
            "standby_cooldown",
            adapter.evaluateHypothesisJson(valid, nowMs = 4300L).rejectionReason
        )

        val firstAccepted = adapter.evaluateHypothesisJson(valid, nowMs = 5000L)
        assertTrue(firstAccepted.accepted)

        // Duplicate within debounce window must be ignored
        val duplicateRejected = adapter.evaluateHypothesisJson(valid, nowMs = 6000L)
        assertFalse(duplicateRejected.accepted)
        assertEquals("debounced_duplicate", duplicateRejected.rejectionReason)
    }

    @Test
    fun wakeAdapter_enforcesOptionalOwnerSpeakerBiometricsWhenEnabled() {
        val adapter = ExistingOfflineWakeWordAdapter(
            debounceWindowMs = 1000L,
            standbyCooldownMs = 0L
        )
        val withoutSpk = """{"text":"hey jarvis","result":[{"word":"hey","conf":0.9},{"word":"jarvis","conf":0.9}]}"""
        val withSpk = """{"text":"hey jarvis","result":[{"word":"hey","conf":0.9},{"word":"jarvis","conf":0.9}],"spk":[0.1,0.2,0.3]}"""

        val missingSpk = adapter.evaluateHypothesisJson(
            hypothesisJson = withoutSpk,
            nowMs = 10_000L,
            requireOwnerVoice = true,
            ownerVerifier = { true }
        )
        assertFalse(missingSpk.accepted)
        assertEquals("missing_speaker_vector", missingSpk.rejectionReason)

        val mismatchSpk = adapter.evaluateHypothesisJson(
            hypothesisJson = withSpk,
            nowMs = 12_000L,
            requireOwnerVoice = true,
            ownerVerifier = { false }
        )
        assertFalse(mismatchSpk.accepted)
        assertEquals("speaker_mismatch", mismatchSpk.rejectionReason)

        val matchedSpk = adapter.evaluateHypothesisJson(
            hypothesisJson = withSpk,
            nowMs = 14_000L,
            requireOwnerVoice = true,
            ownerVerifier = { vec -> vec.size == 3 }
        )
        assertTrue(matchedSpk.accepted)
        assertTrue(matchedSpk.speakerVerified)
    }

    @Test
    fun audioSessionManager_enforcesSingleOwnerMicrophoneHandoff() = runBlocking {
        var fakeWakeRunning = false
        var startCount = 0
        var stopCount = 0

        val fakeControl = object : JarvisAudioSessionManager.WakeEngineControl {
            override fun isRunning(): Boolean = fakeWakeRunning
            override fun start(): Boolean {
                startCount++
                fakeWakeRunning = true
                return true
            }

            override fun stop(reason: String) {
                stopCount++
                fakeWakeRunning = false
            }
        }

        val audioManager = JarvisAudioSessionManager(handoffDelayMs = 0L, resumeDelayMs = 0L)
        audioManager.attachWakeControl(fakeControl)

        assertTrue(audioManager.startWakeWordCapture(fakeControl))
        assertEquals(MicrophoneOwner.OFFLINE_WAKE_WORD, audioManager.owner.value)
        assertTrue(fakeWakeRunning)

        // Transition to active ASR must stop passive wake detector before active ASR starts
        val acquired = audioManager.acquireForActiveAsr {
            assertFalse("Passive wake engine must stop before ASR acquires mic", fakeWakeRunning)
            true
        }
        assertTrue(acquired)
        assertEquals(MicrophoneOwner.ACTIVE_ASR, audioManager.owner.value)
        assertEquals(1, stopCount)

        // Wake engine cannot steal mic while active ASR holds ownership
        assertFalse(audioManager.startWakeWordCapture(fakeControl))

        // End ASR session -> return microphone ownership cleanly to offline wake detector
        val restored = audioManager.releaseFromActiveAsr(resumeWakeWord = true)
        assertTrue(restored)
        assertTrue(fakeWakeRunning)
        assertEquals(MicrophoneOwner.OFFLINE_WAKE_WORD, audioManager.owner.value)
        assertEquals(2, startCount)

        // Disable monitoring on release
        audioManager.stopWakeWordCapture("test_done")
        assertFalse(fakeWakeRunning)
        assertEquals(MicrophoneOwner.NONE, audioManager.owner.value)
    }

    @Test
    fun recoveryManager_enforcesBoundedExponentialBackoffAndResetsCleanly() = runBlocking {
        val recovery = WakeWordServiceRecoveryManager(
            maxRetryAttempts = 4,
            baseDelayMs = 10L,
            maxDelayMs = 50L
        )
        assertEquals(10L, recovery.nextBackoffDelayMs())
        assertEquals(20L, recovery.nextBackoffDelayMs())
        assertEquals(40L, recovery.nextBackoffDelayMs())
        assertEquals(50L, recovery.nextBackoffDelayMs()) // capped at maxDelayMs
        assertNull(recovery.nextBackoffDelayMs())        // bounded: no infinite retry

        recovery.reset()
        assertEquals(0, recovery.currentAttemptCount())

        var recoveredOnAttempt = 0
        val scheduled = recovery.scheduleRecovery(
            scope = this,
            reason = "mic_busy",
            onAttemptRecovery = { attempt ->
                recoveredOnAttempt = attempt
                true
            },
            onExhausted = { errorReason ->
                throw AssertionError("Should not exhaust on successful recovery: $errorReason")
            }
        )
        assertTrue(scheduled)
        // Wait briefly for coroutine on runBlocking dispatcher
        kotlinx.coroutines.yield()
        kotlinx.coroutines.delay(40L)
        assertEquals(1, recoveredOnAttempt)
        assertEquals(1, WakeWordDiagnostics.getRecoveryCount())
        assertEquals(0, recovery.currentAttemptCount())
    }

    @Test
    fun diagnosticsAndSessionStateManager_syncWakeUiSessionIdWithoutStalling() {
        SessionStateManager.notifyWakeWordDetected("wake-101", "Hey Jarvis")
        val wakeEvent = SessionStateManager.lastWakeEvent.value
        assertNotNull(wakeEvent)
        assertEquals("wake-101", wakeEvent?.sessionId)
        assertEquals("Hey Jarvis", wakeEvent?.phrase)
        assertEquals("WAKE", SessionStateManager.connectionStatus.value)
        assertEquals(VoiceSessionState.CONNECTING, SessionStateManager.voiceState.value)
        assertFalse(SessionStateManager.isPaused.value)

        SessionStateManager.notifyWakeWordDetected("wake-102", "Jarvis")
        assertNotEquals(wakeEvent?.sessionId, SessionStateManager.lastWakeEvent.value?.sessionId)

        val snapshot = WakeWordRuntimeSnapshot(
            state = WakeWordRuntimeState.LISTENING,
            modelReady = true,
            modelId = "en-in-small",
            modelTitle = "Banglish & South Asian English (Recommended)",
            modelDiskSizeMb = 54.1f,
            isMicCapturingForWakeWord = true,
            isForegroundServiceActive = true,
            isBackgroundMonitoringEnabled = true,
            isScreenOffMonitoringEnabled = true,
            isDefaultAssistant = true,
            isVoiceInteractionActive = true
        )
        val report = WakeWordDiagnostics.buildHumanReadableReport(snapshot)
        assertTrue(report.contains("Banglish & South Asian English"))
        assertTrue(report.contains("54.1 MB"))
        assertTrue(report.contains("VoiceInteraction Active: true"))
    }

    @Test
    fun wakeAdapter_acceptsRealisticSouthAsianConfidenceAndRejectsBelowFloor() {
        val adapter = ExistingOfflineWakeWordAdapter(
            debounceWindowMs = 1000L,
            standbyCooldownMs = 0L
        )
        val moderateHeyJarvis = """
            {
              "text": "hey jarvis",
              "result": [
                {"word": "hey", "conf": 0.54},
                {"word": "jarvis", "conf": 0.56}
              ]
            }
        """.trimIndent()
        val moderateBanglishHeyJarvis = """
            {
              "text": "hei jarbes",
              "result": [
                {"word": "hei", "conf": 0.58},
                {"word": "jarbes", "conf": 0.62}
              ]
            }
        """.trimIndent()
        val noiseLow = """
            {
              "text": "hey jarvis",
              "result": [
                {"word": "hey", "conf": 0.25},
                {"word": "jarvis", "conf": 0.30}
              ]
            }
        """.trimIndent()

        assertTrue(adapter.evaluateHypothesisJson(moderateHeyJarvis, nowMs = 5_000L).accepted)
        assertTrue(adapter.evaluateHypothesisJson(moderateBanglishHeyJarvis, nowMs = 7_000L).accepted)
        assertFalse(adapter.evaluateHypothesisJson(noiseLow, nowMs = 9_000L).accepted)
    }

    @Test
    fun hangUp_clearsActiveAndTerminalTasksAndHidesDynamicIsland() {
        com.jarvis.assistant.automation.state.CentralTaskStateManager.resetForTests()
        val task = com.jarvis.assistant.automation.state.CentralTaskStateManager.startTask(
            command = "Open YouTube",
            intent = "OPEN_APP"
        )
        assertTrue(com.jarvis.assistant.automation.state.CentralTaskStateManager.hasVisibleTask())
        assertTrue(
            com.jarvis.assistant.background.VoiceSessionService.shouldShowDynamicIsland(
                sessionOn = true,
                isForeground = false,
                isDynamicIslandEnabled = true,
                isFloatingVoiceControlEnabled = true,
                activeTask = task
            )
        )

        com.jarvis.assistant.automation.state.CentralTaskStateManager.clearOnHangUp("Hung up by user")
        assertFalse(com.jarvis.assistant.automation.state.CentralTaskStateManager.hasVisibleTask())
        assertNull(com.jarvis.assistant.automation.state.CentralTaskStateManager.activeTask.value)
        assertFalse(
            com.jarvis.assistant.background.VoiceSessionService.shouldShowDynamicIsland(
                sessionOn = false,
                isForeground = false,
                isDynamicIslandEnabled = true,
                isFloatingVoiceControlEnabled = true,
                activeTask = com.jarvis.assistant.automation.state.CentralTaskStateManager.activeTask.value
            )
        )
    }

    @Test
    fun wakeSensitivity_controlsConfidenceAndPreampThresholdsDeterministically() {
        val adapter = ExistingOfflineWakeWordAdapter(
            debounceWindowMs = 0L,
            standbyCooldownMs = 0L
        )
        val softHeyJarvis = """
            {
              "text": "hey jarvis",
              "result": [
                {"word": "hey", "conf": 0.35},
                {"word": "jarvis", "conf": 0.37}
              ]
            }
        """.trimIndent()

        // HIGH sensitivity accepts soft multi-word speech (0.36 >= 0.32 & < 0.38/0.50), whereas NORMAL (0.38) and LOW (0.50) reject
        assertTrue(
            adapter.evaluateHypothesisJson(
                softHeyJarvis,
                nowMs = 1_000L,
                sensitivity = com.jarvis.assistant.audio.WakeSensitivity.HIGH
            ).accepted
        )
        assertFalse(
            adapter.evaluateHypothesisJson(
                softHeyJarvis,
                nowMs = 2_000L,
                sensitivity = com.jarvis.assistant.audio.WakeSensitivity.NORMAL
            ).accepted
        )
        assertFalse(
            adapter.evaluateHypothesisJson(
                softHeyJarvis,
                nowMs = 3_000L,
                sensitivity = com.jarvis.assistant.audio.WakeSensitivity.LOW
            ).accepted
        )

        // Preamp gain scales higher in HIGH mode than LOW mode
        val highGain = com.jarvis.assistant.audio.AudioUtils.computeAdaptivePreampGain(
            rawRms = 0.002f,
            noiseFloor = 0.0005f,
            targetRms = com.jarvis.assistant.audio.WakeSensitivity.HIGH.targetPreampRms,
            maxGain = com.jarvis.assistant.audio.WakeSensitivity.HIGH.maxPreampGain
        )
        val lowGain = com.jarvis.assistant.audio.AudioUtils.computeAdaptivePreampGain(
            rawRms = 0.002f,
            noiseFloor = 0.0005f,
            targetRms = com.jarvis.assistant.audio.WakeSensitivity.LOW.targetPreampRms,
            maxGain = com.jarvis.assistant.audio.WakeSensitivity.LOW.maxPreampGain
        )
        assertTrue(highGain > lowGain)
    }

    @Test
    fun highPassFilter_stripsDcOffsetWhilePreservingSpeechSignal() {
        val sampleCount = 640
        val dcPlusTone = ByteArray(sampleCount * 2)
        for (i in 0 until sampleCount) {
            val s = (4000 + 250.0 * kotlin.math.sin(2.0 * Math.PI * 300.0 * i / 16000.0)).toInt()
            dcPlusTone[i * 2] = (s and 0xFF).toByte()
            dcPlusTone[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
        }
        val state = com.jarvis.assistant.audio.AudioUtils.HighPassFilterState()
        val filtered = com.jarvis.assistant.audio.AudioUtils.applyHighPassFilter(dcPlusTone, dcPlusTone.size, state)
        // After transient settles (last 320 samples), mean sample amplitude should be near 0 instead of 4000
        var sum = 0L
        for (i in 320 until sampleCount) {
            val lo = filtered[i * 2].toInt() and 0xFF
            val hi = filtered[i * 2 + 1].toInt()
            val sample = ((hi shl 8) or lo).toShort().toInt()
            sum += sample
        }
        val meanAfterFilter = kotlin.math.abs(sum.toDouble() / 320.0)
        assertTrue("Expected DC bias removed cleanly, mean=$meanAfterFilter", meanAfterFilter < 150.0)
    }

    @Test
    fun enrollmentQualityAnalyzer_verifiesFivePromptsAndDetectsBadAudio() {
        val prompts = com.jarvis.assistant.audio.WakeSampleQualityAnalyzer.ENROLLMENT_PROMPTS
        assertEquals(5, prompts.size)
        assertEquals(listOf("JARVIS", "Hey JARVIS", "জার্ভিস", "হেই জার্ভিস", "Jarvis shono"), prompts.map { it.phrase })

        // Too short (<380ms -> e.g. 200ms = 3200 samples = 6400 bytes)
        val shortPcm = ByteArray(6400)
        val shortRes = com.jarvis.assistant.audio.WakeSampleQualityAnalyzer.analyzeAcousticQuality(shortPcm)
        assertFalse(shortRes.passedQuality)
        assertEquals(com.jarvis.assistant.audio.SampleQualityGrade.TOO_SHORT, shortRes.grade)

        // Silent 1s recording (16000 samples = 32000 bytes)
        val silentPcm = ByteArray(32000)
        val silentRes = com.jarvis.assistant.audio.WakeSampleQualityAnalyzer.analyzeAcousticQuality(silentPcm)
        assertFalse(silentRes.passedQuality)
        assertEquals(com.jarvis.assistant.audio.SampleQualityGrade.TOO_QUIET, silentRes.grade)

        // Clipped 1s recording
        val clippedPcm = ByteArray(32000)
        for (i in 0 until 16000) {
            val s = if (i % 2 == 0) 32700 else -32700
            clippedPcm[i * 2] = (s and 0xFF).toByte()
            clippedPcm[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
        }
        val clippedRes = com.jarvis.assistant.audio.WakeSampleQualityAnalyzer.analyzeAcousticQuality(clippedPcm)
        assertFalse(clippedRes.passedQuality)
        assertEquals(com.jarvis.assistant.audio.SampleQualityGrade.CLIPPED, clippedRes.grade)

        // Clear 1s speech-like burst (0.25s quiet + 0.65s 240Hz tone @ amp 3000 + 0.1s quiet)
        val goodPcm = ByteArray(32000)
        for (i in 4000 until 14400) {
            val s = (3000.0 * kotlin.math.sin(2.0 * Math.PI * 240.0 * i / 16000.0)).toInt()
            goodPcm[i * 2] = (s and 0xFF).toByte()
            goodPcm[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
        }
        val goodRes = com.jarvis.assistant.audio.WakeSampleQualityAnalyzer.analyzeAcousticQuality(goodPcm)
        assertTrue("Expected clear synthetic speech to pass quality: ${goodRes.qualitySummary}", goodRes.passedQuality)
        assertTrue(goodRes.snrDb > 10f)
    }
}
