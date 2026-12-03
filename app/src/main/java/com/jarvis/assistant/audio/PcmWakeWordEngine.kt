package com.jarvis.assistant.audio

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.SensorPrivacyManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import com.google.gson.JsonParser
import com.jarvis.assistant.wake.DiagnosticEventType
import com.jarvis.assistant.wake.WakeGrammarValidator
import com.jarvis.assistant.wake.WakeWordDiagnostics
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.SpeakerModel
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class WakeBurstCapture(
    val pcmBytes: ByteArray,
    val durationMs: Long,
    val rawRms: Float,
    val boostedRms: Float,
    val peakNormalized: Float,
    val noiseFloor: Float,
    val gateThreshold: Float,
    val avgPreampGain: Float,
    val rawHypothesisJson: String,
    val fallbackPartialText: String,
    val engineErrorReason: String? = null
)

/**
 * High-speed decoupled continuous PCM Wake-Word Engine backed by a single 16 kHz Mono PCM16
 * [AudioRecord] feeding:
 * 1. Continuous 3-second circular [PcmRingBuffer] (`96,000` bytes) for ~300 ms warm pre-roll.
 * 2. Pass-through [PcmFanOutListener] stream so active conversation ASR receives pre-roll + live
 *    PCM frames without closing or reopening hardware AudioRecord during handoff.
 * 3. Bounded non-blocking frame queue (`DROP_OLDEST`) into a pre-warmed Vosk [Recognizer]
 *    inference coroutine using lexicon-validated grammar and partial-stability early trigger.
 */
class PcmWakeWordEngine(
    private val onHypothesisJson: (json: String) -> Unit,
    private val onEngineError: (reason: String) -> Unit = {},
    private val onSpeechBurstCaptured: (WakeBurstCapture) -> Unit = {},
    private val grammarJson: String? = WAKE_GRAMMAR,
    private val onPartialText: (partial: String) -> Unit = {},
    private val onRmsLevel: (rms: Float) -> Unit = {},
    private val onAudioFrameTimestamp: (timestampMs: Long) -> Unit = {},
    private val onAudioSilencedByOs: (silenced: Boolean) -> Unit = {},
    private val onWordEndTimestampMs: (t0WordEndMs: Long) -> Unit = {}
) {
    companion object {
        private const val TAG = "PcmWakeWordEngine"
        private const val SAMPLE_RATE = 16000
        private const val FRAME_SAMPLES = 320 // 20ms frame @ 16kHz -> 640 bytes
        private const val FRAME_BYTES = FRAME_SAMPLES * 2
        private const val PRE_ROLL_FRAMES = 40 // 800ms pre-roll before voiced onset
        const val SPEECH_HANGOVER_MS = 500L
        const val MAX_SPEECH_BURST_MS = 3_200L
        private const val PARTIAL_FINALIZE_IDLE_MS = 80L
        private const val PARTIAL_MATCH_MAX_WAIT_MS = 120L
        private const val CONSECUTIVE_PARTIAL_HITS_REQUIRED = 1
        private const val ZERO_FRAME_LIMIT = 150 // 150 * 20ms = 3.0s pure 0x00 silent frames
        private const val INFERENCE_QUEUE_CAPACITY = 32

        val WAKE_GRAMMAR: String = WakeGrammarValidator.validateAgainstLexicon(
            lexicon = emptySet(),
            lexiconFound = false,
            recordDiagnostics = false
        ).let {
            // Preserve the broad default Latin/Banglish/Bengali grammar string when words.txt wasn't parsed
            org.json.JSONArray().apply {
                WakeGrammarValidator.CANDIDATE_GRAMMAR_PHRASES.forEach { put(it) }
                put("[unk]")
            }.toString()
        }

        fun isMicPrivacyBlocked(context: Context?): Boolean {
            val ctx = context?.applicationContext ?: return false
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
            return runCatching {
                val spm = ctx.getSystemService(SensorPrivacyManager::class.java) ?: return@runCatching false
                if (!spm.supportsSensorToggle(SensorPrivacyManager.Sensors.MICROPHONE)) return@runCatching false
                false
            }.getOrDefault(false)
        }
    }

    /**
     * Crowd-adaptive noise-floor & burst-unstick tracker for offline Vosk PCM wake detection.
     */
    class WakeCrowdNoiseGate(
        private val sensitivity: WakeSensitivity = WakeSensitivity.NORMAL,
        private val hangoverMs: Long = SPEECH_HANGOVER_MS,
        private val maxBurstMs: Long = MAX_SPEECH_BURST_MS
    ) {
        data class GateStep(
            val isSpeechFrame: Boolean,
            val gateThreshold: Float,
            val noiseFloor: Float,
            val shouldEndBurstBySilence: Boolean,
            val shouldForceResetBurst: Boolean
        )

        var noiseFloor: Float = 0.0012f
            private set

        private var burstStartedAtMs: Long = 0L

        fun evaluate(
            rms: Float,
            nowMs: Long,
            inSpeechBurst: Boolean,
            lastVoiceAtMs: Long
        ): GateStep {
            val burstElapsedMs = if (inSpeechBurst && burstStartedAtMs > 0L) (nowMs - burstStartedAtMs) else 0L
            val allowIdleAdapt = !inSpeechBurst && rms < 0.08f
            val allowSustainedCrowdAdapt = inSpeechBurst && burstElapsedMs >= 900L && rms < (noiseFloor * 1.90f).coerceAtLeast(0.055f)
            if (allowIdleAdapt || allowSustainedCrowdAdapt) {
                val alpha = if (rms > noiseFloor) 0.08f else 0.04f
                noiseFloor = (noiseFloor * (1f - alpha) + rms * alpha).coerceIn(0.0003f, 0.045f)
            }

            val quietOrBaselineCap = if (noiseFloor <= sensitivity.maxGateRms) {
                maxOf(sensitivity.minActiveRms, noiseFloor * sensitivity.noiseFloorMultiplier)
                    .coerceAtMost(sensitivity.maxGateRms)
            } else {
                maxOf(
                    sensitivity.minActiveRms,
                    noiseFloor * sensitivity.noiseFloorMultiplier.coerceAtLeast(1.24f)
                ).coerceAtMost(0.065f)
            }

            val isSpeech = rms >= quietOrBaselineCap
            if (isSpeech && !inSpeechBurst) {
                burstStartedAtMs = nowMs
            }

            val silenceExpired = inSpeechBurst && !isSpeech && lastVoiceAtMs > 0L && (nowMs - lastVoiceAtMs) >= hangoverMs
            val forceReset = inSpeechBurst && burstStartedAtMs > 0L && (nowMs - burstStartedAtMs) >= maxBurstMs
            if (silenceExpired || forceReset) {
                burstStartedAtMs = 0L
            }

            return GateStep(
                isSpeechFrame = isSpeech,
                gateThreshold = quietOrBaselineCap,
                noiseFloor = noiseFloor,
                shouldEndBurstBySilence = silenceExpired,
                shouldForceResetBurst = forceReset
            )
        }

        fun resetBurstTiming() {
            burstStartedAtMs = 0L
        }
    }

    private val running = AtomicBoolean(false)
    private val passThroughHandoff = AtomicBoolean(false)
    private val lastFrameAtMs = AtomicLong(0L)
    private val ringBuffer = PcmRingBuffer()

    @Volatile
    private var fanOutListener: PcmFanOutListener? = null
    private val fanOutLock = Any()

    private var readerJob: Job? = null
    private var inferenceJob: Job? = null
    @Volatile
    private var workerFinished: CompletableDeferred<Unit>? = null
    @Volatile
    private var activeRecord: AudioRecord? = null

    fun isRunning(): Boolean = running.get()

    fun isPassThroughActive(): Boolean = running.get() && passThroughHandoff.get()

    fun getLastAudioFrameTimestampMs(): Long = lastFrameAtMs.get()

    fun snapshotRecentPreRollMs(durationMs: Int = 300): ByteArray =
        ringBuffer.snapshotLastMs(durationMs)

    /**
     * Switches the active AudioRecord loop to zero-gap PCM fan-out mode:
     * sends the last [preRollMs] of audio immediately to [listener], then forwards all
     * live 20ms PCM frames while pausing Vosk CPU work until [exitPassThroughHandoff] is called.
     */
    fun enterPassThroughHandoff(preRollMs: Int = 300, listener: PcmFanOutListener): Boolean {
        if (!running.get()) return false
        val preRoll = ringBuffer.snapshotLastMs(preRollMs)
        synchronized(fanOutLock) {
            fanOutListener = listener
            passThroughHandoff.set(true)
            if (preRoll.isNotEmpty()) {
                runCatching { listener.onPcmFrame(preRoll, preRoll.size) }
            }
        }
        WakeWordDiagnostics.record(
            DiagnosticEventType.FAN_OUT_HANDOFF,
            "Entered warm PCM fan-out (preRoll=${preRoll.size}B)"
        )
        return true
    }

    fun exitPassThroughHandoff() {
        synchronized(fanOutLock) {
            passThroughHandoff.set(false)
            fanOutListener = null
        }
        WakeWordDiagnostics.record(
            DiagnosticEventType.FAN_OUT_HANDOFF,
            "Exited warm PCM fan-out; resumed offline Vosk inference"
        )
    }

    @SuppressLint("MissingPermission")
    fun start(
        scope: CoroutineScope,
        model: Model,
        speakerModel: SpeakerModel? = null,
        sensitivity: WakeSensitivity = WakeSensitivity.NORMAL,
        context: Context? = null
    ): Boolean {
        if (!running.compareAndSet(false, true)) return true

        passThroughHandoff.set(false)
        fanOutListener = null
        ringBuffer.clear()
        val doneSignal = CompletableDeferred<Unit>()
        workerFinished = doneSignal

        val frameChannel = Channel<ByteArray>(
            capacity = INFERENCE_QUEUE_CAPACITY,
            onBufferOverflow = BufferOverflow.DROP_OLDEST
        )

        readerJob = scope.launch(Dispatchers.IO) {
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            } catch (_: Exception) {
                try {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
                } catch (_: Exception) {}
            }

            var recognizer: Recognizer? = null
            var record: AudioRecord? = null
            var automaticGainControl: AutomaticGainControl? = null
            var echoCanceler: AcousticEchoCanceler? = null
            var noiseSuppressor: NoiseSuppressor? = null
            var recordingCallback: AudioManager.AudioRecordingCallback? = null
            val audioManager = context?.applicationContext?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

            try {
                recognizer = if (!grammarJson.isNullOrBlank()) {
                    runCatching {
                        Recognizer(model, SAMPLE_RATE.toFloat(), grammarJson)
                    }.getOrElse { grammarErr ->
                        Log.w(TAG, "Grammar unsupported by model (${grammarErr.message}); falling back to open vocabulary Recognizer")
                        Recognizer(model, SAMPLE_RATE.toFloat())
                    }
                } else {
                    Recognizer(model, SAMPLE_RATE.toFloat())
                }.apply {
                    setWords(true)
                    if (speakerModel != null) {
                        setSpeakerModel(speakerModel)
                    }
                }

                val minBuf = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                )
                val bufferSize = maxOf(minBuf * 4, FRAME_BYTES * 16, 16384)

                val sources = intArrayOf(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    MediaRecorder.AudioSource.MIC
                )
                for (retryAttempt in 0 until 8) {
                    if (!isActive || !running.get()) break
                    for (src in sources) {
                        val candidate = try {
                            AudioRecord(
                                src,
                                SAMPLE_RATE,
                                AudioFormat.CHANNEL_IN_MONO,
                                AudioFormat.ENCODING_PCM_16BIT,
                                bufferSize
                            )
                        } catch (e: Exception) {
                            Log.w(TAG, "AudioRecord source $src init threw: ${e.message}")
                            null
                        }
                        if (candidate != null && candidate.state == AudioRecord.STATE_INITIALIZED) {
                            record = candidate
                            break
                        }
                        try { candidate?.release() } catch (_: Exception) {}
                    }
                    if (record != null) break
                    delay(120L)
                }

                if (record == null || record.state != AudioRecord.STATE_INITIALIZED) {
                    running.set(false)
                    frameChannel.close()
                    onEngineError("Failed to initialize silent PCM AudioRecord")
                    return@launch
                }

                activeRecord = record
                val sessionId = record.audioSessionId

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && audioManager != null) {
                    val cb = object : AudioManager.AudioRecordingCallback() {
                        override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>?) {
                            val mine = configs?.firstOrNull { it.clientAudioSessionId == sessionId }
                            val silenced = mine != null && mine.isClientSilenced
                            if (silenced) {
                                WakeWordDiagnostics.record(
                                    DiagnosticEventType.AUDIO_SILENCED_BY_OS,
                                    "AudioRecordingCallback reports isClientSilenced=true (session=$sessionId)"
                                )
                            }
                            runCatching { onAudioSilencedByOs(silenced) }
                        }
                    }
                    recordingCallback = cb
                    runCatching {
                        audioManager.registerAudioRecordingCallback(cb, Handler(Looper.getMainLooper()))
                    }
                }

                if (AutomaticGainControl.isAvailable()) {
                    automaticGainControl = runCatching {
                        AutomaticGainControl.create(sessionId)?.apply { enabled = true }
                    }.getOrNull()
                }
                if (AcousticEchoCanceler.isAvailable()) {
                    echoCanceler = runCatching {
                        AcousticEchoCanceler.create(sessionId)?.apply { enabled = true }
                    }.getOrNull()
                }
                val nsActive = sensitivity.preferNoiseSuppressor
                if (NoiseSuppressor.isAvailable()) {
                    noiseSuppressor = runCatching {
                        NoiseSuppressor.create(sessionId)?.apply { enabled = nsActive }
                    }.getOrNull()
                }

                val inferenceDone = CompletableDeferred<Unit>()
                val activeRecognizer = recognizer
                inferenceJob = launchInferenceWorker(
                    scope = scope,
                    channel = frameChannel,
                    recognizer = activeRecognizer,
                    sensitivity = sensitivity,
                    done = inferenceDone
                )

                record.startRecording()
                lastFrameAtMs.set(System.currentTimeMillis())
                Log.i(
                    TAG,
                    "Decoupled PCM wake loop started (16kHz 20ms frames, sensitivity=${sensitivity.prefValue}, ns=$nsActive)"
                )

                val byteBuf = ByteArray(FRAME_BYTES)
                var consecutiveZeroFrames = 0
                var lastRmsEmitMs = 0L

                while (isActive && running.get()) {
                    val read = record.read(byteBuf, 0, byteBuf.size)
                    if (read <= 0) {
                        if (read < 0) {
                            Log.w(TAG, "PCM read error code: $read")
                            delay(40L)
                        }
                        continue
                    }

                    val now = System.currentTimeMillis()
                    lastFrameAtMs.set(now)
                    runCatching { onAudioFrameTimestamp(now) }

                    // Write raw PCM to circular 3s buffer before inference/fan-out
                    ringBuffer.write(byteBuf, 0, read)

                    val rawRms = AudioUtils.calculateRmsNormalized(byteBuf, read)
                    if (now - lastRmsEmitMs >= 50L) {
                        lastRmsEmitMs = now
                        runCatching { onRmsLevel(rawRms) }
                    }

                    if (passThroughHandoff.get()) {
                        val listener = synchronized(fanOutLock) { fanOutListener }
                        if (listener != null) {
                            val copy = byteBuf.copyOf(read)
                            runCatching { listener.onPcmFrame(copy, read) }
                        }
                        consecutiveZeroFrames = 0
                        continue
                    }

                    if (rawRms == 0f) {
                        consecutiveZeroFrames++
                        if (consecutiveZeroFrames >= ZERO_FRAME_LIMIT) {
                            Log.w(TAG, "AudioRecord returning pure zeros for $consecutiveZeroFrames frames; triggering recovery")
                            val silentCapturePcm = ByteArray(SAMPLE_RATE * 2)
                            runCatching {
                                onSpeechBurstCaptured(
                                    WakeBurstCapture(
                                        pcmBytes = silentCapturePcm,
                                        durationMs = 1000L,
                                        rawRms = 0f,
                                        boostedRms = 0f,
                                        peakNormalized = 0f,
                                        noiseFloor = 0f,
                                        gateThreshold = sensitivity.minActiveRms,
                                        avgPreampGain = 1.0f,
                                        rawHypothesisJson = "",
                                        fallbackPartialText = "",
                                        engineErrorReason = "mic_silenced_zeros"
                                    )
                                )
                            }
                            if (running.get()) {
                                running.set(false)
                                onEngineError("mic_silenced_zeros")
                            }
                            break
                        }
                    } else {
                        consecutiveZeroFrames = 0
                    }

                    // Non-blocking enqueue into bounded Vosk inference channel
                    frameChannel.trySend(byteBuf.copyOf(read))
                }

                frameChannel.close()
                withTimeoutOrNull(500L) { inferenceDone.await() }
            } catch (e: Throwable) {
                Log.e(TAG, "Silent PCM wake engine terminated with error: ${e.message}", e)
                if (running.get()) {
                    onEngineError(e.message ?: "PCM wake error")
                }
            } finally {
                running.set(false)
                passThroughHandoff.set(false)
                fanOutListener = null
                frameChannel.close()
                inferenceJob?.cancel()
                inferenceJob = null
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && audioManager != null) {
                    recordingCallback?.let { cb ->
                        runCatching { audioManager.unregisterAudioRecordingCallback(cb) }
                    }
                }
                try { noiseSuppressor?.release() } catch (_: Exception) {}
                try { automaticGainControl?.release() } catch (_: Exception) {}
                try { echoCanceler?.release() } catch (_: Exception) {}
                try {
                    record?.let {
                        if (it.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                            it.stop()
                        }
                        it.release()
                    }
                } catch (_: Exception) {}
                activeRecord = null
                try { recognizer?.close() } catch (_: Exception) {}
                doneSignal.complete(Unit)
            }
        }
        return true
    }

    private fun launchInferenceWorker(
        scope: CoroutineScope,
        channel: Channel<ByteArray>,
        recognizer: Recognizer,
        sensitivity: WakeSensitivity,
        done: CompletableDeferred<Unit>
    ): Job = scope.launch(Dispatchers.Default) {
        data class PreRollFrame(
            val boostedPcm: ByteArray,
            val rawRms: Float,
            val boostedRms: Float,
            val peakNorm: Float,
            val gain: Float
        )

        val highPassState = AudioUtils.HighPassFilterState()
        val preRoll = ArrayDeque<PreRollFrame>(PRE_ROLL_FRAMES + 1)
        val crowdGate = WakeCrowdNoiseGate(sensitivity = sensitivity)
        var inSpeechBurst = false
        var lastVoiceAtMs = 0L
        var burstFrames = 0
        var lastPartialPhraseMatchAtMs = 0L
        var lastMatchedPartialPhrase = ""
        var lastStablePartial = ""
        var consecutivePartialHits = 0
        var lastNonEmptyPartialText = ""
        var smoothedGain = 1.0f

        val maxCaptureBytes = SAMPLE_RATE * 2 * 8
        val burstPcmStream = ByteArrayOutputStream(FRAME_BYTES * 64)
        var burstVoicedFrames = 0
        var burstCaptureFrameCount = 0
        var burstRawRmsSum = 0.0
        var burstBoostedRmsSum = 0.0
        var burstGainSum = 0.0
        var burstPeakNorm = 0f
        var burstNoiseFloor = crowdGate.noiseFloor
        var burstGateThreshold = sensitivity.minActiveRms

        fun computePeakNormalized(buf: ByteArray, len: Int): Float {
            var maxAbs = 0
            var i = 0
            while (i < len - 1) {
                val lo = buf[i].toInt() and 0xFF
                val hi = buf[i + 1].toInt()
                val s = kotlin.math.abs((hi shl 8) or lo)
                if (s > maxAbs) maxAbs = s
                i += 2
            }
            return (maxAbs / 32767f).coerceIn(0f, 1f)
        }

        fun appendCaptureFrame(
            pcm: ByteArray,
            rawRmsVal: Float,
            boostedRmsVal: Float,
            peakNormVal: Float,
            gainVal: Float
        ) {
            val remaining = maxCaptureBytes - burstPcmStream.size()
            if (remaining > 0) {
                val toWrite = minOf(pcm.size, remaining)
                burstPcmStream.write(pcm, 0, toWrite)
            }
            burstCaptureFrameCount++
            burstRawRmsSum += rawRmsVal
            burstBoostedRmsSum += boostedRmsVal
            burstGainSum += gainVal
            if (peakNormVal > burstPeakNorm) burstPeakNorm = peakNormVal
        }

        fun resetCaptureAccumulators() {
            burstPcmStream.reset()
            burstVoicedFrames = 0
            burstCaptureFrameCount = 0
            burstRawRmsSum = 0.0
            burstBoostedRmsSum = 0.0
            burstGainSum = 0.0
            burstPeakNorm = 0f
        }

        fun finalizeAndEmitCapture(
            rawJson: String?,
            partialFallback: String,
            errorReason: String? = null
        ) {
            val pcm = burstPcmStream.toByteArray()
            val parsedText = extractResultText(rawJson)
            val shouldEmit = pcm.isNotEmpty() && (
                burstVoicedFrames >= 2 ||
                    errorReason != null ||
                    (parsedText.isNotEmpty() && parsedText != "[unk]")
                )
            if (shouldEmit) {
                val count = burstCaptureFrameCount.coerceAtLeast(1)
                val durationMs = ((pcm.size / 2L) * 1000L) / SAMPLE_RATE
                runCatching {
                    onSpeechBurstCaptured(
                        WakeBurstCapture(
                            pcmBytes = pcm,
                            durationMs = durationMs,
                            rawRms = (burstRawRmsSum / count).toFloat(),
                            boostedRms = (burstBoostedRmsSum / count).toFloat(),
                            peakNormalized = burstPeakNorm,
                            noiseFloor = burstNoiseFloor,
                            gateThreshold = burstGateThreshold,
                            avgPreampGain = (burstGainSum / count).toFloat(),
                            rawHypothesisJson = rawJson.orEmpty(),
                            fallbackPartialText = partialFallback,
                            engineErrorReason = errorReason
                        )
                    )
                }
            }
            resetCaptureAccumulators()
        }

        fun emitVerifiedResult(rawJson: String?, wordEndClockMs: Long) {
            runCatching { onWordEndTimestampMs(wordEndClockMs) }
            val parsedText = extractResultText(rawJson)
            if (!rawJson.isNullOrBlank() && parsedText.isNotEmpty() && parsedText != "[unk]") {
                onHypothesisJson(rawJson)
            } else if (lastMatchedPartialPhrase.isNotEmpty() && WakeWordMatcher.isWakePhrase(lastMatchedPartialPhrase)) {
                val esc = org.json.JSONObject.quote(lastMatchedPartialPhrase)
                onHypothesisJson("{\"text\":$esc,\"closed_grammar_verified\":true,\"partial_stable\":true}")
            }
        }

        try {
            for (rawFrame in channel) {
                if (!isActive || !running.get()) break
                if (passThroughHandoff.get()) {
                    if (inSpeechBurst) {
                        runCatching { recognizer.reset() }
                        crowdGate.resetBurstTiming()
                        inSpeechBurst = false
                        resetCaptureAccumulators()
                    }
                    continue
                }

                val filteredBuf = ByteArray(rawFrame.size)
                val rawRms = AudioUtils.calculateRmsNormalized(rawFrame, rawFrame.size)
                val rawPeakNorm = computePeakNormalized(rawFrame, rawFrame.size)
                AudioUtils.applyHighPassFilter(rawFrame, rawFrame.size, highPassState, filteredBuf)

                val rms = AudioUtils.calculateRmsNormalized(filteredBuf, filteredBuf.size)
                val now = System.currentTimeMillis()
                val gateStep = crowdGate.evaluate(
                    rms = rms,
                    nowMs = now,
                    inSpeechBurst = inSpeechBurst,
                    lastVoiceAtMs = lastVoiceAtMs
                )
                val adaptiveNoiseFloor = gateStep.noiseFloor
                val isSpeechFrame = gateStep.isSpeechFrame
                burstNoiseFloor = adaptiveNoiseFloor
                burstGateThreshold = gateStep.gateThreshold

                val targetGain = AudioUtils.computeAdaptivePreampGain(
                    rawRms = rms,
                    noiseFloor = adaptiveNoiseFloor,
                    targetRms = sensitivity.targetPreampRms,
                    maxGain = sensitivity.maxPreampGain
                )
                smoothedGain = if (targetGain > smoothedGain) {
                    smoothedGain * 0.55f + targetGain * 0.45f
                } else {
                    smoothedGain * 0.85f + targetGain * 0.15f
                }.coerceIn(1.0f, sensitivity.maxPreampGain)

                val boostedFrame = AudioUtils.boostLowVoicePcm(filteredBuf, filteredBuf.size, smoothedGain)
                val boostedRms = AudioUtils.calculateRmsNormalized(boostedFrame, boostedFrame.size)

                if (isSpeechFrame) {
                    lastVoiceAtMs = now
                    if (!inSpeechBurst) {
                        inSpeechBurst = true
                        burstFrames = 0
                        lastPartialPhraseMatchAtMs = 0L
                        lastMatchedPartialPhrase = ""
                        lastStablePartial = ""
                        consecutivePartialHits = 0
                        lastNonEmptyPartialText = ""
                        resetCaptureAccumulators()
                        while (preRoll.isNotEmpty()) {
                            val pre = preRoll.removeFirst()
                            recognizer.acceptWaveForm(pre.boostedPcm, pre.boostedPcm.size)
                            appendCaptureFrame(
                                pcm = pre.boostedPcm,
                                rawRmsVal = pre.rawRms,
                                boostedRmsVal = pre.boostedRms,
                                peakNormVal = pre.peakNorm,
                                gainVal = pre.gain
                            )
                        }
                    }
                    burstVoicedFrames++
                }

                if (inSpeechBurst) {
                    burstFrames++
                    appendCaptureFrame(
                        pcm = boostedFrame,
                        rawRmsVal = rawRms,
                        boostedRmsVal = boostedRms,
                        peakNormVal = rawPeakNorm,
                        gainVal = smoothedGain
                    )
                    val isEnd = recognizer.acceptWaveForm(boostedFrame, boostedFrame.size)
                    if (isEnd) {
                        val resultJson = recognizer.result
                        emitVerifiedResult(resultJson, now)
                        finalizeAndEmitCapture(resultJson, lastMatchedPartialPhrase.ifBlank { lastNonEmptyPartialText })
                        lastPartialPhraseMatchAtMs = 0L
                        lastMatchedPartialPhrase = ""
                        lastStablePartial = ""
                        consecutivePartialHits = 0
                        lastNonEmptyPartialText = ""
                    } else if (burstFrames % 2 == 0) {
                        val partial = extractPartialText(recognizer.partialResult)
                        if (partial.isNotEmpty()) {
                            lastNonEmptyPartialText = partial
                            runCatching { onPartialText(partial) }
                        }
                        if (partial.isNotEmpty() && WakeWordMatcher.isWakePhrase(partial)) {
                            val normPartial = WakeWordMatcher.normalizeTranscript(partial)
                            if (normPartial == lastStablePartial) {
                                consecutivePartialHits++
                            } else {
                                lastStablePartial = normPartial
                                consecutivePartialHits = 1
                            }
                            lastMatchedPartialPhrase = partial
                            if (lastPartialPhraseMatchAtMs == 0L) {
                                lastPartialPhraseMatchAtMs = now
                            }
                            val stableEarlyTrigger = consecutivePartialHits >= CONSECUTIVE_PARTIAL_HITS_REQUIRED
                            val idleOrMaxWait = (now - lastVoiceAtMs) >= PARTIAL_FINALIZE_IDLE_MS ||
                                (now - lastPartialPhraseMatchAtMs) >= PARTIAL_MATCH_MAX_WAIT_MS
                            if (stableEarlyTrigger || idleOrMaxWait) {
                                val finalJson = recognizer.finalResult
                                emitVerifiedResult(finalJson, lastVoiceAtMs.takeIf { it > 0L } ?: now)
                                finalizeAndEmitCapture(finalJson, lastMatchedPartialPhrase.ifBlank { lastNonEmptyPartialText })
                                recognizer.reset()
                                crowdGate.resetBurstTiming()
                                inSpeechBurst = false
                                lastPartialPhraseMatchAtMs = 0L
                                lastMatchedPartialPhrase = ""
                                lastStablePartial = ""
                                consecutivePartialHits = 0
                                lastNonEmptyPartialText = ""
                                continue
                            }
                        } else {
                            lastPartialPhraseMatchAtMs = 0L
                            lastStablePartial = ""
                            consecutivePartialHits = 0
                        }
                    }

                    if (gateStep.shouldEndBurstBySilence || gateStep.shouldForceResetBurst) {
                        val finalJson = recognizer.finalResult
                        emitVerifiedResult(finalJson, lastVoiceAtMs.takeIf { it > 0L } ?: now)
                        finalizeAndEmitCapture(finalJson, lastMatchedPartialPhrase.ifBlank { lastNonEmptyPartialText })
                        recognizer.reset()
                        crowdGate.resetBurstTiming()
                        inSpeechBurst = false
                        lastPartialPhraseMatchAtMs = 0L
                        lastMatchedPartialPhrase = ""
                        lastStablePartial = ""
                        consecutivePartialHits = 0
                        lastNonEmptyPartialText = ""
                    }
                } else {
                    if (preRoll.size >= PRE_ROLL_FRAMES) {
                        preRoll.removeFirst()
                    }
                    preRoll.addLast(
                        PreRollFrame(
                            boostedPcm = boostedFrame,
                            rawRms = rawRms,
                            boostedRms = boostedRms,
                            peakNorm = rawPeakNorm,
                            gain = smoothedGain
                        )
                    )
                }
            }
            if (inSpeechBurst && burstPcmStream.size() > 0) {
                finalizeAndEmitCapture(null, lastMatchedPartialPhrase.ifBlank { lastNonEmptyPartialText })
            }
        } finally {
            done.complete(Unit)
        }
    }

    fun stop() {
        running.set(false)
        passThroughHandoff.set(false)
        fanOutListener = null
        inferenceJob?.cancel()
        inferenceJob = null
        readerJob?.cancel()
        readerJob = null
        try {
            activeRecord?.let {
                if (it.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    it.stop()
                }
            }
        } catch (_: Exception) {}
    }

    suspend fun stopAndAwaitRelease(timeoutMs: Long = 350L) {
        val signal = workerFinished
        stop()
        if (signal != null && !signal.isCompleted) {
            withTimeoutOrNull(timeoutMs) {
                signal.await()
            }
        }
        workerFinished = null
    }

    private fun extractPartialText(partialJson: String?): String {
        if (partialJson.isNullOrBlank()) return ""
        return try {
            val elem = JsonParser.parseString(partialJson)
            if (!elem.isJsonObject) return ""
            elem.asJsonObject
                .get("partial")
                ?.takeIf { !it.isJsonNull }
                ?.asString
                ?.trim()
                ?.lowercase(Locale.ROOT)
                .orEmpty()
        } catch (_: Throwable) {
            ""
        }
    }

    private fun extractResultText(resultJson: String?): String {
        if (resultJson.isNullOrBlank()) return ""
        return try {
            val elem = JsonParser.parseString(resultJson)
            if (!elem.isJsonObject) return ""
            elem.asJsonObject
                .get("text")
                ?.takeIf { !it.isJsonNull }
                ?.asString
                ?.trim()
                ?.lowercase(Locale.ROOT)
                .orEmpty()
        } catch (_: Throwable) {
            ""
        }
    }
}
