package com.jarvis.assistant.offline.llm

import android.content.Context
import android.util.Log
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.mediapipe.tasks.genai.llminference.LlmInference
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.offline.InstalledOfflineAsset
import com.jarvis.assistant.offline.OfflineBackendType
import com.jarvis.assistant.offline.OfflineModelRepository
import dev.ffmpegkit.llama.Llama
import dev.ffmpegkit.llama.LlamaConfig
import dev.ffmpegkit.llama.LlamaModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Unified local inference manager supporting:
 * 1. LiteRT-LM (.litertlm) — Gemma 4 E2B Multimodal (streaming text + image vision) & Qwen3 0.6B
 * 2. MediaPipe GenAI (.task) — streaming Gemma/MediaPipe bundles
 * 3. llama.cpp GGUF (.gguf) — Gemma 3 1B, Qwen 2.5 1.5B/3B
 */
object OfflineLlmManager {
    private const val TAG = "OfflineLlmManager"

    private val mutex = Mutex()

    @Volatile
    private var loadedAssetId: String = ""

    @Volatile
    private var loadedAssetPath: String = ""

    @Volatile
    private var liteRtEngine: Engine? = null

    @Volatile
    private var mediaPipeLlm: LlmInference? = null

    @Volatile
    private var llamaModel: LlamaModel? = null

    fun isModelAvailable(context: Context): Boolean {
        return OfflineModelRepository.getActiveLlmAsset(context) != null
    }

    fun getActiveAsset(context: Context): InstalledOfflineAsset? {
        return OfflineModelRepository.getActiveLlmAsset(context)
    }

    suspend fun warmupActiveModel(context: Context): Boolean = withContext(Dispatchers.IO) {
        val asset = OfflineModelRepository.getActiveLlmAsset(context) ?: return@withContext false
        mutex.withLock {
            ensureLoadedLocked(context.applicationContext, asset)
        }
    }

    fun streamResponse(
        context: Context,
        userPrompt: String,
        systemInstruction: String,
        imageJpegBytes: ByteArray? = null
    ): Flow<String> = callbackFlow {
        val appContext = context.applicationContext
        val asset = OfflineModelRepository.getActiveLlmAsset(appContext)
        if (asset == null) {
            trySend("কোনো অফলাইন AI মডেল ইনস্টল করা নেই। Offline AI Hub থেকে Gemma বা Qwen মডেল নামিয়ে নিন।")
            close()
            return@callbackFlow
        }

        val ready = mutex.withLock {
            ensureLoadedLocked(appContext, asset)
        }
        if (!ready) {
            trySend("অফলাইন মডেল '${asset.title}' লোড করা যায়নি। র‍্যাম খালি করে আবার চেষ্টা করুন বা অন্য মডেল বেছে নিন।")
            close()
            return@callbackFlow
        }

        try {
            when (asset.backendType) {
                OfflineBackendType.LITERT_LM -> {
                    val engine = liteRtEngine ?: throw IllegalStateException("LiteRT Engine unavailable")
                    val convConfig = ConversationConfig(
                        systemMessage = Message.of(Content.Text(systemInstruction)),
                        samplerConfig = SamplerConfig(
                            topK = 40,
                            topP = 0.92,
                            temperature = 0.7
                        )
                    )
                    engine.createConversation(convConfig).use { conversation ->
                        val contents = mutableListOf<Content>()
                        if (imageJpegBytes != null && imageJpegBytes.isNotEmpty() && asset.supportsVision) {
                            contents.add(Content.ImageBytes(imageJpegBytes))
                        }
                        contents.add(Content.Text(userPrompt))
                        val message = Message.of(contents)
                        conversation.sendMessageAsync(message).collect { chunkMessage ->
                            val textChunk = chunkMessage.toString()
                            if (textChunk.isNotEmpty()) {
                                trySend(textChunk)
                            }
                        }
                    }
                }

                OfflineBackendType.MEDIAPIPE_TASK -> {
                    val llm = mediaPipeLlm ?: throw IllegalStateException("MediaPipe LLM unavailable")
                    val fullPrompt = buildChatMlPrompt(systemInstruction, userPrompt, asset.family)
                    val doneSignal = kotlinx.coroutines.CompletableDeferred<Unit>()
                    llm.generateResponseAsync(fullPrompt) { partialResult, done ->
                        if (!partialResult.isNullOrEmpty()) {
                            trySend(partialResult)
                        }
                        if (done) {
                            doneSignal.complete(Unit)
                        }
                    }
                    doneSignal.await()
                }

                OfflineBackendType.GGUF_LLAMA -> {
                    val model = llamaModel ?: throw IllegalStateException("LlamaModel unavailable")
                    val result = Llama.complete(
                        model = model,
                        prompt = userPrompt,
                        systemPrompt = systemInstruction,
                        maxTokens = 512
                    )
                    val cleaned = result.text.trim()
                    if (cleaned.isNotEmpty()) {
                        // Emit sentence-by-sentence smoothly via Flow to feed the TTS queue immediately
                        val parts = cleaned.split(Regex("(?<=[।.?!。？！\\n])\\s*"))
                        for (part in parts) {
                            if (part.isNotBlank()) trySend("$part ")
                        }
                    }
                }

                else -> {
                    trySend("নির্বাচিত ফরম্যাটটি টেক্সট জেনারেশনের জন্য উপযোগী নয়।")
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Log.e(TAG, "Offline generation failed (${asset.id}): ${e.message}", e)
            trySend("অফলাইন মডেলে উত্তর তৈরি করতে সমস্যা হয়েছে: ${e.message ?: "ত্রুটি"}")
        } finally {
            close()
        }

        awaitClose {}
    }.flowOn(Dispatchers.IO)

    suspend fun unloadAll() = withContext(Dispatchers.IO) {
        mutex.withLock {
            releaseAllLocked()
        }
    }

    private suspend fun ensureLoadedLocked(context: Context, asset: InstalledOfflineAsset): Boolean {
        if (loadedAssetId == asset.id && loadedAssetPath == asset.localPath) {
            val alreadyLive = when (asset.backendType) {
                OfflineBackendType.LITERT_LM -> liteRtEngine != null
                OfflineBackendType.MEDIAPIPE_TASK -> mediaPipeLlm != null
                OfflineBackendType.GGUF_LLAMA -> llamaModel?.isLoaded == true
                else -> false
            }
            if (alreadyLive) return true
        }

        releaseAllLocked()
        val file = File(asset.localPath)
        if (!file.exists() || !file.isFile) {
            Log.e(TAG, "Offline model file missing at ${asset.localPath}")
            return false
        }

        val prefs = (context.applicationContext as? JarvisApp)?.preferences
        val useGpu = prefs?.offlineUseGpu ?: true

        return try {
            when (asset.backendType) {
                OfflineBackendType.LITERT_LM -> {
                    val config = EngineConfig(
                        modelPath = file.absolutePath,
                        backend = if (useGpu) Backend.GPU else Backend.CPU,
                        visionBackend = if (asset.supportsVision) Backend.GPU else null,
                        cacheDir = context.cacheDir.absolutePath
                    )
                    val engine = Engine(config)
                    engine.initialize()
                    liteRtEngine = engine
                }

                OfflineBackendType.MEDIAPIPE_TASK -> {
                    val options = LlmInference.LlmInferenceOptions.builder()
                        .setModelPath(file.absolutePath)
                        .setMaxTokens(1024)
                        .setMaxTopK(40)
                        .build()
                    mediaPipeLlm = LlmInference.createFromOptions(context, options)
                }

                OfflineBackendType.GGUF_LLAMA -> {
                    val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 6)
                    val config = LlamaConfig(
                        contextSize = 2048,
                        threads = threads,
                        gpuLayers = 0,
                        temperature = 0.7f,
                        topP = 0.92f,
                        topK = 40,
                        seed = -1
                    )
                    val loaded = Llama.loadModel(file.absolutePath, config)
                    if (!loaded.isLoaded) {
                        throw IllegalStateException("Llama.loadModel did not stay loaded for ${file.name}")
                    }
                    llamaModel = loaded
                }

                else -> return false
            }
            loadedAssetId = asset.id
            loadedAssetPath = asset.localPath
            Log.i(TAG, "Initialized offline model engine '${asset.title}' (${asset.backendType})")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load offline model '${asset.title}': ${e.message}", e)
            // Automatic CPU fallback for LiteRT-LM if GPU delegate fails on older SoC
            if (asset.backendType == OfflineBackendType.LITERT_LM && useGpu) {
                try {
                    val cpuConfig = EngineConfig(
                        modelPath = file.absolutePath,
                        backend = Backend.CPU,
                        visionBackend = if (asset.supportsVision) Backend.CPU else null,
                        cacheDir = context.cacheDir.absolutePath
                    )
                    val engine = Engine(cpuConfig)
                    engine.initialize()
                    liteRtEngine = engine
                    loadedAssetId = asset.id
                    loadedAssetPath = asset.localPath
                    Log.i(TAG, "LiteRT-LM fell back cleanly to CPU backend for '${asset.title}'")
                    return true
                } catch (cpuEx: Exception) {
                    Log.e(TAG, "LiteRT CPU fallback also failed: ${cpuEx.message}", cpuEx)
                }
            }
            releaseAllLocked()
            false
        }
    }

    private fun releaseAllLocked() {
        try { liteRtEngine?.close() } catch (_: Exception) {}
        try { mediaPipeLlm?.close() } catch (_: Exception) {}
        llamaModel?.let { model ->
            try { Llama.releaseModel(model) } catch (_: Exception) {}
        }
        liteRtEngine = null
        mediaPipeLlm = null
        llamaModel = null
        loadedAssetId = ""
        loadedAssetPath = ""
    }

    private fun buildChatMlPrompt(system: String, user: String, family: String): String {
        return if (family.equals("Gemma", ignoreCase = true)) {
            "<start_of_turn>user\n$system\n\n$user<end_of_turn>\n<start_of_turn>model\n"
        } else {
            "<|im_start|>system\n$system<|im_end|>\n<|im_start|>user\n$user<|im_end|>\n<|im_start|>assistant\n"
        }
    }
}
