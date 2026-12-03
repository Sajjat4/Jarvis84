package com.jarvis.assistant.offline.audio

import android.content.Context
import android.util.Log
import com.jarvis.assistant.audio.AudioPlayer
import com.jarvis.assistant.offline.InstalledOfflineAsset
import com.jarvis.assistant.offline.OfflineModelRepository
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * Human-like offline neural TTS engine powered by Sherpa-ONNX VITS / Piper models.
 * Synthesizes Bangla and English clauses fast and resamples cleanly into AudioPlayer's 24kHz PCM pipeline
 * so barge-in, orb pulse amplitude, and AudioFocus behave identically to online Gemini Live voice.
 */
object OfflineNeuralTtsEngine {
    private const val TAG = "OfflineNeuralTts"
    private const val TARGET_SAMPLE_RATE = AudioPlayer.SAMPLE_RATE // 24000 Hz

    private val mutex = Mutex()

    private var bnTts: OfflineTts? = null
    private var bnAssetPath: String = ""

    private var enTts: OfflineTts? = null
    private var enAssetPath: String = ""

    fun hasVoiceForText(context: Context, text: String): Boolean {
        val lang = if (StreamingClauseChunker.containsBengaliScript(text)) "bn" else "en"
        val alt = if (lang == "bn") "en" else "bn"
        return OfflineModelRepository.getActiveTtsAsset(context, lang) != null ||
            OfflineModelRepository.getActiveTtsAsset(context, alt) != null
    }

    /**
     * Synthesizes a single natural clause (supporting mixed Bangla + English spans cleanly)
     * directly into 24kHz little-endian PCM16 bytes.
     * Returns null if no neural pack is installed so caller can fall back gracefully.
     */
    suspend fun synthesizeClauseToPcm24k(
        context: Context,
        clause: String,
        speed: Float = 1.03f
    ): ByteArray? = withContext(Dispatchers.IO) {
        val clean = StreamingClauseChunker.sanitizeForSpeech(clause)
        if (clean.isBlank()) return@withContext null

        val spans = StreamingClauseChunker.splitBilingualSpeechSpans(clean)
        if (spans.isEmpty()) return@withContext null

        val bnAsset = OfflineModelRepository.getActiveTtsAsset(context, "bn")
        val enAsset = OfflineModelRepository.getActiveTtsAsset(context, "en")
        if (bnAsset == null && enAsset == null) return@withContext null

        mutex.withLock {
            val clampedSpeed = speed.coerceIn(0.75f, 1.35f)
            val spanPcms = mutableListOf<ByteArray>()
            val fadeSamples = (TARGET_SAMPLE_RATE * 8) / 1000 // ~8ms linear edge fade
            val interSpanSilenceBytes = ((TARGET_SAMPLE_RATE * 35) / 1000) * 2 // ~35ms smooth pause

            for (span in spans) {
                val primaryIsBn = span.isBengali
                val chosenAsset = if (primaryIsBn) bnAsset ?: enAsset else enAsset ?: bnAsset
                if (chosenAsset == null) continue
                val assetIsBn = chosenAsset.languageTag.startsWith("bn", ignoreCase = true)
                val tts = getOrInitTtsLocked(chosenAsset, assetIsBn) ?: continue
                try {
                    val generated = tts.generate(text = span.text, sid = 0, speed = clampedSpeed)
                    val samples = generated.samples
                    val srcRate = generated.sampleRate
                    if (samples.isEmpty() || srcRate <= 0) continue
                    val pcm = floatsToResampledPcm16(samples, srcRate, TARGET_SAMPLE_RATE)
                    if (pcm.isNotEmpty()) {
                        applyEdgeFadePcm16(pcm, fadeSamples)
                        spanPcms.add(pcm)
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Neural TTS synthesis failed for '${span.text}': ${e.message}", e)
                }
            }

            if (spanPcms.isEmpty()) return@withLock null
            if (spanPcms.size == 1) return@withLock spanPcms.first()

            val totalBytes = spanPcms.sumOf { it.size } + (spanPcms.size - 1) * interSpanSilenceBytes
            val combined = ByteArray(totalBytes)
            var cursor = 0
            spanPcms.forEachIndexed { idx, chunk ->
                System.arraycopy(chunk, 0, combined, cursor, chunk.size)
                cursor += chunk.size
                if (idx < spanPcms.lastIndex) {
                    cursor += interSpanSilenceBytes
                }
            }
            combined
        }
    }

    private fun applyEdgeFadePcm16(pcm: ByteArray, fadeSamples: Int) {
        val totalSamples = pcm.size / 2
        if (totalSamples < 4 || fadeSamples <= 0) return
        val effectiveFade = minOf(fadeSamples, totalSamples / 4)
        for (i in 0 until effectiveFade) {
            val gain = i.toFloat() / effectiveFade.toFloat()
            val startIdx = i * 2
            val sStart = ((pcm[startIdx + 1].toInt() shl 8) or (pcm[startIdx].toInt() and 0xFF)).toShort()
            val scaledStart = (sStart * gain).roundToInt().coerceIn(-32768, 32767)
            pcm[startIdx] = (scaledStart and 0xFF).toByte()
            pcm[startIdx + 1] = ((scaledStart shr 8) and 0xFF).toByte()

            val endSampleIdx = totalSamples - 1 - i
            val endByteIdx = endSampleIdx * 2
            val sEnd = ((pcm[endByteIdx + 1].toInt() shl 8) or (pcm[endByteIdx].toInt() and 0xFF)).toShort()
            val scaledEnd = (sEnd * gain).roundToInt().coerceIn(-32768, 32767)
            pcm[endByteIdx] = (scaledEnd and 0xFF).toByte()
            pcm[endByteIdx + 1] = ((scaledEnd shr 8) and 0xFF).toByte()
        }
    }

    /**
     * Convenience helper that streams a clause immediately to AudioPlayer if an offline neural pack exists.
     */
    suspend fun speakClauseIntoAudioPlayer(
        context: Context,
        clause: String,
        audioPlayer: AudioPlayer,
        notifyComplete: Boolean = false
    ): Boolean {
        val pcm24k = synthesizeClauseToPcm24k(context, clause) ?: return false
        if (pcm24k.isNotEmpty()) {
            audioPlayer.start()
            // Slice into ~80ms chunks so AudioPlayer amplitude animation & barge-in flush feel crisp
            val chunkBytes = 3840
            var offset = 0
            while (offset < pcm24k.size) {
                val end = minOf(offset + chunkBytes, pcm24k.size)
                audioPlayer.enqueueAudio(pcm24k.copyOfRange(offset, end))
                offset = end
            }
            if (notifyComplete) {
                audioPlayer.notifyTurnComplete()
            }
            return true
        }
        return false
    }

    suspend fun release() = withContext(Dispatchers.IO) {
        mutex.withLock {
            try { bnTts?.release() } catch (_: Exception) {}
            try { enTts?.release() } catch (_: Exception) {}
            bnTts = null
            enTts = null
            bnAssetPath = ""
            enAssetPath = ""
        }
    }

    private fun getOrInitTtsLocked(asset: InstalledOfflineAsset, isBangla: Boolean): OfflineTts? {
        if (isBangla && bnTts != null && bnAssetPath == asset.localPath) return bnTts
        if (!isBangla && enTts != null && enAssetPath == asset.localPath) return enTts

        val dir = File(asset.localPath)
        if (!dir.isDirectory) return null

        val allFiles = dir.walkTopDown().filter { it.isFile }.toList()
        val onnxModel = allFiles.firstOrNull { it.name.endsWith(".onnx", ignoreCase = true) }
        val tokens = allFiles.firstOrNull { it.name.contains("tokens", ignoreCase = true) && it.name.endsWith(".txt", ignoreCase = true) }
        val lexicon = allFiles.firstOrNull { it.name.contains("lexicon", ignoreCase = true) && it.name.endsWith(".txt", ignoreCase = true) }
        val espeakDir = dir.walkTopDown().firstOrNull { it.isDirectory && it.name.equals("espeak-ng-data", ignoreCase = true) }

        if (onnxModel == null || tokens == null) {
            Log.e(TAG, "Neural TTS pack incomplete in ${dir.absolutePath}: model=$onnxModel tokens=$tokens")
            return null
        }

        return try {
            val vitsConfig = OfflineTtsVitsModelConfig(
                model = onnxModel.absolutePath,
                lexicon = lexicon?.absolutePath.orEmpty(),
                tokens = tokens.absolutePath,
                dataDir = espeakDir?.absolutePath.orEmpty(),
                noiseScale = 0.667f,
                noiseScaleW = 0.8f,
                lengthScale = 1.0f
            )
            val modelConfig = OfflineTtsModelConfig(
                vits = vitsConfig,
                numThreads = 2,
                debug = false
            )
            val config = OfflineTtsConfig(model = modelConfig)
            val instance = OfflineTts(config = config)
            if (isBangla) {
                try { bnTts?.release() } catch (_: Exception) {}
                bnTts = instance
                bnAssetPath = asset.localPath
            } else {
                try { enTts?.release() } catch (_: Exception) {}
                enTts = instance
                enAssetPath = asset.localPath
            }
            Log.i(TAG, "Loaded Neural TTS pack '${asset.title}' (lang=${if (isBangla) "bn" else "en"})")
            instance
        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize Sherpa OfflineTts: ${e.message}", e)
            null
        }
    }

    fun floatsToResampledPcm16(
        src: FloatArray,
        srcRate: Int,
        dstRate: Int = TARGET_SAMPLE_RATE
    ): ByteArray {
        if (src.isEmpty() || srcRate <= 0) return ByteArray(0)
        if (srcRate == dstRate) {
            val bb = ByteBuffer.allocate(src.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            for (sample in src) {
                val clamped = (sample.coerceIn(-1.0f, 1.0f) * 32767f).roundToInt().coerceIn(-32768, 32767)
                bb.putShort(clamped.toShort())
            }
            return bb.array()
        }

        val ratio = srcRate.toDouble() / dstRate.toDouble()
        val dstCount = ((src.size.toDouble() * dstRate) / srcRate).toInt().coerceAtLeast(1)
        val bb = ByteBuffer.allocate(dstCount * 2).order(ByteOrder.LITTLE_ENDIAN)
        val lastIdx = src.lastIndex
        for (i in 0 until dstCount) {
            val srcPos = i * ratio
            val idx0 = srcPos.toInt().coerceIn(0, lastIdx)
            val idx1 = (idx0 + 1).coerceAtMost(lastIdx)
            val frac = (srcPos - idx0).toFloat()
            val sample = src[idx0] * (1.0f - frac) + src[idx1] * frac
            val clamped = (sample.coerceIn(-1.0f, 1.0f) * 32767f).roundToInt().coerceIn(-32768, 32767)
            bb.putShort(clamped.toShort())
        }
        return bb.array()
    }
}
