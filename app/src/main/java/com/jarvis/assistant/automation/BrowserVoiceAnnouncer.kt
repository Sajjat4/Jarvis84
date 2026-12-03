package com.jarvis.assistant.automation

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import com.jarvis.assistant.automation.voice.VoiceResponseManager
import com.jarvis.assistant.automation.voice.VoiceResponseType
import java.util.Locale
import java.util.UUID

/**
 * Speaks Smart Browser events cleanly through JARVIS's centralized VoiceResponseManager when the
 * live voice service is active, and falls back to local Android TextToSpeech when opened standalone.
 */
class BrowserVoiceAnnouncer(context: Context) {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val sessionId = "browser_${UUID.randomUUID().toString().take(8)}"

    @Volatile
    private var localTts: TextToSpeech? = null

    @Volatile
    private var ttsReady = false

    @Volatile
    private var pendingUtterance: String? = null

    fun speak(
        text: String,
        type: VoiceResponseType = VoiceResponseType.ACKNOWLEDGEMENT,
        taskId: String = "smart_browser",
        responseId: String = "browser_${type.name}_${System.nanoTime()}"
    ) {
        val clean = text.trim()
        if (clean.isEmpty()) return

        if (VoiceResponseManager.hasAttachedBackend()) {
            VoiceResponseManager.enqueue(
                taskId = taskId,
                sessionId = sessionId,
                text = clean,
                type = type,
                responseId = responseId
            )
            return
        }

        speakWithLocalTts(clean)
    }

    private fun speakWithLocalTts(text: String) {
        mainHandler.post {
            val engine = localTts
            if (engine != null && ttsReady) {
                runCatching {
                    engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, "jarvis_browser_${System.nanoTime()}")
                }
                return@post
            }
            pendingUtterance = text
            if (localTts == null) {
                localTts = TextToSpeech(appContext) { status ->
                    if (status == TextToSpeech.SUCCESS) {
                        val tts = localTts ?: return@TextToSpeech
                        val bangla = Locale.forLanguageTag("bn-BD")
                        val langResult = tts.setLanguage(bangla)
                        if (langResult == TextToSpeech.LANG_MISSING_DATA ||
                            langResult == TextToSpeech.LANG_NOT_SUPPORTED
                        ) {
                            tts.setLanguage(Locale.US)
                        }
                        ttsReady = true
                        pendingUtterance?.let { queued ->
                            pendingUtterance = null
                            runCatching {
                                tts.speak(queued, TextToSpeech.QUEUE_FLUSH, null, "jarvis_browser_init")
                            }
                        }
                    }
                }
            }
        }
    }

    fun release() {
        mainHandler.post {
            pendingUtterance = null
            ttsReady = false
            runCatching {
                localTts?.stop()
                localTts?.shutdown()
            }
            localTts = null
        }
    }
}
