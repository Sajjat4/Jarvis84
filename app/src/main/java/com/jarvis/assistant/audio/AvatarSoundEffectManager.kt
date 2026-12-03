package com.jarvis.assistant.audio

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.automation.session.AvatarState
import com.jarvis.assistant.automation.voice.VoiceResponseManager
import com.jarvis.assistant.background.JarvisConversationService
import com.jarvis.assistant.data.model.ConversationState

/**
 * Manages micro-interaction sound effects and haptic feedback for Overlay Avatar transitions.
 * Uses [SoundFeedbackPolicy] + studio-clean procedural [JarvisSoundEffects] earcons so overlay state
 * changes never overlap, blast noisy raw loops, or interrupt Gemini Live / user voice.
 */
object AvatarSoundEffectManager {
    private val policy = SoundFeedbackPolicy()

    fun playStateFeedback(context: Context, state: AvatarState) {
        val prefs = JarvisApp.instance.preferences

        // 1. Subtle Haptic Feedback on meaningful transitions (skip auto-reset to IDLE)
        if (prefs.isHapticFeedbackEnabled && state != AvatarState.IDLE) {
            triggerHaptic(context, state)
        }

        // 2. Semantic Earcon Policy Check
        val convState = JarvisConversationService.conversationState.value
        val cue = policy.evaluate(
            state = state,
            audioFeedbackEnabled = prefs.isAudioFeedbackEnabled,
            silentExecutionMode = prefs.isSilentExecutionMode,
            isLiveSpeakerActive = convState == ConversationState.SPEAKING,
            isTtsSpeaking = VoiceResponseManager.isTtsSpeaking.value,
            isUserSpeaking = convState == ConversationState.LISTENING
        )
        if (cue != SemanticSoundCue.NONE) {
            JarvisSoundEffects.playCue(cue)
        }
    }

    fun playCueDirectlyIfAllowed(cue: SemanticSoundCue) {
        val prefs = JarvisApp.instance.preferences
        if (!prefs.isAudioFeedbackEnabled || prefs.isSilentExecutionMode) return
        val convState = JarvisConversationService.conversationState.value
        if (convState == ConversationState.SPEAKING || VoiceResponseManager.isTtsSpeaking.value) return
        JarvisSoundEffects.playCue(cue)
    }

    fun resetPolicyForTests() {
        policy.reset()
    }

    private fun triggerHaptic(context: Context, state: AvatarState) {
        try {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            } ?: return

            if (!vibrator.hasVibrator()) return

            val effect = when (state) {
                AvatarState.SUCCESS -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK)
                    } else {
                        VibrationEffect.createOneShot(25, 120)
                    }
                }
                AvatarState.FAILED, AvatarState.ERROR -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        VibrationEffect.createPredefined(VibrationEffect.EFFECT_HEAVY_CLICK)
                    } else {
                        VibrationEffect.createOneShot(45, 200)
                    }
                }
                AvatarState.RETRYING, AvatarState.RECONNECTING, AvatarState.WARNING, AvatarState.WAITING -> {
                    VibrationEffect.createOneShot(18, 80)
                }
                else -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK)
                    } else {
                        VibrationEffect.createOneShot(12, 60)
                    }
                }
            }
            vibrator.vibrate(effect)
        } catch (_: Exception) {}
    }
}
