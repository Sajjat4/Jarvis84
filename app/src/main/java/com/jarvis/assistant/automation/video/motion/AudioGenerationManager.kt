package com.jarvis.assistant.automation.video.motion

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import com.jarvis.assistant.automation.video.motion.ai.MotionGraphicsAIManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.Locale
import kotlin.coroutines.resume

/**
 * Orchestrates Natural Voiceover Synthesis (Neural HD Android TTS or OpenRouter Audio AI),
 * SoundDesignEngine SFX & genre music synthesis, silence-trimmed tight scene timing recalibration,
 * user audio file replacement/deletion/import, and 5-track master mix WAV export.
 */
class AudioGenerationManager(private val context: Context) {

    companion object {
        private const val TAG = "AudioGenManager"
    }

    private var tts: TextToSpeech? = null
    private var isTtsInitialized = false

    private suspend fun ensureTts(): Boolean {
        if (isTtsInitialized && tts != null) return true
        return withTimeoutOrNull(9500L) {
            suspendCancellableCoroutine { continuation ->
                tts = TextToSpeech(context.applicationContext) { status ->
                    val ok = status == TextToSpeech.SUCCESS
                    isTtsInitialized = ok
                    if (!ok) {
                        Log.e(TAG, "Failed to initialize TextToSpeech engine")
                    }
                    if (continuation.isActive) {
                        continuation.resume(ok)
                    }
                }
            }
        } ?: false
    }

    fun shutdown() {
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (_: Exception) {
        } finally {
            tts = null
            isTtsInitialized = false
        }
    }

    /**
     * Full autonomous sound production for a MotionProjectBundle:
     * 1. Generates natural voiceovers & trims dead pauses so scene durations match speech tightly
     * 2. Generates genre-matched music stem + scene SFX stems + ambient stem
     * 3. Mixes all 5 audio lanes into master_mix.wav
     */
    suspend fun produceFullAudioDesign(
        bundle: MotionProjectBundle,
        audioDir: File,
        aiManager: MotionGraphicsAIManager? = null
    ): File = withContext(Dispatchers.IO) {
        if (!audioDir.exists()) audioDir.mkdirs()

        val sourceMasterFile = bundle.metadata.sourceAudioPath?.let { File(it) }?.takeIf { it.exists() && it.length() > 64L }
        val sourceInfo = bundle.videoSourceInfo
        val requestedTotalMs = when {
            bundle.metadata.inputMode == StudioInputMode.VIDEO_TO_VIDEO && sourceInfo != null ->
                sourceInfo.durationMs.coerceAtLeast(3000L)
            sourceMasterFile != null ->
                maxOf(bundle.scenes.sumOf { it.durationMs }, measureAudioDurationMs(sourceMasterFile)).coerceAtLeast(3000L)
            else -> (bundle.metadata.targetDurationSec.coerceAtLeast(3) * 1000L)
        }

        val voMeasuredDurationsMs = mutableMapOf<String, Long>()
        if (sourceMasterFile != null) {
            // Audio-Only / Video-to-Video source audio preserved cleanly
            for (scene in bundle.scenes) {
                scene.audioFilePath = null
            }
            enforceExactTimelineDuration(bundle, requestedTotalMs)
        } else {
            val measured = synthesizeSceneVoiceovers(
                scenes = bundle.scenes,
                audioDir = audioDir,
                language = bundle.metadata.language,
                voiceEngineMode = bundle.metadata.voiceEngineMode,
                aiVoiceName = bundle.metadata.aiVoiceName,
                aiManager = aiManager
            )
            voMeasuredDurationsMs.putAll(measured)
            // Keep requested video length intact: expand short scenes back up to requestedTotalMs,
            // only stretching requestedTotalMs if narration physically exceeds planned slots.
            val currentMinNeed = bundle.scenes.sumOf { s ->
                maxOf(s.durationMs, (voMeasuredDurationsMs[s.sceneId] ?: 0L) + 120L)
            }
            val finalTargetMs = maxOf(requestedTotalMs, currentMinNeed).coerceAtLeast(3000L)
            enforceExactTimelineDuration(bundle, finalTargetMs)
        }

        val totalDurationMs = bundle.scenes.sumOf { it.durationMs }.coerceAtLeast(requestedTotalMs)
        val direction = bundle.creativeDirection

        val musicFile = File(audioDir, "music_${direction.musicGenre.name.lowercase()}.wav")
        SoundDesignEngine.synthesizeGenreMusicWav(
            genre = direction.musicGenre,
            outputFile = musicFile,
            durationMs = totalDurationMs,
            bpm = direction.pacingBpm
        )

        val ambientFile = File(audioDir, "ambient_bed.wav")
        SoundDesignEngine.synthesizeAmbientWav(ambientFile, totalDurationMs)

        val sfxDir = File(audioDir, "sfx").apply { mkdirs() }
        val updatedClips = mutableListOf<AudioTrackClip>()
        val prevMap = bundle.audioTracks.associateBy { it.clipId }

        if (sourceMasterFile != null) {
            val prevMaster = prevMap["source_audio_master"]
            updatedClips.add(
                AudioTrackClip(
                    clipId = "source_audio_master",
                    trackRole = AudioTrackRole.VOICEOVER,
                    sceneId = null,
                    label = prevMaster?.label ?: "Uploaded Source Audio",
                    filePath = sourceMasterFile.absolutePath,
                    startMs = 0L,
                    durationMs = totalDurationMs,
                    volume = prevMaster?.volume ?: 1.12f,
                    fadeInMs = prevMaster?.fadeInMs ?: 20L,
                    fadeOutMs = prevMaster?.fadeOutMs ?: 140L,
                    eqPreset = prevMaster?.eqPreset ?: EqPreset.VOICE_CLARITY,
                    muted = prevMaster?.muted ?: false,
                    solo = prevMaster?.solo ?: false
                )
            )
        } else {
            for (scene in bundle.scenes) {
                val voId = "vo_${scene.sceneId}"
                val prev = prevMap[voId]
                val sceneAudioPath = scene.audioFilePath
                if (!sceneAudioPath.isNullOrBlank()) {
                    val clipDur = (voMeasuredDurationsMs[scene.sceneId] ?: measureAudioDurationMs(File(sceneAudioPath)))
                        .coerceIn(300L, scene.durationMs)
                    updatedClips.add(
                        AudioTrackClip(
                            clipId = voId,
                            trackRole = AudioTrackRole.VOICEOVER,
                            sceneId = scene.sceneId,
                            label = "VO: ${scene.title}",
                            filePath = scene.audioFilePath,
                            startMs = scene.startMs,
                            durationMs = clipDur,
                            volume = prev?.volume ?: 1.10f,
                            fadeInMs = prev?.fadeInMs ?: 20L,
                            fadeOutMs = prev?.fadeOutMs ?: 35L,
                            eqPreset = prev?.eqPreset ?: EqPreset.VOICE_CLARITY,
                            muted = prev?.muted ?: false,
                            solo = prev?.solo ?: false
                        )
                    )
                }
            }
        }

        val prevMusic = prevMap["music_main_bed"]
        val defaultMusicVol = if (sourceMasterFile != null) 0.22f else 0.48f
        updatedClips.add(
            AudioTrackClip(
                clipId = "music_main_bed",
                trackRole = AudioTrackRole.MUSIC,
                label = "${direction.musicGenre.displayName} (${direction.pacingBpm} BPM)",
                filePath = musicFile.absolutePath,
                startMs = 0L,
                durationMs = totalDurationMs,
                volume = prevMusic?.volume ?: defaultMusicVol,
                fadeInMs = prevMusic?.fadeInMs ?: 400L,
                fadeOutMs = prevMusic?.fadeOutMs ?: 900L,
                loop = true,
                duckUnderVoiceover = prevMusic?.duckUnderVoiceover ?: true,
                eqPreset = prevMusic?.eqPreset ?: EqPreset.WARM_BASS,
                muted = prevMusic?.muted ?: false,
                solo = prevMusic?.solo ?: false
            )
        )

        for ((idx, scene) in bundle.scenes.withIndex()) {
            val sfxPreset = scene.sfxPresetId?.let { SfxLibraryCatalog.getById(it) }
            if (sfxPreset != null || scene.sfxKind != SfxKind.NONE) {
                val presetKey = sfxPreset?.id ?: "sfx_${scene.sfxKind.name.lowercase()}"
                val entryFile = File(sfxDir, "$presetKey.wav")
                if (!entryFile.exists()) {
                    if (sfxPreset != null) {
                        SfxLibraryCatalog.synthesizePresetToWav(sfxPreset, entryFile)
                    } else {
                        SoundDesignEngine.synthesizeSfxWav(scene.sfxKind, entryFile, 750L)
                    }
                }
                val entryId = "sfx_entry_${scene.sceneId}"
                val prevEntry = prevMap[entryId]
                val sfxDur = sfxPreset?.durationMs ?: 750L
                updatedClips.add(
                    AudioTrackClip(
                        clipId = entryId,
                        trackRole = AudioTrackRole.SFX,
                        sceneId = scene.sceneId,
                        label = "${sfxPreset?.name ?: scene.sfxKind.displayName} (${scene.title})",
                        filePath = entryFile.absolutePath,
                        startMs = scene.startMs,
                        durationMs = sfxDur,
                        volume = prevEntry?.volume ?: 0.58f,
                        fadeInMs = 15L,
                        fadeOutMs = 120L,
                        eqPreset = prevEntry?.eqPreset ?: EqPreset.CRISP_AIR,
                        muted = prevEntry?.muted ?: false,
                        solo = prevEntry?.solo ?: false
                    )
                )
            }
            if (idx < bundle.scenes.size - 1) {
                val transKind = mapTransitionToSfx(scene.transitionSpec.type)
                val transFile = File(sfxDir, "sfx_${transKind.name.lowercase()}.wav")
                if (!transFile.exists()) {
                    SoundDesignEngine.synthesizeSfxWav(transKind, transFile, 550L)
                }
                val transId = "sfx_trans_${scene.sceneId}"
                val prevTrans = prevMap[transId]
                val transStart = (scene.endMs - scene.transitionSpec.durationMs).coerceAtLeast(0L)
                updatedClips.add(
                    AudioTrackClip(
                        clipId = transId,
                        trackRole = AudioTrackRole.SFX,
                        sceneId = scene.sceneId,
                        label = "Transition ${scene.transitionSpec.type.displayName}",
                        filePath = transFile.absolutePath,
                        startMs = transStart,
                        durationMs = 550L,
                        volume = prevTrans?.volume ?: 0.45f,
                        fadeInMs = 15L,
                        fadeOutMs = 100L,
                        eqPreset = prevTrans?.eqPreset ?: EqPreset.CRISP_AIR,
                        muted = prevTrans?.muted ?: false,
                        solo = prevTrans?.solo ?: false
                    )
                )
            }
        }

        val prevAmb = prevMap["ambient_atmosphere"]
        updatedClips.add(
            AudioTrackClip(
                clipId = "ambient_atmosphere",
                trackRole = AudioTrackRole.AMBIENT,
                label = "Studio Atmosphere Bed",
                filePath = ambientFile.absolutePath,
                startMs = 0L,
                durationMs = totalDurationMs,
                volume = prevAmb?.volume ?: 0.14f,
                fadeInMs = 500L,
                fadeOutMs = 700L,
                loop = true,
                duckUnderVoiceover = prevAmb?.duckUnderVoiceover ?: true,
                eqPreset = prevAmb?.eqPreset ?: EqPreset.FLAT,
                muted = prevAmb?.muted ?: false,
                solo = prevAmb?.solo ?: false
            )
        )

        for (extra in bundle.audioTracks.filter { it.trackRole == AudioTrackRole.EXTRA }) {
            updatedClips.add(extra)
        }

        bundle.audioTracks = updatedClips

        val masterFile = File(audioDir, "master_mix.wav")
        SoundDesignEngine.mixTracksToMasterWav(updatedClips, masterFile, totalDurationMs)
        bundle.metadata.masterAudioPath = masterFile.absolutePath
        bundle.metadata.targetDurationSec = (totalDurationMs / 1000L).toInt().coerceAtLeast(1)

        masterFile
    }

    /**
     * Re-mixes bundle audio tracks after user tweaks track volumes, EQ, ducking, deletes/replaces clips, or changes genre.
     */
    suspend fun remixAudioTracks(bundle: MotionProjectBundle, audioDir: File): File = withContext(Dispatchers.IO) {
        if (!audioDir.exists()) audioDir.mkdirs()
        recalibrateTimelineAfterAudio(bundle)
        val totalDurationMs = bundle.scenes.sumOf { it.durationMs }.coerceAtLeast(3000L)
        val direction = bundle.creativeDirection

        val musicClip = bundle.audioTracks.firstOrNull { it.trackRole == AudioTrackRole.MUSIC }
        if (musicClip != null) {
            val expectedMusicFile = File(audioDir, "music_${direction.musicGenre.name.lowercase()}.wav")
            val musicPath = musicClip.filePath
            if (musicPath.isNullOrBlank() ||
                (musicPath.contains("music_") && !musicPath.contains("custom_"))
            ) {
                if (!expectedMusicFile.exists() || musicClip.filePath != expectedMusicFile.absolutePath) {
                    SoundDesignEngine.synthesizeGenreMusicWav(direction.musicGenre, expectedMusicFile, totalDurationMs, direction.pacingBpm)
                    musicClip.filePath = expectedMusicFile.absolutePath
                    musicClip.label = "${direction.musicGenre.displayName} (${direction.pacingBpm} BPM)"
                }
            }
            musicClip.durationMs = totalDurationMs
        }

        val ambientClip = bundle.audioTracks.firstOrNull { it.trackRole == AudioTrackRole.AMBIENT }
        if (ambientClip != null) {
            ambientClip.durationMs = totalDurationMs
        }

        val masterFile = File(audioDir, "master_mix.wav")
        SoundDesignEngine.mixTracksToMasterWav(bundle.audioTracks, masterFile, totalDurationMs)
        bundle.metadata.masterAudioPath = masterFile.absolutePath
        bundle.metadata.targetDurationSec = (totalDurationMs / 1000L).toInt().coerceAtLeast(1)
        masterFile
    }

    /**
     * Replaces any existing AudioTrackClip (voiceover, music, SFX, or custom) with user-picked audio file.
     * Supports MP3, M4A, AAC, OGG, WAV via MediaCodec decoder -> 44.1kHz mono WAV.
     */
    suspend fun replaceAudioClipFromUri(
        bundle: MotionProjectBundle,
        clipId: String,
        uri: Uri,
        audioDir: File,
        customDisplayName: String? = null
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val clip = bundle.audioTracks.firstOrNull { it.clipId == clipId }
            ?: return@withContext false to "Audio clip not found"
        val destWav = File(audioDir, "custom_${clipId}_${System.currentTimeMillis()}.wav")
        val ok = AudioImportDecoder.decodeUriToWav(context, uri, destWav)
        if (!ok || !destWav.exists()) {
            return@withContext false to "Could not decode selected audio file."
        }
        val measuredMs = measureAudioDurationMs(destWav).coerceAtLeast(500L)
        clip.filePath = destWav.absolutePath
        clip.durationMs = measuredMs
        clip.trimStartMs = 0L
        clip.muted = false
        if (!customDisplayName.isNullOrBlank()) {
            clip.label = customDisplayName
        }

        // If replacing a scene voiceover, sync scene audio & duration tightly
        if (clip.trackRole == AudioTrackRole.VOICEOVER && !clip.sceneId.isNullOrBlank()) {
            val scene = bundle.scenes.firstOrNull { it.sceneId == clip.sceneId }
            if (scene != null) {
                val trimmedMs = SoundDesignEngine.trimWavSilenceFile(destWav, threshold = 220, keepPadSamples = 1100)
                    .takeIf { it > 400L } ?: measuredMs
                scene.audioFilePath = destWav.absolutePath
                scene.durationMs = (trimmedMs + 60L).coerceAtLeast(1000L)
                clip.durationMs = trimmedMs
                recalibrateTimelineAfterAudio(bundle)
                syncClipOffsetsToScenes(bundle)
            }
        }

        remixAudioTracks(bundle, audioDir)
        true to "Audio replaced & master mix updated"
    }

    /**
     * Replaces a specific scene's voiceover directly (e.g. from Scene Editor Dialog), creating the clip if deleted earlier.
     */
    suspend fun replaceSceneVoiceoverFromUri(
        bundle: MotionProjectBundle,
        sceneId: String,
        uri: Uri,
        audioDir: File,
        customName: String? = null
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val scene = bundle.scenes.firstOrNull { it.sceneId == sceneId }
            ?: return@withContext false to "Scene not found"
        val voId = "vo_$sceneId"
        if (bundle.audioTracks.none { it.clipId == voId }) {
            bundle.audioTracks.add(
                0,
                AudioTrackClip(
                    clipId = voId,
                    trackRole = AudioTrackRole.VOICEOVER,
                    sceneId = sceneId,
                    label = customName ?: "VO: ${scene.title}",
                    startMs = scene.startMs,
                    durationMs = scene.durationMs,
                    volume = 1.08f,
                    fadeInMs = 35L,
                    fadeOutMs = 60L,
                    eqPreset = EqPreset.VOICE_CLARITY
                )
            )
        }
        replaceAudioClipFromUri(bundle, voId, uri, audioDir, customName)
    }

    /**
     * Deletes an AudioTrackClip completely and re-mixes master_mix.wav cleanly.
     */
    suspend fun deleteAudioClip(
        bundle: MotionProjectBundle,
        clipId: String,
        audioDir: File
    ): Boolean = withContext(Dispatchers.IO) {
        val removed = bundle.audioTracks.firstOrNull { it.clipId == clipId } ?: return@withContext false
        bundle.audioTracks.removeAll { it.clipId == clipId }
        if (removed.trackRole == AudioTrackRole.VOICEOVER && !removed.sceneId.isNullOrBlank()) {
            bundle.scenes.firstOrNull { it.sceneId == removed.sceneId }?.audioFilePath = null
        }
        remixAudioTracks(bundle, audioDir)
        true
    }

    /**
     * Adds an arbitrary user audio track (voice recording, custom song, or sound effect) at the desired timestamp.
     */
    suspend fun addCustomAudioClipFromUri(
        bundle: MotionProjectBundle,
        role: AudioTrackRole,
        label: String,
        startMs: Long,
        uri: Uri,
        audioDir: File
    ): AudioTrackClip? = withContext(Dispatchers.IO) {
        val clipId = "custom_${role.name.lowercase()}_${System.currentTimeMillis()}"
        val destWav = File(audioDir, "$clipId.wav")
        if (!AudioImportDecoder.decodeUriToWav(context, uri, destWav)) return@withContext null
        val durMs = measureAudioDurationMs(destWav).coerceAtLeast(500L)
        val clip = AudioTrackClip(
            clipId = clipId,
            trackRole = role,
            label = label.ifBlank { "Custom ${role.displayName}" },
            filePath = destWav.absolutePath,
            startMs = startMs.coerceAtLeast(0L),
            durationMs = durMs,
            volume = if (role == AudioTrackRole.MUSIC) 0.55f else 1.0f,
            loop = role == AudioTrackRole.MUSIC || role == AudioTrackRole.AMBIENT,
            duckUnderVoiceover = role == AudioTrackRole.MUSIC || role == AudioTrackRole.AMBIENT,
            eqPreset = if (role == AudioTrackRole.VOICEOVER) EqPreset.VOICE_CLARITY else EqPreset.FLAT
        )
        bundle.audioTracks.add(clip)
        remixAudioTracks(bundle, audioDir)
        clip
    }

    private suspend fun synthesizeSceneVoiceovers(
        scenes: List<StoryboardScene>,
        audioDir: File,
        language: String,
        voiceEngineMode: VoiceEngineMode,
        aiVoiceName: String,
        aiManager: MotionGraphicsAIManager?
    ): Map<String, Long> {
        val measuredMap = mutableMapOf<String, Long>()
        if (voiceEngineMode == VoiceEngineMode.SILENT_NO_VO) {
            for (scene in scenes) {
                scene.audioFilePath = null
            }
            return measuredMap
        }

        val audioAiModel = if (
            voiceEngineMode == VoiceEngineMode.OPENROUTER_AI_VOICE &&
            aiManager?.config?.primaryProvider?.supportsOpenRouterModalities == true
        ) {
            aiManager.modelRepository.findAudioOutputModel()
        } else {
            null
        }

        val ttsReady = ensureTts()
        val isBn = language.equals("bn", ignoreCase = true) || language.contains("bengali", true)
        val targetLocale = if (isBn) Locale("bn", "BD") else Locale.US

        val activeTts = tts
        if (ttsReady && activeTts != null) {
            try {
                configureNaturalTtsVoice(activeTts, targetLocale)
            } catch (e: Exception) {
                Log.w(TAG, "Setting TTS voice warning: ${e.message}")
            }
        }

        for (scene in scenes) {
            val audioFile = File(audioDir, "${scene.sceneId}.wav")
            var synthesized = false

            // 1. Try OpenRouter Natural AI Voice if requested and supported by an audio model
            if (!synthesized && audioAiModel != null && aiManager != null && scene.voiceoverText.isNotBlank()) {
                val aiRes = aiManager.client.generateSpeechWav(
                    modelId = audioAiModel,
                    text = scene.voiceoverText,
                    voice = aiVoiceName,
                    language = language
                )
                aiRes.onSuccess { bytes ->
                    if (bytes.size > 128) {
                        audioFile.writeBytes(bytes)
                        synthesized = SoundDesignEngine.readWavSamples(audioFile) != null
                    }
                }
            }

            // 2. Fallback or primary: Neural HD Android TTS spoken naturally by sentence chunks
            if (!synthesized && ttsReady && tts != null && scene.voiceoverText.isNotBlank()) {
                synthesized = synthesizeNaturalSpeechToFile(scene.voiceoverText, audioFile)
            }

            if (synthesized && audioFile.exists() && audioFile.length() > 120L) {
                val trimmedMs = SoundDesignEngine.trimWavSilenceFile(audioFile, threshold = 220, keepPadSamples = 1100)
                    .takeIf { it > 350L } ?: measureAudioDurationMs(audioFile)
                scene.audioFilePath = audioFile.absolutePath
                measuredMap[scene.sceneId] = trimmedMs
                // Never shrink planned scene duration below requested budget; only expand if speech exceeds slot
                if (trimmedMs + 120L > scene.durationMs) {
                    scene.durationMs = trimmedMs + 120L
                }
            } else {
                if (audioFile.exists()) audioFile.delete()
                scene.audioFilePath = null
            }
        }
        return measuredMap
    }

    private fun configureNaturalTtsVoice(engine: TextToSpeech, targetLocale: Locale) {
        val voices = runCatching { engine.voices }.getOrNull().orEmpty()
        val langPrefix = targetLocale.language.lowercase()

        val matching = voices.filter { v ->
            !v.isNetworkConnectionRequired &&
                v.locale.language.equals(langPrefix, ignoreCase = true)
        }
        val fallbackAny = voices.filter { v -> v.locale.language.equals(langPrefix, ignoreCase = true) }

        val pool = matching.ifEmpty { fallbackAny }
        val nonRoboticPool = pool.filter { v ->
            val lower = v.name.lowercase()
            !lower.contains("espeak") && !lower.contains("pico") && !lower.contains("robot")
        }.ifEmpty { pool }
        val bestVoice: Voice? = nonRoboticPool.maxWithOrNull(
            compareBy<Voice> { it.quality }
                .thenBy { if (it.name.contains("neural", true) || it.name.contains("wavenet", true) || it.name.contains("x-", true)) 1 else 0 }
                .thenBy { if (it.locale.country.equals(targetLocale.country, true)) 1 else 0 }
                .thenBy { if (!it.isNetworkConnectionRequired) 1 else 0 }
        )

        if (bestVoice != null) {
            engine.voice = bestVoice
        } else {
            val available = engine.isLanguageAvailable(targetLocale)
            if (available == TextToSpeech.LANG_AVAILABLE || available == TextToSpeech.LANG_COUNTRY_AVAILABLE) {
                engine.language = targetLocale
            } else {
                engine.language = Locale.US
            }
        }
        // Natural engaging human storytelling narration pace & warm pitch
        engine.setSpeechRate(1.07f)
        engine.setPitch(1.01f)
    }

    private suspend fun synthesizeNaturalSpeechToFile(text: String, outputFile: File): Boolean {
        val sentences = splitIntoNaturalClauses(text)
        if (sentences.size <= 1) {
            return synthesizeSpeechChunk(text, outputFile)
        }
        val chunks = mutableListOf<ShortArray>()
        for ((idx, sentence) in sentences.withIndex()) {
            val chunkFile = File(outputFile.parentFile, "${outputFile.nameWithoutExtension}_part$idx.wav")
            val ok = synthesizeSpeechChunk(sentence, chunkFile)
            if (ok) {
                val samples = SoundDesignEngine.readWavSamples(chunkFile)
                if (samples != null && samples.isNotEmpty()) {
                    chunks.add(SoundDesignEngine.trimWavSilence(samples, threshold = 220, keepPadSamples = 1000))
                }
            }
            chunkFile.delete()
        }
        if (chunks.isEmpty()) {
            return synthesizeSpeechChunk(text, outputFile)
        }
        val merged = SoundDesignEngine.concatenateWavSamples(chunks, gapSamples = 1350)
        return SoundDesignEngine.writeWavFile(outputFile, merged, SoundDesignEngine.SAMPLE_RATE)
    }

    internal fun splitIntoNaturalClauses(text: String): List<String> {
        val raw = text.split(Regex("(?<=[।.!?])\\s+"))
            .map { it.trim() }
            .filter { it.isNotBlank() }
        return if (raw.isEmpty()) listOf(text.trim()) else raw
    }

    private fun syncClipOffsetsToScenes(bundle: MotionProjectBundle) {
        val sceneMap = bundle.scenes.associateBy { it.sceneId }
        for (clip in bundle.audioTracks) {
            val sc = clip.sceneId?.let { sceneMap[it] } ?: continue
            when {
                clip.clipId.startsWith("vo_") -> clip.startMs = sc.startMs
                clip.clipId.startsWith("sfx_entry_") -> clip.startMs = sc.startMs
                clip.clipId.startsWith("sfx_trans_") -> clip.startMs = (sc.endMs - sc.transitionSpec.durationMs).coerceAtLeast(0L)
            }
        }
    }

    /**
     * Ensures scene startMs/endMs and nested TimelineLayer endOffsetMs stay contiguous and exact.
     */
    fun recalibrateTimelineAfterAudio(bundle: MotionProjectBundle) {
        var cursorMs = 0L
        for (scene in bundle.scenes) {
            val prevEnd = scene.durationMs
            val dur = scene.durationMs.coerceAtLeast(950L)
            scene.startMs = cursorMs
            scene.durationMs = dur
            scene.endMs = cursorMs + dur
            for (layer in scene.layers) {
                if (layer.endOffsetMs <= 0L || layer.endOffsetMs >= prevEnd - 80L || layer.endOffsetMs > dur) {
                    layer.endOffsetMs = dur
                }
            }
            cursorMs += dur
        }
    }

    /**
     * Module 8 Exact Duration Enforcement: scales scenes cleanly to equal targetTotalMs with 0ms gap.
     */
    fun enforceExactTimelineDuration(bundle: MotionProjectBundle, targetTotalMs: Long) {
        if (bundle.scenes.isEmpty() || targetTotalMs <= 0L) return
        val safeTarget = targetTotalMs.coerceAtLeast(bundle.scenes.size * 950L)
        val currentTotal = bundle.scenes.sumOf { it.durationMs.coerceAtLeast(950L) }.coerceAtLeast(1L)
        var cursorMs = 0L
        var assigned = 0L
        for (i in bundle.scenes.indices) {
            val s = bundle.scenes[i]
            val newDur = if (i == bundle.scenes.lastIndex) {
                (safeTarget - assigned).coerceAtLeast(950L)
            } else {
                ((s.durationMs.coerceAtLeast(950L).toDouble() / currentTotal.toDouble()) * safeTarget)
                    .toLong()
                    .coerceAtLeast(950L)
            }
            val oldDur = s.durationMs.coerceAtLeast(1L)
            s.startMs = cursorMs
            s.durationMs = newDur
            s.endMs = cursorMs + newDur
            for (layer in s.layers) {
                if (layer.endOffsetMs <= 0L || layer.endOffsetMs >= oldDur - 120L) {
                    layer.endOffsetMs = newDur
                } else {
                    layer.endOffsetMs = layer.endOffsetMs.coerceAtMost(newDur)
                }
                layer.startOffsetMs = layer.startOffsetMs.coerceIn(0L, (newDur - 150L).coerceAtLeast(0L))
            }
            cursorMs += newDur
            assigned += newDur
        }
    }

    fun measureWavOrAudioDurationMs(file: File): Long = measureAudioDurationMs(file)

    private fun mapTransitionToSfx(type: TransitionType15): SfxKind = when (type) {
        TransitionType15.GLITCH -> SfxKind.DIGITAL_BEEP
        TransitionType15.LIGHT_SWEEP, TransitionType15.FLASH -> SfxKind.RISER_BUILD
        TransitionType15.WHIP_PAN, TransitionType15.DIRECTIONAL_WIPE -> SfxKind.SWISH
        TransitionType15.CINEMATIC_CAMERA, TransitionType15.ZOOM -> SfxKind.TRANSITION_SWELL
        else -> SfxKind.WHOOSH
    }

    private suspend fun synthesizeSpeechChunk(text: String, outputFile: File): Boolean =
        withTimeoutOrNull(14000L) {
            suspendCancellableCoroutine { cont ->
                val utteranceId = "utt_${System.nanoTime()}"
                val params = Bundle()

                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) {}
                    override fun onDone(id: String?) {
                        if (id == utteranceId && cont.isActive) cont.resume(true)
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(id: String?) {
                        if (id == utteranceId && cont.isActive) cont.resume(false)
                    }

                    override fun onError(id: String?, errorCode: Int) {
                        if (id == utteranceId && cont.isActive) cont.resume(false)
                    }
                })

                val result = tts?.synthesizeToFile(text, params, outputFile, utteranceId)
                if (result != TextToSpeech.SUCCESS && cont.isActive) {
                    cont.resume(false)
                }
            }
        } ?: false

    private fun measureAudioDurationMs(file: File): Long {
        if (!file.exists()) return 0L
        SoundDesignEngine.readWavSamples(file)?.let { samples ->
            if (samples.isNotEmpty()) {
                return (samples.size * 1000L) / SoundDesignEngine.SAMPLE_RATE
            }
        }
        return try {
            val mmr = MediaMetadataRetriever()
            mmr.setDataSource(file.absolutePath)
            val dur = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            mmr.release()
            dur
        } catch (_: Exception) {
            0L
        }
    }
}
