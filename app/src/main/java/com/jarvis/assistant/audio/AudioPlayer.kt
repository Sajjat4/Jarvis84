package com.jarvis.assistant.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class AudioPlayer(
    private val onPlaybackStateChanged: (isPlaying: Boolean) -> Unit,
    private val onPlaybackAmplitude: (amplitude: Float) -> Unit
) {
    companion object {
        private const val TAG = "AudioPlayer"
        const val SAMPLE_RATE = 24000
        const val CHANNEL_CONFIG = AudioFormat.CHANNEL_OUT_MONO
        const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT
    }

    private var audioTrack: AudioTrack? = null
    private val trackLock = Any()
    private val audioQueue = LinkedBlockingQueue<ByteArray>()
    private val isRunning = AtomicBoolean(false)
    private val isPlayingState = AtomicBoolean(false)
    private var playbackThread: Thread? = null

    private val isTurnComplete = AtomicBoolean(false)
    private val tailPaddingWrittenForTurn = AtomicBoolean(false)
    private var totalFramesWrittenSinceReset: Long = 0L
    private var headBaselineFrames: Long = 0L

    private fun initAudioTrack() {
        val minBufferSize = AudioTrack.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT)
        // ~1 second (48,000 bytes) of 24kHz 16-bit mono PCM headroom prevents jitter underruns
        // while keeping hardware playback onset crisp and low-latency.
        val bufferSize = maxOf(minBufferSize * 4, 48000)

        // USAGE_MEDIA maps to STREAM_MUSIC, ensuring audio plays strictly through the
        // phone's LOUDSPEAKER (or connected headphones), NEVER the call earpiece speaker.
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        val format = AudioFormat.Builder()
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(CHANNEL_CONFIG)
            .setEncoding(AUDIO_FORMAT)
            .build()

        val track = AudioTrack.Builder()
            .setAudioAttributes(attributes)
            .setAudioFormat(format)
            .setBufferSizeInBytes(bufferSize)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        if (track.state == AudioTrack.STATE_INITIALIZED) {
            try {
                track.setVolume(AudioTrack.getMaxVolume())
            } catch (_: Exception) {}
        } else {
            Log.e(TAG, "AudioTrack failed to initialize (state=${track.state})")
        }
        audioTrack = track
        totalFramesWrittenSinceReset = 0L
        headBaselineFrames = 0L
    }

    fun notifyTurnComplete() {
        isTurnComplete.set(true)
    }

    fun start() {
        if (isRunning.get()) return
        isRunning.set(true)

        playbackThread = Thread {
            try {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
            } catch (_: Exception) {}
            synchronized(trackLock) {
                if (audioTrack == null) {
                    try {
                        initAudioTrack()
                    } catch (e: Exception) {
                        Log.e(TAG, "Error pre-initializing AudioTrack on playback thread: ${e.message}")
                    }
                }
            }
            var silenceCounter = 0
            var headCaughtUpCycles = 0
            var drainWaitStartMs = 0L
            var lastObservedHeadFrames = -1L
            var lastHeadProgressMs = 0L
            var lastAmplitudeEmitMs = 0L
            val tailPaddingBytes = ByteArray(((SAMPLE_RATE * AudioDrainPolicy.TAIL_SILENCE_MS) / 1000L).toInt() * 2)

            while (isRunning.get()) {
                try {
                    // If not currently playing, wait for chunks and prepare AudioTrack before notifying SPEAKING
                    if (!isPlayingState.get()) {
                        val firstChunk = audioQueue.poll(30, TimeUnit.MILLISECONDS)
                        if (firstChunk != null && firstChunk.isNotEmpty()) {
                            isTurnComplete.set(false)
                            tailPaddingWrittenForTurn.set(false)
                            silenceCounter = 0
                            headCaughtUpCycles = 0
                            drainWaitStartMs = 0L
                            lastObservedHeadFrames = -1L
                            lastHeadProgressMs = 0L

                            val wrote = writeToTrack(firstChunk)
                            if (wrote) {
                                isPlayingState.set(true)
                                onPlaybackStateChanged(true)
                                val amplitude = AudioUtils.calculateRmsNormalized(firstChunk, firstChunk.size)
                                lastAmplitudeEmitMs = System.currentTimeMillis()
                                onPlaybackAmplitude(amplitude)
                            } else {
                                Log.w(TAG, "Skipping SPEAKING state because AudioTrack failed to accept initial audio chunk")
                            }
                        }
                        continue
                    }

                    // Currently playing: stream incoming chunks to the hardware AudioTrack
                    val chunk = audioQueue.poll(AudioDrainPolicy.IDLE_POLL_MS, TimeUnit.MILLISECONDS)
                    if (chunk != null && chunk.isNotEmpty()) {
                        silenceCounter = 0
                        headCaughtUpCycles = 0
                        drainWaitStartMs = 0L
                        lastObservedHeadFrames = -1L
                        tailPaddingWrittenForTurn.set(false)
                        val emitNow = System.currentTimeMillis()
                        if (emitNow - lastAmplitudeEmitMs >= 32L) {
                            lastAmplitudeEmitMs = emitNow
                            val amplitude = AudioUtils.calculateRmsNormalized(chunk, chunk.size)
                            onPlaybackAmplitude(amplitude)
                        }

                        writeToTrack(chunk)
                    } else {
                        silenceCounter++
                        val nowMs = System.currentTimeMillis()
                        if (drainWaitStartMs == 0L) {
                            drainWaitStartMs = nowMs
                            lastHeadProgressMs = nowMs
                        }

                        // Once turnComplete arrives and queue is empty, write a 160ms zero-PCM tail once
                        // so Bluetooth/HAL hardware DMA buffers push the entire final word cleanly out.
                        if (isTurnComplete.get() && audioQueue.isEmpty() && !tailPaddingWrittenForTurn.getAndSet(true)) {
                            writeToTrack(tailPaddingBytes)
                        }

                        val (remainingFrames, currentPlayedFrames) = queryRemainingAndPlayedFrames()
                        if (lastObservedHeadFrames < 0L || currentPlayedFrames > lastObservedHeadFrames) {
                            lastObservedHeadFrames = currentPlayedFrames
                            lastHeadProgressMs = nowMs
                        }
                        headCaughtUpCycles = if (remainingFrames <= 0L) headCaughtUpCycles + 1 else 0

                        val shouldFinish = AudioDrainPolicy.shouldFinishPlayback(
                            isTurnComplete = isTurnComplete.get(),
                            silenceCycles = silenceCounter,
                            headCaughtUpCycles = headCaughtUpCycles,
                            remainingFrames = remainingFrames,
                            drainWaitElapsedMs = nowMs - drainWaitStartMs,
                            cursorStalledMs = nowMs - lastHeadProgressMs
                        )

                        if (shouldFinish && isPlayingState.get()) {
                            // Pause & flush only AFTER hardware playback cursor has drained all written
                            // frames + tail silence, avoiding wedged HAL sinks without clipping final words.
                            synchronized(trackLock) {
                                audioTrack?.let { t ->
                                    if (t.state == AudioTrack.STATE_INITIALIZED && t.playState == AudioTrack.PLAYSTATE_PLAYING) {
                                        try { t.pause() } catch (_: Exception) {}
                                        try { t.flush() } catch (_: Exception) {}
                                    }
                                }
                                totalFramesWrittenSinceReset = 0L
                                headBaselineFrames = 0L
                            }
                            isPlayingState.set(false)
                            tailPaddingWrittenForTurn.set(false)
                            onPlaybackStateChanged(false)
                            onPlaybackAmplitude(0f)
                        }
                    }
                } catch (e: InterruptedException) {
                    break
                } catch (e: Exception) {
                    Log.e(TAG, "Error in playback worker: ${e.message}")
                }
            }
        }.apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    fun enqueueAudio(pcmData: ByteArray) {
        if (pcmData.size >= 2) {
            val validLen = pcmData.size and 1.inv()
            val aligned = if (validLen == pcmData.size) pcmData else pcmData.copyOf(validLen)
            if (aligned.isNotEmpty()) {
                audioQueue.offer(aligned)
            }
        }
    }

    /**
     * Instantly flushes audio playback upon interruption.
     */
    fun flush() {
        audioQueue.clear()
        isTurnComplete.set(true)
        tailPaddingWrittenForTurn.set(false)
        synchronized(trackLock) {
            try {
                audioTrack?.let {
                    if (it.state == AudioTrack.STATE_INITIALIZED) {
                        try { it.pause() } catch (_: Exception) {}
                        try { it.flush() } catch (_: Exception) {}
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error flushing AudioTrack: ${e.message}")
            } finally {
                totalFramesWrittenSinceReset = 0L
                headBaselineFrames = 0L
            }
        }
        if (isPlayingState.getAndSet(false)) {
            onPlaybackStateChanged(false)
            onPlaybackAmplitude(0f)
        }
    }

    fun isPlaying(): Boolean = isPlayingState.get() || !audioQueue.isEmpty()

    fun release() {
        isRunning.set(false)
        playbackThread?.interrupt()
        playbackThread = null
        audioQueue.clear()

        synchronized(trackLock) {
            try {
                audioTrack?.let {
                    if (it.playState == AudioTrack.PLAYSTATE_PLAYING) {
                        it.stop()
                    }
                    it.release()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error releasing AudioTrack: ${e.message}")
            } finally {
                audioTrack = null
                totalFramesWrittenSinceReset = 0L
                headBaselineFrames = 0L
            }
        }
    }

    private fun queryRemainingAndPlayedFrames(): Pair<Long, Long> {
        synchronized(trackLock) {
            val t = audioTrack
            if (t == null || t.state != AudioTrack.STATE_INITIALIZED || totalFramesWrittenSinceReset <= 0L) {
                return 0L to 0L
            }
            val rawHead = try {
                t.playbackHeadPosition.toLong() and 0xFFFFFFFFL
            } catch (_: Exception) {
                return 0L to totalFramesWrittenSinceReset
            }
            val played = (rawHead - headBaselineFrames).coerceAtLeast(0L)
            val remaining = AudioDrainPolicy.remainingFrames(totalFramesWrittenSinceReset, played)
            return remaining to played
        }
    }

    private fun writeToTrack(chunk: ByteArray): Boolean {
        synchronized(trackLock) {
            var track = audioTrack
            if (track == null || track.state != AudioTrack.STATE_INITIALIZED) {
                try { track?.release() } catch (_: Exception) {}
                initAudioTrack()
                track = audioTrack
            }
            val t = track ?: return false
            if (t.state != AudioTrack.STATE_INITIALIZED) return false

            try {
                if (t.playState != AudioTrack.PLAYSTATE_PLAYING) {
                    if (totalFramesWrittenSinceReset == 0L) {
                        headBaselineFrames = try {
                            t.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                        } catch (_: Exception) {
                            0L
                        }
                    }
                    t.setVolume(AudioTrack.getMaxVolume())
                    t.play()
                }
                val written = t.write(chunk, 0, chunk.size)
                if (written > 0) {
                    totalFramesWrittenSinceReset += (written / 2L)
                    return true
                }
                Log.w(TAG, "AudioTrack.write returned $written; recreating AudioTrack...")
            } catch (e: Exception) {
                Log.w(TAG, "AudioTrack write threw ${e.message}; recreating AudioTrack...")
            }

            try { t.release() } catch (_: Exception) {}
            audioTrack = null
            initAudioTrack()
            val reloaded = audioTrack ?: return false
            return try {
                if (reloaded.state == AudioTrack.STATE_INITIALIZED) {
                    headBaselineFrames = 0L
                    reloaded.setVolume(AudioTrack.getMaxVolume())
                    reloaded.play()
                    val retried = reloaded.write(chunk, 0, chunk.size)
                    if (retried > 0) {
                        totalFramesWrittenSinceReset += (retried / 2L)
                    }
                    retried > 0
                } else {
                    false
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error playing recreated AudioTrack: ${e.message}")
                false
            }
        }
    }
}

internal object AudioDrainPolicy {
    const val TAIL_SILENCE_MS = 160L
    const val POST_DRAIN_GRACE_CYCLES = 3 // 60ms HAL pipeline drain margin after head reaches EOF
    const val IDLE_POLL_MS = 20L
    const val TURN_COMPLETE_FALLBACK_TIMEOUT_MS = 1_800L
    const val NO_SIGNAL_TIMEOUT_MS = 1_400L

    fun remainingFrames(totalFramesWritten: Long, playedFrames: Long): Long {
        return (totalFramesWritten - playedFrames).coerceAtLeast(0L)
    }

    fun shouldFinishPlayback(
        isTurnComplete: Boolean,
        silenceCycles: Int,
        headCaughtUpCycles: Int,
        remainingFrames: Long,
        drainWaitElapsedMs: Long,
        cursorStalledMs: Long
    ): Boolean {
        if (remainingFrames <= 0L) {
            return if (isTurnComplete) {
                headCaughtUpCycles >= POST_DRAIN_GRACE_CYCLES
            } else {
                silenceCycles >= 35
            }
        }
        val maxWait = if (isTurnComplete) TURN_COMPLETE_FALLBACK_TIMEOUT_MS else NO_SIGNAL_TIMEOUT_MS
        return isTurnComplete && drainWaitElapsedMs >= maxWait && cursorStalledMs >= 360L
    }
}
