package com.jarvis.assistant.automation.video.motion.assets

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

interface AssetProviderStore {
    var pexelsEnabled: Boolean
    var pixabayEnabled: Boolean
    var maxSingleAssetMb: Int
    var maxCacheBudgetMb: Int
    var preferExternalStockOverProcedural: Boolean
    fun getPexelsApiKey(): String
    fun setPexelsApiKey(key: String): Boolean
    fun getPixabayApiKey(): String
    fun setPixabayApiKey(key: String): Boolean
    fun hasAnyExternalStockKey(): Boolean
}

class InMemoryAssetProviderStore(
    private var pexelsKey: String = "",
    private var pixabayKey: String = "",
    override var pexelsEnabled: Boolean = true,
    override var pixabayEnabled: Boolean = true,
    override var maxSingleAssetMb: Int = 25,
    override var maxCacheBudgetMb: Int = 250,
    override var preferExternalStockOverProcedural: Boolean = true
) : AssetProviderStore {
    override fun getPexelsApiKey(): String = pexelsKey
    override fun setPexelsApiKey(key: String): Boolean {
        pexelsKey = key.trim()
        return true
    }

    override fun getPixabayApiKey(): String = pixabayKey
    override fun setPixabayApiKey(key: String): Boolean {
        pixabayKey = key.trim()
        return true
    }

    override fun hasAnyExternalStockKey(): Boolean =
        (pexelsEnabled && pexelsKey.isNotBlank()) || (pixabayEnabled && pixabayKey.isNotBlank())
}

/**
 * Encrypted configuration store for autonomous external media providers (Pexels, Pixabay, etc.)
 * and asset download/storage safety budgets.
 */
class AssetProviderConfig(context: Context) : AssetProviderStore {

    companion object {
        private const val TAG = "AssetProviderConfig"
        private const val PREF_FILE = "jarvis_motion_asset_provider_prefs"
        private const val SECURE_PREF_FILE = "jarvis_motion_asset_provider_secure_prefs"

        private const val KEY_PEXELS_API = "pexels_api_key"
        private const val KEY_PIXABAY_API = "pixabay_api_key"
        private const val KEY_PEXELS_ENABLED = "pexels_enabled"
        private const val KEY_PIXABAY_ENABLED = "pixabay_enabled"
        private const val KEY_MAX_ASSET_MB = "max_single_asset_mb"
        private const val KEY_MAX_CACHE_MB = "max_cache_budget_mb"
        private const val KEY_PREFER_EXTERNAL = "prefer_external_stock"

        @Volatile
        private var instance: AssetProviderConfig? = null

        fun getInstance(context: Context): AssetProviderConfig {
            return instance ?: synchronized(this) {
                instance ?: AssetProviderConfig(context.applicationContext).also { instance = it }
            }
        }
    }

    private val appContext = context.applicationContext
    private val prefs: SharedPreferences = appContext.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)

    @Volatile
    private var securePrefs: SharedPreferences? = null

    init {
        initSecurePrefs()
    }

    @Synchronized
    private fun initSecurePrefs() {
        if (securePrefs != null) return
        try {
            val masterKey = MasterKey.Builder(appContext)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            securePrefs = EncryptedSharedPreferences.create(
                appContext,
                SECURE_PREF_FILE,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (e: Exception) {
            Log.e(TAG, "EncryptedSharedPreferences unavailable for AssetProviderConfig", e)
        }
    }

    override var pexelsEnabled: Boolean
        get() = prefs.getBoolean(KEY_PEXELS_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_PEXELS_ENABLED, value).apply()

    override var pixabayEnabled: Boolean
        get() = prefs.getBoolean(KEY_PIXABAY_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_PIXABAY_ENABLED, value).apply()

    override var maxSingleAssetMb: Int
        get() = prefs.getInt(KEY_MAX_ASSET_MB, 25).coerceIn(2, 150)
        set(value) = prefs.edit().putInt(KEY_MAX_ASSET_MB, value.coerceIn(2, 150)).apply()

    override var maxCacheBudgetMb: Int
        get() = prefs.getInt(KEY_MAX_CACHE_MB, 250).coerceIn(50, 2000)
        set(value) = prefs.edit().putInt(KEY_MAX_CACHE_MB, value.coerceIn(50, 2000)).apply()

    override var preferExternalStockOverProcedural: Boolean
        get() = prefs.getBoolean(KEY_PREFER_EXTERNAL, true)
        set(value) = prefs.edit().putBoolean(KEY_PREFER_EXTERNAL, value).apply()

    override fun getPexelsApiKey(): String {
        if (securePrefs == null) initSecurePrefs()
        return securePrefs?.getString(KEY_PEXELS_API, "")?.trim().orEmpty()
    }

    override fun setPexelsApiKey(key: String): Boolean {
        val clean = key.trim()
        if (securePrefs == null) initSecurePrefs()
        val secure = securePrefs ?: return false
        return if (clean.isEmpty()) {
            secure.edit().remove(KEY_PEXELS_API).commit()
        } else {
            secure.edit().putString(KEY_PEXELS_API, clean).commit()
        }
    }

    override fun getPixabayApiKey(): String {
        if (securePrefs == null) initSecurePrefs()
        return securePrefs?.getString(KEY_PIXABAY_API, "")?.trim().orEmpty()
    }

    override fun setPixabayApiKey(key: String): Boolean {
        val clean = key.trim()
        if (securePrefs == null) initSecurePrefs()
        val secure = securePrefs ?: return false
        return if (clean.isEmpty()) {
            secure.edit().remove(KEY_PIXABAY_API).commit()
        } else {
            secure.edit().putString(KEY_PIXABAY_API, clean).commit()
        }
    }

    override fun hasAnyExternalStockKey(): Boolean =
        (pexelsEnabled && getPexelsApiKey().isNotBlank()) || (pixabayEnabled && getPixabayApiKey().isNotBlank())
}
