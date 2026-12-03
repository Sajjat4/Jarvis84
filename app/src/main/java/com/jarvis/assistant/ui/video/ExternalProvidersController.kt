package com.jarvis.assistant.ui.video

import android.content.Context
import android.widget.Toast
import com.jarvis.assistant.automation.video.motion.assets.AssetProviderConfig
import com.jarvis.assistant.databinding.ActivityVideoCreationStudioBinding
import java.io.File

/**
 * UI Controller for Pexels, Pixabay & Asset Budget Settings inside Motion Studio.
 */
class ExternalProvidersController(
    private val context: Context,
    private val binding: ActivityVideoCreationStudioBinding,
    private val onStatusUpdated: () -> Unit
) {
    private val config = AssetProviderConfig.getInstance(context)

    fun init() {
        binding.swPexelsEnabled.isChecked = config.pexelsEnabled
        binding.swPixabayEnabled.isChecked = config.pixabayEnabled
        binding.swPreferStockMedia.isChecked = config.preferExternalStockOverProcedural
        binding.etMaxAssetMb.setText(config.maxSingleAssetMb.toString())
        binding.etCacheBudgetMb.setText(config.maxCacheBudgetMb.toString())
        refreshProviderBadge()

        binding.swPexelsEnabled.setOnCheckedChangeListener { _, checked ->
            config.pexelsEnabled = checked
            refreshProviderBadge()
        }
        binding.swPixabayEnabled.setOnCheckedChangeListener { _, checked ->
            config.pixabayEnabled = checked
            refreshProviderBadge()
        }
        binding.swPreferStockMedia.setOnCheckedChangeListener { _, checked ->
            config.preferExternalStockOverProcedural = checked
        }

        binding.btnSaveAssetProviders.setOnClickListener {
            val pxKey = binding.etPexelsApiKey.text?.toString()?.trim().orEmpty()
            val pbKey = binding.etPixabayApiKey.text?.toString()?.trim().orEmpty()
            if (pxKey.isNotBlank()) {
                config.setPexelsApiKey(pxKey)
                binding.etPexelsApiKey.setText("")
            }
            if (pbKey.isNotBlank()) {
                config.setPixabayApiKey(pbKey)
                binding.etPixabayApiKey.setText("")
            }
            config.maxSingleAssetMb = binding.etMaxAssetMb.text?.toString()?.toIntOrNull()?.coerceIn(2, 150) ?: config.maxSingleAssetMb
            config.maxCacheBudgetMb = binding.etCacheBudgetMb.text?.toString()?.toIntOrNull()?.coerceIn(50, 2000) ?: config.maxCacheBudgetMb
            refreshProviderBadge()
            onStatusUpdated()
            Toast.makeText(context, "Stock Provider settings saved", Toast.LENGTH_SHORT).show()
        }

        binding.btnClearAssetProviders.setOnClickListener {
            config.setPexelsApiKey("")
            config.setPixabayApiKey("")
            binding.etPexelsApiKey.setText("")
            binding.etPixabayApiKey.setText("")
            refreshProviderBadge()
            onStatusUpdated()
            Toast.makeText(context, "Pexels & Pixabay API keys cleared", Toast.LENGTH_SHORT).show()
        }

        binding.btnClearStockCache.setOnClickListener {
            val motionRoot = File(context.filesDir, "motion_studio_projects")
            var freedBytes = 0L
            motionRoot.walkTopDown().forEach { f ->
                if (f.isFile && (f.name.endsWith(".part") || f.name.startsWith("stock_"))) {
                    val sz = f.length()
                    if (f.delete()) freedBytes += sz
                }
            }
            Toast.makeText(context, "Cleared ${freedBytes / 1024} KB cached stock files", Toast.LENGTH_SHORT).show()
        }
    }

    private fun refreshProviderBadge() {
        val pexelsOk = config.pexelsEnabled && config.getPexelsApiKey().isNotBlank()
        val pixabayOk = config.pixabayEnabled && config.getPixabayApiKey().isNotBlank()
        binding.tvAssetProvidersStatus.text = buildString {
            append("Pexels: ").append(if (pexelsOk) "Ready" else "Off/No Key")
            append(" • Pixabay: ").append(if (pixabayOk) "Ready" else "Off/No Key")
            append(" • Cap: ").append(config.maxSingleAssetMb).append("MB / ").append(config.maxCacheBudgetMb).append("MB")
        }
    }
}
