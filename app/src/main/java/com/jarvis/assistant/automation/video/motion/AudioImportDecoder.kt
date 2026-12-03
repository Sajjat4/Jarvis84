package com.jarvis.assistant.automation.video.motion

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Decodes user-picked audio files (.mp3, .m4a, .aac, .ogg, .wav, .flac) into standardized
 * 44.1kHz mono 16-bit PCM WAV files compatible with SoundDesignEngine & AAC export.
 */
object AudioImportDecoder {

    private const val TAG = "AudioImportDecoder"

    fun decodeUriToWav(context: Context, uri: Uri, outputWav: File): Boolean {
        val tempSrc = File(outputWav.parentFile, "src_${System.currentTimeMillis()}.tmp")
        return try {
            outputWav.parentFile?.mkdirs()
            val inputStream = context.contentResolver.openInputStream(uri) ?: return false
            inputStream.use { inp ->
                tempSrc.outputStream().use { out -> inp.copyTo(out) }
            }
            if (tempSrc.length() < 128) return false

            // Fast-path if already valid WAV (16-bit PCM)
            SoundDesignEngine.readWavSamples(tempSrc)?.let { wavSamples ->
                if (wavSamples.isNotEmpty()) {
                    val srcRate = readWavSampleRate(tempSrc) ?: SoundDesignEngine.SAMPLE_RATE
                    val resampled = resampleLinear(wavSamples, srcRate, SoundDesignEngine.SAMPLE_RATE)
                    return SoundDesignEngine.writeWavFile(outputWav, resampled, SoundDesignEngine.SAMPLE_RATE)
                }
            }

            decodeCompressedToWav(tempSrc, outputWav)
        } catch (e: Exception) {
            Log.e(TAG, "Audio decode error: ${e.message}", e)
            false
        } finally {
            runCatching { tempSrc.delete() }
        }
    }

    fun decodeAudioFileToWav(srcFile: File, outputWav: File): Boolean {
        return try {
            outputWav.parentFile?.mkdirs()
            if (!srcFile.exists() || srcFile.length() < 32L) return false
            SoundDesignEngine.readWavSamples(srcFile)?.let { wavSamples ->
                if (wavSamples.isNotEmpty()) {
                    val srcRate = readWavSampleRate(srcFile) ?: SoundDesignEngine.SAMPLE_RATE
                    val resampled = resampleLinear(wavSamples, srcRate, SoundDesignEngine.SAMPLE_RATE)
                    return SoundDesignEngine.writeWavFile(outputWav, resampled, SoundDesignEngine.SAMPLE_RATE)
                }
            }
            decodeCompressedToWav(srcFile, outputWav)
        } catch (e: Exception) {
            Log.e(TAG, "File audio decode error: ${e.message}", e)
            false
        }
    }

    fun decodeCompressedToWav(srcFile: File, outputWav: File): Boolean {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        return try {
            extractor.setDataSource(srcFile.absolutePath)
            var trackIndex = -1
            var trackFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    trackIndex = i
                    trackFormat = fmt
                    break
                }
            }
            if (trackIndex < 0 || trackFormat == null) return false

            extractor.selectTrack(trackIndex)
            val mime = trackFormat.getString(MediaFormat.KEY_MIME)!!
            var srcSampleRate = trackFormat.getIntegerOrNull(MediaFormat.KEY_SAMPLE_RATE) ?: SoundDesignEngine.SAMPLE_RATE
            var srcChannels = trackFormat.getIntegerOrNull(MediaFormat.KEY_CHANNEL_COUNT) ?: 1

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(trackFormat, null, null, 0)
            codec.start()

            val bufferInfo = MediaCodec.BufferInfo()
            val pcmBytes = ByteArrayOutputStream()
            var inputDone = false
            var outputDone = false
            val timeoutUs = 10_000L

            while (!outputDone) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(timeoutUs)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)!!
                        val sampleSize = extractor.readSampleData(inBuf, 0)
                        if (sampleSize < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, sampleSize, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(bufferInfo, timeoutUs)
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val newFmt = codec.outputFormat
                    srcSampleRate = newFmt.getIntegerOrNull(MediaFormat.KEY_SAMPLE_RATE) ?: srcSampleRate
                    srcChannels = newFmt.getIntegerOrNull(MediaFormat.KEY_CHANNEL_COUNT) ?: srcChannels
                } else if (outIdx >= 0) {
                    val outBuf = codec.getOutputBuffer(outIdx)
                    if (outBuf != null && bufferInfo.size > 0) {
                        val chunk = ByteArray(bufferInfo.size)
                        outBuf.position(bufferInfo.offset)
                        outBuf.get(chunk)
                        pcmBytes.write(chunk)
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                    if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outputDone = true
                    }
                }
            }

            val rawByteArr = pcmBytes.toByteArray()
            if (rawByteArr.size < 4) return false
            val totalShorts = rawByteArr.size / 2
            val shorts = ShortArray(totalShorts)
            ByteBuffer.wrap(rawByteArr, 0, totalShorts * 2).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(shorts)

            val mono = foldToMono(shorts, srcChannels.coerceAtLeast(1))
            val resampled = resampleLinear(mono, srcSampleRate, SoundDesignEngine.SAMPLE_RATE)
            SoundDesignEngine.writeWavFile(outputWav, resampled, SoundDesignEngine.SAMPLE_RATE)
        } catch (e: Exception) {
            Log.e(TAG, "Codec decode failed: ${e.message}", e)
            false
        } finally {
            runCatching { codec?.stop(); codec?.release() }
            runCatching { extractor.release() }
        }
    }

    private fun MediaFormat.getIntegerOrNull(key: String): Int? {
        return if (containsKey(key)) runCatching { getInteger(key) }.getOrNull() else null
    }

    private fun foldToMono(samples: ShortArray, channels: Int): ShortArray {
        if (channels <= 1) return samples
        val count = samples.size / channels
        val out = ShortArray(count)
        for (i in 0 until count) {
            var sum = 0
            for (c in 0 until channels) {
                sum += samples[i * channels + c]
            }
            out[i] = (sum / channels).toShort()
        }
        return out
    }

    internal fun resampleLinear(input: ShortArray, srcRate: Int, dstRate: Int): ShortArray {
        if (input.isEmpty() || srcRate <= 0 || srcRate == dstRate) return input
        val ratio = srcRate.toDouble() / dstRate.toDouble()
        val outLen = ((input.size.toDouble() / ratio).toInt()).coerceAtLeast(1)
        val out = ShortArray(outLen)
        for (i in 0 until outLen) {
            val pos = i * ratio
            val idx0 = pos.toInt().coerceIn(0, input.lastIndex)
            val idx1 = (idx0 + 1).coerceIn(0, input.lastIndex)
            val frac = pos - idx0
            val interp = input[idx0] * (1.0 - frac) + input[idx1] * frac
            out[i] = interp.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        return out
    }

    private fun readWavSampleRate(file: File): Int? {
        return runCatching {
            val bytes = file.readBytes()
            if (bytes.size < 32) return@runCatching null
            ByteBuffer.wrap(bytes, 24, 4).order(ByteOrder.LITTLE_ENDIAN).int
        }.getOrNull()
    }
}
