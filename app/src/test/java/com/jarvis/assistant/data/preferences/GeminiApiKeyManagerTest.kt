package com.jarvis.assistant.data.preferences

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GeminiApiKeyManagerTest {

    private class FakeStorage : KeyPoolStorage {
        private var rawJson: String? = null
        private var legacyKey: String = ""

        override fun loadRawJson(): String? = rawJson
        override fun saveRawJson(json: String) { rawJson = json }
        override fun getLegacyActiveKey(): String = legacyKey
        override fun setLegacyActiveKey(key: String) { legacyKey = key }
    }

    @Test
    fun extractApiKeys_parsesSingleAndBatchMultiLineInput() {
        val raw = """
            AIzaSyAbcDef1234567890_KeyOne111
            AIzaSyAbcDef1234567890_KeyTwo222, AIzaSyAbcDef1234567890_KeyThree3
            AIzaSyAbcDef1234567890_KeyOne111
        """.trimIndent()

        val extracted = GeminiApiKeyManager.extractApiKeys(raw)
        assertEquals(
            listOf(
                "AIzaSyAbcDef1234567890_KeyOne111",
                "AIzaSyAbcDef1234567890_KeyTwo222",
                "AIzaSyAbcDef1234567890_KeyThree3"
            ),
            extracted
        )
    }

    @Test
    fun addKeysAndQuotaRotationAndCooldownRecoveryWork() {
        var nowMs = 1_000_000L
        val storage = FakeStorage()
        val pool = GeminiApiKeyPool(storage = storage, clock = { nowMs })

        val added = pool.addKeys(
            listOf(
                "AIzaSyPrimary1111111111111111111",
                "AIzaSyBackup2222222222222222222"
            )
        )
        assertEquals(2, added.size)
        assertEquals("AIzaSyPrimary1111111111111111111", pool.getActiveKey())

        // Simulate quota exhaustion on primary key -> rotates automatically to backup key
        val rotated = pool.rotateOnError(
            failedKey = "AIzaSyPrimary1111111111111111111",
            isInvalidKey = false,
            reason = "RESOURCE_EXHAUSTED",
            baseCooldownMs = 30_000L
        )
        assertNotNull(rotated)
        assertEquals("QUOTA_EXHAUSTED", rotated?.reason)
        assertEquals("AIzaSyBackup2222222222222222222", pool.getActiveKey())

        // Before cooldown expires, no recovery switch yet
        nowMs += 10_000L
        assertNull(pool.checkCooldownRecovery { true })

        // After cooldown expires and probe passes, automatically recovers earlier primary key
        nowMs += 25_000L
        val recovered = pool.checkCooldownRecovery { candidate ->
            candidate == "AIzaSyPrimary1111111111111111111"
        }
        assertNotNull(recovered)
        assertTrue(recovered!!.isRecoveryToEarlierKey)
        assertEquals("COOLDOWN_RECOVERED", recovered.reason)
        assertEquals("AIzaSyPrimary1111111111111111111", pool.getActiveKey())
    }
}
