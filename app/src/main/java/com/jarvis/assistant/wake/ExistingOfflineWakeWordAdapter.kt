package com.jarvis.assistant.wake

import android.content.Context
import android.media.AudioManager
import android.util.Log
import com.google.gson.JsonParser
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.audio.OwnerVoiceManager
import com.jarvis.assistant.audio.PcmFanOutListener
import com.jarvis.assistant.audio.PcmWakeWordEngine
import com.jarvis.assistant.audio.VoskModelManager
import com.jarvis.assistant.audio.WakeSensitivity
import com.jarvis.assistant.audio.WakeWordMatcher
import com.jarvis.assistant.automation.voice.VoiceResponseManager
import kotlinx.coroutines.CoroutineScope
import org.vosk.Model
import org.vosk.SpeakerModel
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

data class WakeEvaluationResult(
    val accepted: Boolean,
    val phrase: String = "",
    val confidence: Double = 0.0,
    val speakerVerified: Boolean = false,
    val rejectionReason: String? = null,
    val detectionLatencyMs: Long = 0L,
    val wordEndTimestampMs: Long = 0L
)

/**
 * Adapter around JARVIS's downloaded offline Vosk acoustic model, lexicon-validated
 * keyword grammar ([WakeGrammarValidator]), [PcmWakeWordEngine], [WakeWordMatcher],
 * [WakeSensitivity], and [OwnerVoiceManager].
 *
 * Zero duplicate model files or secondary wake-word engines are created.
 */
class ExistingOfflineWakeWordAdapter(
    private val debounceWindowMs: Long = 2500L,
    private val standbyCooldownMs: Long = 800L,
    private val speakerVerifier: ((FloatArray) -> Boolean)? = null,
    private val logger: (String) -> Unit = { msg -> runCatching { Log.i(TAG, msg) } }
) {
    companion object {
        private const val TAG = "ExistingWakeAdapter"
        const val MIN_SINGLE_WORD_CONF = 0.48
        const val MIN_MULTI_WORD_CONF = 0.38
        const val MIN_FALLBACK_AVG_CONF = 0.44
        const val MIN_PLAUSIBLE_DURATION_SEC = 0.16
        const val MAX_PLAUSIBLE_DURATION_SEC = 2.20
        const val MUSIC_CONFIDENCE_PENALTY = 0.12
        const val MUSIC_CONFIDENCE_CAP = 0.90
    }

    private val running = AtomicBoolean(false)
    private val lastAcceptedAtMs = AtomicLong(0L)
    private val standbyActivatedAtMs = AtomicLong(0L)
    private val cooldownActive = AtomicBoolean(false)
    private val lastWordEndMs = AtomicLong(0L)

    @Volatile
    private var currentSensitivity: WakeSensitivity = WakeSensitivity.NORMAL

    @Volatile
    private var activeEngine: PcmWakeWordEngine? = null

    @Volatile
    var lastGrammarValidation: WakeGrammarValidationResult? = null
        private set

    fun isRunning(): Boolean = running.get() && (activeEngine?.isRunning() == true)

    fun isModelLoadedInMemory(): Boolean = VoskModelManager.model != null

    fun setSensitivity(sensitivity: WakeSensitivity) {
        currentSensitivity = sensitivity
    }

    fun getSensitivity(): WakeSensitivity = currentSensitivity

    fun getSupportedPhrases(): List<String> =
        WakeWordMatcher.ENGLISH_WAKE_PHRASES +
            WakeWordMatcher.BANGLISH_WAKE_PHRASES_DISPLAY +
            WakeWordMatcher.BENGALI_WAKE_PHRASES_DISPLAY

    fun getLastAudioFrameTimestampMs(): Long =
        activeEngine?.getLastAudioFrameTimestampMs() ?: 0L

    fun enterPassThroughHandoff(preRollMs: Int = 300, listener: PcmFanOutListener): Boolean =
        activeEngine?.enterPassThroughHandoff(preRollMs, listener) == true

    fun exitPassThroughHandoff() {
        activeEngine?.exitPassThroughHandoff()
    }

    fun validateGrammarForContext(context: Context): WakeGrammarValidationResult {
        val report = OfflineModelPersistenceManager.inspectExistingModel(context.applicationContext)
        val modelDir = report.modelDirPath.takeIf { it.isNotBlank() }?.let(::File)
        val validated = WakeGrammarValidator.validateForModelDirectory(modelDir)
        lastGrammarValidation = validated
        return validated
    }

    /**
     * Ensures the existing downloaded Vosk model from `filesDir/vosk-model` is loaded
     * in memory once cleanly without re-downloading or duplicating files.
     */
    fun ensureModelLoaded(
        context: Context,
        scope: CoroutineScope,
        onResult: (ready: Boolean, report: OfflineModelIntegrityReport, loadDurationMs: Long) -> Unit
    ) {
        val startedAt = System.currentTimeMillis()
        val report = OfflineModelPersistenceManager.reconcileAndPersistMetadata(context)
        if (!report.isValid) {
            onResult(false, report, 0L)
            return
        }

        validateGrammarForContext(context)

        val inMemory = VoskModelManager.model
        if (inMemory != null) {
            onResult(true, report, 0L)
            return
        }

        VoskModelManager.ensureSpeechModelLoaded(context.applicationContext, scope) { loaded ->
            val duration = (System.currentTimeMillis() - startedAt).coerceAtLeast(0L)
            if (loaded) {
                WakeWordDiagnostics.recordModelInitDuration(duration)
                WakeWordDiagnostics.record(
                    DiagnosticEventType.MODEL_LOADED,
                    "Loaded existing '${report.modelTitle}' in ${duration}ms"
                )
            } else {
                WakeWordDiagnostics.record(
                    DiagnosticEventType.MODEL_LOAD_FAILED,
                    "Failed loading Vosk model at ${report.modelDirPath}"
                )
            }
            onResult(loaded, report, duration)
        }
    }

    /**
     * Starts continuous silent 16kHz PCM + Vosk keyword spotting using the existing engine.
     */
    fun startListening(
        context: Context,
        scope: CoroutineScope,
        onWakeWordDetected: (WakeEvaluationResult) -> Unit,
        onEngineStoppedOrError: (reason: String) -> Unit,
        onPartialText: (String) -> Unit = {},
        onRmsLevel: (Float) -> Unit = {},
        onAudioFrameTimestamp: (Long) -> Unit = {},
        onAudioSilencedByOs: (Boolean) -> Unit = {}
    ): Boolean {
        if (running.get() && activeEngine?.isRunning() == true) {
            return true
        }
        val model: Model = VoskModelManager.model ?: run {
            logger("Cannot start wake adapter: Vosk model is not loaded yet.")
            return false
        }
        val speakerModel: SpeakerModel? = VoskModelManager.speakerModel
        val appContext = context.applicationContext
        val prefs = (appContext as? JarvisApp)?.preferences
        val sensitivity = WakeSensitivity.fromPref(prefs?.wakeUpSensitivity)
        currentSensitivity = sensitivity

        val grammarValidation = lastGrammarValidation ?: validateGrammarForContext(appContext)

        standbyActivatedAtMs.set(System.currentTimeMillis())
        val lastEvalForBurst = AtomicReference<WakeEvaluationResult?>(null)
        val engine = PcmWakeWordEngine(
            onHypothesisJson = { json ->
                val result = evaluateHypothesisWithContext(appContext, json)
                lastEvalForBurst.set(result)
                if (result.accepted) {
                    val wordEndTs = lastWordEndMs.get().takeIf { it > 0L } ?: System.currentTimeMillis()
                    onWakeWordDetected(result.copy(wordEndTimestampMs = wordEndTs))
                }
            },
            onEngineError = { reason ->
                running.set(false)
                activeEngine = null
                WakeWordDiagnostics.record(
                    DiagnosticEventType.MICROPHONE_BUSY,
                    "Wake engine stopped: $reason"
                )
                onEngineStoppedOrError(reason)
            },
            onSpeechBurstCaptured = { burst ->
                val eval = lastEvalForBurst.getAndSet(null)
                val roleStatus = JarvisAssistantRoleManager.inspectStatus(appContext)
                val snap = WakeWordRuntimeController.runtimeSnapshot.value
                val isWakeEnabled = WakeWordRuntimeController.isBackgroundMonitoringEnabled(appContext)
                val shouldSave = WakeCallCapturePolicy.shouldCapture(
                    saveEnabled = prefs?.saveWakeWordCallAudioEnabled ?: true,
                    onlyWhenClosedAndDefaultAssistant = prefs?.saveWakeAudioOnlyClosedAssistant ?: true,
                    isAppForeground = JarvisApp.isAppForeground.value,
                    isDefaultAssistant = roleStatus.isDefaultAssistant || snap.isDefaultAssistant,
                    isVoiceInteractionActive = roleStatus.isVoiceInteractionServiceActive || snap.isVoiceInteractionActive,
                    isWakeWordEnabled = isWakeEnabled
                )
                if (shouldSave) {
                    val rawParsedText = extractRawHypothesisText(burst.rawHypothesisJson)
                        .ifBlank { burst.fallbackPartialText }
                    val outcome: WakeCallOutcome
                    val reasonCode: String
                    val recognizedText: String
                    val confidence: Double
                    when {
                        burst.engineErrorReason == "mic_silenced_zeros" -> {
                            outcome = WakeCallOutcome.MIC_SILENCED
                            reasonCode = "mic_silenced_zeros"
                            recognizedText = ""
                            confidence = 0.0
                        }
                        burst.engineErrorReason != null -> {
                            outcome = WakeCallOutcome.ENGINE_ERROR
                            reasonCode = burst.engineErrorReason
                            recognizedText = rawParsedText
                            confidence = 0.0
                        }
                        eval != null && eval.accepted -> {
                            outcome = WakeCallOutcome.ACCEPTED
                            reasonCode = "accepted"
                            recognizedText = eval.phrase
                            confidence = eval.confidence
                        }
                        eval != null && (eval.rejectionReason == "unk_or_blank" || eval.rejectionReason == "empty_hypothesis") -> {
                            outcome = WakeCallOutcome.NO_PHRASE
                            reasonCode = eval.rejectionReason
                            recognizedText = rawParsedText
                            confidence = eval.confidence
                        }
                        eval != null -> {
                            outcome = WakeCallOutcome.REJECTED
                            reasonCode = eval.rejectionReason ?: "rejected"
                            recognizedText = eval.phrase.ifBlank { rawParsedText }
                            confidence = eval.confidence
                        }
                        else -> {
                            outcome = WakeCallOutcome.NO_PHRASE
                            reasonCode = if (rawParsedText.isBlank() || rawParsedText == "[unk]") {
                                "unk_or_blank"
                            } else {
                                "unverified_partial_or_noise"
                            }
                            recognizedText = rawParsedText
                            confidence = 0.0
                        }
                    }
                    val modelLoaded = VoskModelManager.model != null
                    val modelId = snap.modelId.ifBlank { prefs?.offlineVoiceModelId.orEmpty() }
                    val modelTitle = snap.modelTitle.ifBlank { prefs?.offlineVoiceModelTitle.orEmpty() }
                    val sensLabel = currentSensitivity.prefValue
                    val reasonDetail = WakeCallRecordingStore.buildDiagnosticReason(
                        outcome = outcome,
                        reasonCode = reasonCode,
                        recognizedText = recognizedText,
                        confidence = confidence,
                        sensitivity = sensLabel,
                        modelLoaded = modelLoaded,
                        modelTitle = modelTitle,
                        rawRms = burst.rawRms
                    )
                    WakeCallRecordingStore.recordCaptureAsync(
                        context = appContext,
                        pcmBytes = burst.pcmBytes,
                        durationMs = burst.durationMs,
                        recognizedText = recognizedText,
                        outcome = outcome,
                        reasonCode = reasonCode,
                        reasonDetail = reasonDetail,
                        confidence = confidence,
                        rawRms = burst.rawRms,
                        boostedRms = burst.boostedRms,
                        peakNormalized = burst.peakNormalized,
                        noiseFloor = burst.noiseFloor,
                        gateThreshold = burst.gateThreshold,
                        avgPreampGain = burst.avgPreampGain,
                        sensitivity = sensLabel,
                        modelId = modelId,
                        modelTitle = modelTitle,
                        isModelLoaded = modelLoaded,
                        isDefaultAssistant = roleStatus.isDefaultAssistant || snap.isDefaultAssistant,
                        isVoiceInteractionActive = roleStatus.isVoiceInteractionServiceActive || snap.isVoiceInteractionActive,
                        isAppClosed = !JarvisApp.isAppForeground.value,
                        isWakeWordEnabled = isWakeEnabled,
                        isScreenOff = snap.isScreenOff,
                        audioRoute = snap.activeAudioRoute,
                        sourceType = "WAKE_STANDBY"
                    )
                }
            },
            grammarJson = grammarValidation.grammarJson ?: PcmWakeWordEngine.WAKE_GRAMMAR,
            onPartialText = onPartialText,
            onRmsLevel = onRmsLevel,
            onAudioFrameTimestamp = onAudioFrameTimestamp,
            onAudioSilencedByOs = onAudioSilencedByOs,
            onWordEndTimestampMs = { t0 -> lastWordEndMs.set(t0) }
        )

        val started = engine.start(scope, model, speakerModel, sensitivity, context = appContext)
        if (started) {
            activeEngine = engine
            running.set(true)
            WakeWordDiagnostics.record(
                DiagnosticEventType.WAKE_LISTENER_STARTED,
                "Listening via ExistingOfflineWakeWordAdapter (sensitivity=${sensitivity.prefValue}, phrases=${grammarValidation.validatedPhrases.size})"
            )
            logger("ExistingOfflineWakeWordAdapter active (16kHz PCM + Vosk, sensitivity=${sensitivity.prefValue})")
        } else {
            running.set(false)
            activeEngine = null
        }
        return started
    }

    fun stopListening(reason: String = "manual_stop") {
        val wasRunning = running.getAndSet(false)
        try {
            activeEngine?.stop()
        } catch (t: Throwable) {
            logger("Error stopping PcmWakeWordEngine: ${t.message}")
        } finally {
            activeEngine = null
        }
        if (wasRunning) {
            WakeWordDiagnostics.record(
                DiagnosticEventType.WAKE_LISTENER_STOPPED,
                "Wake listener stopped ($reason)"
            )
        }
    }

    suspend fun stopListeningAndAwait(reason: String = "manual_stop", timeoutMs: Long = 350L) {
        val wasRunning = running.getAndSet(false)
        val engine = activeEngine
        activeEngine = null
        try {
            engine?.stopAndAwaitRelease(timeoutMs)
        } catch (t: Throwable) {
            logger("Error stopping/awaiting PcmWakeWordEngine: ${t.message}")
        }
        if (wasRunning) {
            WakeWordDiagnostics.record(
                DiagnosticEventType.WAKE_LISTENER_STOPPED,
                "Wake listener stopped ($reason)"
            )
        }
    }

    fun markStandbyActivated(nowMs: Long = System.currentTimeMillis()) {
        standbyActivatedAtMs.set(nowMs)
        cooldownActive.set(true)
    }

    fun resetDebounceForTests() {
        lastAcceptedAtMs.set(0L)
        standbyActivatedAtMs.set(0L)
        cooldownActive.set(false)
    }

    private fun evaluateHypothesisWithContext(context: Context, jsonStr: String?): WakeEvaluationResult {
        val app = context.applicationContext as? JarvisApp
        val prefs = app?.preferences
        val requireOwnerVoice = prefs?.isOwnerVoiceEnabled == true && prefs.hasOwnerVoiceProfile()
        val sensitivity = WakeSensitivity.fromPref(prefs?.wakeUpSensitivity)
        currentSensitivity = sensitivity
        val am = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val isMusicPlaying = runCatching { am?.isMusicActive == true }.getOrDefault(false)
        val isTtsPlaying = VoiceResponseManager.isTtsSpeaking.value

        return evaluateHypothesisJson(
            hypothesisJson = jsonStr,
            requireOwnerVoice = requireOwnerVoice,
            ownerVerifier = { spkVector ->
                if (speakerVerifier != null) {
                    speakerVerifier.invoke(spkVector)
                } else if (prefs != null) {
                    OwnerVoiceManager.verifySpeakerVector(spkVector, prefs).isMatch
                } else {
                    false
                }
            },
            sensitivity = sensitivity,
            isMusicPlaying = isMusicPlaying,
            isTtsPlaying = isTtsPlaying
        )
    }

    private fun extractRawHypothesisText(jsonStr: String?): String {
        if (jsonStr.isNullOrBlank()) return ""
        return runCatching {
            val elem = JsonParser.parseString(jsonStr)
            if (!elem.isJsonObject) return@runCatching ""
            elem.asJsonObject
                .get("text")
                ?.takeIf { !it.isJsonNull }
                ?.asString
                ?.trim()
                ?.lowercase(Locale.ROOT)
                .orEmpty()
        }.getOrDefault("")
    }

    /**
     * Pure deterministic evaluator usable on both Android devices and JVM unit tests.
     */
    fun evaluateHypothesisJson(
        hypothesisJson: String?,
        nowMs: Long = System.currentTimeMillis(),
        isPhoneCallActive: Boolean = false,
        requireOwnerVoice: Boolean = false,
        ownerVerifier: ((FloatArray) -> Boolean)? = speakerVerifier,
        sensitivity: WakeSensitivity = currentSensitivity,
        isMusicPlaying: Boolean = false,
        isTtsPlaying: Boolean = false,
        tokenDurationSec: Double? = null,
        isPartialStableTrigger: Boolean = false
    ): WakeEvaluationResult {
        if (hypothesisJson.isNullOrBlank()) {
            return WakeEvaluationResult(accepted = false, rejectionReason = "empty_hypothesis")
        }
        if (isPhoneCallActive) {
            return WakeEvaluationResult(accepted = false, rejectionReason = "phone_call_active")
        }
        if (isTtsPlaying) {
            return WakeEvaluationResult(accepted = false, rejectionReason = "self_tts_active")
        }

        // Prevent immediate loopback triggers right after closing TTS/ASR
        if (cooldownActive.get() && (nowMs - standbyActivatedAtMs.get()) < standbyCooldownMs) {
            return WakeEvaluationResult(accepted = false, rejectionReason = "standby_cooldown")
        }
        cooldownActive.set(false)

        // Debounce duplicate hypotheses fired from recognizer result + finalResult on the same utterance
        val lastWake = lastAcceptedAtMs.get()
        if (lastWake > 0L && (nowMs - lastWake) < debounceWindowMs) {
            return WakeEvaluationResult(accepted = false, rejectionReason = "debounced_duplicate")
        }

        return try {
            val startEval = System.currentTimeMillis()
            val rootElement = JsonParser.parseString(hypothesisJson)
            if (!rootElement.isJsonObject) {
                return WakeEvaluationResult(accepted = false, rejectionReason = "malformed_json")
            }
            val json = rootElement.asJsonObject
            val rawText = json.get("text")?.takeIf { !it.isJsonNull }?.asString?.trim()?.lowercase(Locale.ROOT).orEmpty()
            if (rawText.isEmpty() || rawText == "[unk]") {
                return WakeEvaluationResult(accepted = false, rejectionReason = "unk_or_blank")
            }

            val resultArr = json.get("result")?.takeIf { it.isJsonArray }?.asJsonArray
            val fallbackTokens = rawText.split(Regex("\\s+")).filter { it.isNotBlank() && it != "[unk]" }
            val closedGrammarVerified = json.get("closed_grammar_verified")
                ?.takeIf { it.isJsonPrimitive }?.asBoolean == true
            val partialStableJson = json.get("partial_stable")
                ?.takeIf { it.isJsonPrimitive }?.asBoolean == true
            val allowMissingResult = (resultArr == null || resultArr.size() == 0) &&
                WakeWordMatcher.isWakePhrase(rawText) &&
                (fallbackTokens.size >= 2 || closedGrammarVerified)
            if (!allowMissingResult && (resultArr == null || resultArr.size() == 0)) {
                WakeWordDiagnostics.record(
                    DiagnosticEventType.WAKE_DETECTION_REJECTED,
                    "Missing word confidence metadata for '$rawText'"
                )
                return WakeEvaluationResult(accepted = false, rejectionReason = "missing_word_confidence")
            }

            var totalConf = 0.0
            val wordList = mutableListOf<String>()
            val wordConfMap = mutableMapOf<String, Double>()
            var earliestStartSec = Double.POSITIVE_INFINITY
            var latestEndSec = Double.NEGATIVE_INFINITY

            if (resultArr != null && resultArr.size() > 0) {
                for (elem in resultArr) {
                    if (!elem.isJsonObject) continue
                    val wObj = elem.asJsonObject
                    val conf = wObj.get("conf")?.takeIf { it.isJsonPrimitive }?.asDouble ?: 0.0
                    val w = wObj.get("word")?.takeIf { !it.isJsonNull }?.asString?.trim()?.lowercase(Locale.ROOT).orEmpty()
                    val startSec = wObj.get("start")?.takeIf { it.isJsonPrimitive }?.asDouble
                    val endSec = wObj.get("end")?.takeIf { it.isJsonPrimitive }?.asDouble
                    if (w.isNotEmpty() && w != "[unk]") {
                        totalConf += conf
                        wordList.add(w)
                        wordConfMap[w] = maxOf(wordConfMap[w] ?: 0.0, conf)
                        if (startSec != null && startSec < earliestStartSec) earliestStartSec = startSec
                        if (endSec != null && endSec > latestEndSec) latestEndSec = endSec
                    }
                }
            } else if (allowMissingResult) {
                val synthConf = maxOf(0.55, sensitivity.singleWordMinConf + 0.04)
                for (w in fallbackTokens) {
                    totalConf += synthConf
                    wordList.add(w)
                    wordConfMap[w] = synthConf
                }
            }

            if (wordList.isEmpty()) {
                return WakeEvaluationResult(accepted = false, rejectionReason = "no_valid_tokens")
            }

            val measuredDurationSec = tokenDurationSec ?: if (
                earliestStartSec.isFinite() &&
                latestEndSec.isFinite() &&
                latestEndSec >= earliestStartSec
            ) {
                latestEndSec - earliestStartSec
            } else {
                null
            }
            if (measuredDurationSec != null &&
                (measuredDurationSec < MIN_PLAUSIBLE_DURATION_SEC || measuredDurationSec > MAX_PLAUSIBLE_DURATION_SEC)
            ) {
                WakeWordDiagnostics.record(
                    DiagnosticEventType.WAKE_DETECTION_REJECTED,
                    "Implausible wake duration ${String.format(Locale.US, "%.2f", measuredDurationSec)}s"
                )
                return WakeEvaluationResult(
                    accepted = false,
                    phrase = wordList.joinToString(" "),
                    rejectionReason = "implausible_duration"
                )
            }

            val cleanPhrase = wordList.joinToString(" ")
            if (!WakeWordMatcher.isWakePhrase(cleanPhrase)) {
                WakeWordDiagnostics.record(
                    DiagnosticEventType.WAKE_DETECTION_REJECTED,
                    "Rejected non-wake phrase '$cleanPhrase'"
                )
                return WakeEvaluationResult(accepted = false, rejectionReason = "not_wake_phrase")
            }

            val avgConf = totalConf / wordList.size
            val heyConf = maxOf(
                wordConfMap["hey"] ?: 0.0,
                wordConfMap["hei"] ?: 0.0,
                wordConfMap["হেই"] ?: 0.0
            )
            val jarvisConf = maxOf(
                wordConfMap["jarvis"] ?: 0.0,
                wordConfMap["jarvish"] ?: 0.0,
                wordConfMap["jarves"] ?: 0.0,
                wordConfMap["jarbes"] ?: 0.0,
                wordConfMap["jarbez"] ?: 0.0,
                wordConfMap["jarvez"] ?: 0.0,
                wordConfMap["jarbis"] ?: 0.0,
                wordConfMap["jarbish"] ?: 0.0,
                wordConfMap["jarwis"] ?: 0.0,
                wordConfMap["jahvis"] ?: 0.0,
                wordConfMap["zarvis"] ?: 0.0,
                wordConfMap["vis"] ?: 0.0,
                wordConfMap["bes"] ?: 0.0,
                wordConfMap["জার্ভিস"] ?: 0.0,
                wordConfMap["জারভিস"] ?: 0.0,
                wordConfMap["জারবেস"] ?: 0.0,
                wordConfMap["জার্ভেস"] ?: 0.0,
                wordConfMap["জারভেস"] ?: 0.0,
                wordConfMap["জারবিস"] ?: 0.0
            )
            if (wordList.size < 2) {
                WakeWordDiagnostics.record(
                    DiagnosticEventType.WAKE_DETECTION_REJECTED,
                    "Rejected single-word '$cleanPhrase' — strict 'Hey Jarvis' required"
                )
                return WakeEvaluationResult(
                    accepted = false,
                    phrase = cleanPhrase,
                    confidence = avgConf,
                    rejectionReason = "not_hey_jarvis"
                )
            }
            val baseMinRequired = sensitivity.multiWordMinConf
            val minRequired = if (isMusicPlaying) {
                (baseMinRequired + MUSIC_CONFIDENCE_PENALTY).coerceAtMost(MUSIC_CONFIDENCE_CAP)
            } else {
                baseMinRequired
            }

            if (isMusicPlaying && !isPartialStableTrigger && !partialStableJson && (jarvisConf < minRequired || heyConf < (minRequired - 0.08).coerceAtLeast(0.32))) {
                WakeWordDiagnostics.record(
                    DiagnosticEventType.WAKE_DETECTION_REJECTED,
                    "Wake suppressed during music playback (heyConf=$heyConf, jarvisConf=$jarvisConf < $minRequired)"
                )
                return WakeEvaluationResult(
                    accepted = false,
                    phrase = cleanPhrase,
                    confidence = avgConf,
                    rejectionReason = "low_confidence_music"
                )
            }

            val minHeyRequired = (minRequired - 0.10).coerceAtLeast(0.28)
            val fallbackAvgFloor = if (isMusicPlaying) {
                (sensitivity.fallbackAvgConf + MUSIC_CONFIDENCE_PENALTY).coerceAtMost(MUSIC_CONFIDENCE_CAP)
            } else {
                sensitivity.fallbackAvgConf
            }
            if ((jarvisConf < minRequired || heyConf < minHeyRequired) && avgConf < fallbackAvgFloor) {
                WakeWordDiagnostics.record(
                    DiagnosticEventType.WAKE_DETECTION_REJECTED,
                    "Low confidence for '$cleanPhrase' (heyConf=$heyConf, jarvisConf=$jarvisConf, avg=$avgConf, sens=${sensitivity.prefValue})"
                )
                return WakeEvaluationResult(
                    accepted = false,
                    phrase = cleanPhrase,
                    confidence = avgConf,
                    rejectionReason = "low_confidence"
                )
            }
            if (avgConf < minRequired) {
                WakeWordDiagnostics.record(
                    DiagnosticEventType.WAKE_DETECTION_REJECTED,
                    "Average confidence below threshold for '$cleanPhrase' (avg=$avgConf < $minRequired, sens=${sensitivity.prefValue}, music=$isMusicPlaying)"
                )
                return WakeEvaluationResult(
                    accepted = false,
                    phrase = cleanPhrase,
                    confidence = avgConf,
                    rejectionReason = if (isMusicPlaying) "low_confidence_music" else "avg_confidence_too_low"
                )
            }

            var speakerOk = !requireOwnerVoice
            if (requireOwnerVoice) {
                val spkArray = json.get("spk")?.takeIf { it.isJsonArray }?.asJsonArray
                if (spkArray == null || spkArray.size() == 0) {
                    WakeWordDiagnostics.record(
                        DiagnosticEventType.WAKE_DETECTION_REJECTED,
                        "Owner voice profile required but hypothesis lacked speaker vector"
                    )
                    return WakeEvaluationResult(
                        accepted = false,
                        phrase = cleanPhrase,
                        confidence = avgConf,
                        rejectionReason = "missing_speaker_vector"
                    )
                }
                val spkVec = FloatArray(spkArray.size()) { idx -> spkArray.get(idx).asDouble.toFloat() }
                speakerOk = ownerVerifier?.invoke(spkVec) == true
                if (!speakerOk) {
                    WakeWordDiagnostics.record(
                        DiagnosticEventType.WAKE_DETECTION_REJECTED,
                        "Speaker biometric mismatch for '$cleanPhrase'"
                    )
                    return WakeEvaluationResult(
                        accepted = false,
                        phrase = cleanPhrase,
                        confidence = avgConf,
                        speakerVerified = false,
                        rejectionReason = "speaker_mismatch"
                    )
                }
            }

            if (!lastAcceptedAtMs.compareAndSet(lastWake, nowMs)) {
                return WakeEvaluationResult(accepted = false, rejectionReason = "concurrent_debounce")
            }

            val evalLatency = (System.currentTimeMillis() - startEval).coerceAtLeast(1L)
            WakeWordDiagnostics.recordDetectionLatency(evalLatency)
            WakeWordDiagnostics.record(
                DiagnosticEventType.WAKE_WORD_DETECTED,
                "Confirmed '$cleanPhrase' (conf=${String.format(Locale.US, "%.2f", avgConf)}, spk=$speakerOk, sens=${sensitivity.prefValue})"
            )
            WakeEvaluationResult(
                accepted = true,
                phrase = cleanPhrase,
                confidence = avgConf,
                speakerVerified = speakerOk,
                detectionLatencyMs = evalLatency
            )
        } catch (t: Throwable) {
            WakeWordDiagnostics.record(
                DiagnosticEventType.WAKE_DETECTION_REJECTED,
                "Malformed hypothesis JSON: ${t.message}"
            )
            WakeEvaluationResult(accepted = false, rejectionReason = "malformed_json")
        }
    }
}
