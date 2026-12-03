package com.jarvis.assistant.audio

import android.content.Context
import android.content.res.AssetManager
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.vosk.Model
import org.vosk.SpeakerModel
import java.io.File
import java.io.FileOutputStream

object VoskModelManager {
    private const val TAG = "VoskModelManager"

    private val _isModelReady = MutableStateFlow(false)
    val isModelReady: StateFlow<Boolean> = _isModelReady.asStateFlow()

    private val _isSpeakerModelReady = MutableStateFlow(false)
    val isSpeakerModelReady: StateFlow<Boolean> = _isSpeakerModelReady.asStateFlow()

    @Volatile
    var model: Model? = null
        private set

    @Volatile
    var speakerModel: SpeakerModel? = null
        private set

    private val isInitializing = java.util.concurrent.atomic.AtomicBoolean(false)

    private val modelLoadLock = Any()

    fun init(context: Context, scope: CoroutineScope) {
        if (model != null && speakerModel != null) return
        if (!isInitializing.compareAndSet(false, true)) return

        scope.launch(Dispatchers.IO) {
            try {
                // 1. Load speech recognition model (from downloaded filesDir or bundled assets if present)
                ensureSpeechModelLoadedSync(context)

                // 2. Unpack & load speaker recognition model (x-vector extractor)
                try {
                    val spkTargetDir = File(context.filesDir, "vosk-spk-model")
                    val spkMarkerFile = File(spkTargetDir, "final.ext.raw")

                    if (!spkMarkerFile.exists() || spkMarkerFile.length() == 0L) {
                        Log.i(TAG, "Unpacking Vosk Speaker model to: ${spkTargetDir.absolutePath}")
                        spkTargetDir.deleteRecursively()
                        spkTargetDir.mkdirs()
                        copyAssetFolder(context.assets, "model-spk", spkTargetDir)
                        Log.i(TAG, "Vosk Speaker model assets unpacked.")
                    }

                    if (spkMarkerFile.exists() && spkMarkerFile.length() > 0L) {
                        val loadedSpk = SpeakerModel(spkTargetDir.absolutePath)
                        speakerModel = loadedSpk
                        _isSpeakerModelReady.value = true
                        Log.i(TAG, "Vosk SpeakerModel ready in memory!")
                    } else {
                        Log.w(TAG, "Vosk speaker model file (final.ext.raw) not present. Speaker verification in standby.")
                        speakerModel = null
                        _isSpeakerModelReady.value = false
                    }
                } catch (e: Throwable) {
                    Log.w(TAG, "Failed to load Vosk SpeakerModel: ${e.message}")
                    speakerModel = null
                    _isSpeakerModelReady.value = false
                }
            } catch (e: Throwable) {
                Log.w(TAG, "Vosk init completed with warning: ${e.message}")
            } finally {
                isInitializing.set(false)
            }
        }
    }

    /**
     * Ensures the existing speech model from `filesDir/vosk-model` is loaded once cleanly.
     * Unlike [reloadFromDisk], this NEVER unloads an already loaded/loading model.
     */
    fun ensureSpeechModelLoaded(context: Context, scope: CoroutineScope, onLoaded: (Boolean) -> Unit) {
        if (model != null) {
            onLoaded(true)
            return
        }
        scope.launch(Dispatchers.IO) {
            val ready = ensureSpeechModelLoadedSync(context.applicationContext)
            onLoaded(ready)
        }
    }

    fun unloadSpeechModel() {
        synchronized(modelLoadLock) {
            val prev = model
            model = null
            _isModelReady.value = false
            try {
                prev?.close()
            } catch (e: Throwable) {
                Log.w(TAG, "Error closing previous Vosk model: ${e.message}")
            }
        }
    }

    fun reloadFromDisk(context: Context, scope: CoroutineScope, onLoaded: ((Boolean) -> Unit)? = null) {
        scope.launch(Dispatchers.IO) {
            synchronized(modelLoadLock) {
                val prev = model
                model = null
                _isModelReady.value = false
                try {
                    prev?.close()
                } catch (e: Throwable) {
                    Log.w(TAG, "Error closing previous Vosk model: ${e.message}")
                }
                val targetDir = File(context.filesDir, "vosk-model")
                val loaded = loadSpeechModelFromDir(targetDir)
                onLoaded?.invoke(loaded)
            }
        }
    }

    private fun ensureSpeechModelLoadedSync(context: Context): Boolean {
        synchronized(modelLoadLock) {
            if (model != null) {
                _isModelReady.value = true
                return true
            }
            val targetDir = File(context.filesDir, "vosk-model")
            val markerFile = File(targetDir, "am/final.mdl")
            if (!markerFile.exists() || markerFile.length() == 0L) {
                val hasBundledAcoustic = hasAsset(context.assets, "model-en-us/am/final.mdl")
                if (hasBundledAcoustic) {
                    Log.i(TAG, "Unpacking bundled Vosk model to internal storage: ${targetDir.absolutePath}")
                    targetDir.deleteRecursively()
                    targetDir.mkdirs()
                    copyAssetFolder(context.assets, "model-en-us", targetDir)
                    Log.i(TAG, "Vosk model assets unpacked.")
                }
            }
            return loadSpeechModelFromDir(targetDir)
        }
    }

    private fun loadSpeechModelFromDir(targetDir: File): Boolean {
        val markerFile = File(targetDir, "am/final.mdl")
        return if (markerFile.exists() && markerFile.length() > 0L) {
            try {
                val loadedModel = Model(targetDir.absolutePath)
                model = loadedModel
                _isModelReady.value = true
                Log.i(TAG, "Vosk Model ready in memory from ${targetDir.absolutePath}")
                true
            } catch (e: Throwable) {
                Log.w(TAG, "Vosk speech model could not be loaded: ${e.message}")
                model = null
                _isModelReady.value = false
                false
            }
        } else {
            Log.i(TAG, "No downloaded Vosk acoustic model (am/final.mdl). Using offline SpeechRecognizer fallback in standby.")
            model = null
            _isModelReady.value = false
            false
        }
    }

    private fun hasAsset(assetManager: AssetManager, path: String): Boolean {
        return try {
            assetManager.open(path).use { true }
        } catch (_: Exception) {
            false
        }
    }

    private fun copyAssetFolder(assetManager: AssetManager, fromAssetPath: String, toDir: File) {
        val list = assetManager.list(fromAssetPath)
        if (list.isNullOrEmpty()) {
            try {
                assetManager.open(fromAssetPath).use { input ->
                    toDir.parentFile?.mkdirs()
                    FileOutputStream(toDir).use { output ->
                        input.copyTo(output)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Could not copy asset $fromAssetPath: ${e.message}")
            }
        } else {
            toDir.mkdirs()
            for (item in list) {
                val childAsset = if (fromAssetPath.isEmpty()) item else "$fromAssetPath/$item"
                val childTarget = File(toDir, item)
                copyAssetFolder(assetManager, childAsset, childTarget)
            }
        }
    }
}
