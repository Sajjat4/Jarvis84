package com.jarvis.assistant.offline.audio

import android.content.Context
import android.util.Log
import com.jarvis.assistant.data.preferences.AppPreferences
import com.jarvis.assistant.offline.InstalledOfflineAsset
import com.jarvis.assistant.offline.OfflineModelRepository
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Zero-beep offline bilingual (Bangla + English) speech recognizer powered by Sherpa-ONNX Whisper.
 * Consumes raw 16kHz mono PCM16 frames directly from AudioRecorder/VAD without invoking
 * Android SpeechRecognizer UI or system microphone beep sounds.
 */
object OfflineSttEngine {
    private const val TAG = "OfflineSttEngine"
    private const val SAMPLE_RATE = 16000

    private val mutex = Mutex()

    @Volatile
    private var recognizer: OfflineRecognizer? = null

    @Volatile
    private var loadedAssetId: String = ""

    @Volatile
    private var loadedAssetPath: String = ""

    @Volatile
    private var loadedLanguageCode: String = ""

    fun isReady(context: Context): Boolean {
        return OfflineModelRepository.getActiveSttAsset(context) != null
    }

    fun resolveWhisperLanguageCode(preferredLanguage: String?): String {
        val norm = preferredLanguage.orEmpty().trim().lowercase()
        return when {
            norm == "en" || norm == "english" || norm == "en-us" || norm == "en-gb" -> "en"
            else -> "bn" // Lock to Bengali for Bangla/Bengali/bilingual defaults to prevent foreign-script drift
        }
    }

    fun isLikelyGarbledTranscript(text: String): Boolean {
        val clean = text.trim()
        if (clean.length < 2) return true
        // Reject bracketed Whisper noise markers like [BLANK_AUDIO], (music), [applause]
        if (clean.matches(Regex("^[\\[\\(].*[\\]\\)]$"))) return true
        val lettersOrDigits = clean.count { it.isLetterOrDigit() }
        if (lettersOrDigits == 0) return true
        val nonSpace = clean.count { !it.isWhitespace() }.coerceAtLeast(1)
        if (lettersOrDigits.toFloat() / nonSpace.toFloat() < 0.42f) return true
        // Reject extreme character repetition like "aaaaaaa" or "নননননন"
        if (Regex("(.)\\1{5,}").containsMatchIn(clean)) return true
        // Reject repetitive loop tokens ("you you you you")
        val tokens = clean.lowercase().split(Regex("\\s+")).filter { it.isNotBlank() }
        if (tokens.size >= 4 && tokens.distinct().size == 1) return true
        return false
    }

    suspend fun ensureLoaded(
        context: Context,
        preferredLanguage: String? = null
    ): Boolean = withContext(Dispatchers.IO) {
        val asset = OfflineModelRepository.getActiveSttAsset(context) ?: return@withContext false
        val targetLang = resolveWhisperLanguageCode(
            preferredLanguage ?: runCatching { AppPreferences(context).language }.getOrNull()
        )
        mutex.withLock {
            if (recognizer != null &&
                loadedAssetId == asset.id &&
                loadedAssetPath == asset.localPath &&
                loadedLanguageCode == targetLang
            ) {
                return@withLock true
            }
            releaseLocked()
            return@withLock initRecognizerLocked(asset, targetLang)
        }
    }

    suspend fun transcribePcm16(
        context: Context,
        pcm16Bytes: ByteArray,
        sampleRate: Int = SAMPLE_RATE,
        preferredLanguage: String? = null
    ): String = withContext(Dispatchers.IO) {
        if (pcm16Bytes.size < 3200) return@withContext ""
        val asset = OfflineModelRepository.getActiveSttAsset(context) ?: return@withContext ""
        val targetLang = resolveWhisperLanguageCode(
            preferredLanguage ?: runCatching { AppPreferences(context).language }.getOrNull()
        )
        mutex.withLock {
            if (recognizer == null ||
                loadedAssetId != asset.id ||
                loadedAssetPath != asset.localPath ||
                loadedLanguageCode != targetLang
            ) {
                releaseLocked()
                if (!initRecognizerLocked(asset, targetLang)) {
                    return@withContext ""
                }
            }
            val engine = recognizer ?: return@withContext ""
            try {
                val floatSamples = pcm16ToNormalizedFloats(pcm16Bytes)
                if (floatSamples.isEmpty()) return@withContext ""
                val stream = engine.createStream()
                try {
                    stream.acceptWaveform(floatSamples, sampleRate)
                    engine.decode(stream)
                    val result = engine.getResult(stream)
                    val text = result?.text?.trim().orEmpty()
                    Log.d(TAG, "Whisper offline transcription ($targetLang, ${floatSamples.size / sampleRate.toFloat()}s): '$text'")
                    if (isLikelyGarbledTranscript(text)) {
                        Log.w(TAG, "Rejected garbled/low-confidence Whisper output: '$text'")
                        ""
                    } else {
                        text
                    }
                } finally {
                    stream.release()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Whisper PCM transcription error: ${e.message}", e)
                ""
            }
        }
    }

    suspend fun release() = withContext(Dispatchers.IO) {
        mutex.withLock {
            releaseLocked()
        }
    }

    private fun initRecognizerLocked(asset: InstalledOfflineAsset, languageCode: String): Boolean {
        val dir = File(asset.localPath)
        if (!dir.isDirectory) return false
        val files = dir.listFiles()?.filter { it.isFile } ?: emptyList()

        // Prefer quantized int8 if both exist, otherwise standard .onnx
        val encoder = pickBestOnnx(files, "encoder")
        val decoder = pickBestOnnx(files, "decoder")
        val tokens = files.firstOrNull { it.name.contains("tokens", ignoreCase = true) && it.name.endsWith(".txt", ignoreCase = true) }

        if (encoder == null || decoder == null || tokens == null) {
            Log.e(TAG, "Whisper pack incomplete in ${dir.absolutePath}: enc=$encoder dec=$decoder tok=$tokens")
            return false
        }

        return try {
            val whisperConfig = OfflineWhisperModelConfig(
                encoder = encoder.absolutePath,
                decoder = decoder.absolutePath,
                language = languageCode,
                task = "transcribe",
                tailPaddings = 1200
            )
            val modelConfig = OfflineModelConfig(
                whisper = whisperConfig,
                tokens = tokens.absolutePath,
                numThreads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4),
                debug = false,
                modelType = "whisper"
            )
            val config = OfflineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
                modelConfig = modelConfig,
                decodingMethod = "greedy_search"
            )
            recognizer = OfflineRecognizer(config = config)
            loadedAssetId = asset.id
            loadedAssetPath = asset.localPath
            loadedLanguageCode = languageCode
            Log.i(TAG, "Loaded Whisper STT pack '${asset.title}' (lang='$languageCode') successfully")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize Whisper OfflineRecognizer: ${e.message}", e)
            releaseLocked()
            false
        }
    }

    private fun pickBestOnnx(files: List<File>, role: String): File? {
        val candidates = files.filter {
            it.name.contains(role, ignoreCase = true) && it.name.endsWith(".onnx", ignoreCase = true)
        }
        return candidates.firstOrNull { it.name.contains("int8", ignoreCase = true) }
            ?: candidates.firstOrNull()
    }

    private fun releaseLocked() {
        try {
            recognizer?.release()
        } catch (_: Exception) {}
        recognizer = null
        loadedAssetId = ""
        loadedAssetPath = ""
        loadedLanguageCode = ""
    }

    fun pcm16ToNormalizedFloats(pcmBytes: ByteArray): FloatArray {
        val sampleCount = pcmBytes.size / 2
        if (sampleCount <= 0) return FloatArray(0)
        val floats = FloatArray(sampleCount)
        val bb = ByteBuffer.wrap(pcmBytes, 0, sampleCount * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until sampleCount) {
            floats[i] = bb.short / 32768.0f
        }
        return floats
    }
}
