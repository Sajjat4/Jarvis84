package com.jarvis.assistant.audio

/**
 * Callback receiving raw 16 kHz Mono PCM16 frames directly from the single wake [AudioRecord]
 * reader loop during warm fan-out handoff to active conversation ASR.
 */
fun interface PcmFanOutListener {
    fun onPcmFrame(pcmBytes: ByteArray, length: Int)
}

/**
 * Lock-protected circular PCM byte buffer holding up to [capacityBytes] of recent audio
 * (default: 3 seconds @ 16 kHz Mono PCM16 = 96,000 bytes).
 *
 * Allows instant extraction of the trailing pre-roll window (e.g., 300 ms right around wake-word
 * confirmation) during warm fan-out handoff without closing or reopening hardware AudioRecord.
 */
class PcmRingBuffer(
    val capacityBytes: Int = DEFAULT_CAPACITY_BYTES
) {
    companion object {
        const val DEFAULT_SAMPLE_RATE = 16_000
        const val DEFAULT_BYTES_PER_SAMPLE = 2
        const val DEFAULT_DURATION_SECONDS = 3
        const val DEFAULT_CAPACITY_BYTES = DEFAULT_SAMPLE_RATE * DEFAULT_BYTES_PER_SAMPLE * DEFAULT_DURATION_SECONDS
    }

    init {
        require(capacityBytes > 0 && capacityBytes % 2 == 0) {
            "PcmRingBuffer capacityBytes must be a positive even byte count"
        }
    }

    private val buffer = ByteArray(capacityBytes)
    private var writePos = 0
    private var validBytes = 0
    private val lock = Any()

    fun write(data: ByteArray, offset: Int = 0, length: Int = data.size) {
        if (length <= 0 || offset < 0 || offset + length > data.size) return
        synchronized(lock) {
            if (length >= capacityBytes) {
                val tailStart = offset + (length - capacityBytes)
                System.arraycopy(data, tailStart, buffer, 0, capacityBytes)
                writePos = 0
                validBytes = capacityBytes
                return
            }
            val firstPart = minOf(length, capacityBytes - writePos)
            System.arraycopy(data, offset, buffer, writePos, firstPart)
            val remaining = length - firstPart
            if (remaining > 0) {
                System.arraycopy(data, offset + firstPart, buffer, 0, remaining)
            }
            writePos = (writePos + length) % capacityBytes
            validBytes = minOf(capacityBytes, validBytes + length)
        }
    }

    /**
     * Returns chronological copy of the last [durationMs] milliseconds (PCM16 Mono),
     * aligned to 2-byte sample boundaries.
     */
    fun snapshotLastMs(
        durationMs: Int,
        sampleRateHz: Int = DEFAULT_SAMPLE_RATE,
        bytesPerSample: Int = DEFAULT_BYTES_PER_SAMPLE
    ): ByteArray {
        if (durationMs <= 0) return ByteArray(0)
        val requestedBytes = ((sampleRateHz.toLong() * bytesPerSample * durationMs) / 1000L)
            .toInt()
            .let { it and 0x7FFFFFFE } // align even sample boundary
        if (requestedBytes <= 0) return ByteArray(0)

        synchronized(lock) {
            val count = minOf(requestedBytes, validBytes) and 0x7FFFFFFE
            if (count <= 0) return ByteArray(0)
            val out = ByteArray(count)
            val startPos = (writePos - count + capacityBytes) % capacityBytes
            val firstPart = minOf(count, capacityBytes - startPos)
            System.arraycopy(buffer, startPos, out, 0, firstPart)
            val remaining = count - firstPart
            if (remaining > 0) {
                System.arraycopy(buffer, 0, out, firstPart, remaining)
            }
            return out
        }
    }

    fun snapshotAll(): ByteArray {
        synchronized(lock) {
            if (validBytes <= 0) return ByteArray(0)
            val out = ByteArray(validBytes)
            val startPos = (writePos - validBytes + capacityBytes) % capacityBytes
            val firstPart = minOf(validBytes, capacityBytes - startPos)
            System.arraycopy(buffer, startPos, out, 0, firstPart)
            val remaining = validBytes - firstPart
            if (remaining > 0) {
                System.arraycopy(buffer, 0, out, firstPart, remaining)
            }
            return out
        }
    }

    fun totalBufferedBytes(): Int = synchronized(lock) { validBytes }

    fun clear() {
        synchronized(lock) {
            writePos = 0
            validBytes = 0
        }
    }
}
