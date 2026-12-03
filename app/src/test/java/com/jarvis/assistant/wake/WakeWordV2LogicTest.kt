package com.jarvis.assistant.wake

import com.jarvis.assistant.audio.PcmRingBuffer
import com.jarvis.assistant.audio.WakeSensitivity
import com.jarvis.assistant.audio.WakeWordMatcher
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.text.Normalizer

class WakeWordV2LogicTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Before
    fun setUp() {
        WakeWordDiagnostics.clearForTesting()
    }

    // ── §9.1 Bengali / Banglish Normalization & Matcher ─────────────────────────────

    @Test
    fun wakeWordMatcher_normalizesNfcNfdZeroWidthNuktaAndElongation() {
        // NFD decomposed nukta (য় = য + ়) + ZWJ/ZWNJ + punctuation with strict Hey Jarvis
        val decomposedBengali = Normalizer.normalize("হেই জারবেস!", Normalizer.Form.NFD)
        val withZeroWidth = "\u200Cহেই\u200D জার\u200Dবেস\uFEFF।"
        assertTrue(WakeWordMatcher.isWakePhrase(decomposedBengali))
        assertTrue(WakeWordMatcher.isWakePhrase(withZeroWidth))
        assertTrue(WakeWordMatcher.isWakePhrase("হেই জার্ভিস?"))
        assertTrue(WakeWordMatcher.isWakePhrase("হেই জারভেস"))

        // Standalone Jarvis without "Hey" is strictly rejected
        assertFalse(WakeWordMatcher.isWakePhrase("জারবেস"))
        assertFalse(WakeWordMatcher.isWakePhrase("jarvis"))
        assertFalse(WakeWordMatcher.isWakePhrase("এই জারবেস"))
        assertFalse(WakeWordMatcher.isWakePhrase("ও জারভেস"))

        // Repeated-letter elongation on strict Hey Jarvis ("heeeey jarrrvis", "hey jaaaarviiis")
        assertTrue(WakeWordMatcher.isWakePhrase("heeeey jarrrvis"))
        assertTrue(WakeWordMatcher.isWakePhrase("hey jaaaarviiis"))
        assertTrue(WakeWordMatcher.isWakePhrase("hey jarbes"))
        assertTrue(WakeWordMatcher.isWakePhrase("hei jarbez"))

        // Nukta equivalence (য় <-> য + nukta)
        val nfdChar = "\u09AF\u09BC"
        val folded = WakeWordMatcher.normalizeTranscript(nfdChar)
        assertEquals("\u09DF", folded)

        // Non-wake phrases still rejected
        assertFalse(WakeWordMatcher.isWakePhrase("open youtube now"))
        assertFalse(WakeWordMatcher.isWakePhrase("[unk]"))
    }

    // ── §9.2 Grammar & Lexicon Validator ────────────────────────────────────────────

    @Test
    fun wakeGrammarValidator_filtersOovTokensAndDetectsMissingBengaliLexicon() {
        val englishOnlyLexicon = setOf("jarvis", "hey", "hei", "jarvish", "jarbes")
        val enResult = WakeGrammarValidator.validateAgainstLexicon(
            lexicon = englishOnlyLexicon,
            lexiconFound = true,
            recordDiagnostics = true
        )
        assertTrue(enResult.lexiconFound)
        assertFalse(enResult.bengaliWakeSupported)
        assertFalse(enResult.validatedPhrases.contains("jarvis"))
        assertTrue(enResult.validatedPhrases.contains("hey jarvis"))
        assertTrue(enResult.validatedPhrases.contains("hey jarbes"))
        assertTrue(enResult.droppedTokens.contains("হেই") || enResult.droppedTokens.contains("জার্ভিস"))
        assertNotNull(enResult.grammarJson)
        assertTrue(enResult.grammarJson!!.endsWith("\"[unk]\"]"))
        assertTrue(enResult.statusMessage.contains("not supported", ignoreCase = true))
        assertTrue(WakeWordDiagnostics.getEntriesSnapshot().any { it.type == DiagnosticEventType.GRAMMAR_TOKENS_DROPPED })

        // Now include Bengali strict wake tokens in words.txt on disk
        val modelDir = tempFolder.newFolder("vosk-bn-test")
        File(modelDir, "graph").mkdirs()
        File(modelDir, "graph/words.txt").writeText(
            "<eps> 0\njarvis 1\nhey 2\nহেই 3\nজারবেস 4\nজার্ভিস 5\n",
            Charsets.UTF_8
        )
        val bnResult = WakeGrammarValidator.validateForModelDirectory(modelDir, recordDiagnostics = false)
        assertTrue(bnResult.lexiconFound)
        assertTrue(bnResult.bengaliWakeSupported)
        assertTrue(bnResult.validatedPhrases.contains("হেই জারবেস"))
        assertTrue(bnResult.validatedPhrases.contains("হেই জার্ভিস"))
    }

    // ── §9.3 False-Accept Guards (Duration, Music Penalty, Self-TTS, Debounce) ──────

    @Test
    fun adapter_rejectsImplausibleDurationSelfTtsAndEnforcesMusicConfidencePenalty() {
        val adapter = ExistingOfflineWakeWordAdapter(standbyCooldownMs = 0L)
        val cleanHeyJarvisJson = """
            {
              "text": "hey jarvis",
              "result": [
                {"word": "hey", "conf": 0.45, "start": 0.10, "end": 0.30},
                {"word": "jarvis", "conf": 0.50, "start": 0.32, "end": 0.65}
              ]
            }
        """.trimIndent()

        // 1. Self-TTS active -> strictly ignored
        val ttsRes = adapter.evaluateHypothesisJson(
            hypothesisJson = cleanHeyJarvisJson,
            nowMs = 10_000L,
            isTtsPlaying = true
        )
        assertFalse(ttsRes.accepted)
        assertEquals("self_tts_active", ttsRes.rejectionReason)

        // 2. Implausibly short clip (< 0.16s) -> rejected
        val shortRes = adapter.evaluateHypothesisJson(
            hypothesisJson = cleanHeyJarvisJson,
            nowMs = 10_500L,
            tokenDurationSec = 0.08
        )
        assertFalse(shortRes.accepted)
        assertEquals("implausible_duration", shortRes.rejectionReason)

        // 3. Implausibly long clip (> 2.20s) -> rejected
        val longRes = adapter.evaluateHypothesisJson(
            hypothesisJson = cleanHeyJarvisJson,
            nowMs = 11_000L,
            tokenDurationSec = 2.60
        )
        assertFalse(longRes.accepted)
        assertEquals("implausible_duration", longRes.rejectionReason)

        // 4. Music playing bumps threshold (+0.12): 0.50 jarvisConf < 0.44 + 0.12 = 0.56 -> rejected
        val musicLowRes = adapter.evaluateHypothesisJson(
            hypothesisJson = cleanHeyJarvisJson,
            nowMs = 12_000L,
            sensitivity = WakeSensitivity.NORMAL,
            isMusicPlaying = true
        )
        assertFalse(musicLowRes.accepted)
        assertEquals("low_confidence_music", musicLowRes.rejectionReason)

        // 5. High confidence during music (0.91 > 0.90 cap) -> accepted
        val highConfJson = """
            {
              "text": "hey jarvis",
              "result": [
                {"word": "hey", "conf": 0.91, "start": 0.10, "end": 0.30},
                {"word": "jarvis", "conf": 0.92, "start": 0.32, "end": 0.65}
              ]
            }
        """.trimIndent()
        val musicHighRes = adapter.evaluateHypothesisJson(
            hypothesisJson = highConfJson,
            nowMs = 13_000L,
            sensitivity = WakeSensitivity.NORMAL,
            isMusicPlaying = true
        )
        assertTrue(musicHighRes.accepted)

        // 6. Default debounce (2500ms) rejects repeat trigger at +1500ms, accepts at +2600ms
        val debounced = adapter.evaluateHypothesisJson(
            hypothesisJson = cleanHeyJarvisJson,
            nowMs = 14_500L
        )
        assertFalse(debounced.accepted)
        assertEquals("debounced_duplicate", debounced.rejectionReason)

        val afterDebounce = adapter.evaluateHypothesisJson(
            hypothesisJson = cleanHeyJarvisJson,
            nowMs = 15_600L
        )
        assertTrue(afterDebounce.accepted)
    }

    // ── §8 PCM Ring Buffer Wrap-Around & Pre-Roll Extraction ────────────────────────

    @Test
    fun pcmRingBuffer_preservesWrapAroundOrderAndExtractsPreRoll() {
        // Default 3s @ 16kHz mono PCM16 capacity is 96,000 bytes
        val defaultBuf = PcmRingBuffer()
        assertEquals(96_000, defaultBuf.capacityBytes)

        // Test exact wrap-around ordering on small even-byte buffer (10 bytes capacity)
        val ring = PcmRingBuffer(capacityBytes = 10)
        ring.write(byteArrayOf(1, 2, 3, 4, 5, 6))
        ring.write(byteArrayOf(7, 8, 9, 10, 11, 12))
        assertEquals(10, ring.totalBufferedBytes())
        assertArrayEquals(byteArrayOf(3, 4, 5, 6, 7, 8, 9, 10, 11, 12), ring.snapshotAll())

        // Write 300ms (9600 bytes) into default ring after 50,000 bytes -> exact tail matches
        val filler = ByteArray(50_000) { (it % 100).toByte() }
        defaultBuf.write(filler)
        val expectedTail = filler.copyOfRange(filler.size - 9_600, filler.size)
        val actual300ms = defaultBuf.snapshotLastMs(300)
        assertEquals(9_600, actual300ms.size)
        assertArrayEquals(expectedTail, actual300ms)
    }

    // ── §10 Lock-Aware WakeRouter Decision Table ────────────────────────────────────

    @Test
    fun wakeRouter_decidesAllFiveLockAndPermissionBranchesAccurately() {
        assertEquals(
            WakeRouteAction.SHOW_OVERLAY_DIRECT,
            WakeRouter.decideRoute(WakeEnvironment(isScreenOn = true, isLocked = false, hasOverlayPermission = true, canUseFullScreenIntent = false))
        )
        assertEquals(
            WakeRouteAction.SHOW_WHEN_LOCKED_ACTIVITY,
            WakeRouter.decideRoute(WakeEnvironment(isScreenOn = true, isLocked = false, hasOverlayPermission = false, canUseFullScreenIntent = true))
        )
        assertEquals(
            WakeRouteAction.FULL_SCREEN_INTENT,
            WakeRouter.decideRoute(WakeEnvironment(isScreenOn = false, isLocked = true, hasOverlayPermission = true, canUseFullScreenIntent = true))
        )
        assertEquals(
            WakeRouteAction.SHOW_WHEN_LOCKED_ACTIVITY,
            WakeRouter.decideRoute(WakeEnvironment(isScreenOn = true, isLocked = true, hasOverlayPermission = false, canUseFullScreenIntent = false))
        )
        assertEquals(
            WakeRouteAction.VOICE_ONLY_LOCKED,
            WakeRouter.decideRoute(WakeEnvironment(isScreenOn = false, isLocked = true, hasOverlayPermission = true, canUseFullScreenIntent = false))
        )
    }

    // ── §13 & §17 Reliability Health Score & WakeStartReason ────────────────────────

    @Test
    fun oemReliabilityInspector_computesBoundedHealthScoresAndNormalizesReasons() {
        assertEquals(
            100,
            OemReliabilityInspector.computeHealthScore(
                hasRecordAudio = true,
                hasNotifications = true,
                standbyChannelActive = true,
                batteryUnrestricted = true,
                exactAlarmsAllowed = true,
                fullScreenIntentAllowed = true,
                overlayAllowed = true,
                modelReady = true,
                defaultAssistant = true,
                completedManualStepsCount = 4,
                totalManualStepsCount = 4
            )
        )
        assertEquals(
            0,
            OemReliabilityInspector.computeHealthScore(
                hasRecordAudio = false,
                hasNotifications = false,
                standbyChannelActive = false,
                batteryUnrestricted = false,
                exactAlarmsAllowed = false,
                fullScreenIntentAllowed = false,
                overlayAllowed = false,
                modelReady = false,
                defaultAssistant = false,
                completedManualStepsCount = 0,
                totalManualStepsCount = 4
            )
        )
        assertEquals(OemFamily.XIAOMI_HYPEROS_MIUI, OemReliabilityInspector.detectOemFamily("Xiaomi", "Redmi", "HyperOS"))
        assertEquals(OemFamily.SAMSUNG, OemReliabilityInspector.detectOemFamily("samsung", "samsung", ""))
        assertEquals("boot_completed", WakeStartReason.normalize("BOOT_COMPLETED"))
        assertEquals("task_removed", WakeStartReason.normalize("task_removed"))
    }
}
