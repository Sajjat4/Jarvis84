package com.jarvis.assistant.wake

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import com.jarvis.assistant.audio.AudioUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

data class WakePlaybackState(
    val activeRecordId: String? = null,
    val isPlaying: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val boostEnabled: Boolean = false
)

/**
 * Lightweight PCM16 16kHz Mono WAV player backed by [AudioTrack] with optional 2.5x playback
 * boost so users can clearly hear faint or muffled background mic captures.
 */
object WakeCallAudioPlayer {

    private val playerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _playbackState = MutableStateFlow(WakePlaybackState())
    val playbackState: StateFlow<WakePlaybackState> = _playbackState.asStateFlow()

    @Volatile
    private var playJob: Job? = null

    @Volatile
    private var boostVolume: Boolean = false

    fun setBoostEnabled(enabled: Boolean) {
        boostVolume = enabled
        _playbackState.value = _playbackState.value.copy(boostEnabled = enabled)
    }

    fun playOrToggle(context: Context, record: WakeCallCaptureRecord) {
        val current = _playbackState.value
        if (current.activeRecordId == record.id && current.isPlaying) {
            stop()
            return
        }
        val wavFile = WakeCallRecordingStore.resolveAudioFile(context, record) ?: return
        startPlayback(record.id, wavFile, record.durationMs)
    }

    private fun startPlayback(recordId: String, wavFile: File, expectedDurationMs: Long) {
        stop()
        val pcm = WavFileCodec.readPcm16Payload(wavFile)
        if (pcm.isEmpty()) return

        val sampleRate = WavFileCodec.DEFAULT_SAMPLE_RATE
        val bytesPerMs = (sampleRate * 2) / 1000 // 32 bytes/ms
        val totalDurationMs = if (expectedDurationMs > 0L) expectedDurationMs else (pcm.size / bytesPerMs).toLong().coerceAtLeast(100L)

        _playbackState.value = WakePlaybackState(
            activeRecordId = recordId,
            isPlaying = true,
            positionMs = 0L,
            durationMs = totalDurationMs,
            boostEnabled = boostVolume
        )

        playJob = playerScope.launch {
            var track: AudioTrack? = null
            try {
                val minBuf = AudioTrack.getMinBufferSize(
                    sampleRate,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(4096)

                track = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    AudioTrack.Builder()
                        .setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build()
                        )
                        .setAudioFormat(
                            AudioFormat.Builder()
                                .setSampleRate(sampleRate)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .build()
                        )
                        .setBufferSizeInBytes(minBuf * 2)
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .build()
                } else {
                    @Suppress("DEPRECATION")
                    AudioTrack(
                        AudioManager.STREAM_MUSIC,
                        sampleRate,
                        AudioFormat.CHANNEL_OUT_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        minBuf * 2,
                        AudioTrack.MODE_STREAM
                    )
                }

                track.play()
                val chunkBytes = 1280 // 40ms @ 16kHz PCM16
                var offset = 0
                while (isActive && offset < pcm.size) {
                    val len = minOf(chunkBytes, pcm.size - offset)
                    val slice = pcm.copyOfRange(offset, offset + len)
                    val toWrite = if (boostVolume) {
                        AudioUtils.boostLowVoicePcm(slice, slice.size, 2.5f)
                    } else {
                        slice
                    }
                    val written = track.write(toWrite, 0, toWrite.size)
                    if (written < 0) break
                    offset += len
                    val posMs = (offset / bytesPerMs).toLong().coerceIn(0L, totalDurationMs)
                    _playbackState.value = _playbackState.value.copy(positionMs = posMs)
                }
                if (isActive) {
                    delay(120L)
                }
            } catch (_: Throwable) {
            } finally {
                runCatching {
                    track?.pause()
                    track?.flush()
                    track?.release()
                }
                _playbackState.value = WakePlaybackState(
                    activeRecordId = null,
                    isPlaying = false,
                    positionMs = 0L,
                    durationMs = 0L,
                    boostEnabled = boostVolume
                )
            }
        }
    }

    fun stop() {
        playJob?.cancel()
        playJob = null
        _playbackState.value = _playbackState.value.copy(
            activeRecordId = null,
            isPlaying = false,
            positionMs = 0L,
            durationMs = 0L
        )
    }
}
