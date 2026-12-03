package com.jarvis.assistant.offline

import com.jarvis.assistant.offline.audio.OfflineSttEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OfflineSttEngineTest {

    @Test
    fun resolveWhisperLanguageCode_locksBengaliUnlessExplicitEnglish() {
        assertEquals("bn", OfflineSttEngine.resolveWhisperLanguageCode(null))
        assertEquals("bn", OfflineSttEngine.resolveWhisperLanguageCode(""))
        assertEquals("bn", OfflineSttEngine.resolveWhisperLanguageCode("bn"))
        assertEquals("bn", OfflineSttEngine.resolveWhisperLanguageCode("bangla"))
        assertEquals("bn", OfflineSttEngine.resolveWhisperLanguageCode("bilingual"))
        assertEquals("en", OfflineSttEngine.resolveWhisperLanguageCode("en"))
        assertEquals("en", OfflineSttEngine.resolveWhisperLanguageCode("English"))
        assertEquals("en", OfflineSttEngine.resolveWhisperLanguageCode("en-US"))
    }

    @Test
    fun isLikelyGarbledTranscript_filtersWhisperArtifactsAndAllowsRealSpeech() {
        assertTrue(OfflineSttEngine.isLikelyGarbledTranscript(""))
        assertTrue(OfflineSttEngine.isLikelyGarbledTranscript("[BLANK_AUDIO]"))
        assertTrue(OfflineSttEngine.isLikelyGarbledTranscript("(music)"))
        assertTrue(OfflineSttEngine.isLikelyGarbledTranscript("...---!!!"))
        assertTrue(OfflineSttEngine.isLikelyGarbledTranscript("aaaaaaa"))
        assertTrue(OfflineSttEngine.isLikelyGarbledTranscript("you you you you"))

        assertFalse(OfflineSttEngine.isLikelyGarbledTranscript("আমি এখন বাসায় যাচ্ছি"))
        assertFalse(OfflineSttEngine.isLikelyGarbledTranscript("Open WhatsApp and wait"))
    }
}
