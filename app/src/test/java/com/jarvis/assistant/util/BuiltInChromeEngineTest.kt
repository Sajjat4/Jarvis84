package com.jarvis.assistant.util

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BuiltInChromeEngineTest {

    @Test
    fun `lite and html and google parsers extract clean snippets without html tags`() {
        val liteHtml = """
            <table>
              <tr><td class='result-snippet'>Kotlin &amp; Coroutines provide <b>structured</b> concurrency.</td></tr>
              <tr><td class='result-snippet'>Jetpack Compose accelerates native Android UI.</td></tr>
            </table>
        """.trimIndent()
        val liteParsed = BuiltInChromeEngine.parseDuckDuckGoLiteHtml(liteHtml)
        assertEquals(2, liteParsed.size)
        assertTrue(liteParsed[0].contains("Kotlin & Coroutines provide structured concurrency."))

        val ddgHtml = """
            <div class="result">
              <a class="result__snippet" href="#">DuckDuckGo fast search &quot;snippet&quot; output for test.</a>
            </div>
        """.trimIndent()
        val ddgParsed = BuiltInChromeEngine.parseDuckDuckGoHtml(ddgHtml)
        assertEquals(1, ddgParsed.size)
        assertTrue(ddgParsed[0].contains("DuckDuckGo fast search \"snippet\" output for test."))

        val googleHtml = """
            <div class="BNeawe s3v9rd VwiC3b yXK7lf">Fast local parser extracts <span>exact</span> search text cleanly.</div>
        """.trimIndent()
        val googleParsed = BuiltInChromeEngine.parseGoogleHtml(googleHtml)
        assertEquals(1, googleParsed.size)
        assertTrue(googleParsed[0].contains("Fast local parser extracts exact search text cleanly."))
    }

    @Test
    fun `cache key normalizes whitespace and unnecessary search heuristic catches screen and static queries`() {
        assertEquals("dhaka weather today", BuiltInChromeEngine.normalizeCacheKey("  Dhaka   Weather\nToday  "))

        assertEquals(
            "screen_context_candidate",
            BuiltInChromeEngine.isLikelyUnnecessaryForSearch("স্ক্রিনে লেখা লাইনটার মানে", screenShareActive = true)
        )
        assertEquals(
            "unnecessary_candidate",
            BuiltInChromeEngine.isLikelyUnnecessaryForSearch("explain photosynthesis briefly", screenShareActive = false)
        )
        assertNull(
            BuiltInChromeEngine.isLikelyUnnecessaryForSearch("today Dhaka weather update", screenShareActive = false)
        )
    }

    @Test
    fun `empty query fails immediately without network call`() = runBlocking {
        val outcome = BuiltInChromeEngine.searchFast("   ")
        assertFalse(outcome.success)
        assertEquals("empty", outcome.source)
        assertNotNull(outcome.text)
    }

    @Test
    fun `instant workflow recipes return sub-millisecond Facebook and Messenger recovery hints without network`() = runBlocking {
        val fbDataOutcome = BuiltInChromeEngine.lookupAutomationRecoveryHint(
            packageName = "com.facebook.katana",
            goal = "ফেসবুক ডাটা ডাউনলোড করো",
            failedTarget = "Profile Settings",
            failReason = "No screen change",
            allowNetwork = false
        )
        assertTrue(fbDataOutcome.success)
        assertEquals("instant_workflow_cache", fbDataOutcome.source)
        assertTrue(fbDataOutcome.text.contains("Accounts Center"))
        assertTrue(fbDataOutcome.text.contains("Download your information"))

        val fbMenuOutcome = BuiltInChromeEngine.lookupAutomationRecoveryHint(
            packageName = "com.facebook.katana",
            goal = "Open Facebook settings",
            failedTarget = "Profile Settings",
            failReason = "No screen change",
            allowNetwork = false
        )
        assertTrue(fbMenuOutcome.success)
        assertTrue(fbMenuOutcome.text.contains("Menu"))

        val query = BuiltInChromeEngine.buildAutomationRecoveryQuery(
            packageName = "com.instagram.android",
            goal = "find liked posts",
            failedTarget = "Your activity",
            failReason = "timeout"
        )
        assertTrue(query.contains("Instagram Android"))
    }
}
