package com.jarvis.assistant.data.preferences

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.jarvis.assistant.data.model.ChatTurn
import com.jarvis.assistant.data.model.GeminiConstants

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class AppPreferences(context: Context) {
    private val appContext = context.applicationContext
    private val prefs: SharedPreferences = appContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
    @Volatile
    private var secureApiPrefs: SharedPreferences? = null
    private val securePrefsReady = CompletableDeferred<Unit>()
    private val initScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gson get() = com.jarvis.assistant.util.GsonProvider.shared

    init {
        val current = prefs.getString(KEY_MODEL, null)
        if (current == null || current !in GeminiConstants.SUPPORTED_MODELS) {
            prefs.edit().putString(KEY_MODEL, GeminiConstants.DEFAULT_MODEL).apply()
        }
        initScope.launch {
            try {
                val masterKey = MasterKey.Builder(appContext)
                    .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                    .build()
                secureApiPrefs = EncryptedSharedPreferences.create(
                    appContext,
                    ENCRYPTED_API_PREF_NAME,
                    masterKey,
                    EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                    EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
                )
                migrateApiKeyToEncryptedStorage()
                GeminiApiKeyManager.getPool(this@AppPreferences).reloadFromStorage()
            } catch (e: Exception) {
                Log.e(TAG, "Secure API-key storage could not be initialized", e)
            } finally {
                securePrefsReady.complete(Unit)
            }
        }
    }

    suspend fun awaitSecurePrefsReady() {
        securePrefsReady.await()
    }

    companion object {
        private const val PREF_NAME = "jarvis_prefs"
        private const val ENCRYPTED_API_PREF_NAME = "jarvis_secure_api_prefs"
        private const val TAG = "AppPreferences"
        private const val KEY_API_KEY = "key_api_key"
        private const val KEY_API_KEY_POOL = "key_api_key_pool"
        private const val KEY_MODEL = "key_model"
        private const val KEY_VOICE = "key_voice"
        private const val KEY_PERSONALITY = "key_personality"
        private const val KEY_USER_NAME = "key_user_name"
        private const val KEY_MIC_MUTED = "key_mic_muted"
        private const val KEY_CHAT_HISTORY = "key_chat_history"
        private const val KEY_FAVORITE_SONG = "key_favorite_song"
        private const val KEY_FAVORITE_APP = "key_favorite_app"
        private const val KEY_SONG_COUNTS = "key_song_counts"
        private const val KEY_USER_BIRTHDAY = "key_user_birthday"
        private const val KEY_USER_LOCATION = "key_user_location"
        private const val KEY_USER_AGE = "key_user_age"
        private const val KEY_DAILY_ROUTINE = "key_daily_routine"
        private const val KEY_OWNER_VOICE_ENABLED = "key_owner_voice_enabled"
        private const val KEY_OWNER_VOICE_PROFILE = "key_owner_voice_profile"
        private const val KEY_OWNER_VOICE_SAMPLES = "key_owner_voice_samples"
        private const val KEY_OWNER_VOICE_THRESHOLD = "key_owner_voice_threshold"
        private const val KEY_OWNER_VOICE_SAMPLE_COUNT = "key_owner_voice_sample_count"
        private const val KEY_LANGUAGE = "key_language"
        private const val KEY_SILENT_EXECUTION_MODE = "key_silent_execution_mode"
        private const val KEY_STEP_BY_STEP_STATUS_ENABLED = "key_step_by_step_status_enabled"
        private const val KEY_TASK_OVERLAY_ENABLED = "key_task_overlay_enabled"
        private const val KEY_TASK_OVERLAY_AVATAR = "key_task_overlay_avatar"
        private const val KEY_TASK_OVERLAY_MODE = "key_task_overlay_mode"
        private const val KEY_TASK_OVERLAY_EDGE = "key_task_overlay_edge"
        private const val KEY_TASK_OVERLAY_FREE_POSITION = "key_task_overlay_free_position"
        private const val KEY_TASK_OVERLAY_X = "key_task_overlay_x"
        private const val KEY_TASK_OVERLAY_Y = "key_task_overlay_y"
        private const val KEY_TASK_OVERLAY_MOVEMENT = "key_task_overlay_movement"
        private const val KEY_TASK_OVERLAY_SOUND = "key_task_overlay_sound"
        private const val KEY_FLOATING_VOICE_CONTROL_ENABLED = "key_floating_voice_control_enabled"
        private const val KEY_DYNAMIC_ISLAND_ENABLED = "key_dynamic_island_enabled"
        private const val KEY_AVATAR_STYLE = "key_avatar_style"
        private const val KEY_AVATAR_SOUND_PROFILE = "key_avatar_sound_profile"
        private const val KEY_AVATAR_ANIMATION_SPEED = "key_avatar_animation_speed"
        private const val KEY_AVATAR_COLOR_THEME = "key_avatar_color_theme"
        private const val KEY_PARTICLE_ANIMATION_ENABLED = "key_particle_animation_enabled"
        private const val KEY_AUDIO_WAVEFORM_ENABLED = "key_audio_waveform_enabled"
        private const val KEY_AUDIO_FEEDBACK_ENABLED = "key_audio_feedback_enabled"
        private const val KEY_HAPTIC_FEEDBACK_ENABLED = "key_haptic_feedback_enabled"
        private const val KEY_SHOW_STATUS_TEXT_ENABLED = "key_show_status_text_enabled"
        private const val KEY_REDUCE_MOTION_ENABLED = "key_reduce_motion_enabled"
        private const val KEY_AVATAR_SCALE_PERCENT = "key_avatar_scale_percent"
        private const val KEY_APP_THEME = "key_app_theme"
        private const val KEY_OBSIDIAN_DEFAULT_V1 = "key_obsidian_default_v1"
        private const val KEY_CUSTOM_THEME_COLOR = "key_custom_theme_color"
        private const val KEY_ORB_ANIMATION = "key_orb_animation"
        private const val KEY_ORB_SPEED = "key_orb_speed"
        private const val KEY_ORB_GLOW = "key_orb_glow"
        private const val KEY_ORB_SCALE = "key_orb_scale"
        private const val KEY_ORB_HUE = "key_orb_hue"
        private const val KEY_CUSTOM_ENDPOINT = "key_custom_endpoint"
        private const val KEY_EDGE_LIGHTING_ENABLED = "key_edge_lighting_enabled"
        private const val KEY_EDGE_LIGHTING_VOICE_PULSE = "key_edge_lighting_voice_pulse"
        private const val KEY_EDGE_LIGHTING_WIDTH = "key_edge_lighting_width"
        private const val KEY_EDGE_LIGHTING_BORDER_WIDTH = "key_edge_lighting_border_width"
        private const val KEY_EDGE_LIGHTING_GLOW_DEPTH = "key_edge_lighting_glow_depth"
        private const val KEY_EDGE_LIGHTING_BRIGHTNESS = "key_edge_lighting_brightness"
        private const val KEY_EDGE_LIGHTING_SPEED = "key_edge_lighting_speed"
        private const val KEY_EDGE_LIGHTING_CORNER_RADIUS = "key_edge_lighting_corner_radius"
        private const val KEY_UNINTERRUPTED_AUTONOMOUS_MODE = "key_uninterrupted_autonomous_mode"
        private const val KEY_OFFLINE_VOICE_MODEL_ID = "key_offline_voice_model_id"
        private const val KEY_OFFLINE_VOICE_MODEL_TITLE = "key_offline_voice_model_title"
        private const val KEY_OFFLINE_MODEL_VERIFIED_AT = "key_offline_model_verified_at"
        private const val KEY_CONTINUE_LISTENING_BG = "key_continue_listening_bg"
        private const val KEY_SCREEN_OFF_MONITORING = "key_screen_off_monitoring"
        private const val KEY_WAKE_WORD_ACTIVE_DESIRED = "key_wake_word_active_desired"
        private const val KEY_WAKE_UP_SENSITIVITY = "key_wake_up_sensitivity"
        private const val KEY_OWNER_VOICE_ENROLLMENT_META = "key_owner_voice_enrollment_meta"
        private const val KEY_VAD_BARGE_IN_ENABLED = "key_vad_barge_in_enabled"
        private const val KEY_VAD_SENSITIVITY = "key_vad_sensitivity"
        private const val KEY_DYNAMIC_ISLAND_WIDTH_DP = "key_dynamic_island_width_dp"
        private const val KEY_DYNAMIC_ISLAND_HEIGHT_DP = "key_dynamic_island_height_dp"
        private const val KEY_AUTO_AD_SKIP_ENABLED = "key_auto_ad_skip_enabled"
        private const val KEY_AUTO_RETRY_ENABLED = "key_auto_retry_enabled"
        private const val KEY_RESUME_PENDING_TASKS_ENABLED = "key_resume_pending_tasks_enabled"
        private const val KEY_RETRY_LIMIT = "key_retry_limit"
        private const val KEY_RETRY_DELAY_SEC = "key_retry_delay_sec"
        private const val KEY_WIFI_ONLY_DOWNLOADS = "key_wifi_only_downloads"
        private const val KEY_MOBILE_DATA_ALLOWED = "key_mobile_data_allowed"
        private const val KEY_LIVING_ORB_MAIN_ID = "key_living_orb_main_id"
        private const val KEY_LIVING_ORB_PINNED_SATELLITES = "key_living_orb_pinned_satellites"
        private const val KEY_LIVING_ORB_FAVORITES = "key_living_orb_favorites"
        private const val KEY_LIVING_ORB_AUTO_ORCHESTRATE = "key_living_orb_auto_orchestrate"
        private const val KEY_LIVING_ORB_QUALITY = "key_living_orb_quality"
        private const val KEY_LIVING_ORB_PARTICLE_DENSITY = "key_living_orb_particle_density"
        private const val KEY_LIVING_ORB_ROTATION_SPEED = "key_living_orb_rotation_speed"
        private const val KEY_LIVING_ORB_PULSE_SPEED = "key_living_orb_pulse_speed"
        private const val KEY_LIVING_ORB_GLOW_INTENSITY = "key_living_orb_glow_intensity"
        private const val KEY_LIVING_ORB_SMOOTHNESS = "key_living_orb_smoothness"
        private const val KEY_LIVING_ORB_SHOW_CONNECTIONS = "key_living_orb_show_connections"
        private const val KEY_LIVING_ORB_SATELLITE_COUNT = "key_living_orb_satellite_count"
        private const val KEY_LIVING_ORB_AUDIO_REACTIVITY = "key_living_orb_audio_reactivity"
        private const val KEY_LIVING_ORB_BG_EFFECTS = "key_living_orb_bg_effects"
        private const val KEY_LIVING_ORB_BATTERY_SAVER = "key_living_orb_battery_saver"
        private const val KEY_LIVING_ORB_CUSTOMIZATIONS = "key_living_orb_customizations"
        private const val KEY_LIVING_ORB_COMBINATION_ID = "key_living_orb_combination_id"
        private const val KEY_LIVING_ORB_OVERLAY_ENABLED = "key_living_orb_overlay_enabled"
        private const val KEY_BACKGROUND_OVERLAY_SCALE_PERCENT = "key_background_overlay_scale_percent"
        private const val KEY_BACKGROUND_OVERLAY_PASS_THROUGH = "key_background_overlay_pass_through"
        private const val KEY_SAVE_WAKE_CALL_AUDIO_ENABLED = "key_save_wake_call_audio_enabled"
        private const val KEY_SAVE_WAKE_AUDIO_ONLY_CLOSED_ASSISTANT = "key_save_wake_audio_only_closed_assistant"
        private const val KEY_WAKE_LAST_HEARTBEAT_AT = "key_wake_last_heartbeat_at"
        private const val KEY_WAKE_LAST_TASK_REMOVED_AT = "key_wake_last_task_removed_at"
        private const val KEY_WAKE_LAST_START_REASON = "key_wake_last_start_reason"
        private const val KEY_WAKE_AGGRESSIVE_STANDBY = "key_wake_aggressive_standby"
        private const val KEY_WAKE_UNLOCK_PRIVATE_DATA = "key_wake_unlock_private_data"
        private const val KEY_WAKE_RECORDING_RETENTION_DAYS = "key_wake_recording_retention_days"
        private const val KEY_OEM_CHECKLIST_DONE = "key_oem_checklist_done"
        private const val KEY_WAKE_ATTENTION_LAST_SHOWN_PREFIX = "key_wake_attention_last_shown_"
        private const val KEY_ELEVENLABS_API_KEY = "key_elevenlabs_api_key"
        private const val KEY_ELEVENLABS_VOICE_ID = "key_elevenlabs_voice_id"
        private const val KEY_AI_ROUTING_MODE = "key_ai_routing_mode"
        private const val KEY_ACTIVE_OFFLINE_LLM_ID = "key_active_offline_llm_id"
        private const val KEY_ACTIVE_OFFLINE_STT_ID = "key_active_offline_stt_id"
        private const val KEY_ACTIVE_OFFLINE_TTS_BN_ID = "key_active_offline_tts_bn_id"
        private const val KEY_ACTIVE_OFFLINE_TTS_EN_ID = "key_active_offline_tts_en_id"
        private const val KEY_INSTALLED_OFFLINE_ASSETS_JSON = "key_installed_offline_assets_json"
        private const val KEY_OFFLINE_USE_GPU = "key_offline_use_gpu"
        private const val KEY_PAUSED_AUTOMATION_CHECKPOINT_JSON = "key_paused_automation_checkpoint_json"
        private const val KEY_VOICE_DIAG_RETENTION_DAYS = "key_voice_diag_retention_days"
    }

    var isOwnerVoiceEnabled: Boolean
        get() = prefs.getBoolean(KEY_OWNER_VOICE_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_OWNER_VOICE_ENABLED, value).apply()

    var ownerVoiceThreshold: Float
        get() {
            val stored = prefs.getFloat(KEY_OWNER_VOICE_THRESHOLD, 0.70f)
            // Auto-migrate older builds that saved overly strict 0.50f threshold
            return if (stored < 0.60f) 0.70f else stored
        }
        set(value) = prefs.edit().putFloat(KEY_OWNER_VOICE_THRESHOLD, value).apply()

    var ownerVoiceSampleCount: Int
        get() = prefs.getInt(KEY_OWNER_VOICE_SAMPLE_COUNT, 0)
        set(value) = prefs.edit().putInt(KEY_OWNER_VOICE_SAMPLE_COUNT, value).apply()

    fun hasOwnerVoiceProfile(): Boolean {
        val str = prefs.getString(KEY_OWNER_VOICE_PROFILE, null)
        return !str.isNullOrBlank()
    }

    fun getOwnerVoiceProfile(): FloatArray? {
        val json = prefs.getString(KEY_OWNER_VOICE_PROFILE, null) ?: return null
        return try {
            val arr = org.json.JSONArray(json)
            FloatArray(arr.length()) { i -> arr.getDouble(i).toFloat() }
        } catch (e: Exception) {
            null
        }
    }

    fun getOwnerVoiceSamples(): List<FloatArray> {
        val json = prefs.getString(KEY_OWNER_VOICE_SAMPLES, null) ?: return emptyList()
        return try {
            val root = org.json.JSONArray(json)
            val list = mutableListOf<FloatArray>()
            for (i in 0 until root.length()) {
                val arr = root.getJSONArray(i)
                val vec = FloatArray(arr.length()) { j -> arr.getDouble(j).toFloat() }
                if (vec.isNotEmpty()) list.add(vec)
            }
            list
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun saveOwnerVoiceProfile(masterProfile: FloatArray, sampleVectors: List<FloatArray>) {
        val masterArr = org.json.JSONArray()
        for (v in masterProfile) {
            masterArr.put(v.toDouble())
        }

        val samplesArr = org.json.JSONArray()
        for (vec in sampleVectors) {
            val arr = org.json.JSONArray()
            for (v in vec) {
                arr.put(v.toDouble())
            }
            samplesArr.put(arr)
        }

        prefs.edit()
            .putString(KEY_OWNER_VOICE_PROFILE, masterArr.toString())
            .putString(KEY_OWNER_VOICE_SAMPLES, samplesArr.toString())
            .putInt(KEY_OWNER_VOICE_SAMPLE_COUNT, sampleVectors.size)
            .putBoolean(KEY_OWNER_VOICE_ENABLED, true)
            .apply()
    }

    fun saveOwnerVoiceProfile(profile: FloatArray, sampleCount: Int) {
        val arr = org.json.JSONArray()
        for (v in profile) {
            arr.put(v.toDouble())
        }
        prefs.edit()
            .putString(KEY_OWNER_VOICE_PROFILE, arr.toString())
            .putInt(KEY_OWNER_VOICE_SAMPLE_COUNT, sampleCount)
            .putBoolean(KEY_OWNER_VOICE_ENABLED, true)
            .apply()
    }

    fun clearOwnerVoiceProfile() {
        prefs.edit()
            .remove(KEY_OWNER_VOICE_PROFILE)
            .remove(KEY_OWNER_VOICE_SAMPLES)
            .remove(KEY_OWNER_VOICE_SAMPLE_COUNT)
            .remove(KEY_OWNER_VOICE_ENROLLMENT_META)
            .putBoolean(KEY_OWNER_VOICE_ENABLED, false)
            .apply()
    }

    var ownerVoiceEnrollmentMetaJson: String
        get() = prefs.getString(KEY_OWNER_VOICE_ENROLLMENT_META, "") ?: ""
        set(value) = prefs.edit().putString(KEY_OWNER_VOICE_ENROLLMENT_META, value).apply()

    internal var rawLegacyApiKey: String
        get() {
            val secureVal = secureApiPrefs?.getString(KEY_API_KEY, "")?.trim().orEmpty()
            if (secureVal.isNotEmpty()) return secureVal
            val stored = prefs.getString(KEY_API_KEY, "")?.trim().orEmpty()
            if (stored.isNotEmpty()) return stored
            return GeminiConstants.RELEASE_API_KEY.trim()
        }
        set(value) {
            val clean = value.trim()
            val secure = secureApiPrefs
            try {
                if (secure != null) {
                    if (clean.isEmpty()) secure.edit().remove(KEY_API_KEY).apply()
                    else secure.edit().putString(KEY_API_KEY, clean).apply()
                } else {
                    if (clean.isEmpty()) prefs.edit().remove(KEY_API_KEY).apply()
                    else prefs.edit().putString(KEY_API_KEY, clean).apply()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error saving API key to storage", e)
                if (clean.isEmpty()) prefs.edit().remove(KEY_API_KEY).apply()
                else prefs.edit().putString(KEY_API_KEY, clean).apply()
            }
        }

    internal var rawApiKeyPoolJson: String?
        get() = secureApiPrefs?.getString(KEY_API_KEY_POOL, null) ?: prefs.getString(KEY_API_KEY_POOL, null)
        set(value) {
            val secure = secureApiPrefs
            try {
                if (secure != null) {
                    if (value.isNullOrBlank()) secure.edit().remove(KEY_API_KEY_POOL).apply()
                    else secure.edit().putString(KEY_API_KEY_POOL, value).apply()
                } else {
                    if (value.isNullOrBlank()) prefs.edit().remove(KEY_API_KEY_POOL).apply()
                    else prefs.edit().putString(KEY_API_KEY_POOL, value).apply()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error saving API key pool to storage", e)
            }
        }

    var apiKey: String
        get() = GeminiApiKeyManager.getPool(this).getActiveKey()
        set(value) {
            val clean = value.trim()
            if (clean.isEmpty()) {
                rawLegacyApiKey = ""
            } else {
                GeminiApiKeyManager.getPool(this).addOrActivateKey(clean, makeActive = true)
                rawLegacyApiKey = clean
            }
        }

    var elevenLabsApiKey: String
        get() {
            val secureVal = secureApiPrefs?.getString(KEY_ELEVENLABS_API_KEY, "")?.trim().orEmpty()
            if (secureVal.isNotEmpty()) return secureVal
            return prefs.getString(KEY_ELEVENLABS_API_KEY, "")?.trim().orEmpty()
        }
        set(value) {
            val clean = value.trim()
            val secure = secureApiPrefs
            try {
                if (secure != null) {
                    if (clean.isEmpty()) secure.edit().remove(KEY_ELEVENLABS_API_KEY).apply()
                    else secure.edit().putString(KEY_ELEVENLABS_API_KEY, clean).apply()
                } else {
                    if (clean.isEmpty()) prefs.edit().remove(KEY_ELEVENLABS_API_KEY).apply()
                    else prefs.edit().putString(KEY_ELEVENLABS_API_KEY, clean).apply()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error saving ElevenLabs API key", e)
                if (clean.isEmpty()) prefs.edit().remove(KEY_ELEVENLABS_API_KEY).apply()
                else prefs.edit().putString(KEY_ELEVENLABS_API_KEY, clean).apply()
            }
        }

    var elevenLabsVoiceId: String
        get() = prefs.getString(KEY_ELEVENLABS_VOICE_ID, "21m00Tcm4TlvDq8ikWAM")
            ?.trim()
            ?.ifBlank { "21m00Tcm4TlvDq8ikWAM" }
            ?: "21m00Tcm4TlvDq8ikWAM"
        set(value) {
            val clean = value.trim()
            if (clean.isEmpty()) prefs.edit().remove(KEY_ELEVENLABS_VOICE_ID).apply()
            else prefs.edit().putString(KEY_ELEVENLABS_VOICE_ID, clean).apply()
        }

    val canStoreApiKeySecurely: Boolean get() = secureApiPrefs != null

    private fun migrateApiKeyToEncryptedStorage() {
        val legacyKey = prefs.getString(KEY_API_KEY, null)?.trim().orEmpty()
        if (legacyKey.isEmpty()) return
        val secure = secureApiPrefs ?: run {
            prefs.edit().remove(KEY_API_KEY).commit()
            return
        }
        try {
            val existing = secure.getString(KEY_API_KEY, null)
            if (existing.isNullOrEmpty()) {
                check(secure.edit().putString(KEY_API_KEY, legacyKey).commit())
            }
            if (!secure.getString(KEY_API_KEY, null).isNullOrEmpty()) prefs.edit().remove(KEY_API_KEY).commit()
        } catch (e: Exception) {
            Log.e(TAG, "Legacy API-key migration to encrypted storage failed", e)
        }
    }

    var aiModel: String
        get() {
            val stored = prefs.getString(KEY_MODEL, GeminiConstants.DEFAULT_MODEL) ?: GeminiConstants.DEFAULT_MODEL
            if (stored !in GeminiConstants.SUPPORTED_MODELS) {
                prefs.edit().putString(KEY_MODEL, GeminiConstants.DEFAULT_MODEL).apply()
                return GeminiConstants.DEFAULT_MODEL
            }
            return stored
        }
        set(value) {
            val toSave = if (value in GeminiConstants.SUPPORTED_MODELS) value else GeminiConstants.DEFAULT_MODEL
            prefs.edit().putString(KEY_MODEL, toSave).apply()
        }

    var language: String
        get() {
            val stored = prefs.getString(KEY_LANGUAGE, GeminiConstants.DEFAULT_LANGUAGE) ?: GeminiConstants.DEFAULT_LANGUAGE
            return if (stored.isBlank() || stored.equals("Auto", ignoreCase = true)) GeminiConstants.DEFAULT_LANGUAGE else stored
        }
        set(value) {
            val clean = if (value.isBlank()) GeminiConstants.DEFAULT_LANGUAGE else value.trim()
            prefs.edit().putString(KEY_LANGUAGE, clean).apply()
        }

    var voice: String
        get() = prefs.getString(KEY_VOICE, GeminiConstants.DEFAULT_VOICE) ?: GeminiConstants.DEFAULT_VOICE
        set(value) = prefs.edit().putString(KEY_VOICE, value).apply()

    var personality: String
        get() {
            val raw = prefs.getString(KEY_PERSONALITY, GeminiConstants.PERSONALITY_ASSISTANT) ?: GeminiConstants.PERSONALITY_ASSISTANT
            return if (raw == "TechGPT X Mode") GeminiConstants.PERSONALITY_TECHGPT_X else raw
        }
        set(value) = prefs.edit().putString(KEY_PERSONALITY, value).apply()

    var userName: String
        get() {
            val name = prefs.getString(KEY_USER_NAME, "") ?: ""
            return if (name.isBlank() || name == "Salaam" || name == "TechGPT X" || name == "Rehaan") "Sajjat Hossain" else name
        }
        set(value) {
            prefs.edit().putString(KEY_USER_NAME, value.trim()).apply()
        }

    var appTheme: String
        get() {
            if (!prefs.getBoolean(KEY_OBSIDIAN_DEFAULT_V1, false)) {
                prefs.edit()
                    .putBoolean(KEY_OBSIDIAN_DEFAULT_V1, true)
                    .putString(KEY_APP_THEME, "dark")
                    .apply()
                return "dark"
            }
            val stored = prefs.getString(KEY_APP_THEME, "dark") ?: "dark"
            return when (stored) {
                "light", "pearl_white" -> "light"
                "dark", "midnight_onyx", "cyberpunk_neon", "emerald_obsidian" -> "dark"
                "red" -> "red"
                "sunset", "rose_gold" -> "sunset"
                "custom" -> "custom"
                else -> "dark"
            }
        }
        set(value) {
            prefs.edit()
                .putBoolean(KEY_OBSIDIAN_DEFAULT_V1, true)
                .putString(KEY_APP_THEME, value)
                .apply()
        }

    var customThemeColor: String
        get() = prefs.getString(KEY_CUSTOM_THEME_COLOR, "#FFFFFF") ?: "#FFFFFF"
        set(value) = prefs.edit().putString(KEY_CUSTOM_THEME_COLOR, value.trim()).apply()

    var orbAnimation: String
        get() {
            val valid = listOf("holographic_plasma", "cosmic_pulsar", "quantum_core", "cyber_ring", "siri_glow")
            val stored = prefs.getString(KEY_ORB_ANIMATION, "holographic_plasma") ?: "holographic_plasma"
            return if (stored in valid) stored else "holographic_plasma"
        }
        set(value) = prefs.edit().putString(KEY_ORB_ANIMATION, value).apply()

    var orbSpeed: Float
        get() = prefs.getFloat(KEY_ORB_SPEED, 1.0f)
        set(value) = prefs.edit().putFloat(KEY_ORB_SPEED, value).apply()

    var orbGlow: Float
        get() = prefs.getFloat(KEY_ORB_GLOW, 1.0f)
        set(value) = prefs.edit().putFloat(KEY_ORB_GLOW, value).apply()

    var orbScale: Float
        get() = prefs.getFloat(KEY_ORB_SCALE, 1.0f)
        set(value) = prefs.edit().putFloat(KEY_ORB_SCALE, value).apply()

    var orbHue: Float
        get() = prefs.getFloat(KEY_ORB_HUE, -1f)
        set(value) = prefs.edit().putFloat(KEY_ORB_HUE, value).apply()

    var customEndpoint: String
        get() = prefs.getString(KEY_CUSTOM_ENDPOINT, "") ?: ""
        set(value) = prefs.edit().putString(KEY_CUSTOM_ENDPOINT, value.trim()).apply()

    var userBirthday: String
        get() = prefs.getString(KEY_USER_BIRTHDAY, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_USER_BIRTHDAY, value.trim()).apply()
        }

    var userLocation: String
        get() = prefs.getString(KEY_USER_LOCATION, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_USER_LOCATION, value.trim()).apply()
        }

    var userAge: String
        get() = prefs.getString(KEY_USER_AGE, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_USER_AGE, value.trim()).apply()
        }

    var dailyRoutine: String
        get() = prefs.getString(KEY_DAILY_ROUTINE, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_DAILY_ROUTINE, value.trim()).apply()
        }

    var favoriteSong: String
        get() = prefs.getString(KEY_FAVORITE_SONG, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_FAVORITE_SONG, value.trim()).apply()
        }

    var favoriteApp: String
        get() = prefs.getString(KEY_FAVORITE_APP, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_FAVORITE_APP, value.trim()).apply()
        }

    var isMicMuted: Boolean
        get() = prefs.getBoolean(KEY_MIC_MUTED, false)
        set(value) = prefs.edit().putBoolean(KEY_MIC_MUTED, value).apply()

    var isSilentExecutionMode: Boolean
        get() = prefs.getBoolean(KEY_SILENT_EXECUTION_MODE, false)
        set(value) = prefs.edit().putBoolean(KEY_SILENT_EXECUTION_MODE, value).apply()

    var isStepByStepStatusEnabled: Boolean
        get() = prefs.getBoolean(KEY_STEP_BY_STEP_STATUS_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_STEP_BY_STEP_STATUS_ENABLED, value).apply()

    var isTaskOverlayEnabled: Boolean
        get() = prefs.getBoolean(KEY_TASK_OVERLAY_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_TASK_OVERLAY_ENABLED, value).apply()

    var taskOverlayAvatar: String
        get() = prefs.getString(KEY_TASK_OVERLAY_AVATAR, "droid") ?: "droid"
        set(value) {
            val available = listOf(
                "droid", "grok bot", "grok chibi", "cat", "ghost", "alien",
                "flower", "star", "cloud", "drop", "blob", "mech",
                "pebble", "pill", "puddle", "hexagon", "triangle", "circle",
                "square", "metamuse", "classic", "neon", "cosmic", "minimal", "pixel"
            )
            val normalized = value.lowercase().trim()
            val matched = available.firstOrNull { it.equals(normalized, ignoreCase = true) } ?: "droid"
            prefs.edit().putString(KEY_TASK_OVERLAY_AVATAR, matched).apply()
        }

    /** always keeps the avatar visible while the service is alive; working limits it to active tasks. */
    var taskOverlayMode: String
        get() = prefs.getString(KEY_TASK_OVERLAY_MODE, "always") ?: "always"
        set(value) = prefs.edit().putString(KEY_TASK_OVERLAY_MODE, if (value == "working") "working" else "always").apply()

    /** Preferred dock edge. Dragging the overlay updates this to the closest edge. */
    var taskOverlayEdge: String
        get() = prefs.getString(KEY_TASK_OVERLAY_EDGE, "right") ?: "right"
        set(value) = prefs.edit().putString(KEY_TASK_OVERLAY_EDGE, value.takeIf { it in setOf("left", "right", "top", "bottom") } ?: "right").apply()

    var taskOverlayFreePosition: Boolean
        get() = prefs.getBoolean(KEY_TASK_OVERLAY_FREE_POSITION, false)
        set(value) = prefs.edit().putBoolean(KEY_TASK_OVERLAY_FREE_POSITION, value).apply()

    var taskOverlayX: Int
        get() = prefs.getInt(KEY_TASK_OVERLAY_X, -1)
        set(value) = prefs.edit().putInt(KEY_TASK_OVERLAY_X, value.coerceAtLeast(0)).apply()

    var taskOverlayY: Int
        get() = prefs.getInt(KEY_TASK_OVERLAY_Y, -1)
        set(value) = prefs.edit().putInt(KEY_TASK_OVERLAY_Y, value.coerceAtLeast(0)).apply()

    var isTaskOverlayMovementEnabled: Boolean
        get() = prefs.getBoolean(KEY_TASK_OVERLAY_MOVEMENT, true)
        set(value) = prefs.edit().putBoolean(KEY_TASK_OVERLAY_MOVEMENT, value).apply()

    var isTaskOverlaySoundEnabled: Boolean
        get() = prefs.getBoolean(KEY_TASK_OVERLAY_SOUND, true)
        set(value) = prefs.edit().putBoolean(KEY_TASK_OVERLAY_SOUND, value).apply()

    var isFloatingVoiceControlEnabled: Boolean
        get() = prefs.getBoolean(KEY_FLOATING_VOICE_CONTROL_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_FLOATING_VOICE_CONTROL_ENABLED, value).apply()

    var isDynamicIslandEnabled: Boolean
        get() = prefs.getBoolean(KEY_DYNAMIC_ISLAND_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_DYNAMIC_ISLAND_ENABLED, value).apply()

    var avatarStyle: String
        get() = prefs.getString(KEY_AVATAR_STYLE, "Droid") ?: "Droid"
        set(value) {
            val allowed = setOf(
                "Droid", "Grok Bot", "Grok Chibi", "Cat", "Ghost", "Alien",
                "Flower", "Star", "Cloud", "Drop", "Blob", "Mech",
                "Pebble", "Pill", "Puddle", "Hexagon", "Triangle", "Circle",
                "Square", "MetaMuse", "Classic", "Neon", "Cosmic", "Minimal", "Pixel"
            )
            val matched = allowed.firstOrNull { it.equals(value.trim(), ignoreCase = true) } ?: value.trim()
            prefs.edit().putString(KEY_AVATAR_STYLE, matched).apply()
        }

    var avatarSoundProfile: String
        get() = prefs.getString(KEY_AVATAR_SOUND_PROFILE, "Cyber Neon") ?: "Cyber Neon"
        set(value) {
            val allowed = setOf("Cyber Neon", "Cute Chibi", "Deep Mech", "Hyper Pulse", "Soft Ambient", "Retro 8-Bit")
            prefs.edit().putString(KEY_AVATAR_SOUND_PROFILE, if (value in allowed) value else "Cyber Neon").apply()
        }

    var avatarAnimationSpeed: String
        get() = prefs.getString(KEY_AVATAR_ANIMATION_SPEED, "Normal") ?: "Normal"
        set(value) {
            val allowed = setOf("Slow", "Normal", "Fast")
            prefs.edit().putString(KEY_AVATAR_ANIMATION_SPEED, if (value in allowed) value else "Normal").apply()
        }

    var avatarColorTheme: String
        get() = prefs.getString(KEY_AVATAR_COLOR_THEME, "Blue") ?: "Blue"
        set(value) {
            val allowed = setOf("Blue", "Purple", "Green", "Pink", "Orange")
            prefs.edit().putString(KEY_AVATAR_COLOR_THEME, if (value in allowed) value else "Blue").apply()
        }

    var isParticleAnimationEnabled: Boolean
        get() = prefs.getBoolean(KEY_PARTICLE_ANIMATION_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_PARTICLE_ANIMATION_ENABLED, value).apply()

    var isAudioWaveformEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUDIO_WAVEFORM_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_AUDIO_WAVEFORM_ENABLED, value).apply()

    var isAudioFeedbackEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUDIO_FEEDBACK_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_AUDIO_FEEDBACK_ENABLED, value).apply()

    var isHapticFeedbackEnabled: Boolean
        get() = prefs.getBoolean(KEY_HAPTIC_FEEDBACK_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_HAPTIC_FEEDBACK_ENABLED, value).apply()

    var isShowStatusTextEnabled: Boolean
        get() = prefs.getBoolean(KEY_SHOW_STATUS_TEXT_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_SHOW_STATUS_TEXT_ENABLED, value).apply()

    var isReduceMotionEnabled: Boolean
        get() = prefs.getBoolean(KEY_REDUCE_MOTION_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_REDUCE_MOTION_ENABLED, value).apply()

    var avatarScalePercent: Int
        get() = prefs.getInt(KEY_AVATAR_SCALE_PERCENT, 100)
        set(value) = prefs.edit().putInt(KEY_AVATAR_SCALE_PERCENT, value.coerceIn(50, 150)).apply()

    var isEdgeLightingEnabled: Boolean
        get() = prefs.getBoolean(KEY_EDGE_LIGHTING_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_EDGE_LIGHTING_ENABLED, value).apply()

    var isEdgeLightingVoicePulse: Boolean
        get() = prefs.getBoolean(KEY_EDGE_LIGHTING_VOICE_PULSE, true)
        set(value) = prefs.edit().putBoolean(KEY_EDGE_LIGHTING_VOICE_PULSE, value).apply()

    var edgeLightingWidthDp: Int
        get() = prefs.getInt(KEY_EDGE_LIGHTING_BORDER_WIDTH, prefs.getInt(KEY_EDGE_LIGHTING_WIDTH, 2))
        set(value) {
            prefs.edit().putInt(KEY_EDGE_LIGHTING_BORDER_WIDTH, value.coerceIn(1, 8)).apply()
            prefs.edit().putInt(KEY_EDGE_LIGHTING_WIDTH, value).apply()
        }

    var edgeLightingGlowDepthDp: Int
        get() = prefs.getInt(KEY_EDGE_LIGHTING_GLOW_DEPTH, 6)
        set(value) = prefs.edit().putInt(KEY_EDGE_LIGHTING_GLOW_DEPTH, value.coerceIn(2, 20)).apply()

    var edgeLightingBrightness: Float
        get() = prefs.getFloat(KEY_EDGE_LIGHTING_BRIGHTNESS, 0.90f)
        set(value) = prefs.edit().putFloat(KEY_EDGE_LIGHTING_BRIGHTNESS, value.coerceIn(0.2f, 1.0f)).apply()

    var edgeLightingSpeedMs: Int
        get() = prefs.getInt(KEY_EDGE_LIGHTING_SPEED, 3200)
        set(value) = prefs.edit().putInt(KEY_EDGE_LIGHTING_SPEED, value.coerceIn(1600, 7000)).apply()

    var edgeLightingCornerRadiusDp: Int
        get() = prefs.getInt(KEY_EDGE_LIGHTING_CORNER_RADIUS, 28)
        set(value) = prefs.edit().putInt(KEY_EDGE_LIGHTING_CORNER_RADIUS, value.coerceIn(0, 48)).apply()

    fun getSongPlayCounts(): MutableMap<String, Int> {
        val json = prefs.getString(KEY_SONG_COUNTS, null) ?: return mutableMapOf()
        return try {
            val type = object : TypeToken<MutableMap<String, Int>>() {}.type
            gson.fromJson(json, type) ?: mutableMapOf()
        } catch (e: Exception) {
            mutableMapOf()
        }
    }

    fun recordSongPlay(rawSong: String): String {
        val cleanSong = rawSong.trim()
        if (cleanSong.isBlank()) return favoriteSong

        val counts = getSongPlayCounts()
        val currentCount = counts.getOrDefault(cleanSong.lowercase(), 0) + 1
        counts[cleanSong.lowercase()] = currentCount

        // Update stored JSON
        prefs.edit().putString(KEY_SONG_COUNTS, gson.toJson(counts)).apply()

        // Auto-promote to favorite song if played at least 2 times, or if favoriteSong is empty
        val currentFav = favoriteSong
        if (currentFav.isBlank() || currentCount >= 2) {
            // Find most played song
            val topSong = counts.maxByOrNull { it.value }?.key
            if (!topSong.isNullOrBlank()) {
                favoriteSong = cleanSong
            }
        }
        return favoriteSong
    }

    fun loadChatHistory(): List<ChatTurn> {
        val json = prefs.getString(KEY_CHAT_HISTORY, null) ?: return emptyList()
        return try {
            val type = object : TypeToken<List<ChatTurn>>() {}.type
            gson.fromJson(json, type) ?: emptyList()
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun saveChatHistory(history: List<ChatTurn>) {
        val json = gson.toJson(history)
        prefs.edit().putString(KEY_CHAT_HISTORY, json).apply()
    }

    fun clearChatHistory() {
        prefs.edit().remove(KEY_CHAT_HISTORY).apply()
    }

    var uninterruptedAutonomousMode: Boolean
        get() = prefs.getBoolean(KEY_UNINTERRUPTED_AUTONOMOUS_MODE, true)
        set(value) = prefs.edit().putBoolean(KEY_UNINTERRUPTED_AUTONOMOUS_MODE, value).apply()

    var offlineVoiceModelId: String
        get() = prefs.getString(KEY_OFFLINE_VOICE_MODEL_ID, "") ?: ""
        set(value) = prefs.edit().putString(KEY_OFFLINE_VOICE_MODEL_ID, value.trim()).apply()

    var offlineVoiceModelTitle: String
        get() = prefs.getString(KEY_OFFLINE_VOICE_MODEL_TITLE, "") ?: ""
        set(value) = prefs.edit().putString(KEY_OFFLINE_VOICE_MODEL_TITLE, value.trim()).apply()

    var offlineModelVerifiedAtMs: Long
        get() = prefs.getLong(KEY_OFFLINE_MODEL_VERIFIED_AT, 0L)
        set(value) = prefs.edit().putLong(KEY_OFFLINE_MODEL_VERIFIED_AT, value).apply()

    var continueListeningWhenUiClosed: Boolean
        get() = prefs.getBoolean(KEY_CONTINUE_LISTENING_BG, true)
        set(value) = prefs.edit().putBoolean(KEY_CONTINUE_LISTENING_BG, value).apply()

    var screenOffMonitoringEnabled: Boolean
        get() = prefs.getBoolean(KEY_SCREEN_OFF_MONITORING, true)
        set(value) = prefs.edit().putBoolean(KEY_SCREEN_OFF_MONITORING, value).apply()

    var wakeWordDesiredActive: Boolean
        get() = prefs.getBoolean(KEY_WAKE_WORD_ACTIVE_DESIRED, true)
        set(value) = prefs.edit().putBoolean(KEY_WAKE_WORD_ACTIVE_DESIRED, value).apply()

    var wakeUpSensitivity: String
        get() = prefs.getString(KEY_WAKE_UP_SENSITIVITY, "Normal") ?: "Normal"
        set(value) {
            val allowed = setOf("Low", "Normal", "High")
            val normalized = allowed.firstOrNull { it.equals(value.trim(), ignoreCase = true) } ?: "Normal"
            prefs.edit().putString(KEY_WAKE_UP_SENSITIVITY, normalized).apply()
        }

    var vadBargeInEnabled: Boolean
        get() = prefs.getBoolean(KEY_VAD_BARGE_IN_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_VAD_BARGE_IN_ENABLED, value).apply()

    var vadSensitivity: String
        get() = prefs.getString(KEY_VAD_SENSITIVITY, "Normal") ?: "Normal"
        set(value) {
            val allowed = setOf("Low", "Normal", "High")
            val normalized = allowed.firstOrNull { it.equals(value.trim(), ignoreCase = true) } ?: "Normal"
            prefs.edit().putString(KEY_VAD_SENSITIVITY, normalized).apply()
        }

    var dynamicIslandWidthDp: Int
        get() = prefs.getInt(KEY_DYNAMIC_ISLAND_WIDTH_DP, 160).coerceIn(116, 260)
        set(value) = prefs.edit().putInt(KEY_DYNAMIC_ISLAND_WIDTH_DP, value.coerceIn(116, 260)).apply()

    var dynamicIslandHeightDp: Int
        get() = prefs.getInt(KEY_DYNAMIC_ISLAND_HEIGHT_DP, 46).coerceIn(36, 72)
        set(value) = prefs.edit().putInt(KEY_DYNAMIC_ISLAND_HEIGHT_DP, value.coerceIn(36, 72)).apply()

    var isAutoAdSkipEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_AD_SKIP_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_AD_SKIP_ENABLED, value).apply()

    var isAutoRetryEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_RETRY_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_RETRY_ENABLED, value).apply()

    var isResumePendingTasksEnabled: Boolean
        get() = prefs.getBoolean(KEY_RESUME_PENDING_TASKS_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_RESUME_PENDING_TASKS_ENABLED, value).apply()

    var retryLimit: Int
        get() = prefs.getInt(KEY_RETRY_LIMIT, 3).coerceIn(1, 10)
        set(value) = prefs.edit().putInt(KEY_RETRY_LIMIT, value.coerceIn(1, 10)).apply()

    var retryDelaySec: Int
        get() = prefs.getInt(KEY_RETRY_DELAY_SEC, 5).coerceIn(2, 60)
        set(value) = prefs.edit().putInt(KEY_RETRY_DELAY_SEC, value.coerceIn(2, 60)).apply()

    var isWifiOnlyDownloadsEnabled: Boolean
        get() = prefs.getBoolean(KEY_WIFI_ONLY_DOWNLOADS, false)
        set(value) = prefs.edit().putBoolean(KEY_WIFI_ONLY_DOWNLOADS, value).apply()

    var isMobileDataAllowed: Boolean
        get() = prefs.getBoolean(KEY_MOBILE_DATA_ALLOWED, true)
        set(value) = prefs.edit().putBoolean(KEY_MOBILE_DATA_ALLOWED, value).apply()

    var livingOrbMainId: String
        get() = prefs.getString(KEY_LIVING_ORB_MAIN_ID, "orb_01_classic_blue_pulse") ?: "orb_01_classic_blue_pulse"
        set(value) = prefs.edit().putString(KEY_LIVING_ORB_MAIN_ID, value.ifBlank { "orb_01_classic_blue_pulse" }).apply()

    var livingOrbPinnedSatellitesJson: String
        get() = prefs.getString(KEY_LIVING_ORB_PINNED_SATELLITES, "[\"orb_21_memory_node\",\"orb_23_tool_agent_node\"]")
            ?: "[\"orb_21_memory_node\",\"orb_23_tool_agent_node\"]"
        set(value) = prefs.edit().putString(KEY_LIVING_ORB_PINNED_SATELLITES, value).apply()

    var livingOrbFavoritesJson: String
        get() = prefs.getString(KEY_LIVING_ORB_FAVORITES, "[\"orb_01_classic_blue_pulse\",\"orb_18_neural_mesh\",\"orb_20_knowledge_core\"]")
            ?: "[]"
        set(value) = prefs.edit().putString(KEY_LIVING_ORB_FAVORITES, value).apply()

    var isLivingOrbAutoOrchestrate: Boolean
        get() = prefs.getBoolean(KEY_LIVING_ORB_AUTO_ORCHESTRATE, true)
        set(value) = prefs.edit().putBoolean(KEY_LIVING_ORB_AUTO_ORCHESTRATE, value).apply()

    var livingOrbQuality: String
        get() = prefs.getString(KEY_LIVING_ORB_QUALITY, "balanced") ?: "balanced"
        set(value) = prefs.edit().putString(KEY_LIVING_ORB_QUALITY, value).apply()

    var livingOrbParticleDensity: Float
        get() = prefs.getFloat(KEY_LIVING_ORB_PARTICLE_DENSITY, 1.0f).coerceIn(0.25f, 1.5f)
        set(value) = prefs.edit().putFloat(KEY_LIVING_ORB_PARTICLE_DENSITY, value.coerceIn(0.25f, 1.5f)).apply()

    var livingOrbRotationSpeed: Float
        get() = prefs.getFloat(KEY_LIVING_ORB_ROTATION_SPEED, 1.0f).coerceIn(0.3f, 2.5f)
        set(value) = prefs.edit().putFloat(KEY_LIVING_ORB_ROTATION_SPEED, value.coerceIn(0.3f, 2.5f)).apply()

    var livingOrbPulseSpeed: Float
        get() = prefs.getFloat(KEY_LIVING_ORB_PULSE_SPEED, 1.0f).coerceIn(0.3f, 2.5f)
        set(value) = prefs.edit().putFloat(KEY_LIVING_ORB_PULSE_SPEED, value.coerceIn(0.3f, 2.5f)).apply()

    var livingOrbGlowIntensity: Float
        get() = prefs.getFloat(KEY_LIVING_ORB_GLOW_INTENSITY, 1.0f).coerceIn(0.2f, 2.0f)
        set(value) = prefs.edit().putFloat(KEY_LIVING_ORB_GLOW_INTENSITY, value.coerceIn(0.2f, 2.0f)).apply()

    var livingOrbSmoothness: Float
        get() = prefs.getFloat(KEY_LIVING_ORB_SMOOTHNESS, 1.0f).coerceIn(0.4f, 1.5f)
        set(value) = prefs.edit().putFloat(KEY_LIVING_ORB_SMOOTHNESS, value.coerceIn(0.4f, 1.5f)).apply()

    var isLivingOrbShowConnections: Boolean
        get() = prefs.getBoolean(KEY_LIVING_ORB_SHOW_CONNECTIONS, true)
        set(value) = prefs.edit().putBoolean(KEY_LIVING_ORB_SHOW_CONNECTIONS, value).apply()

    var livingOrbSatelliteCount: Int
        get() = prefs.getInt(KEY_LIVING_ORB_SATELLITE_COUNT, 4).coerceIn(1, 4)
        set(value) = prefs.edit().putInt(KEY_LIVING_ORB_SATELLITE_COUNT, value.coerceIn(1, 4)).apply()

    var isLivingOrbAudioReactivityEnabled: Boolean
        get() = prefs.getBoolean(KEY_LIVING_ORB_AUDIO_REACTIVITY, true)
        set(value) = prefs.edit().putBoolean(KEY_LIVING_ORB_AUDIO_REACTIVITY, value).apply()

    var isLivingOrbBackgroundEffectsEnabled: Boolean
        get() = prefs.getBoolean(KEY_LIVING_ORB_BG_EFFECTS, true)
        set(value) = prefs.edit().putBoolean(KEY_LIVING_ORB_BG_EFFECTS, value).apply()

    var isLivingOrbBatterySaverEnabled: Boolean
        get() = prefs.getBoolean(KEY_LIVING_ORB_BATTERY_SAVER, false)
        set(value) = prefs.edit().putBoolean(KEY_LIVING_ORB_BATTERY_SAVER, value).apply()

    var livingOrbCustomizationsJson: String
        get() = prefs.getString(KEY_LIVING_ORB_CUSTOMIZATIONS, "{}") ?: "{}"
        set(value) = prefs.edit().putString(KEY_LIVING_ORB_CUSTOMIZATIONS, value).apply()

    var livingOrbSelectedCombinationId: String?
        get() = prefs.getString(KEY_LIVING_ORB_COMBINATION_ID, null)
        set(value) {
            if (value.isNullOrBlank()) prefs.edit().remove(KEY_LIVING_ORB_COMBINATION_ID).apply()
            else prefs.edit().putString(KEY_LIVING_ORB_COMBINATION_ID, value).apply()
        }

    /**
     * When ON (true), exiting the app displays the synced Living 3D Multi-Orb floating overlay
     * and turns off the classic 2D Overlay Avatar. When OFF (false), the classic Overlay Avatar runs instead.
     */
    var isLivingOrbOverlayEnabled: Boolean
        get() = prefs.getBoolean(KEY_LIVING_ORB_OVERLAY_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_LIVING_ORB_OVERLAY_ENABLED, value).apply()

    /**
     * Size percentage (35..140, default 75%) applied strictly to the outside-app background
     * floating orb / avatar overlay. Leaves in-app orb and avatar preview unchanged.
     */
    var backgroundOverlayScalePercent: Int
        get() = prefs.getInt(KEY_BACKGROUND_OVERLAY_SCALE_PERCENT, 75).coerceIn(35, 140)
        set(value) = prefs.edit().putInt(KEY_BACKGROUND_OVERLAY_SCALE_PERCENT, value.coerceIn(35, 140)).apply()

    /**
     * When ON, taps and scroll gestures pass right through the outside-app floating orb
     * to underlying apps without being blocked.
     */
    var isBackgroundOverlayPassThrough: Boolean
        get() = prefs.getBoolean(KEY_BACKGROUND_OVERLAY_PASS_THROUGH, false)
        set(value) = prefs.edit().putBoolean(KEY_BACKGROUND_OVERLAY_PASS_THROUGH, value).apply()

    /**
     * When ON (default), saves standby wake-word call audio captures locally so the user
     * can play back what the offline model heard and inspect why wake triggers succeeded or failed.
     */
    var saveWakeWordCallAudioEnabled: Boolean
        get() = prefs.getBoolean(KEY_SAVE_WAKE_CALL_AUDIO_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_SAVE_WAKE_CALL_AUDIO_ENABLED, value).apply()

    /**
     * When ON (default), captures standby wake calls specifically when set as Default Assistant,
     * the app UI is completely closed (background), and wake-word detection is active.
     */
    var saveWakeAudioOnlyClosedAssistant: Boolean
        get() = prefs.getBoolean(KEY_SAVE_WAKE_AUDIO_ONLY_CLOSED_ASSISTANT, true)
        set(value) = prefs.edit().putBoolean(KEY_SAVE_WAKE_AUDIO_ONLY_CLOSED_ASSISTANT, value).apply()

    var wakeLastHeartbeatAtMs: Long
        get() = prefs.getLong(KEY_WAKE_LAST_HEARTBEAT_AT, 0L)
        set(value) = prefs.edit().putLong(KEY_WAKE_LAST_HEARTBEAT_AT, value).apply()

    var wakeLastTaskRemovedAtMs: Long
        get() = prefs.getLong(KEY_WAKE_LAST_TASK_REMOVED_AT, 0L)
        set(value) = prefs.edit().putLong(KEY_WAKE_LAST_TASK_REMOVED_AT, value).apply()

    var wakeLastStartReason: String
        get() = prefs.getString(KEY_WAKE_LAST_START_REASON, "") ?: ""
        set(value) = prefs.edit().putString(KEY_WAKE_LAST_START_REASON, value).apply()

    var aggressiveStandbyEnabled: Boolean
        get() = prefs.getBoolean(KEY_WAKE_AGGRESSIVE_STANDBY, true)
        set(value) = prefs.edit().putBoolean(KEY_WAKE_AGGRESSIVE_STANDBY, value).apply()

    var unlockForPrivateDataEnabled: Boolean
        get() = prefs.getBoolean(KEY_WAKE_UNLOCK_PRIVATE_DATA, true)
        set(value) = prefs.edit().putBoolean(KEY_WAKE_UNLOCK_PRIVATE_DATA, value).apply()

    var wakeRecordingRetentionDays: Int
        get() = prefs.getInt(KEY_WAKE_RECORDING_RETENTION_DAYS, 7).coerceIn(1, 90)
        set(value) = prefs.edit().putInt(KEY_WAKE_RECORDING_RETENTION_DAYS, value.coerceIn(1, 90)).apply()

    fun getOemChecklistDoneSet(): Set<String> =
        prefs.getStringSet(KEY_OEM_CHECKLIST_DONE, emptySet())?.toSet() ?: emptySet()

    fun isOemChecklistDone(stepId: String): Boolean =
        getOemChecklistDoneSet().contains(stepId)

    fun setOemChecklistDone(stepId: String, done: Boolean) {
        val updated = getOemChecklistDoneSet().toMutableSet()
        if (done) updated.add(stepId) else updated.remove(stepId)
        prefs.edit().putStringSet(KEY_OEM_CHECKLIST_DONE, updated).apply()
    }

    fun getWakeAttentionLastShownMs(cause: String): Long =
        prefs.getLong("$KEY_WAKE_ATTENTION_LAST_SHOWN_PREFIX$cause", 0L)

    fun setWakeAttentionLastShownMs(cause: String, timestampMs: Long) {
        prefs.edit().putLong("$KEY_WAKE_ATTENTION_LAST_SHOWN_PREFIX$cause", timestampMs).apply()
    }

    var aiRoutingMode: String
        get() = prefs.getString(KEY_AI_ROUTING_MODE, "auto") ?: "auto"
        set(value) = prefs.edit().putString(KEY_AI_ROUTING_MODE, value.ifBlank { "auto" }).apply()

    var activeOfflineLlmId: String
        get() = prefs.getString(KEY_ACTIVE_OFFLINE_LLM_ID, "") ?: ""
        set(value) = prefs.edit().putString(KEY_ACTIVE_OFFLINE_LLM_ID, value.trim()).apply()

    var activeOfflineSttId: String
        get() = prefs.getString(KEY_ACTIVE_OFFLINE_STT_ID, "") ?: ""
        set(value) = prefs.edit().putString(KEY_ACTIVE_OFFLINE_STT_ID, value.trim()).apply()

    var activeOfflineTtsBnId: String
        get() = prefs.getString(KEY_ACTIVE_OFFLINE_TTS_BN_ID, "") ?: ""
        set(value) = prefs.edit().putString(KEY_ACTIVE_OFFLINE_TTS_BN_ID, value.trim()).apply()

    var activeOfflineTtsEnId: String
        get() = prefs.getString(KEY_ACTIVE_OFFLINE_TTS_EN_ID, "") ?: ""
        set(value) = prefs.edit().putString(KEY_ACTIVE_OFFLINE_TTS_EN_ID, value.trim()).apply()

    var installedOfflineAssetsJson: String
        get() = prefs.getString(KEY_INSTALLED_OFFLINE_ASSETS_JSON, "[]") ?: "[]"
        set(value) = prefs.edit().putString(KEY_INSTALLED_OFFLINE_ASSETS_JSON, value.ifBlank { "[]" }).apply()

    var offlineUseGpu: Boolean
        get() = prefs.getBoolean(KEY_OFFLINE_USE_GPU, true)
        set(value) = prefs.edit().putBoolean(KEY_OFFLINE_USE_GPU, value).apply()

    var pausedAutomationCheckpointJson: String
        get() = prefs.getString(KEY_PAUSED_AUTOMATION_CHECKPOINT_JSON, "") ?: ""
        set(value) {
            if (value.isBlank()) prefs.edit().remove(KEY_PAUSED_AUTOMATION_CHECKPOINT_JSON).apply()
            else prefs.edit().putString(KEY_PAUSED_AUTOMATION_CHECKPOINT_JSON, value).apply()
        }

    /**
     * Auto-retention period in days for recorded Diagnostics voice audio clips (3 or 7 days; default 7).
     */
    var voiceDiagRetentionDays: Int
        get() = if (prefs.getInt(KEY_VOICE_DIAG_RETENTION_DAYS, 7) <= 3) 3 else 7
        set(value) {
            val normalized = if (value <= 3) 3 else 7
            prefs.edit().putInt(KEY_VOICE_DIAG_RETENTION_DAYS, normalized).apply()
        }
}
