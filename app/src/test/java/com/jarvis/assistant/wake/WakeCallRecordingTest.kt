package com.jarvis.assistant.wake

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.io.path.createTempDirectory

class WakeCallRecordingTest {

    @Test
    fun policyCapturesWhenAppClosedDefaultAssistantAndWakeEnabled() {
        assertTrue(
            WakeCallCapturePolicy.shouldCapture(
                saveEnabled = true,
                onlyWhenClosedAndDefaultAssistant = true,
                isAppForeground = false,
                isDefaultAssistant = true,
                isVoiceInteractionActive = false,
                isWakeWordEnabled = true
            )
        )
        assertTrue(
            WakeCallCapturePolicy.shouldCapture(
                saveEnabled = true,
                onlyWhenClosedAndDefaultAssistant = true,
                isAppForeground = false,
                isDefaultAssistant = false,
                isVoiceInteractionActive = true,
                isWakeWordEnabled = true
            )
        )
    }

    @Test
    fun policyBlocksWhenAppOpenOrNotDefaultAssistantInStrictMode() {
        assertFalse(
            WakeCallCapturePolicy.shouldCapture(
                saveEnabled = true,
                onlyWhenClosedAndDefaultAssistant = true,
                isAppForeground = true,
                isDefaultAssistant = true,
                isVoiceInteractionActive = true,
                isWakeWordEnabled = true
            )
        )
        assertFalse(
            WakeCallCapturePolicy.shouldCapture(
                saveEnabled = true,
                onlyWhenClosedAndDefaultAssistant = true,
                isAppForeground = false,
                isDefaultAssistant = false,
                isVoiceInteractionActive = false,
                isWakeWordEnabled = true
            )
        )
    }

    @Test
    fun policyAllowsTestModeWhenStrictFilterOffAndWakeActive() {
        assertTrue(
            WakeCallCapturePolicy.shouldCapture(
                saveEnabled = true,
                onlyWhenClosedAndDefaultAssistant = false,
                isAppForeground = true,
                isDefaultAssistant = false,
                isVoiceInteractionActive = false,
                isWakeWordEnabled = true
            )
        )
    }

    @Test
    fun policyBlocksWhenSaveDisabledOrWakeWordDisabled() {
        assertFalse(
            WakeCallCapturePolicy.shouldCapture(
                saveEnabled = false,
                onlyWhenClosedAndDefaultAssistant = false,
                isAppForeground = false,
                isDefaultAssistant = true,
                isVoiceInteractionActive = true,
                isWakeWordEnabled = true
            )
        )
        assertFalse(
            WakeCallCapturePolicy.shouldCapture(
                saveEnabled = true,
                onlyWhenClosedAndDefaultAssistant = false,
                isAppForeground = false,
                isDefaultAssistant = true,
                isVoiceInteractionActive = true,
                isWakeWordEnabled = false
            )
        )
    }

    @Test
    fun wavCodecWritesValid16kHzMonoPcm16HeaderAndRoundTripsPayload() {
        val tempDir = createTempDirectory("wav_codec_test").toFile()
        try {
            val wavFile = File(tempDir, "sample_burst.wav")
            val pcmPayload = ByteArray(640) { i -> ((i * 37) and 0xFF).toByte() }

            WavFileCodec.writePcm16MonoWav(wavFile, pcmPayload, WavFileCodec.DEFAULT_SAMPLE_RATE)

            assertTrue(wavFile.exists())
            assertEquals((WavFileCodec.WAV_HEADER_BYTES + pcmPayload.size).toLong(), wavFile.length())

            val allBytes = wavFile.readBytes()
            assertEquals("RIFF", String(allBytes, 0, 4))
            assertEquals("WAVE", String(allBytes, 8, 4))
            assertEquals("fmt ", String(allBytes, 12, 4))
            assertEquals("data", String(allBytes, 36, 4))

            val headerBuf = ByteBuffer.wrap(allBytes, 0, WavFileCodec.WAV_HEADER_BYTES)
                .order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(pcmPayload.size + 36, headerBuf.getInt(4))
            assertEquals(1.toShort(), headerBuf.getShort(20)) // PCM format
            assertEquals(1.toShort(), headerBuf.getShort(22)) // Mono
            assertEquals(16000, headerBuf.getInt(24)) // Sample rate
            assertEquals(32000, headerBuf.getInt(28)) // Byte rate
            assertEquals(16.toShort(), headerBuf.getShort(34)) // Bits per sample
            assertEquals(pcmPayload.size, headerBuf.getInt(40)) // Data length

            val readBack = WavFileCodec.readPcm16Payload(wavFile)
            assertArrayEquals(pcmPayload, readBack)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun diagnosticReasonSummarizesOfflineWakeFailuresClearly() {
        val lowConf = WakeCallRecordingStore.buildDiagnosticReason(
            outcome = WakeCallOutcome.REJECTED,
            reasonCode = "low_confidence",
            recognizedText = "hey jarvis",
            confidence = 0.27,
            sensitivity = "Normal",
            modelLoaded = true,
            modelTitle = "Banglish & South Asian English",
            rawRms = 0.014f
        )
        assertTrue(lowConf.contains("0.27"))
        assertTrue(lowConf.contains("Normal"))

        val unkReason = WakeCallRecordingStore.buildDiagnosticReason(
            outcome = WakeCallOutcome.NO_PHRASE,
            reasonCode = "unk_or_blank",
            recognizedText = "[unk]",
            confidence = 0.0,
            sensitivity = "High",
            modelLoaded = true,
            modelTitle = "Banglish & South Asian English",
            rawRms = 0.018f
        )
        assertTrue(unkReason.contains("[unk]"))

        val zeroMic = WakeCallRecordingStore.buildDiagnosticReason(
            outcome = WakeCallOutcome.MIC_SILENCED,
            reasonCode = "mic_silenced_zeros",
            recognizedText = "",
            confidence = 0.0,
            sensitivity = "Normal",
            modelLoaded = true,
            modelTitle = "Banglish & South Asian English",
            rawRms = 0f
        )
        assertTrue(zeroMic.contains("zero/muted PCM frames"))
    }
}
