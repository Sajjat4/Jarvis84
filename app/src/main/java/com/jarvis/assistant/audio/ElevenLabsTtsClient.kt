package com.jarvis.assistant.audio

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class ElevenLabsAlignmentResult(
    val audioBytes: ByteArray,
    val characters: List<String>,
    val startTimesSec: List<Double>,
    val endTimesSec: List<Double>
)

/**
 * ElevenLabs `/with-timestamps` REST client producing PCM 24kHz audio + character-level
 * start/end timestamps for word & sentence highlight synchronization.
 */
object ElevenLabsTtsClient {

    private const val DEFAULT_VOICE_ID = "21m00Tcm4TlvDq8ikWAM" // Rachel
    private val client = com.jarvis.assistant.network.HttpClientProvider.newBuilder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    suspend fun synthesizeWithTimestamps(
        text: String,
        apiKey: String,
        voiceId: String = DEFAULT_VOICE_ID
    ): ElevenLabsAlignmentResult? = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        val cleanText = text.trim()
        if (cleanKey.isBlank() || cleanText.isBlank()) return@withContext null

        val resolvedVoice = voiceId.trim().ifBlank { DEFAULT_VOICE_ID }
        val url = "https://api.elevenlabs.io/v1/text-to-speech/$resolvedVoice/with-timestamps?output_format=pcm_24000"

        val bodyJson = JSONObject().apply {
            put("text", cleanText)
            put("model_id", "eleven_multilingual_v2")
        }.toString()

        val request = Request.Builder()
            .url(url)
            .addHeader("xi-api-key", cleanKey)
            .addHeader("Content-Type", "application/json")
            .post(bodyJson.toRequestBody("application/json".toMediaType()))
            .build()

        runCatching {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val raw = response.body?.string().orEmpty()
                if (raw.isBlank()) return@use null
                parseResponseJson(raw)
            }
        }.getOrNull()
    }

    fun parseResponseJson(rawJson: String): ElevenLabsAlignmentResult? {
        val root = runCatching { JSONObject(rawJson) }.getOrNull() ?: return null
        val audioB64 = root.optString("audio_base64", "")
        if (audioB64.isBlank()) return null
        val audioBytes = runCatching { Base64.decode(audioB64, Base64.DEFAULT) }.getOrNull() ?: return null

        val alignment = root.optJSONObject("alignment")
            ?: root.optJSONObject("normalized_alignment")
            ?: return ElevenLabsAlignmentResult(audioBytes, emptyList(), emptyList(), emptyList())

        val charsArr = alignment.optJSONArray("characters")
        val startsArr = alignment.optJSONArray("character_start_times_seconds")
        val endsArr = alignment.optJSONArray("character_end_times_seconds")

        val chars = mutableListOf<String>()
        val starts = mutableListOf<Double>()
        val ends = mutableListOf<Double>()

        if (charsArr != null && startsArr != null && endsArr != null) {
            val count = minOf(charsArr.length(), startsArr.length(), endsArr.length())
            for (i in 0 until count) {
                chars += charsArr.optString(i, "")
                starts += startsArr.optDouble(i, 0.0)
                ends += endsArr.optDouble(i, 0.0)
            }
        }
        return ElevenLabsAlignmentResult(audioBytes, chars, starts, ends)
    }
}
