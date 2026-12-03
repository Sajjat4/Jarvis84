package com.jarvis.assistant.ui.voice

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.R
import com.jarvis.assistant.audio.OwnerVoiceManager
import com.jarvis.assistant.audio.SampleAnalysisResult
import com.jarvis.assistant.audio.VoskModelManager
import com.jarvis.assistant.audio.WakeSampleQualityAnalyzer
import com.jarvis.assistant.background.JarvisConversationService
import com.jarvis.assistant.databinding.ActivityVoiceEnrollmentBinding
import com.jarvis.assistant.wake.WakeWordRuntimeController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Locale

class VoiceEnrollmentActivity : AppCompatActivity() {

    private lateinit var binding: ActivityVoiceEnrollmentBinding
    private val preferences by lazy { JarvisApp.instance.preferences }

    private val prompts = WakeSampleQualityAnalyzer.ENROLLMENT_PROMPTS
    private val recordedVectors = mutableListOf<FloatArray>()
    private val recordedAnalyses = mutableListOf<SampleAnalysisResult>()
    private var currentSampleIndex = 0

    private var isRecording = false
    private var isTesting = false
    private var recordingJob: Job? = null
    private var audioRecord: AudioRecord? = null
    private val recordingBuffer = ByteArrayOutputStream()
    private var previousMicMutedState: Boolean = false
    private var pausedWakeWordForEnrollment: Boolean = false

    private val requestAudioLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            Toast.makeText(this, "Microphone permission required for wake-phrase enrollment", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        com.jarvis.assistant.util.ThemeManager.applyTheme(this)
        super.onCreate(savedInstanceState)
        binding = ActivityVoiceEnrollmentBinding.inflate(layoutInflater)
        setContentView(binding.root)
        com.jarvis.assistant.util.ThemeManager.applyDynamicBackground(binding.root)

        binding.btnBack.setOnClickListener { finish() }

        // Initialize Vosk speech & speaker models in background if available on disk
        VoskModelManager.init(applicationContext, lifecycleScope)

        setupUI()
        setupListeners()
        checkPermissions()
    }

    override fun onStart() {
        super.onStart()
        try {
            previousMicMutedState = JarvisConversationService.isMicMuted.value
            JarvisConversationService.setMicMuted(true)
        } catch (_: Exception) {}

        // Release passive standby AudioRecord cleanly so enrollment capture has exclusive mic access
        if (WakeWordRuntimeController.isWakeEngineRunning()) {
            pausedWakeWordForEnrollment = true
            lifecycleScope.launch {
                WakeWordRuntimeController.pauseWakeWordAndAwaitRelease("voice_enrollment")
            }
        }
    }

    override fun onStop() {
        if (isRecording) {
            isRecording = false
            stopAudioCapture()
        }
        if (isTesting) {
            isTesting = false
            stopAudioCapture()
        }
        try {
            JarvisConversationService.setMicMuted(previousMicMutedState)
        } catch (_: Exception) {}

        if (pausedWakeWordForEnrollment &&
            WakeWordRuntimeController.isBackgroundMonitoringEnabled(applicationContext) &&
            !JarvisConversationService.isSessionOn.value
        ) {
            pausedWakeWordForEnrollment = false
            WakeWordRuntimeController.ensureBackgroundWakeWordRunning(applicationContext, "voice_enrollment_closed")
        }
        super.onStop()
    }

    private fun checkPermissions() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestAudioLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun setupUI() {
        val hasProfile = preferences.hasOwnerVoiceProfile()
        val isEnabled = preferences.isOwnerVoiceEnabled && hasProfile
        val savedCount = preferences.ownerVoiceSampleCount.coerceAtLeast(if (hasProfile) 1 else 0)
        val hasVoskSpeakerXVector = VoskModelManager.speakerModel != null && VoskModelManager.model != null

        binding.switchOwnerOnly.setOnCheckedChangeListener(null)
        binding.switchOwnerOnly.isChecked = isEnabled
        binding.switchOwnerOnly.isEnabled = hasProfile
        binding.switchOwnerOnly.setOnCheckedChangeListener { _, isChecked ->
            preferences.isOwnerVoiceEnabled = isChecked
            setupUI()
        }

        if (hasProfile) {
            binding.tvEnrollmentStatus.text = if (isEnabled) "VOICE PROFILE: ACTIVE ($savedCount SAMPLES)" else "VOICE PROFILE: PAUSED ($savedCount SAMPLES)"
            val statusColor = getColor(if (isEnabled) R.color.status_green else R.color.text_secondary)
            binding.tvEnrollmentStatus.setTextColor(statusColor)
            binding.viewStatusDot.setBackgroundResource(R.drawable.circle_cyan)
            binding.viewStatusDot.backgroundTintList = ColorStateList.valueOf(statusColor)
            binding.tvStatusDescription.text = if (isEnabled) {
                "Your 5-sample voiceprint is saved locally. Owner voice filtering verifies your vocal signature when enabled."
            } else {
                "Your $savedCount voice samples are saved locally, but owner-only filtering is currently paused."
            }
        } else {
            val amberColor = getColor(R.color.status_amber)
            binding.tvEnrollmentStatus.text = "VOICE PROFILE: NOT ENROLLED"
            binding.tvEnrollmentStatus.setTextColor(amberColor)
            binding.viewStatusDot.setBackgroundResource(R.drawable.circle_cyan)
            binding.viewStatusDot.backgroundTintList = ColorStateList.valueOf(amberColor)
            binding.tvStatusDescription.text = "Record all 5 wake-phrase samples (English, Bengali & Banglish) to build your local speaker profile and check pronunciation."
        }

        binding.tvProfileTechnicalNote.text = if (hasVoskSpeakerXVector) {
            "Profile engine: Vosk Kaldi speaker x-vector + local sample analysis (does not retrain Vosk acoustic weights)."
        } else {
            "Profile engine: Local 128-d acoustic speaker fingerprint + quality/Vosk check (bundled model-spk lacks final.ext.raw; does not retrain Vosk acoustic weights)."
        }

        // Speaker Match Strictness
        val threshold = preferences.ownerVoiceThreshold
        when {
            threshold <= OwnerVoiceManager.STRICT_THRESHOLD + 0.02f -> binding.rbStrict.isChecked = true
            threshold >= OwnerVoiceManager.RELAXED_THRESHOLD - 0.02f -> binding.rbRelaxed.isChecked = true
            else -> binding.rbBalanced.isChecked = true
        }

        updateEnrollmentStepUI()
    }

    private fun updateEnrollmentStepUI() {
        val totalSteps = prompts.size
        if (currentSampleIndex < totalSteps) {
            val prompt = prompts[currentSampleIndex]
            binding.tvStepIndicator.text = "ENROLLMENT STEP ${prompt.stepNumber} OF $totalSteps"
            binding.tvPromptLanguageHint.text = prompt.languageHint
            binding.tvPromptPhrase.text = "\"${prompt.phrase}\""
            binding.tvPromptTip.text = prompt.pronunciationTip
            binding.btnRecordSample.text = "TAP & SPEAK SAMPLE ${prompt.stepNumber}"
            if (recordedAnalyses.size == currentSampleIndex) {
                binding.tvRecordFeedback.text = "Tap to record sample ${prompt.stepNumber} of $totalSteps"
            }
        } else {
            binding.tvStepIndicator.text = "5-SAMPLE ENROLLMENT COMPLETE"
            binding.tvPromptLanguageHint.text = "English • Bengali • Banglish"
            binding.tvPromptPhrase.text = "All 5 wake samples saved!"
            binding.tvPromptTip.text = "Local voiceprint active. Retrain anytime below."
            binding.btnRecordSample.text = "RETRAIN ALL 5 SAMPLES"
            binding.tvRecordFeedback.text = "Your 5-sample wake profile is saved locally."
        }

        binding.btnRepeatSample.visibility = if (recordedVectors.isNotEmpty() && currentSampleIndex <= totalSteps && !isRecording) {
            View.VISIBLE
        } else {
            View.GONE
        }
        if (recordedVectors.isNotEmpty()) {
            val prevIdx = recordedVectors.size
            binding.btnRepeatSample.text = "REPEAT SAMPLE $prevIdx (${prompts[prevIdx - 1].phrase})"
        }

        val tvAccent = android.util.TypedValue()
        theme.resolveAttribute(R.attr.themeAccent, tvAccent, true)
        val accentColor = if (tvAccent.data != 0) tvAccent.data else ContextCompat.getColor(this, R.color.primary_cyan)

        val tvMuted = android.util.TypedValue()
        theme.resolveAttribute(R.attr.themeTextMuted, tvMuted, true)
        val mutedColor = if (tvMuted.data != 0) tvMuted.data else ContextCompat.getColor(this, R.color.text_muted)

        val greenColor = ContextCompat.getColor(this, R.color.status_green)

        val stepDots = listOf(
            binding.tvStep1Dot,
            binding.tvStep2Dot,
            binding.tvStep3Dot,
            binding.tvStep4Dot,
            binding.tvStep5Dot
        )
        stepDots.forEachIndexed { idx, view ->
            view.setTextColor(
                when {
                    recordedVectors.size > idx -> greenColor
                    currentSampleIndex == idx -> accentColor
                    else -> mutedColor
                }
            )
        }
    }

    private fun setupListeners() {
        binding.btnRecordSample.setOnClickListener {
            if (isRecording) {
                stopRecordingSample()
            } else {
                if (currentSampleIndex >= prompts.size) {
                    resetInProgressEnrollment(clearFeedback = true)
                }
                startRecordingSample()
            }
        }

        binding.btnRepeatSample.setOnClickListener {
            if (isRecording) return@setOnClickListener
            if (recordedVectors.isNotEmpty()) {
                recordedVectors.removeAt(recordedVectors.lastIndex)
                if (recordedAnalyses.isNotEmpty()) {
                    recordedAnalyses.removeAt(recordedAnalyses.lastIndex)
                }
                currentSampleIndex = recordedVectors.size
                binding.layoutSampleAnalysis.visibility = View.GONE
                updateEnrollmentStepUI()
                binding.tvRecordFeedback.text = "Ready to repeat sample ${currentSampleIndex + 1} (${prompts[currentSampleIndex].phrase})"
            }
        }

        binding.btnTestVoice.setOnClickListener {
            if (isTesting) {
                stopTestingVoice()
            } else {
                startTestingVoice()
            }
        }

        binding.rgSensitivity.setOnCheckedChangeListener { _, checkedId ->
            when (checkedId) {
                R.id.rbStrict -> preferences.ownerVoiceThreshold = OwnerVoiceManager.STRICT_THRESHOLD
                R.id.rbBalanced -> preferences.ownerVoiceThreshold = OwnerVoiceManager.DEFAULT_THRESHOLD
                R.id.rbRelaxed -> preferences.ownerVoiceThreshold = OwnerVoiceManager.RELAXED_THRESHOLD
            }
            Toast.makeText(this, "Speaker match strictness updated", Toast.LENGTH_SHORT).show()
        }

        binding.btnRetrainProfile.setOnClickListener {
            if (isRecording || isTesting) return@setOnClickListener
            resetInProgressEnrollment(clearFeedback = true)
            Toast.makeText(this, "Ready to record 5 fresh wake-phrase samples", Toast.LENGTH_SHORT).show()
        }

        binding.btnClearProfile.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle("Reset Voice Profile?")
                .setMessage("This will remove your 5 enrolled voice samples and local voiceprint. Jarvis will accept all voices until you retrain.")
                .setPositiveButton("RESET") { _, _ ->
                    preferences.clearOwnerVoiceProfile()
                    resetInProgressEnrollment(clearFeedback = true)
                    setupUI()
                    Toast.makeText(this, "Voice profile reset", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("CANCEL", null)
                .show()
        }
    }

    private fun resetInProgressEnrollment(clearFeedback: Boolean) {
        recordedVectors.clear()
        recordedAnalyses.clear()
        currentSampleIndex = 0
        if (clearFeedback) {
            binding.layoutSampleAnalysis.visibility = View.GONE
        }
        updateEnrollmentStepUI()
    }

    @SuppressLint("MissingPermission")
    private fun startRecordingSample() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            checkPermissions()
            return
        }

        isRecording = true
        binding.btnRepeatSample.visibility = View.GONE
        binding.btnRecordSample.text = "STOP & ANALYZE"
        binding.btnRecordSample.setBackgroundColor(getColor(R.color.status_amber))
        val prompt = prompts[currentSampleIndex]
        binding.tvRecordFeedback.text = "Listening... Say \"${prompt.phrase}\" now!"

        startAudioCapture { pcmChunk ->
            recordingBuffer.write(pcmChunk)
        }
    }

    private fun stopRecordingSample() {
        isRecording = false
        stopAudioCapture()

        val pcmAudio = recordingBuffer.toByteArray()
        recordingBuffer.reset()

        val prompt = prompts[currentSampleIndex]
        binding.btnRecordSample.isEnabled = false
        binding.tvRecordFeedback.text = "Analyzing audio quality & pronunciation..."

        lifecycleScope.launch(Dispatchers.Default) {
            // Pause briefly if hardware AudioRecord was just stopped, then evaluate
            val analysis = WakeSampleQualityAnalyzer.evaluateEnrollmentSample(
                pcmAudio = pcmAudio,
                prompt = prompt,
                voskModel = VoskModelManager.model
            )

            withContext(Dispatchers.Main) {
                binding.btnRecordSample.isEnabled = true
                binding.btnRecordSample.setBackgroundColor(getColor(R.color.primary_cyan))
                displaySampleAnalysis(analysis, prompt.stepNumber)

                val vec = analysis.speakerVector
                if (analysis.passedQuality && vec != null && vec.isNotEmpty()) {
                    recordedVectors.add(vec)
                    recordedAnalyses.add(analysis)
                    currentSampleIndex++

                    if (currentSampleIndex >= prompts.size) {
                        val masterProfile = OwnerVoiceManager.averageVectors(recordedVectors)
                        if (masterProfile != null) {
                            preferences.saveOwnerVoiceProfile(masterProfile, recordedVectors)
                            preferences.ownerVoiceEnrollmentMetaJson = buildEnrollmentMetadataJson(recordedAnalyses)
                            preferences.isOwnerVoiceEnabled = true
                            Toast.makeText(
                                this@VoiceEnrollmentActivity,
                                "All 5 wake-phrase samples saved locally!",
                                Toast.LENGTH_LONG
                            ).show()
                            setupUI()
                        } else {
                            Toast.makeText(
                                this@VoiceEnrollmentActivity,
                                "Failed combining voice samples. Please repeat sample 5.",
                                Toast.LENGTH_SHORT
                            ).show()
                            recordedVectors.removeAt(recordedVectors.lastIndex)
                            recordedAnalyses.removeAt(recordedAnalyses.lastIndex)
                            currentSampleIndex = prompts.size - 1
                            updateEnrollmentStepUI()
                        }
                    } else {
                        Toast.makeText(
                            this@VoiceEnrollmentActivity,
                            "Sample ${prompt.stepNumber} accepted (${analysis.grade.label}). Speak sample ${currentSampleIndex + 1}.",
                            Toast.LENGTH_SHORT
                        ).show()
                        updateEnrollmentStepUI()
                    }
                } else {
                    binding.tvRecordFeedback.text = analysis.qualitySummary
                    binding.btnRecordSample.text = "REPEAT SAMPLE ${prompt.stepNumber}"
                    updateEnrollmentStepUI()
                }
            }
        }
    }

    private fun displaySampleAnalysis(analysis: SampleAnalysisResult, stepNumber: Int) {
        binding.layoutSampleAnalysis.visibility = View.VISIBLE
        if (analysis.passedQuality) {
            binding.tvSampleQualityBadge.text = "SAMPLE $stepNumber QUALITY: ${analysis.grade.label.uppercase(Locale.US)}"
            binding.tvSampleQualityBadge.setTextColor(getColor(R.color.status_green))
        } else {
            binding.tvSampleQualityBadge.text = "SAMPLE $stepNumber NEEDS REPEAT: ${analysis.grade.label.uppercase(Locale.US)}"
            binding.tvSampleQualityBadge.setTextColor(getColor(R.color.status_amber))
        }
        binding.tvSampleQualityDetail.text = analysis.qualitySummary
        binding.tvSamplePronunciationDetail.text = analysis.pronunciationSummary
    }

    private fun buildEnrollmentMetadataJson(analyses: List<SampleAnalysisResult>): String {
        val root = JSONObject()
        root.put("enrolledAtMs", System.currentTimeMillis())
        root.put("sampleCount", analyses.size)
        val arr = JSONArray()
        analyses.forEachIndexed { index, item ->
            val obj = JSONObject()
            obj.put("step", index + 1)
            obj.put("prompt", prompts.getOrNull(index)?.phrase ?: "")
            obj.put("grade", item.grade.name)
            obj.put("durationMs", item.durationMs)
            obj.put("snrDb", item.snrDb.toDouble())
            obj.put("recognizedTranscript", item.recognizedTranscript)
            obj.put("pronunciationMatched", item.pronunciationMatched)
            arr.put(obj)
        }
        root.put("samples", arr)
        return root.toString()
    }

    @SuppressLint("MissingPermission")
    private fun startTestingVoice() {
        if (!preferences.hasOwnerVoiceProfile()) {
            Toast.makeText(this, "Please enroll all 5 voice samples first!", Toast.LENGTH_SHORT).show()
            return
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            checkPermissions()
            return
        }

        isTesting = true
        binding.btnTestVoice.text = "STOP & VERIFY NOW"
        val amberColor = ContextCompat.getColor(this, R.color.status_amber)
        binding.btnTestVoice.setTextColor(amberColor)
        binding.btnTestVoice.strokeColor = ColorStateList.valueOf(amberColor)
        binding.layoutTestResult.visibility = View.GONE

        startAudioCapture { pcmChunk ->
            recordingBuffer.write(pcmChunk)
        }
    }

    private fun stopTestingVoice() {
        isTesting = false
        stopAudioCapture()

        val pcmAudio = recordingBuffer.toByteArray()
        recordingBuffer.reset()

        binding.btnTestVoice.text = "TEST VOICE MATCH (SPEAK NOW)"
        val tvAccent = android.util.TypedValue()
        theme.resolveAttribute(R.attr.themeAccent, tvAccent, true)
        val accentColor = if (tvAccent.data != 0) tvAccent.data else ContextCompat.getColor(this, R.color.primary_cyan)
        binding.btnTestVoice.setTextColor(accentColor)
        binding.btnTestVoice.strokeColor = ColorStateList.valueOf(accentColor)

        if (pcmAudio.size < 16000 * 2 * 0.4) {
            binding.layoutTestResult.visibility = View.VISIBLE
            binding.tvTestVerdict.text = "RECORDING TOO SHORT"
            binding.tvTestVerdict.setTextColor(getColor(R.color.status_amber))
            binding.tvTestDetails.text = "Please speak a wake phrase (at least ~0.5 seconds) to verify voice match."
            return
        }

        binding.btnTestVoice.isEnabled = false

        lifecycleScope.launch(Dispatchers.Default) {
            val result = OwnerVoiceManager.verifySpeakerAudio(pcmAudio, preferences)

            withContext(Dispatchers.Main) {
                binding.btnTestVoice.isEnabled = true
                binding.layoutTestResult.visibility = View.VISIBLE

                if (result.isMatch) {
                    binding.tvTestVerdict.text = "VERIFIED: OWNER (${result.similarityPercent}% MATCH)"
                    binding.tvTestVerdict.setTextColor(getColor(R.color.status_green))
                    binding.tvTestDetails.text = "Voice matched! (Distance: ${String.format(Locale.ROOT, "%.2f", result.distance)}, Threshold: ${result.threshold})"
                } else {
                    binding.tvTestVerdict.text = "REJECTED: UNKNOWN VOICE (${result.similarityPercent}% MATCH)"
                    binding.tvTestVerdict.setTextColor(getColor(R.color.status_red))
                    binding.tvTestDetails.text = "Non-owner voice detected! (Distance: ${String.format(Locale.ROOT, "%.2f", result.distance)}, Threshold: ${result.threshold})"
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startAudioCapture(onChunk: (ByteArray) -> Unit) {
        stopAudioCapture()
        recordingBuffer.reset()

        recordingJob = lifecycleScope.launch(Dispatchers.IO) {
            val sampleRate = 16000
            val channelConfig = AudioFormat.CHANNEL_IN_MONO
            val audioFormat = AudioFormat.ENCODING_PCM_16BIT
            val minBufSize = AudioRecord.getMinBufferSize(sampleRate, channelConfig, audioFormat)
            val bufferSize = maxOf(minBufSize * 2, 32000)

            val audioSources = listOf(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MediaRecorder.AudioSource.MIC,
                MediaRecorder.AudioSource.VOICE_COMMUNICATION
            )

            var record: AudioRecord? = null
            for (source in audioSources) {
                try {
                    val candidate = AudioRecord(
                        source,
                        sampleRate,
                        channelConfig,
                        audioFormat,
                        bufferSize
                    )
                    if (candidate.state == AudioRecord.STATE_INITIALIZED) {
                        record = candidate
                        break
                    } else {
                        candidate.release()
                    }
                } catch (_: Exception) {}
            }

            if (record == null || record.state != AudioRecord.STATE_INITIALIZED) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@VoiceEnrollmentActivity, "Microphone initialization failed. Please check permissions.", Toast.LENGTH_SHORT).show()
                }
                return@launch
            }

            try {
                record.startRecording()
                audioRecord = record

                val chunk = ByteArray(640) // 20ms chunk at 16kHz 16-bit
                while (isActive) {
                    val read = record.read(chunk, 0, chunk.size)
                    if (read > 0) {
                        onChunk(chunk.copyOf(read))
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
            } finally {
                try {
                    audioRecord?.stop()
                    audioRecord?.release()
                } catch (_: Exception) {}
                audioRecord = null
            }
        }
    }

    private fun stopAudioCapture() {
        recordingJob?.cancel()
        recordingJob = null
        try {
            audioRecord?.stop()
            audioRecord?.release()
        } catch (_: Exception) {}
        audioRecord = null
    }

    override fun onDestroy() {
        stopAudioCapture()
        super.onDestroy()
    }
}
