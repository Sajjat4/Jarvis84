package com.jarvis.assistant.automation.video.motion

import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.tanh

/**
 * Pure PCM DSP Sound Design Engine (44.1kHz 16-bit WAV).
 * Synthesizes 12 SFX kinds, 9 distinct musical genres synchronized to BPM,
 * ambient studio textures, multi-track mixing with side-chain voiceover ducking,
 * 3-band EQ presets, fade envelopes, and peak-safe normalization.
 */
object SoundDesignEngine {

    const val SAMPLE_RATE = 44100

    data class MixResult(
        val success: Boolean,
        val outputFile: File,
        val durationMs: Long,
        val activeClipCount: Int,
        val peakAmplitude: Float
    )

    fun synthesizeSfxWav(kind: SfxKind, outputFile: File, durationMs: Long = 800L): Boolean {
        val samples = synthesizeSfxSamples(kind, durationMs)
        return writeWavFile(outputFile, samples, SAMPLE_RATE)
    }

    fun synthesizeGenreMusicWav(
        genre: MusicGenre,
        outputFile: File,
        durationMs: Long,
        bpm: Int = genre.defaultBpm
    ): Boolean {
        val samples = synthesizeGenreMusicSamples(genre, durationMs, bpm)
        return writeWavFile(outputFile, samples, SAMPLE_RATE)
    }

    fun synthesizeAmbientWav(outputFile: File, durationMs: Long): Boolean {
        val samples = synthesizeAmbientSamples(durationMs)
        return writeWavFile(outputFile, samples, SAMPLE_RATE)
    }

    fun synthesizeSfxSamples(kind: SfxKind, durationMs: Long = 800L): ShortArray {
        val totalSamples = ((durationMs * SAMPLE_RATE) / 1000L).toInt().coerceAtLeast(SAMPLE_RATE / 10)
        val out = FloatArray(totalSamples)
        var rng = 0x5EED1234L

        fun nextNoise(): Float {
            rng = (rng * 6364136223846793005L + 1442695040888963407L)
            return ((rng shr 33).toInt().toFloat() / Int.MAX_VALUE.toFloat()).coerceIn(-1f, 1f)
        }

        var lpState = 0f
        for (i in 0 until totalSamples) {
            val t = i.toDouble() / SAMPLE_RATE
            val norm = i.toDouble() / totalSamples
            val v: Double = when (kind) {
                SfxKind.NONE -> 0.0
                SfxKind.UI_CLICK -> {
                    val env = exp(-t * 85.0)
                    (sin(2 * PI * 1450.0 * t) * 0.65 + nextNoise() * 0.25) * env
                }
                SfxKind.MECHANICAL_CLICK -> {
                    val env1 = exp(-t * 110.0)
                    val env2 = if (t > 0.028) exp(-(t - 0.028) * 120.0) else 0.0
                    (sin(2 * PI * 920.0 * t) + nextNoise() * 0.4) * env1 * 0.6 +
                        (sin(2 * PI * 1850.0 * t) * env2 * 0.45)
                }
                SfxKind.DIGITAL_BEEP -> {
                    val env = if (norm < 0.08) norm / 0.08 else exp(-(norm - 0.08) * 6.5)
                    val freq = if (norm < 0.45) 1180.0 else 1560.0
                    sin(2 * PI * freq * t) * 0.55 * env
                }
                SfxKind.NOTIFICATION_CHIME -> {
                    val env1 = exp(-t * 4.8)
                    val env2 = if (t > 0.11) exp(-(t - 0.11) * 5.2) else 0.0
                    sin(2 * PI * 880.0 * t) * env1 * 0.45 +
                        sin(2 * PI * 1318.5 * max(0.0, t - 0.11)) * env2 * 0.45 +
                        sin(2 * PI * 1760.0 * t) * env1 * 0.15
                }
                SfxKind.WHOOSH, SfxKind.TRANSITION_SWELL -> {
                    val env = sin(PI * norm).pow(1.4)
                    val cutoff = 0.03f + (sin(PI * norm).toFloat() * 0.25f)
                    val n = nextNoise()
                    lpState += cutoff * (n - lpState)
                    val sub = sin(2 * PI * (80.0 + 180.0 * norm) * t) * 0.28
                    (lpState * 0.85 + sub) * env
                }
                SfxKind.SWISH -> {
                    val env = exp(-abs(norm - 0.38) * 8.5)
                    val n = nextNoise()
                    lpState += 0.22f * (n - lpState)
                    (lpState * 0.7 + sin(2 * PI * (400.0 + 1600.0 * norm) * t) * 0.35) * env
                }
                SfxKind.CINEMATIC_IMPACT -> {
                    val env = exp(-t * 3.8)
                    val dropFreq = 135.0 * exp(-t * 6.5) + 38.0
                    val sub = sin(2 * PI * dropFreq * t) * 0.8
                    val punch = nextNoise() * exp(-t * 28.0) * 0.45
                    (sub + punch) * env
                }
                SfxKind.RISER_BUILD -> {
                    val env = (norm * norm) * (1.0 - max(0.0, (norm - 0.92) / 0.08))
                    val freq = 140.0 + 980.0 * (norm * norm)
                    val tone = sin(2 * PI * freq * t) * 0.5 + sin(2 * PI * freq * 1.5 * t) * 0.25
                    (tone + nextNoise() * 0.2) * env
                }
                SfxKind.ELECTRONIC_PULSE -> {
                    val mod = 0.5 + 0.5 * sin(2 * PI * 14.0 * t)
                    val env = sin(PI * norm)
                    sin(2 * PI * 330.0 * t + sin(2 * PI * 110.0 * t) * 1.8) * 0.55 * mod * env
                }
                SfxKind.SCANNING_SWEEP -> {
                    val env = sin(PI * norm)
                    val sweep = 620.0 + 540.0 * sin(2 * PI * 2.5 * t)
                    sin(2 * PI * sweep * t) * 0.42 * env
                }
                SfxKind.AMBIENT_HUM -> {
                    val env = sin(PI * norm)
                    (sin(2 * PI * 110.0 * t) * 0.4 + sin(2 * PI * 165.0 * t) * 0.25) * env * 0.55
                }
            }
            out[i] = v.toFloat()
        }

        return floatToShortArray(out, gain = 0.82f)
    }

    fun synthesizeGenreMusicSamples(
        genre: MusicGenre,
        durationMs: Long,
        bpm: Int = genre.defaultBpm
    ): ShortArray {
        val clampedBpm = bpm.coerceIn(60, 170)
        val totalSamples = ((durationMs * SAMPLE_RATE) / 1000L).toInt().coerceAtLeast(SAMPLE_RATE)
        val out = FloatArray(totalSamples)
        val beatDurationSec = 60.0 / clampedBpm

        // Genre-specific chord roots in Hz
        val chordRoots = when (genre) {
            MusicGenre.CINEMATIC -> doubleArrayOf(130.81, 103.83, 116.54, 98.00) // C3 Ab2 Bb2 G2
            MusicGenre.ELECTRONIC -> doubleArrayOf(146.83, 110.00, 130.81, 164.81) // D3 A2 C3 E3
            MusicGenre.FUTURISTIC -> doubleArrayOf(123.47, 146.83, 138.59, 110.00) // B2 D3 C#3 A2
            MusicGenre.AMBIENT -> doubleArrayOf(174.61, 130.81, 196.00, 146.83) // F3 C3 G3 D3
            MusicGenre.TECH_CORPORATE -> doubleArrayOf(130.81, 196.00, 220.00, 174.61) // C G A F
            MusicGenre.DOCUMENTARY -> doubleArrayOf(110.00, 130.81, 146.83, 123.47) // Am C Dm Bm
            MusicGenre.MINIMALIST -> doubleArrayOf(220.00, 261.63, 196.00, 293.66) // A3 C4 G3 D4
            MusicGenre.DRAMATIC -> doubleArrayOf(98.00, 103.83, 87.31, 92.50) // G2 Ab2 F2 Gb2
            MusicGenre.ENERGETIC -> doubleArrayOf(164.81, 196.00, 220.00, 246.94) // E3 G3 A3 B3
        }

        val arpeggioMultipliers = when (genre) {
            MusicGenre.ELECTRONIC, MusicGenre.ENERGETIC -> doubleArrayOf(1.0, 1.5, 2.0, 2.5, 2.0, 1.5, 3.0, 2.0)
            MusicGenre.FUTURISTIC -> doubleArrayOf(1.0, 1.414, 1.888, 2.0, 1.5, 2.828)
            MusicGenre.CINEMATIC, MusicGenre.DRAMATIC -> doubleArrayOf(1.0, 1.2, 1.5, 2.0)
            else -> doubleArrayOf(1.0, 1.25, 1.5, 2.0, 1.5, 1.25)
        }

        val hasPercussion = genre != MusicGenre.AMBIENT
        val kickStrength = when (genre) {
            MusicGenre.ELECTRONIC, MusicGenre.ENERGETIC -> 0.42
            MusicGenre.TECH_CORPORATE, MusicGenre.FUTURISTIC -> 0.30
            MusicGenre.CINEMATIC, MusicGenre.DRAMATIC -> 0.25
            else -> 0.14
        }

        val fadeSamples = (SAMPLE_RATE * 0.35).toInt()

        for (i in 0 until totalSamples) {
            val t = i.toDouble() / SAMPLE_RATE
            val beatPos = t / beatDurationSec
            val beatIdx = beatPos.toInt()
            val beatFrac = beatPos - beatIdx
            val barIdx = (beatIdx / 4) % chordRoots.size
            val root = chordRoots[barIdx]

            // Warm pad (root + fifth + soft octave)
            val pad = sin(2 * PI * root * t) * 0.26 +
                sin(2 * PI * (root * 1.498) * t) * 0.18 +
                sin(2 * PI * (root * 2.0) * t) * 0.11

            // Tempo-synced arpeggio / pluck
            val eighthPos = (beatPos * 2.0)
            val eighthIdx = eighthPos.toInt()
            val eighthFrac = eighthPos - eighthIdx
            val arpMult = arpeggioMultipliers[eighthIdx % arpeggioMultipliers.size]
            val pluckEnv = exp(-eighthFrac * (if (genre == MusicGenre.MINIMALIST) 5.0 else 7.5))
            val arp = sin(2 * PI * (root * 2.0 * arpMult) * t) * pluckEnv * 0.24

            // Sub bass pulse
            val bassEnv = exp(-beatFrac * 3.5)
            val bass = sin(2 * PI * (root * 0.5) * t) * (0.22 + 0.14 * bassEnv)

            // Kick on beats 0, 2 (or every beat for electronic/energetic)
            var kick = 0.0
            if (hasPercussion) {
                val kickOnBeat = when (genre) {
                    MusicGenre.ELECTRONIC, MusicGenre.ENERGETIC, MusicGenre.TECH_CORPORATE -> true
                    else -> beatIdx % 2 == 0
                }
                if (kickOnBeat && beatFrac < 0.22) {
                    val kt = beatFrac * beatDurationSec
                    val kFreq = 125.0 * exp(-kt * 26.0) + 46.0
                    kick = sin(2 * PI * kFreq * kt) * exp(-kt * 16.0) * kickStrength
                }
            }

            var env = 1.0
            if (i < fadeSamples) env = i.toDouble() / fadeSamples
            else if (i > totalSamples - fadeSamples) env = (totalSamples - i).toDouble() / fadeSamples

            out[i] = ((pad + arp + bass + kick) * env).toFloat()
        }

        return floatToShortArray(out, gain = 0.72f)
    }

    fun synthesizeAmbientSamples(durationMs: Long): ShortArray {
        val totalSamples = ((durationMs * SAMPLE_RATE) / 1000L).toInt().coerceAtLeast(SAMPLE_RATE)
        val out = FloatArray(totalSamples)
        for (i in 0 until totalSamples) {
            val t = i.toDouble() / SAMPLE_RATE
            val lfo = 0.6 + 0.4 * sin(2 * PI * 0.18 * t)
            val warm = sin(2 * PI * 110.0 * t) * 0.28 +
                sin(2 * PI * 164.81 * t) * 0.18 +
                sin(2 * PI * 220.0 * t) * 0.10
            out[i] = (warm * lfo).toFloat()
        }
        return floatToShortArray(out, gain = 0.35f)
    }

    /**
     * Multi-track audio mixer supporting 5 track roles, mute/solo, loop, trim,
     * fade in/out, side-chain ducking under active VOICEOVER clips, EQ shaping,
     * and soft-knee normalization.
     */
    fun mixTracksToMasterWav(
        clips: List<AudioTrackClip>,
        outputFile: File,
        totalDurationMs: Long
    ): MixResult {
        val safeDurationMs = totalDurationMs.coerceAtLeast(1000L)
        val totalSamples = ((safeDurationMs * SAMPLE_RATE) / 1000L).toInt().coerceAtLeast(SAMPLE_RATE)
        val mixFloat = FloatArray(totalSamples)

        val anySolo = clips.any { it.solo && !it.muted }
        val activeClips = clips.filter { clip ->
            !clip.muted && (!anySolo || clip.solo) && !clip.filePath.isNullOrBlank()
        }

        // Build Voiceover activity envelope (1.0f where VO is playing, else 0.0f, smoothed for natural ducking)
        val voiceActivity = FloatArray(totalSamples)
        for (vo in activeClips.filter { it.trackRole == AudioTrackRole.VOICEOVER }) {
            val startIdx = ((vo.startMs * SAMPLE_RATE) / 1000L).toInt().coerceIn(0, totalSamples)
            val endIdx = (((vo.startMs + vo.durationMs) * SAMPLE_RATE) / 1000L).toInt().coerceIn(startIdx, totalSamples)
            for (idx in startIdx until endIdx) {
                voiceActivity[idx] = 1f
            }
        }
        // Smooth voiceover envelope (approx 100ms attack/release)
        val duckGainEnvelope = FloatArray(totalSamples) { 1f }
        var smoothedVo = 0f
        val coeff = 0.0005f // ~45ms time constant @ 44.1kHz
        for (i in 0 until totalSamples) {
            smoothedVo += coeff * (voiceActivity[i] - smoothedVo)
            duckGainEnvelope[i] = 1.0f - (smoothedVo * 0.72f) // Ducks down to 28% when VO speaks
        }

        var mixedCount = 0
        for (clip in activeClips) {
            val file = File(clip.filePath ?: continue)
            val rawSamples = readWavSamples(file) ?: continue
            if (rawSamples.isEmpty()) continue

            val startSampleIdx = ((clip.startMs * SAMPLE_RATE) / 1000L).toInt()
            val clipDurationSamples = ((clip.durationMs * SAMPLE_RATE) / 1000L).toInt().coerceAtLeast(1)
            val trimSamples = ((clip.trimStartMs * SAMPLE_RATE) / 1000L).toInt().coerceIn(0, rawSamples.size - 1)
            val fadeInSamples = ((clip.fadeInMs * SAMPLE_RATE) / 1000L).toInt().coerceAtLeast(1)
            val fadeOutSamples = ((clip.fadeOutMs * SAMPLE_RATE) / 1000L).toInt().coerceAtLeast(1)

            var prevSample = 0f
            var lowState = 0f

            for (offset in 0 until clipDurationSamples) {
                val destIdx = startSampleIdx + offset
                if (destIdx !in 0 until totalSamples) continue

                val srcIdxRaw = trimSamples + offset
                val srcIdx = if (clip.loop) {
                    srcIdxRaw % rawSamples.size
                } else {
                    if (srcIdxRaw >= rawSamples.size) break
                    srcIdxRaw
                }

                var sampleVal = rawSamples[srcIdx] / 32768f

                // Simple deterministic EQ shaping per clip
                sampleVal = applyEqSample(sampleVal, clip.eqPreset, prevSample, lowState).also {
                    lowState += 0.04f * (sampleVal - lowState)
                    prevSample = sampleVal
                }

                // Clip Fade In / Fade Out envelope
                var env = 1f
                if (offset < fadeInSamples) {
                    env *= offset.toFloat() / fadeInSamples
                }
                val distFromEnd = clipDurationSamples - 1 - offset
                if (distFromEnd < fadeOutSamples) {
                    env *= max(0, distFromEnd).toFloat() / fadeOutSamples
                }

                // Side-chain ducking under VOICEOVER
                val duckFactor = if (clip.duckUnderVoiceover && clip.trackRole != AudioTrackRole.VOICEOVER) {
                    duckGainEnvelope[destIdx]
                } else {
                    1f
                }

                mixFloat[destIdx] += sampleVal * clip.volume * env * duckFactor
            }
            mixedCount++
        }

        // Normalize & soft-limit
        var maxPeak = 0f
        for (v in mixFloat) {
            val av = abs(v)
            if (av > maxPeak) maxPeak = av
        }
        val normScale = if (maxPeak > 0.90f) 0.90f / maxPeak else 1.0f

        val finalShorts = ShortArray(totalSamples)
        var finalPeak = 0f
        for (i in 0 until totalSamples) {
            val limited = tanh((mixFloat[i] * normScale).toDouble()).toFloat()
            val av = abs(limited)
            if (av > finalPeak) finalPeak = av
            finalShorts[i] = (limited * 32767f).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }

        val ok = writeWavFile(outputFile, finalShorts, SAMPLE_RATE)
        return MixResult(
            success = ok,
            outputFile = outputFile,
            durationMs = safeDurationMs,
            activeClipCount = mixedCount,
            peakAmplitude = finalPeak
        )
    }

    private fun applyEqSample(sample: Float, preset: EqPreset, prevSample: Float, lowState: Float): Float {
        return when (preset) {
            EqPreset.FLAT -> sample
            EqPreset.VOICE_CLARITY -> {
                // Warm vocal presence + gentle soft compression to reduce harsh TTS artifacts
                val high = sample - prevSample
                val shaped = (sample * 1.04f + lowState * 0.16f + high * 0.14f)
                tanh((shaped * 1.08).toDouble()).toFloat()
            }
            EqPreset.WARM_BASS -> {
                val high = sample - prevSample
                (sample + lowState * 0.38f - high * 0.15f)
            }
            EqPreset.CRISP_AIR -> {
                val high = sample - prevSample
                (sample + high * 0.42f)
            }
        }
    }

    /**
     * Strips leading/trailing dead air from TTS or recorded WAV samples so points flow cleanly
     * without awkward multi-second pauses.
     */
    fun trimWavSilence(
        samples: ShortArray,
        threshold: Int = 260,
        keepPadSamples: Int = 3200
    ): ShortArray {
        if (samples.isEmpty()) return samples
        var firstActive = -1
        var lastActive = -1
        for (i in samples.indices) {
            if (abs(samples[i].toInt()) >= threshold) {
                if (firstActive == -1) firstActive = i
                lastActive = i
            }
        }
        if (firstActive == -1 || lastActive < firstActive) {
            return samples
        }
        val start = max(0, firstActive - keepPadSamples)
        val end = min(samples.size - 1, lastActive + keepPadSamples)
        val trimmed = samples.copyOfRange(start, end + 1)

        // Apply crisp 12ms fade-in/out to prevent boundary clicks
        val fadeCount = min(520, trimmed.size / 4)
        for (i in 0 until fadeCount) {
            val gIn = i.toFloat() / fadeCount.toFloat()
            trimmed[i] = (trimmed[i] * gIn).toInt().toShort()
            val tailIdx = trimmed.size - 1 - i
            trimmed[tailIdx] = (trimmed[tailIdx] * gIn).toInt().toShort()
        }
        return trimmed
    }

    /**
     * Trims silence in-place on a 16-bit PCM WAV file and returns exact duration in milliseconds.
     */
    fun trimWavSilenceFile(
        file: File,
        threshold: Int = 260,
        keepPadSamples: Int = 3200
    ): Long {
        val raw = readWavSamples(file) ?: return 0L
        val trimmed = trimWavSilence(raw, threshold, keepPadSamples)
        if (trimmed.size != raw.size) {
            writeWavFile(file, trimmed, SAMPLE_RATE)
        }
        return (trimmed.size * 1000L) / SAMPLE_RATE
    }

    /**
     * Concatenates spoken chunks smoothly with natural micro-pauses (~72ms).
     */
    fun concatenateWavSamples(chunks: List<ShortArray>, gapSamples: Int = 3200): ShortArray {
        val valid = chunks.filter { it.isNotEmpty() }
        if (valid.isEmpty()) return ShortArray(0)
        if (valid.size == 1) return valid[0]
        val totalLen = valid.sumOf { it.size } + gapSamples * (valid.size - 1)
        val out = ShortArray(totalLen)
        var cursor = 0
        for ((idx, chunk) in valid.withIndex()) {
            System.arraycopy(chunk, 0, out, cursor, chunk.size)
            cursor += chunk.size
            if (idx < valid.lastIndex) cursor += gapSamples
        }
        return out
    }

    /**
     * Segments an imported PCM sample buffer into contiguous (startMs, durationMs) visual scene slices
     * snapping cut boundaries to natural low-energy dips (speech pauses/phrase transitions).
     */
    fun segmentWavByEnergy(
        samples: ShortArray,
        targetSegments: Int = 6,
        minSegMs: Long = 2600L,
        maxSegMs: Long = 8000L
    ): List<Pair<Long, Long>> {
        if (samples.isEmpty()) return listOf(0L to 3500L)
        val totalMs = ((samples.size * 1000L) / SAMPLE_RATE).coerceAtLeast(1000L)
        if (totalMs <= minSegMs * 2L) {
            return listOf(0L to totalMs)
        }

        val clampedCount = targetSegments.coerceIn(
            ((totalMs + maxSegMs - 1L) / maxSegMs).toInt().coerceAtLeast(2),
            (totalMs / minSegMs).toInt().coerceAtLeast(2)
        ).coerceIn(2, 16)

        val windowSamples = (SAMPLE_RATE * 0.04).toInt().coerceAtLeast(256) // 40ms energy window
        val searchRadiusMs = 650L
        val boundariesMs = mutableListOf(0L)

        for (segIdx in 1 until clampedCount) {
            val idealMs = (totalMs * segIdx) / clampedCount
            val remainingSegments = clampedCount - segIdx
            val minAllowedMs = boundariesMs.last() + minSegMs
            val maxAllowedMs = (totalMs - remainingSegments * minSegMs).coerceAtLeast(minAllowedMs)
            val loMs = (idealMs - searchRadiusMs).coerceIn(minAllowedMs, maxAllowedMs)
            val hiMs = (idealMs + searchRadiusMs).coerceIn(loMs, maxAllowedMs)

            var bestMs = idealMs.coerceIn(loMs, hiMs)
            var lowestEnergy = Double.MAX_VALUE
            var probeMs = loMs
            while (probeMs <= hiMs) {
                val centerSample = ((probeMs * SAMPLE_RATE) / 1000L).toInt()
                    .coerceIn(0, max(0, samples.size - 1))
                val startS = max(0, centerSample - windowSamples / 2)
                val endS = min(samples.size, centerSample + windowSamples / 2)
                var sumAbs = 0.0
                for (i in startS until endS) {
                    sumAbs += abs(samples[i].toInt())
                }
                val avgEnergy = if (endS > startS) sumAbs / (endS - startS) else Double.MAX_VALUE
                if (avgEnergy < lowestEnergy) {
                    lowestEnergy = avgEnergy
                    bestMs = probeMs
                }
                probeMs += 40L
            }
            boundariesMs.add(bestMs)
        }
        boundariesMs.add(totalMs)

        val segments = ArrayList<Pair<Long, Long>>(clampedCount)
        for (i in 0 until boundariesMs.lastIndex) {
            val s = boundariesMs[i]
            val dur = (boundariesMs[i + 1] - s).coerceAtLeast(800L)
            segments.add(s to dur)
        }
        return segments
    }

    private fun floatToShortArray(samples: FloatArray, gain: Float): ShortArray {
        val out = ShortArray(samples.size)
        for (i in samples.indices) {
            val v = (samples[i] * gain).coerceIn(-1f, 1f)
            out[i] = (v * 32767f).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        return out
    }

    fun writeWavFile(file: File, samples: ShortArray, sampleRate: Int = SAMPLE_RATE): Boolean {
        return try {
            file.parentFile?.mkdirs()
            FileOutputStream(file).use { out ->
                val byteRate = sampleRate * 2
                val dataSize = samples.size * 2
                val totalSize = 36 + dataSize

                out.write("RIFF".toByteArray())
                out.write(intToLittleEndian(totalSize))
                out.write("WAVE".toByteArray())

                out.write("fmt ".toByteArray())
                out.write(intToLittleEndian(16))
                out.write(shortToLittleEndian(1))
                out.write(shortToLittleEndian(1))
                out.write(intToLittleEndian(sampleRate))
                out.write(intToLittleEndian(byteRate))
                out.write(shortToLittleEndian(2))
                out.write(shortToLittleEndian(16))

                out.write("data".toByteArray())
                out.write(intToLittleEndian(dataSize))

                val byteBuf = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
                for (s in samples) {
                    byteBuf.putShort(s)
                }
                out.write(byteBuf.array())
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Reads 16-bit PCM WAV data and converts stereo inputs to mono if needed.
     */
    fun readWavSamples(file: File): ShortArray? {
        return try {
            if (!file.exists() || file.length() < 44) return null
            val bytes = file.readBytes()
            if (String(bytes, 0, 4) != "RIFF" || String(bytes, 8, 4) != "WAVE") return null

            var channels = 1
            var offset = 12
            var dataOffset = -1
            var dataLength = 0

            while (offset + 8 <= bytes.size) {
                val chunkId = String(bytes, offset, 4)
                val chunkSize = ByteBuffer.wrap(bytes, offset + 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
                val bodyStart = offset + 8
                if (chunkId == "fmt " && chunkSize >= 16 && bodyStart + 4 <= bytes.size) {
                    channels = ByteBuffer.wrap(bytes, bodyStart + 2, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt().coerceAtLeast(1)
                } else if (chunkId == "data") {
                    dataOffset = bodyStart
                    dataLength = min(max(0, chunkSize), bytes.size - bodyStart)
                    break
                }
                val paddedSize = if (chunkSize % 2 == 1) chunkSize + 1 else chunkSize
                if (paddedSize <= 0) break
                offset = bodyStart + paddedSize
            }

            if (dataOffset < 0 || dataLength < 2) return null
            val shortCount = dataLength / 2
            val shortBuf = ByteBuffer.wrap(bytes, dataOffset, shortCount * 2).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val raw = ShortArray(shortCount)
            shortBuf.get(raw)

            if (channels == 1) return raw

            val monoCount = raw.size / channels
            val mono = ShortArray(monoCount)
            for (i in 0 until monoCount) {
                var sum = 0
                for (c in 0 until channels) {
                    sum += raw[i * channels + c]
                }
                mono[i] = (sum / channels).toShort()
            }
            mono
        } catch (_: Exception) {
            null
        }
    }

    private fun intToLittleEndian(value: Int): ByteArray = byteArrayOf(
        (value and 0xFF).toByte(),
        ((value shr 8) and 0xFF).toByte(),
        ((value shr 16) and 0xFF).toByte(),
        ((value shr 24) and 0xFF).toByte()
    )

    private fun shortToLittleEndian(value: Int): ByteArray = byteArrayOf(
        (value and 0xFF).toByte(),
        ((value shr 8) and 0xFF).toByte()
    )
}
