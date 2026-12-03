package com.jarvis.assistant.diagnostics

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class VoiceTurnAudioStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun writeWavFile_producesValidRiffWavePcm16HeaderAndPayload() {
        val outFile = File(tempFolder.root, "sample.wav")
        val pcm = ByteArray(32_000) { i -> (i and 0x7F).toByte() } // 1.0s @ 16kHz 16-bit mono

        VoiceTurnAudioStore.writeWavFile(outFile, pcm, sampleRateHz = 16000)

        assertTrue(outFile.exists())
        assertEquals(44L + pcm.size, outFile.length())
        val bytes = outFile.readBytes()
        assertEquals("RIFF", String(bytes, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(bytes, 8, 4, Charsets.US_ASCII))
        assertEquals("fmt ", String(bytes, 12, 4, Charsets.US_ASCII))
        assertEquals("data", String(bytes, 36, 4, Charsets.US_ASCII))

        val header = ByteBuffer.wrap(bytes, 0, 44).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(16000, header.getInt(24))
        assertEquals(32000, header.getInt(28))
        assertEquals(16.toShort(), header.getShort(34))
        assertEquals(pcm.size, header.getInt(40))
        assertArrayEquals(pcm, bytes.copyOfRange(44, bytes.size))
    }

    @Test
    fun retentionPolicy_normalizesAndPrunesExpiredClipsCorrectly() {
        assertEquals(7, VoiceTurnAudioStore.normalizeRetentionDays(7))
        assertEquals(7, VoiceTurnAudioStore.normalizeRetentionDays(30))
        assertEquals(3, VoiceTurnAudioStore.normalizeRetentionDays(3))
        assertEquals(3, VoiceTurnAudioStore.normalizeRetentionDays(1))

        val clipsDir = tempFolder.newFolder("voice_clips")
        val nowMs = 1_750_000_000_000L
        val fourDaysMs = 4L * 86_400_000L
        val oneDayMs = 86_400_000L

        val oldClip = File(clipsDir, "vclip_${nowMs - fourDaysMs}_abc123.wav").apply {
            writeBytes(byteArrayOf(1, 2, 3, 4))
        }
        val recentClip = File(clipsDir, "vclip_${nowMs - oneDayMs}_def456.wav").apply {
            writeBytes(byteArrayOf(5, 6, 7, 8))
        }

        // Under default 7-day policy, 4-day-old clip is retained
        assertEquals(0, VoiceTurnAudioStore.pruneDirectory(clipsDir, retentionDays = 7, nowMs = nowMs))
        assertTrue(oldClip.exists())
        assertTrue(recentClip.exists())

        // Under 3-day policy, 4-day-old clip is auto-deleted while 1-day-old remains
        assertEquals(1, VoiceTurnAudioStore.pruneDirectory(clipsDir, retentionDays = 3, nowMs = nowMs))
        assertFalse(oldClip.exists())
        assertTrue(recentClip.exists())
    }

    @Test
    fun formatDurationLabel_formatsSecondsAndMinutesCleanly() {
        assertEquals("0.1s", VoiceTurnAudioStore.formatDurationLabel(20L))
        assertEquals("4.5s", VoiceTurnAudioStore.formatDurationLabel(4500L))
        assertEquals("1:12s", VoiceTurnAudioStore.formatDurationLabel(72_000L))
    }
}
