package com.jarvis.assistant.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin

/**
 * Procedural, studio-clean earcon synthesizer for JARVIS.
 * Synthesizes warm FRIDAY-inspired 16-bit PCM harmonic chimes with smooth cosine attacks
 * and exponential crystal tails over a serialized single-thread executor so state cues
 * never overlap, clip, or distort.
 */
object JarvisSoundEffects {
    private const val TAG = "JarvisSoundEffects"
    private const val SAMPLE_RATE = 44100

    private val playbackExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "JarvisEarconAudio").apply { isDaemon = true }
    }
    private val activePlaybackGen = AtomicInteger(0)

    private val wakeSoundPcm: ByteArray by lazy { generateWakeSound() }
    private val standbySoundPcm: ByteArray by lazy { generateStandbySound() }
    private val keySwitchSoundPcm: ByteArray by lazy { generateKeySwitchSound() }
    private val processStartSoundPcm: ByteArray by lazy { generateProcessStartSound() }
    private val processingPulseSoundPcm: ByteArray by lazy { generateProcessingPulseSound() }
    private val modelReadySoundPcm: ByteArray by lazy { generateModelReadySound() }
    private val softErrorSoundPcm: ByteArray by lazy { generateSoftErrorSound() }
    private val pauseSoundPcm: ByteArray by lazy { generatePauseSound() }

    /**
     * Plays the synthesized earcon corresponding to a semantic UI/agent state transition.
     */
    fun playCue(cue: SemanticSoundCue) {
        when (cue) {
            SemanticSoundCue.NONE -> return
            SemanticSoundCue.PROCESS_START -> playProcessStartSound()
            SemanticSoundCue.PROCESSING_PULSE -> playProcessingPulseSound()
            SemanticSoundCue.MODEL_READY -> playModelReadySound()
            SemanticSoundCue.SOFT_ERROR -> playSoftErrorSound()
            SemanticSoundCue.STANDBY_PAUSE -> playPauseSound()
            SemanticSoundCue.WAKE -> playWakeSound()
        }
    }

    /**
     * Futuristic ascending dual-tone chime when JARVIS wakes up or comes out of background.
     */
    fun playWakeSound() {
        playPcm(wakeSoundPcm)
    }

    /**
     * Sleek descending harmonic earcon when JARVIS enters standby / goes to background.
     */
    fun playStandbySound() {
        playPcm(standbySoundPcm)
    }

    /**
     * Crisp 3-note orbital rotation chime played when JARVIS rotates or recovers a Gemini API key.
     */
    fun playKeySwitchSound() {
        playPcm(keySwitchSoundPcm)
    }

    /**
     * Warm futuristic hologram wake shimmer (modeled on FRIDAY process-start cue):
     * soft A4 swell gliding cleanly into an airy E5 crystalline harmonic.
     */
    fun playProcessStartSound() {
        playPcm(processStartSoundPcm)
    }

    /**
     * Delicate, low-volume ambient compute pulse for long-running background thinking.
     */
    fun playProcessingPulseSound() {
        playPcm(processingPulseSoundPcm)
    }

    /**
     * Serene 3-note crystalline hologram lock-in chime (D5 -> A5 -> D6) when a model/task completes.
     */
    fun playModelReadySound() {
        playPcm(modelReadySoundPcm)
    }

    /**
     * Muted warm amber tone for recoverable warnings or errors (never a harsh buzzer).
     */
    fun playSoftErrorSound() {
        playPcm(softErrorSoundPcm)
    }

    /**
     * Gentle matte acoustic settle chime when pausing or entering wait state.
     */
    fun playPauseSound() {
        playPcm(pauseSoundPcm)
    }

    private fun playPcm(pcmData: ByteArray) {
        val gen = activePlaybackGen.incrementAndGet()
        playbackExecutor.execute {
            if (activePlaybackGen.get() != gen) return@execute
            var track: AudioTrack? = null
            try {
                val attributes = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()

                val format = AudioFormat.Builder()
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build()

                track = AudioTrack.Builder()
                    .setAudioAttributes(attributes)
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(pcmData.size)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build()

                track.write(pcmData, 0, pcmData.size)
                track.play()

                val totalMs = (pcmData.size / 2 * 1000L) / SAMPLE_RATE + 40L
                val deadline = System.currentTimeMillis() + totalMs
                while (System.currentTimeMillis() < deadline && activePlaybackGen.get() == gen) {
                    Thread.sleep(20L)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Error playing sound effect: ${e.message}")
            } finally {
                try {
                    track?.stop()
                    track?.release()
                } catch (_: Exception) {}
            }
        }
    }

    /**
     * Synthesizes a multi-note smooth chime onto a 16-bit mono PCM buffer using overlapping
     * sinusoidal voices + soft 2nd/3rd harmonics with raised-cosine attack and exponential decay.
     */
    private data class ChimeNote(
        val startMs: Int,
        val durationMs: Int,
        val freqHz: Double,
        val gain: Double,
        val secondHarmonic: Double = 0.24,
        val thirdHarmonic: Double = 0.08,
        val decayRate: Double = 4.6
    )

    private fun synthesizeChimeNotes(totalDurationMs: Int, masterPeak: Double, notes: List<ChimeNote>): ByteArray {
        val totalSamples = (SAMPLE_RATE * totalDurationMs) / 1000
        val mix = DoubleArray(totalSamples)

        for (note in notes) {
            val startIdx = ((SAMPLE_RATE.toLong() * note.startMs) / 1000L).toInt().coerceIn(0, totalSamples)
            val lenSamples = ((SAMPLE_RATE.toLong() * note.durationMs) / 1000L).toInt().coerceAtLeast(1)
            val endIdx = (startIdx + lenSamples).coerceAtMost(totalSamples)
            val attackSamples = (lenSamples * 0.14).coerceIn(180.0, 900.0)

            for (i in startIdx until endIdx) {
                val local = i - startIdx
                val progress = local.toDouble() / lenSamples.toDouble()
                val t = local.toDouble() / SAMPLE_RATE.toDouble()
                val attackEnv = if (local < attackSamples) {
                    0.5 * (1.0 - cos(PI * local / attackSamples))
                } else {
                    1.0
                }
                val releaseEnv = exp(-progress * note.decayRate) * (1.0 - progress).coerceIn(0.0, 1.0)
                val env = attackEnv * releaseEnv

                val fundamental = sin(2.0 * PI * note.freqHz * t)
                val overtone2 = note.secondHarmonic * sin(2.0 * PI * note.freqHz * 2.0 * t)
                val overtone3 = note.thirdHarmonic * sin(2.0 * PI * note.freqHz * 3.0 * t)
                mix[i] += (fundamental + overtone2 + overtone3) * env * note.gain
            }
        }

        val buffer = ByteArray(totalSamples * 2)
        var idx = 0
        for (i in 0 until totalSamples) {
            val sampleVal = (mix[i] * masterPeak * 32767.0).toInt().coerceIn(-32767, 32767).toShort()
            buffer[idx++] = (sampleVal.toInt() and 0xFF).toByte()
            buffer[idx++] = ((sampleVal.toInt() shr 8) and 0xFF).toByte()
        }
        return buffer
    }

    private fun generateProcessStartSound(): ByteArray = synthesizeChimeNotes(
        totalDurationMs = 260,
        masterPeak = 0.26,
        notes = listOf(
            ChimeNote(startMs = 0, durationMs = 150, freqHz = 440.0, gain = 0.72, secondHarmonic = 0.20, thirdHarmonic = 0.05, decayRate = 4.2),
            ChimeNote(startMs = 65, durationMs = 195, freqHz = 659.25, gain = 0.90, secondHarmonic = 0.26, thirdHarmonic = 0.08, decayRate = 4.6)
        )
    )

    private fun generateProcessingPulseSound(): ByteArray = synthesizeChimeNotes(
        totalDurationMs = 210,
        masterPeak = 0.20,
        notes = listOf(
            ChimeNote(startMs = 0, durationMs = 200, freqHz = 523.25, gain = 0.85, secondHarmonic = 0.22, thirdHarmonic = 0.04, decayRate = 5.0),
            ChimeNote(startMs = 20, durationMs = 180, freqHz = 783.99, gain = 0.42, secondHarmonic = 0.14, thirdHarmonic = 0.02, decayRate = 5.4)
        )
    )

    private fun generateModelReadySound(): ByteArray = synthesizeChimeNotes(
        totalDurationMs = 380,
        masterPeak = 0.28,
        notes = listOf(
            ChimeNote(startMs = 0, durationMs = 170, freqHz = 587.33, gain = 0.65, secondHarmonic = 0.22, thirdHarmonic = 0.06, decayRate = 4.0),
            ChimeNote(startMs = 75, durationMs = 210, freqHz = 880.0, gain = 0.82, secondHarmonic = 0.25, thirdHarmonic = 0.08, decayRate = 4.2),
            ChimeNote(startMs = 145, durationMs = 235, freqHz = 1174.66, gain = 0.76, secondHarmonic = 0.18, thirdHarmonic = 0.04, decayRate = 4.8)
        )
    )

    private fun generateSoftErrorSound(): ByteArray = synthesizeChimeNotes(
        totalDurationMs = 240,
        masterPeak = 0.24,
        notes = listOf(
            ChimeNote(startMs = 0, durationMs = 120, freqHz = 440.0, gain = 0.80, secondHarmonic = 0.10, thirdHarmonic = 0.0, decayRate = 4.5),
            ChimeNote(startMs = 95, durationMs = 145, freqHz = 349.23, gain = 0.85, secondHarmonic = 0.08, thirdHarmonic = 0.0, decayRate = 4.8)
        )
    )

    private fun generatePauseSound(): ByteArray = synthesizeChimeNotes(
        totalDurationMs = 190,
        masterPeak = 0.20,
        notes = listOf(
            ChimeNote(startMs = 0, durationMs = 100, freqHz = 523.25, gain = 0.75, secondHarmonic = 0.14, thirdHarmonic = 0.0, decayRate = 5.0),
            ChimeNote(startMs = 60, durationMs = 130, freqHz = 392.0, gain = 0.80, secondHarmonic = 0.12, thirdHarmonic = 0.0, decayRate = 5.2)
        )
    )

    /**
     * Synthesizes a crisp, two-tone ascending futuristic chime:
     * - Note 1: 587.33 Hz (D5) with 1174.66 Hz overtone for ~90ms
     * - Silence: 20ms
     * - Note 2: 880.0 Hz (A5) with 1760.0 Hz & 2640.0 Hz overtones for ~160ms with smooth decay
     */
    private fun generateWakeSound(): ByteArray {
        val totalDurationMs = 270
        val totalSamples = (SAMPLE_RATE * totalDurationMs) / 1000
        val buffer = ByteArray(totalSamples * 2)

        val note1Samples = (SAMPLE_RATE * 90) / 1000
        val silenceSamples = (SAMPLE_RATE * 20) / 1000
        val note2Start = note1Samples + silenceSamples

        var idx = 0
        for (i in 0 until totalSamples) {
            val sampleVal: Short = when {
                i < note1Samples -> {
                    val t = i.toDouble() / SAMPLE_RATE
                    val attack = (i.toDouble() / ((SAMPLE_RATE * 8) / 1000)).coerceAtMost(1.0)
                    val decay = ((note1Samples - i).toDouble() / ((SAMPLE_RATE * 30) / 1000)).coerceIn(0.0, 1.0)
                    val env = attack * decay
                    val wave = sin(2 * PI * 587.33 * t) + 0.3 * sin(2 * PI * 1174.66 * t)
                    (wave * env * 14000.0).toInt().coerceIn(-32767, 32767).toShort()
                }
                i < note2Start -> 0.toShort()
                else -> {
                    val sampleInNote = i - note2Start
                    val note2Total = totalSamples - note2Start
                    val t = sampleInNote.toDouble() / SAMPLE_RATE
                    val attack = (sampleInNote.toDouble() / ((SAMPLE_RATE * 6) / 1000)).coerceAtMost(1.0)
                    val decay = ((note2Total - sampleInNote).toDouble() / (note2Total * 0.75)).coerceIn(0.0, 1.0)
                    val env = attack * decay * decay
                    val wave = sin(2 * PI * 880.0 * t) + 0.35 * sin(2 * PI * 1760.0 * t) + 0.15 * sin(2 * PI * 2640.0 * t)
                    (wave * env * 16500.0).toInt().coerceIn(-32767, 32767).toShort()
                }
            }

            buffer[idx++] = (sampleVal.toInt() and 0xFF).toByte()
            buffer[idx++] = ((sampleVal.toInt() shr 8) and 0xFF).toByte()
        }

        return buffer
    }

    /**
     * Synthesizes a smooth, two-tone descending futuristic standby earcon.
     */
    private fun generateStandbySound(): ByteArray {
        val totalDurationMs = 250
        val totalSamples = (SAMPLE_RATE * totalDurationMs) / 1000
        val buffer = ByteArray(totalSamples * 2)

        val note1Samples = (SAMPLE_RATE * 80) / 1000
        val silenceSamples = (SAMPLE_RATE * 20) / 1000
        val note2Start = note1Samples + silenceSamples

        var idx = 0
        for (i in 0 until totalSamples) {
            val sampleVal: Short = when {
                i < note1Samples -> {
                    val t = i.toDouble() / SAMPLE_RATE
                    val attack = (i.toDouble() / ((SAMPLE_RATE * 6) / 1000)).coerceAtMost(1.0)
                    val decay = ((note1Samples - i).toDouble() / ((SAMPLE_RATE * 35) / 1000)).coerceIn(0.0, 1.0)
                    val env = attack * decay
                    val wave = sin(2 * PI * 880.0 * t) + 0.25 * sin(2 * PI * 1760.0 * t)
                    (wave * env * 13000.0).toInt().coerceIn(-32767, 32767).toShort()
                }
                i < note2Start -> 0.toShort()
                else -> {
                    val sampleInNote = i - note2Start
                    val note2Total = totalSamples - note2Start
                    val t = sampleInNote.toDouble() / SAMPLE_RATE
                    val attack = (sampleInNote.toDouble() / ((SAMPLE_RATE * 6) / 1000)).coerceAtMost(1.0)
                    val decay = ((note2Total - sampleInNote).toDouble() / (note2Total * 0.7)).coerceIn(0.0, 1.0)
                    val env = attack * decay * decay
                    val wave = sin(2 * PI * 587.33 * t) + 0.2 * sin(2 * PI * 1174.66 * t)
                    (wave * env * 13500.0).toInt().coerceIn(-32767, 32767).toShort()
                }
            }

            buffer[idx++] = (sampleVal.toInt() and 0xFF).toByte()
            buffer[idx++] = ((sampleVal.toInt() shr 8) and 0xFF).toByte()
        }

        return buffer
    }

    /**
     * Crisp 3-note orbital chime (F#5 -> A5 -> C#6) for API key rotation / recovery alerts.
     */
    private fun generateKeySwitchSound(): ByteArray {
        val totalDurationMs = 310
        val totalSamples = (SAMPLE_RATE * totalDurationMs) / 1000
        val buffer = ByteArray(totalSamples * 2)
        val freqs = doubleArrayOf(739.99, 880.0, 1108.73)
        val segSamples = totalSamples / 3

        var idx = 0
        for (i in 0 until totalSamples) {
            val seg = (i / segSamples).coerceIn(0, 2)
            val localIdx = i - seg * segSamples
            val freq = freqs[seg]
            val t = localIdx.toDouble() / SAMPLE_RATE
            val attack = (localIdx.toDouble() / ((SAMPLE_RATE * 5) / 1000)).coerceAtMost(1.0)
            val decay = ((segSamples - localIdx).toDouble() / (segSamples * 0.85)).coerceIn(0.0, 1.0)
            val env = attack * decay
            val wave = sin(2 * PI * freq * t) + 0.3 * sin(2 * PI * freq * 2.0 * t)
            val sampleVal = (wave * env * 14500.0).toInt().coerceIn(-32767, 32767).toShort()
            buffer[idx++] = (sampleVal.toInt() and 0xFF).toByte()
            buffer[idx++] = ((sampleVal.toInt() shr 8) and 0xFF).toByte()
        }
        return buffer
    }
}
