package com.jarvis.assistant.background

import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import android.util.Log

/**
 * Lightweight Android [RecognitionService] bridge paired with
 * [JarvisVoiceInteractionService] so OEMs validating voice interaction
 * components display JARVIS inside Default Digital Assistant settings.
 */
class JarvisRecognitionService : RecognitionService() {

    companion object {
        private const val TAG = "JarvisRecognitionSvc"
    }

    override fun onStartListening(recognizerIntent: Intent?, listener: Callback?) {
        Log.d(TAG, "onStartListening invoked")
        runCatching { listener?.readyForSpeech(Bundle()) }
    }

    override fun onStopListening(listener: Callback?) {
        Log.d(TAG, "onStopListening invoked")
        runCatching { listener?.endOfSpeech() }
    }

    override fun onCancel(listener: Callback?) {
        Log.d(TAG, "onCancel invoked")
        runCatching { listener?.error(SpeechRecognizer.ERROR_CLIENT) }
    }
}
