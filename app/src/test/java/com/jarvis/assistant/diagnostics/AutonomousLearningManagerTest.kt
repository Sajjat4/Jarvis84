package com.jarvis.assistant.diagnostics

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

class AutonomousLearningManagerTest {

    private lateinit var tempFile: File

    @Before
    fun setUp() {
        tempFile = File.createTempFile("jarvis_diag_test_", ".json")
        if (tempFile.exists()) tempFile.delete()
        AutonomousLearningManager.clearForTests()
        AutonomousLearningManager.setStorageFileForTest(tempFile)
    }

    @After
    fun tearDown() {
        AutonomousLearningManager.clearForTests()
        if (::tempFile.isInitialized && tempFile.exists()) {
            tempFile.delete()
        }
    }

    @Test
    fun recordsNewPatternToDiagnosticsJsonAndIncrementsSuccessCountOnRepeat() {
        val first = AutonomousLearningManager.recordLearnedPattern(
            triggerPattern = "open bKash send money shortcut",
            intentCategory = "APP_NAVIGATION_RECOVERY",
            appOrDomain = "bKash",
            resolvedMethod = "Tap Send Money on Home -> Enter 11-digit number -> Next",
            source = "built_in_chrome_engine",
            summarySnippet = "Fast recovery recipe for bKash Send Money flow"
        )
        assertNotNull(first)
        assertEquals(1, first!!.successCount)
        assertTrue(tempFile.exists())

        val jsonOnDisk = tempFile.readText(Charsets.UTF_8)
        assertTrue(jsonOnDisk.contains("open bKash send money shortcut"))
        assertTrue(jsonOnDisk.contains("Tap Send Money on Home"))

        val second = AutonomousLearningManager.recordLearnedPattern(
            triggerPattern = "open bKash send money shortcut",
            intentCategory = "APP_NAVIGATION_RECOVERY",
            appOrDomain = "bKash",
            resolvedMethod = "Tap Send Money on Home -> Enter 11-digit number -> Next",
            source = "built_in_chrome_engine",
            summarySnippet = "Verified twice"
        )
        assertNotNull(second)
        assertEquals(first.id, second!!.id)
        assertEquals(2, second.successCount)
        assertEquals(1, AutonomousLearningManager.getLearnedPatterns().size)
    }

    @Test
    fun findLearnedPatternAndBuildDeveloperStaticFixPayloadGeneratesCopyableKotlinRules() {
        AutonomousLearningManager.recordLearnedPattern(
            triggerPattern = "bd train ticket eticket",
            intentCategory = "WEB_RESEARCH",
            appOrDomain = "eticket.railway.gov.bd",
            resolvedMethod = "Open https://eticket.railway.gov.bd and sign in",
            source = "web_search",
            summarySnippet = "Bangladesh Railway official e-ticket portal"
        )

        val matched = AutonomousLearningManager.findLearnedPattern("bd train ticket eticket")
        assertNotNull(matched)
        assertEquals("eticket.railway.gov.bd", matched!!.appOrDomain)

        val devPayload = AutonomousLearningManager.buildDeveloperStaticFixPayload()
        assertTrue(devPayload.contains("JARVIS AUTONOMOUS LEARNING -> STATIC WORKFLOW INTEGRATION SNIPPETS"))
        assertTrue(devPayload.contains("Rule(trigger = \"bd train ticket eticket\""))
        assertTrue(devPayload.contains("RAW diagnostics.json"))
        assertTrue(devPayload.contains("eticket.railway.gov.bd"))
    }
}
