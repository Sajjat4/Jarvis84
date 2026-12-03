package com.jarvis.assistant.audio

import kotlin.math.sqrt

data class AudioFrequencyData(
    val amplitude: Float = 0f,
    val pitchHz: Float = 0f,
    val bass: Float = 0f,
    val mid: Float = 0f,
    val high: Float = 0f,
    val peakSampleNorm: Float = 0f,
    val crestFactor: Float = 0f,
    val zcr: Float = 0f,
    val spectralSpeechRatio: Float = 0f
)

object AudioUtils {

    /**
     * Calculates normalized RMS (0.0 to 1.0) from 16-bit Mono PCM bytes.
     */
    fun calculateRmsNormalized(bytes: ByteArray, length: Int): Float {
        if (length <= 0) return 0f
        var sumSquares = 0.0
        val sampleCount = length / 2
        if (sampleCount == 0) return 0f

        var i = 0
        while (i < length - 1) {
            val low = bytes[i].toInt() and 0xFF
            val high = bytes[i + 1].toInt()
            val sample = (high shl 8) or low
            sumSquares += (sample * sample).toDouble()
            i += 2
        }

        val rms = sqrt(sumSquares / sampleCount)
        val normalized = (rms / 3500.0).toFloat()
        return normalized.coerceIn(0f, 1f)
    }

    /**
     * Stateful 1st-order high-pass filter (~80Hz cutoff at 16kHz) to strip DC offset and
     * handling/HVAC sub-bass rumble so quiet consonant energy is preserved before preamplification.
     */
    class HighPassFilterState {
        var prevInput: Float = 0f
        var prevOutput: Float = 0f
    }

    fun applyHighPassFilter(
        input: ByteArray,
        length: Int,
        state: HighPassFilterState,
        output: ByteArray = ByteArray(length),
        alpha: Float = 0.968f
    ): ByteArray {
        val validLen = minOf(length, input.size, output.size)
        if (validLen <= 1) return output
        var prevX = state.prevInput
        var prevY = state.prevOutput
        var i = 0
        while (i < validLen - 1) {
            val low = input[i].toInt() and 0xFF
            val high = input[i + 1].toInt()
            val x = ((high shl 8) or low).toShort().toFloat()
            val y = alpha * (prevY + x - prevX)
            prevX = x
            prevY = y
            val clamped = y.toInt().coerceIn(-32767, 32767)
            output[i] = (clamped and 0xFF).toByte()
            output[i + 1] = ((clamped shr 8) and 0xFF).toByte()
            i += 2
        }
        state.prevInput = prevX
        state.prevOutput = prevY
        return output
    }

    /**
     * Computes a bounded digital preamp multiplier (1.0f..6.5f) with default Normal ceiling
     * so soft / low-voice speech reaches Vosk clearly without boosting pure noise into clipping.
     */
    fun computeAdaptivePreampGain(rawRms: Float, noiseFloor: Float): Float {
        return computeAdaptivePreampGain(
            rawRms = rawRms,
            noiseFloor = noiseFloor,
            targetRms = 0.14f,
            maxGain = 6.5f
        )
    }

    /**
     * Sensitivity-aware digital preamp multiplier allowing Higher boost for quiet/distant pickup
     * or conservative boost in noisy rooms.
     */
    fun computeAdaptivePreampGain(
        rawRms: Float,
        noiseFloor: Float,
        targetRms: Float,
        maxGain: Float
    ): Float {
        if (rawRms <= 0.00018f) return 1.0f
        if (rawRms >= targetRms) return 1.0f
        val snrBoostScale = if (rawRms > noiseFloor * 1.15f) 1.0f else 0.65f
        val rawGain = (targetRms / rawRms) * snrBoostScale
        return rawGain.coerceIn(1.0f, maxGain.coerceAtLeast(1.0f))
    }

    /**
     * Applies smooth linear gain with soft-limiting saturation to 16-bit mono PCM audio.
     */
    fun boostLowVoicePcm(
        input: ByteArray,
        length: Int,
        gain: Float,
        output: ByteArray = ByteArray(length)
    ): ByteArray {
        val validLen = minOf(length, input.size, output.size)
        if (validLen <= 1) return output
        if (gain <= 1.02f) {
            System.arraycopy(input, 0, output, 0, validLen)
            return output
        }
        var i = 0
        while (i < validLen - 1) {
            val low = input[i].toInt() and 0xFF
            val high = input[i + 1].toInt()
            val sample = ((high shl 8) or low).toShort().toFloat()
            var scaled = sample * gain
            // Soft knee limiting above ~85% headroom to prevent harsh digital clipping harmonics
            if (scaled > 28000f) {
                scaled = 28000f + (scaled - 28000f) * 0.25f
            } else if (scaled < -28000f) {
                scaled = -28000f + (scaled + 28000f) * 0.25f
            }
            val clamped = scaled.toInt().coerceIn(-32767, 32767)
            output[i] = (clamped and 0xFF).toByte()
            output[i + 1] = ((clamped shr 8) and 0xFF).toByte()
            i += 2
        }
        return output
    }

    /**
     * Performs lightweight real-time frequency analysis on 16-bit Mono PCM audio.
     * Returns amplitude, estimated pitch (Hz), Bass/Mid/High band energies, and
     * transient metrics (crestFactor, zcr, spectralSpeechRatio).
     */
    fun analyzeFrequency(bytes: ByteArray, length: Int, sampleRate: Int = 16000): AudioFrequencyData {
        if (length <= 0) return AudioFrequencyData()
        val sampleCount = length / 2
        if (sampleCount < 4) return AudioFrequencyData()

        var sumSquares = 0.0
        var maxAbsSample = 0
        var zeroCrossings = 0
        var lastSample = 0
        var diffSumSquares = 0.0
        var lowPassSumSquares = 0.0
        var lowPassFilterState = 0.0

        // Simple single-pole low pass filter coefficient for ~500Hz cutoff at 16kHz
        val alpha = 0.17

        var i = 0
        var idx = 0
        while (i < length - 1) {
            val low = bytes[i].toInt() and 0xFF
            val high = bytes[i + 1].toInt()
            val sample = (high shl 8) or low
            val absSample = kotlin.math.abs(sample)
            if (absSample > maxAbsSample) {
                maxAbsSample = absSample
            }
            sumSquares += (sample * sample).toDouble()

            if (idx > 0) {
                if ((sample >= 0 && lastSample < 0) || (sample < 0 && lastSample >= 0)) {
                    zeroCrossings++
                }
                val diff = sample - lastSample
                diffSumSquares += (diff * diff).toDouble()
            }

            lowPassFilterState += alpha * (sample - lowPassFilterState)
            lowPassSumSquares += (lowPassFilterState * lowPassFilterState)

            lastSample = sample
            idx++
            i += 2
        }

        val rms = sqrt(sumSquares / sampleCount)
        val amp = (rms / 3500.0).toFloat().coerceIn(0f, 1f)
        val peakNorm = (maxAbsSample / 32767f).coerceIn(0f, 1f)
        val crestFactor = if (rms > 1.0) (maxAbsSample / rms).toFloat() else 0f
        val zcr = zeroCrossings.toFloat() / (sampleCount - 1).coerceAtLeast(1)
        if (amp < 0.015f) {
            return AudioFrequencyData(
                amplitude = amp,
                peakSampleNorm = peakNorm,
                crestFactor = crestFactor,
                zcr = zcr,
                spectralSpeechRatio = 0f
            )
        }

        // Estimate dominant vocal pitch via Zero Crossing Rate
        val pitchHz = (zcr * (sampleRate / 2.0f)).coerceIn(80f, 3500f)

        // Bass energy (from low-pass filtered audio)
        val bassRms = sqrt(lowPassSumSquares / sampleCount)
        val bass = ((bassRms / 2500.0).toFloat() * 1.2f).coerceIn(0f, 1f)

        // High frequency energy (from high-pass difference signal)
        val highRms = sqrt(diffSumSquares / (sampleCount - 1).coerceAtLeast(1))
        val high = ((highRms / 3000.0).toFloat() * 1.1f).coerceIn(0f, 1f)

        // Mid energy represents body of voice
        val mid = ((amp * 1.3f) - (bass * 0.4f) - (high * 0.3f)).coerceIn(0f, 1f)
        val speechRatio = (mid / (mid + bass + high + 0.001f)).coerceIn(0f, 1f)

        return AudioFrequencyData(
            amplitude = amp,
            pitchHz = pitchHz,
            bass = bass,
            mid = mid,
            high = high,
            peakSampleNorm = peakNorm,
            crestFactor = crestFactor,
            zcr = zcr,
            spectralSpeechRatio = speechRatio
        )
    }

    /**
     * Shapes raw mic spectral data with adaptive noise-floor gating and Stevens perceptual compression
     * so everyday speaking volume produces crisp 0.28–0.92 wave and shape-shifting response across
     * the 3D Living Orb and background overlays while background stillness settles cleanly to 0f.
     */
    fun shapeForOrb(raw: AudioFrequencyData, noiseFloor: Float): AudioFrequencyData {
        val gate = (noiseFloor * 1.15f).coerceIn(0.012f, 0.08f)
        val cleanFloor = gate * 0.85f
        if (raw.amplitude <= cleanFloor) {
            return raw.copy(
                amplitude = 0f,
                bass = 0f,
                mid = 0f,
                high = 0f
            )
        }
        val denom = (1f - cleanFloor).coerceAtLeast(0.1f)
        val normalized = ((raw.amplitude - cleanFloor) / denom).coerceIn(0f, 1f)
        val shapedAmp = (Math.pow(normalized.toDouble(), 0.56).toFloat() * 1.18f).coerceIn(0f, 1f)

        val bassInput = if (raw.bass > 0f) raw.bass else raw.amplitude * 0.8f
        val midInput = if (raw.mid > 0f) raw.mid else raw.amplitude * 0.9f
        val highInput = if (raw.high > 0f) raw.high else raw.amplitude * 0.65f

        val shapedBass = (Math.pow(bassInput.coerceIn(0f, 1f).toDouble(), 0.58).toFloat() * 1.15f)
            .coerceIn(0f, 1f)
        val shapedMid = (Math.pow(midInput.coerceIn(0f, 1f).toDouble(), 0.56).toFloat() * 1.18f)
            .coerceIn(0f, 1f)
        val shapedHigh = (Math.pow(highInput.coerceIn(0f, 1f).toDouble(), 0.60).toFloat() * 1.12f)
            .coerceIn(0f, 1f)

        return raw.copy(
            amplitude = shapedAmp,
            bass = maxOf(shapedBass, shapedAmp * 0.55f).coerceIn(0f, 1f),
            mid = maxOf(shapedMid, shapedAmp * 0.65f).coerceIn(0f, 1f),
            high = maxOf(shapedHigh, shapedAmp * 0.40f).coerceIn(0f, 1f)
        )
    }
}

