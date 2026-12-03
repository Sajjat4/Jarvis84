package com.jarvis.assistant.offline

import android.app.ActivityManager
import android.content.Context
import android.os.Environment
import android.os.StatFs
import java.io.File

enum class AiRoutingMode(val storageKey: String) {
    AUTO("auto"),
    FORCE_ONLINE("force_online"),
    FORCE_OFFLINE("force_offline");

    companion object {
        fun fromKey(key: String?): AiRoutingMode {
            return entries.firstOrNull { it.storageKey.equals(key?.trim(), ignoreCase = true) } ?: AUTO
        }
    }
}

enum class OfflineAssetCategory {
    LLM_VLM,
    STT_WHISPER,
    TTS_NEURAL
}

enum class OfflineBackendType {
    LITERT_LM,
    MEDIAPIPE_TASK,
    GGUF_LLAMA,
    SHERPA_WHISPER_STT,
    SHERPA_NEURAL_TTS
}

enum class DeviceRamTier(val labelBn: String, val labelEn: String) {
    TIER_4GB("৪ জিবি র‍্যাম টিয়ার (কমপ্যাক্ট ও দ্রুত)", "4GB RAM Tier (Compact & Fast)"),
    TIER_8GB_PLUS("৮+ জিবি র‍্যাম টিয়ার (মাল্টিমোডাল ভিশন ও প্রো)", "8GB+ RAM Tier (Multimodal Vision & Pro)")
}

data class DeviceHardwareProfile(
    val totalRamGb: Float,
    val availableRamGb: Float,
    val freeStorageGb: Float,
    val ramTier: DeviceRamTier
)

data class OfflineModelSpec(
    val id: String,
    val family: String,
    val title: String,
    val titleBn: String,
    val subtitleBn: String,
    val category: OfflineAssetCategory,
    val backendType: OfflineBackendType,
    val ramTier: DeviceRamTier,
    val supportsVision: Boolean,
    val supportsToolCalling: Boolean,
    val languageTag: String, // "multilingual", "bn", "en"
    val approxSizeMb: Int,
    val minRamGb: Float,
    val downloadUrl: String,
    val primaryFileName: String
)

data class InstalledOfflineAsset(
    val id: String,
    val title: String,
    val family: String,
    val category: OfflineAssetCategory,
    val backendType: OfflineBackendType,
    val localPath: String, // file path for .litertlm/.task/.gguf or dir path for Whisper/TTS pack
    val projectorPath: String = "", // optional mmproj for VLM GGUF
    val diskSizeMb: Float,
    val supportsVision: Boolean = false,
    val supportsToolCalling: Boolean = true,
    val languageTag: String = "multilingual",
    val isImportedLocally: Boolean = false,
    val installedAtMs: Long = System.currentTimeMillis()
)

sealed class OfflineAssetDownloadState {
    data object Idle : OfflineAssetDownloadState()
    data class Downloading(
        val assetId: String,
        val title: String,
        val progressPercent: Int,
        val downloadedMb: Float,
        val totalMb: Float
    ) : OfflineAssetDownloadState()

    data class Installing(
        val assetId: String,
        val title: String,
        val stageLabel: String
    ) : OfflineAssetDownloadState()

    data class Error(
        val assetId: String,
        val message: String
    ) : OfflineAssetDownloadState()
}

data class ActiveBrainStatus(
    val routingMode: AiRoutingMode,
    val effectiveOfflineActive: Boolean,
    val isNetworkAvailable: Boolean,
    val hasCloudApiKey: Boolean,
    val hasInstalledLlm: Boolean,
    val activeLlmTitle: String,
    val activeLlmSupportsVision: Boolean,
    val hasInstalledStt: Boolean,
    val hasInstalledBengaliTts: Boolean,
    val hasInstalledEnglishTts: Boolean,
    val statusBadgeText: String,
    val statusDetailBn: String
)

object OfflineModelCatalog {

    val allModels: List<OfflineModelSpec> = listOf(
        // ==================== 4GB RAM TIER (FAST + TOOL CALLING) ====================
        OfflineModelSpec(
            id = "qwen3-0.6b-litert",
            family = "Qwen",
            title = "Qwen3 0.6B (LiteRT-LM)",
            titleBn = "কিউয়েন-৩ ০.৬বি (LiteRT-LM • ৪ জিবি)",
            subtitleBn = "৪ জিবি র‍্যামের জন্য অতি দ্রুত বাংলা+ইংরেজি মডেল এবং অটো টুল-কল সাপোর্ট।",
            category = OfflineAssetCategory.LLM_VLM,
            backendType = OfflineBackendType.LITERT_LM,
            ramTier = DeviceRamTier.TIER_4GB,
            supportsVision = false,
            supportsToolCalling = true,
            languageTag = "multilingual",
            approxSizeMb = 620,
            minRamGb = 3.2f,
            downloadUrl = "https://huggingface.co/litert-community/Qwen3-0.6B/resolve/main/Qwen3-0.6B.litertlm",
            primaryFileName = "Qwen3-0.6B.litertlm"
        ),
        OfflineModelSpec(
            id = "gemma-3-1b-it-gguf",
            family = "Gemma",
            title = "Gemma 3 1B IT (GGUF Q4)",
            titleBn = "জেমা ৩ ১বি ইনস্ট্রাক্ট (৪ জিবি)",
            subtitleBn = "গুগলের কমপ্যাক্ট জেমা ৩ মডেল; ৪ জিবি ফোনে সাবলীল চ্যাট ও অ্যাপ কন্ট্রোল।",
            category = OfflineAssetCategory.LLM_VLM,
            backendType = OfflineBackendType.GGUF_LLAMA,
            ramTier = DeviceRamTier.TIER_4GB,
            supportsVision = false,
            supportsToolCalling = true,
            languageTag = "multilingual",
            approxSizeMb = 806,
            minRamGb = 3.5f,
            downloadUrl = "https://huggingface.co/unsloth/gemma-3-1b-it-GGUF/resolve/main/gemma-3-1b-it-Q4_K_M.gguf",
            primaryFileName = "gemma-3-1b-it-Q4_K_M.gguf"
        ),
        OfflineModelSpec(
            id = "qwen2.5-1.5b-gguf",
            family = "Qwen",
            title = "Qwen 2.5 1.5B Instruct (GGUF Q4)",
            titleBn = "কিউয়েন ২.৫ ১.৫বি ইনস্ট্রাক্ট (৪ জিবি প্রো)",
            subtitleBn = "বাংলা ও ইংরেজি যুক্তি, প্রশ্নোত্তর ও টুল-কলের জন্য ব্যালেন্সড মডেল।",
            category = OfflineAssetCategory.LLM_VLM,
            backendType = OfflineBackendType.GGUF_LLAMA,
            ramTier = DeviceRamTier.TIER_4GB,
            supportsVision = false,
            supportsToolCalling = true,
            languageTag = "multilingual",
            approxSizeMb = 1120,
            minRamGb = 3.8f,
            downloadUrl = "https://huggingface.co/Qwen/Qwen2.5-1.5B-Instruct-GGUF/resolve/main/qwen2.5-1.5b-instruct-q4_k_m.gguf",
            primaryFileName = "qwen2.5-1.5b-instruct-q4_k_m.gguf"
        ),

        // ==================== 8GB+ RAM TIER (MULTIMODAL VISION + PRO) ====================
        OfflineModelSpec(
            id = "gemma-4-e2b-it-litert",
            family = "Gemma",
            title = "Gemma 4 E2B Multimodal (LiteRT-LM)",
            titleBn = "জেমা ৪ E2B মাল্টিমোডাল ভিশন (৮+ জিবি)",
            subtitleBn = "স্ক্রিন শেয়ার ও ক্যামেরা সরাসরি বিশ্লেষণ + বাংলা-ইংরেজি কথা ও সমস্ত টুল কল।",
            category = OfflineAssetCategory.LLM_VLM,
            backendType = OfflineBackendType.LITERT_LM,
            ramTier = DeviceRamTier.TIER_8GB_PLUS,
            supportsVision = true,
            supportsToolCalling = true,
            languageTag = "multilingual",
            approxSizeMb = 2580,
            minRamGb = 6.0f,
            downloadUrl = "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/gemma-4-E2B-it.litertlm",
            primaryFileName = "gemma-4-E2B-it.litertlm"
        ),
        OfflineModelSpec(
            id = "qwen2.5-3b-gguf",
            family = "Qwen",
            title = "Qwen 2.5 3B Instruct (GGUF Q4)",
            titleBn = "কিউয়েন ২.৫ ৩বি প্রো ইনস্ট্রাক্ট (৮+ জিবি)",
            subtitleBn = "গভীর বাংলা-ইংরেজি কথোপকথন ও নির্ভুল ফাংশন কলিংয়ের জন্য শক্তিশালী মডেল।",
            category = OfflineAssetCategory.LLM_VLM,
            backendType = OfflineBackendType.GGUF_LLAMA,
            ramTier = DeviceRamTier.TIER_8GB_PLUS,
            supportsVision = false,
            supportsToolCalling = true,
            languageTag = "multilingual",
            approxSizeMb = 1930,
            minRamGb = 5.5f,
            downloadUrl = "https://huggingface.co/Qwen/Qwen2.5-3B-Instruct-GGUF/resolve/main/qwen2.5-3b-instruct-q4_k_m.gguf",
            primaryFileName = "qwen2.5-3b-instruct-q4_k_m.gguf"
        ),

        // ==================== ZERO-BEEP BILINGUAL PCM STT (WHISPER) ====================
        OfflineModelSpec(
            id = "sherpa-whisper-tiny",
            family = "Whisper",
            title = "Whisper Tiny Multilingual (BN + EN)",
            titleBn = "হুইস্পার টিনি ভয়েস রিকগনিশন (বাংলা + ইংরেজি)",
            subtitleBn = "কোনো বিপ বা সিস্টেম পপআপ ছাড়াই সরাসরি PCM অডিও থেকে বাংলা ও ইংরেজি বোঝে।",
            category = OfflineAssetCategory.STT_WHISPER,
            backendType = OfflineBackendType.SHERPA_WHISPER_STT,
            ramTier = DeviceRamTier.TIER_4GB,
            supportsVision = false,
            supportsToolCalling = false,
            languageTag = "multilingual",
            approxSizeMb = 112,
            minRamGb = 2.0f,
            downloadUrl = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-whisper-tiny.tar.bz2",
            primaryFileName = "sherpa-onnx-whisper-tiny.tar.bz2"
        ),
        OfflineModelSpec(
            id = "sherpa-whisper-small",
            family = "Whisper",
            title = "Whisper Small Multilingual Pro (BN + EN)",
            titleBn = "হুইস্পার স্মল প্রো (উচ্চতর বাংলা নির্ভুলতা)",
            subtitleBn = "৮+ জিবি ফোনের জন্য আরও নিখুঁত বাংলা ও ইংরেজি অফলাইন স্পিচ-টু-টেক্সট।",
            category = OfflineAssetCategory.STT_WHISPER,
            backendType = OfflineBackendType.SHERPA_WHISPER_STT,
            ramTier = DeviceRamTier.TIER_8GB_PLUS,
            supportsVision = false,
            supportsToolCalling = false,
            languageTag = "multilingual",
            approxSizeMb = 385,
            minRamGb = 5.5f,
            downloadUrl = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-whisper-small.tar.bz2",
            primaryFileName = "sherpa-onnx-whisper-small.tar.bz2"
        ),

        // ==================== HUMAN-LIKE NEURAL STREAMING TTS ====================
        OfflineModelSpec(
            id = "sherpa-tts-en-lessac",
            family = "Neural TTS",
            title = "Piper English Natural Voice (Lessac)",
            titleBn = "ন্যাচারাল ইংরেজি নিউরাল কণ্ঠ (Piper Lessac)",
            subtitleBn = "স্ট্রিমিং ক্লজ-বাই-ক্লজ মানুষের মতো স্বাভাবিক ইংরেজি কণ্ঠ।",
            category = OfflineAssetCategory.TTS_NEURAL,
            backendType = OfflineBackendType.SHERPA_NEURAL_TTS,
            ramTier = DeviceRamTier.TIER_4GB,
            supportsVision = false,
            supportsToolCalling = false,
            languageTag = "en",
            approxSizeMb = 64,
            minRamGb = 2.0f,
            downloadUrl = "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/vits-piper-en_US-lessac-medium.tar.bz2",
            primaryFileName = "vits-piper-en_US-lessac-medium.tar.bz2"
        ),
        OfflineModelSpec(
            id = "sherpa-tts-bn-mimic3",
            family = "Neural TTS",
            title = "Mimic3 Bengali Natural Voice",
            titleBn = "ন্যাচারাল বাংলা নিউরাল কণ্ঠ (Mimic3 BN)",
            subtitleBn = "ইন্টারনেট ছাড়াই বাক্য জেনারেট হওয়ার সাথে সাথে স্বাভাবিক বাংলায় কথা বলবে।",
            category = OfflineAssetCategory.TTS_NEURAL,
            backendType = OfflineBackendType.SHERPA_NEURAL_TTS,
            ramTier = DeviceRamTier.TIER_4GB,
            supportsVision = false,
            supportsToolCalling = false,
            languageTag = "bn",
            approxSizeMb = 62,
            minRamGb = 2.0f,
            downloadUrl = "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/vits-mimic3-bn-multi_low.tar.bz2",
            primaryFileName = "vits-mimic3-bn-multi_low.tar.bz2"
        )
    )

    fun inspectHardware(context: Context): DeviceHardwareProfile {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(memInfo)
        val totalRamGb = if (memInfo.totalMem > 0L) memInfo.totalMem / (1024f * 1024f * 1024f) else 4.0f
        val availRamGb = if (memInfo.availMem > 0L) memInfo.availMem / (1024f * 1024f * 1024f) else 1.5f
        val storageRoot: File = context.filesDir ?: Environment.getDataDirectory()
        val freeStorageGb = try {
            val stat = StatFs(storageRoot.absolutePath)
            stat.availableBytes / (1024f * 1024f * 1024f)
        } catch (_: Exception) {
            8.0f
        }
        val tier = if (totalRamGb >= 5.5f) DeviceRamTier.TIER_8GB_PLUS else DeviceRamTier.TIER_4GB
        return DeviceHardwareProfile(
            totalRamGb = totalRamGb,
            availableRamGb = availRamGb,
            freeStorageGb = freeStorageGb,
            ramTier = tier
        )
    }

    fun inferBackendFromFileName(fileName: String): OfflineBackendType? {
        val lower = fileName.trim().lowercase()
        return when {
            lower.endsWith(".litertlm") -> OfflineBackendType.LITERT_LM
            lower.endsWith(".task") -> OfflineBackendType.MEDIAPIPE_TASK
            lower.endsWith(".gguf") -> OfflineBackendType.GGUF_LLAMA
            else -> null
        }
    }
}
