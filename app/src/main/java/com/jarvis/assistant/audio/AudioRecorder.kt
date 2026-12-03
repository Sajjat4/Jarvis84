package com.jarvis.assistant.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

class AudioRecorder(
    private val preferredAudioSource: Int = MediaRecorder.AudioSource.VOICE_RECOGNITION,
    private val enableNoiseSuppressor: Boolean = true,
    private val enableAgc: Boolean = false,
    private val onAudioChunk: (chunk: ByteArray, amplitude: Float, frequencyData: AudioFrequencyData) -> Unit
) {
    companion object {
        private const val TAG = "AudioRecorder"
        const val SAMPLE_RATE = 16000
        const val CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO
        const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT
        // Ultra-low latency 20ms chunk: 16000 samples/sec * 0.02s * 2 bytes/sample = 640 bytes
        const val CHUNK_SIZE_BYTES = 640
    }

    private var audioRecord: AudioRecord? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var automaticGainControl: AutomaticGainControl? = null
    private var recordingJob: Job? = null
    private val isRecording = AtomicBoolean(false)
    val isMuted = AtomicBoolean(false)

    @SuppressLint("MissingPermission")
    private fun openInitializedAudioRecord(bufferSize: Int): AudioRecord? {
        val sources = intArrayOf(
            preferredAudioSource,
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC
        ).distinct().toIntArray()
        for ((attempt, source) in sources.withIndex()) {
            val candidate = try {
                AudioRecord(source, SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT, bufferSize)
            } catch (e: Exception) {
                Log.w(TAG, "AudioRecord attempt ${attempt + 1} threw: ${e.message}")
                null
            }
            if (candidate != null && candidate.state == AudioRecord.STATE_INITIALIZED) {
                return candidate
            }
            try { candidate?.release() } catch (_: Exception) {}
            if (attempt < sources.lastIndex) {
                try { Thread.sleep(100L) } catch (_: InterruptedException) {}
            }
        }
        return null
    }

    private fun attachAudioEffects(sessionId: Int) {
        releaseAudioEffects()
        if (AcousticEchoCanceler.isAvailable()) {
            try {
                echoCanceler = AcousticEchoCanceler.create(sessionId)?.apply {
                    enabled = true
                }
                Log.i(TAG, "Hardware AcousticEchoCanceler enabled on session $sessionId")
            } catch (e: Exception) {
                Log.w(TAG, "Failed to enable AcousticEchoCanceler: ${e.message}")
            }
        }
        if (NoiseSuppressor.isAvailable()) {
            try {
                noiseSuppressor = NoiseSuppressor.create(sessionId)?.apply {
                    enabled = enableNoiseSuppressor
                }
                Log.i(TAG, "Hardware NoiseSuppressor configured (enabled=$enableNoiseSuppressor) on session $sessionId")
            } catch (e: Exception) {
                Log.w(TAG, "Failed to configure NoiseSuppressor: ${e.message}")
            }
        }
        if (AutomaticGainControl.isAvailable()) {
            try {
                automaticGainControl = AutomaticGainControl.create(sessionId)?.apply {
                    enabled = enableAgc
                }
                Log.i(TAG, "Hardware AutomaticGainControl configured (enabled=$enableAgc) on session $sessionId")
            } catch (e: Exception) {
                Log.w(TAG, "Failed to configure AutomaticGainControl: ${e.message}")
            }
        }
    }

    private fun releaseAudioEffects() {
        try {
            echoCanceler?.release()
            noiseSuppressor?.release()
            automaticGainControl?.release()
        } catch (e: Exception) {
            Log.e(TAG, "Error releasing audio effects: ${e.message}")
        } finally {
            echoCanceler = null
            noiseSuppressor = null
            automaticGainControl = null
        }
    }

    @SuppressLint("MissingPermission")
    fun start(scope: CoroutineScope): Boolean {
        if (isRecording.get()) return true

        val minBufferSize = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT)
        if (minBufferSize == AudioRecord.ERROR || minBufferSize == AudioRecord.ERROR_BAD_VALUE) {
            Log.e(TAG, "Unable to get valid min buffer size")
            return false
        }

        val bufferSize = maxOf(minBufferSize * 4, 32000)

        return try {
            val record = openInitializedAudioRecord(bufferSize)
            if (record == null || record.state != AudioRecord.STATE_INITIALIZED) {
                Log.e(TAG, "AudioRecord initialization failed after retries")
                return false
            }

            attachAudioEffects(record.audioSessionId)

            record.startRecording()
            audioRecord = record
            isRecording.set(true)

            recordingJob = scope.launch(Dispatchers.IO) {
                try {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
                } catch (_: Exception) {}
                val buffer = ByteArray(CHUNK_SIZE_BYTES)
                var currentRecord: AudioRecord? = record
                while (isActive && isRecording.get()) {
                    var consecutiveErrors = 0
                    while (isActive && isRecording.get() && currentRecord != null) {
                        try {
                            val readBytes = currentRecord.read(buffer, 0, buffer.size)
                            if (readBytes > 0) {
                                consecutiveErrors = 0
                                val freq = AudioUtils.analyzeFrequency(buffer, readBytes, SAMPLE_RATE)
                                if (!isMuted.get()) {
                                    val chunkCopy = buffer.copyOf(readBytes)
                                    onAudioChunk(chunkCopy, freq.amplitude, freq)
                                } else {
                                    onAudioChunk(ByteArray(0), 0f, AudioFrequencyData())
                                }
                            } else if (readBytes < 0) {
                                consecutiveErrors++
                                Log.w(TAG, "AudioRecord read error code: $readBytes (error count: $consecutiveErrors)")
                                delay(40)
                                if (consecutiveErrors > 10 && isRecording.get()) {
                                    Log.e(TAG, "Consecutive AudioRecord read errors exceeded limit. Attempting auto-recovery...")
                                    break
                                }
                            }
                        } catch (e: Exception) {
                            Log.e(TAG, "Exception during AudioRecord read loop: ${e.message}", e)
                            delay(50)
                        }
                    }

                    // Auto-recovery if broken but still meant to be recording:
                    if (isActive && isRecording.get()) {
                        delay(350)
                        releaseAudioEffects()
                        try {
                            currentRecord?.release()
                        } catch (_: Exception) {}
                        try {
                            val newRecord = openInitializedAudioRecord(bufferSize)
                            if (newRecord != null && newRecord.state == AudioRecord.STATE_INITIALIZED) {
                                attachAudioEffects(newRecord.audioSessionId)
                                newRecord.startRecording()
                                currentRecord = newRecord
                                audioRecord = newRecord
                                Log.i(TAG, "AudioRecord successfully auto-recovered with AEC/NS/AGC!")
                            } else {
                                newRecord?.release()
                                delay(900)
                            }
                        } catch (reInitEx: Exception) {
                            Log.e(TAG, "AudioRecord auto-recovery failed: ${reInitEx.message}")
                            delay(900)
                        }
                    }
                }
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "Error starting AudioRecord: ${e.message}", e)
            false
        }
    }

    fun stop() {
        isRecording.set(false)
        recordingJob?.cancel()
        recordingJob = null

        val recordToRelease = audioRecord
        audioRecord = null
        try {
            recordToRelease?.let {
                if (it.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    it.stop()
                }
                if (it.state == AudioRecord.STATE_INITIALIZED) {
                    it.release()
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping AudioRecord: ${e.message}")
        }

        releaseAudioEffects()
    }

    fun setMuted(muted: Boolean) {
        isMuted.set(muted)
    }
}
