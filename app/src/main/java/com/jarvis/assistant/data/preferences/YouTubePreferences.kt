package com.jarvis.assistant.data.preferences

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class YouTubePreferences(context: Context) {

    companion object {
        private const val TAG = "YouTubePreferences"
        private const val ENCRYPTED_FILE = "jarvis_youtube_secure_prefs"
        private const val FALLBACK_FILE = "jarvis_youtube_prefs"
        private const val KEY_YOUTUBE_API_KEY = "key_youtube_api_key"
        private const val KEY_YOUTUBE_ENABLED = "key_youtube_enabled"
    }

    private val appContext = context.applicationContext
    private val legacyPrefs = appContext.getSharedPreferences(FALLBACK_FILE, Context.MODE_PRIVATE)
    @Volatile
    private var securePrefs: SharedPreferences? = null
    private val secureReady = CompletableDeferred<Unit>()
    private val initScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    init {
        // Initialize EncryptedSharedPreferences asynchronously on Dispatchers.IO so JarvisApp.onCreate()
        // never blocks the Main Thread on KeyStore/cipher setup during cold startup or preview launch.
        initScope.launch {
            try {
                val masterKey = MasterKey.Builder(appContext)
                    .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                    .build()
                securePrefs = EncryptedSharedPreferences.create(
                    appContext,
                    ENCRYPTED_FILE,
                    masterKey,
                    EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                    EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
                )
                migrateLegacyKey()
            } catch (e: Exception) {
                Log.e(TAG, "Encrypted YouTube API-key storage could not be initialized", e)
            } finally {
                secureReady.complete(Unit)
            }
        }
    }

    suspend fun awaitSecureReady() {
        secureReady.await()
    }

    var youtubeApiKey: String
        get() = securePrefs?.getString(KEY_YOUTUBE_API_KEY, "")
            ?: legacyPrefs.getString(KEY_YOUTUBE_API_KEY, "")
            ?: ""
        set(value) {
            val clean = value.trim()
            val secure = securePrefs
            if (secure != null) {
                val saved = if (clean.isEmpty()) secure.edit().remove(KEY_YOUTUBE_API_KEY).commit()
                else secure.edit().putString(KEY_YOUTUBE_API_KEY, clean).commit()
                check(saved) { "Could not save YouTube API key to encrypted storage." }
            } else {
                // If modified before async crypto warmup finishes, persist to legacy and trigger migration on IO
                if (clean.isEmpty()) legacyPrefs.edit().remove(KEY_YOUTUBE_API_KEY).apply()
                else legacyPrefs.edit().putString(KEY_YOUTUBE_API_KEY, clean).apply()
                initScope.launch {
                    secureReady.await()
                    migrateLegacyKey()
                }
            }
        }

    var isYouTubeEnabled: Boolean
        get() = (securePrefs ?: legacyPrefs).getBoolean(KEY_YOUTUBE_ENABLED, true)
        set(value) = (securePrefs ?: legacyPrefs).edit().putBoolean(KEY_YOUTUBE_ENABLED, value).apply()

    private fun migrateLegacyKey() {
        val legacy = legacyPrefs.getString(KEY_YOUTUBE_API_KEY, null)?.trim().orEmpty()
        if (legacy.isEmpty()) return
        val secure = securePrefs ?: return
        try {
            if (secure.getString(KEY_YOUTUBE_API_KEY, null).isNullOrEmpty()) {
                check(secure.edit().putString(KEY_YOUTUBE_API_KEY, legacy).commit())
            }
            if (!secure.getString(KEY_YOUTUBE_API_KEY, null).isNullOrEmpty()) {
                legacyPrefs.edit().remove(KEY_YOUTUBE_API_KEY).commit()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Legacy YouTube API-key migration failed", e)
        }
    }
}
