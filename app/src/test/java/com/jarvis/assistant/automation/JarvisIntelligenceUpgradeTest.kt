package com.jarvis.assistant.automation

import android.graphics.Rect
import com.jarvis.assistant.automation.agent.AgentTaskEngine
import com.jarvis.assistant.automation.agent.MessagingSafetyGuard
import com.jarvis.assistant.automation.intelligence.BanglaIntentResolution
import com.jarvis.assistant.automation.intelligence.BanglaIntentResolver
import com.jarvis.assistant.automation.intelligence.ConversationContextManager
import com.jarvis.assistant.automation.messaging.RecentSentMessageLedger
import com.jarvis.assistant.vision.DeicticContext
import com.jarvis.assistant.vision.UiElementInfo
import com.jarvis.assistant.vision.UiGroundingEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class JarvisIntelligenceUpgradeTest {

    @Before
    fun setUp() {
        RecentSentMessageLedger.clear()
        AgentTaskEngine.clearPausedTaskStack()
    }

    @Test
    fun banglaLockGuard_blocksUnexpectedEnglishTranslationAndAllowsExplicitTranslateOrBengali() {
        assertTrue(
            MessagingSafetyGuard.detectUnexpectedTranslationToEnglish(
                taskGoal = "রহিমকে মেসেজ পাঠাও আমি এখন রাস্তায় আছি",
                draftText = "I am on the way right now"
            )
        )
        assertFalse(
            MessagingSafetyGuard.detectUnexpectedTranslationToEnglish(
                taskGoal = "রহিমকে ইংরেজিতে লিখে দাও আমি এখন আসছি",
                draftText = "I am coming right now"
            )
        )
        assertFalse(
            MessagingSafetyGuard.detectUnexpectedTranslationToEnglish(
                taskGoal = "রহিমকে মেসেজ পাঠাও আমি এখন আসছি",
                draftText = "আমি এখন আসছি"
            )
        )
    }

    @Test
    fun recentSentMessageLedger_capsAtTwentyAndTracksPlatforms() {
        for (i in 1..25) {
            RecentSentMessageLedger.recordSent(
                platformPackage = if (i % 2 == 0) "messenger" else "whatsapp",
                recipientName = "User$i",
                messageSnippet = "Hello #$i",
                sentAtMs = 1000L + i
            )
        }
        assertEquals(20, RecentSentMessageLedger.getRecentHistory().size)
        val latest = RecentSentMessageLedger.getMostRecent()
        assertEquals("User25", latest?.recipientName)
        assertEquals("com.whatsapp", latest?.platformPackage)

        val latestMessenger = RecentSentMessageLedger.getMostRecent("com.facebook.orca")
        assertEquals("User24", latestMessenger?.recipientName)
        assertEquals("com.facebook.orca", latestMessenger?.platformPackage)
    }

    @Test
    fun pauseUntilResumed_neverAutoResumesWithoutExplicitUserCommand() {
        AgentTaskEngine.begin(
            goal = "Open YouTube and search Flutter tutorials",
            scope = "accessibility",
            forceNew = true
        )
        assertNotNull(AgentTaskEngine.pushActiveTask(reason = "User opened WhatsApp"))

        AgentTaskEngine.notifyForegroundAppSwitch("com.whatsapp")
        assertEquals(1, AgentTaskEngine.pausedStackDepth.value)

        // Strict Confirmed Decision 2: switching or finishing another task MUST NOT auto-resume
        assertFalse(AgentTaskEngine.canAutoResumePausedTask("com.whatsapp", explicitUserResume = false))
        // Explicit user resume command unlocks resumption cleanly
        assertTrue(AgentTaskEngine.canAutoResumePausedTask("com.whatsapp", explicitUserResume = true))
    }

    @Test
    fun banglaIntentResolver_handlesUnsendResumeAndSelfSettings() {
        val ctx = ConversationContextManager().apply {
            setEntityBindings(contactName = "Rahim")
        }
        val unsend = BanglaIntentResolver.resolve("মেসেঞ্জারের মেসেজটা আনসেন্ড করে দাও", ctx)
        assertTrue(unsend is BanglaIntentResolution.UnsendLastMessage)
        unsend as BanglaIntentResolution.UnsendLastMessage
        assertEquals("com.facebook.orca", unsend.platform)
        assertEquals("Rahim", unsend.targetContact)

        val resume = BanglaIntentResolver.resolve("আগের কাজটা চালু করো", ctx)
        assertTrue(resume is BanglaIntentResolution.ResumePausedTask)

        val home = BanglaIntentResolver.resolve("জার্ভিসের সেটিংস খোলো", ctx)
        assertTrue(home is BanglaIntentResolution.OpenJarvisHome)
        assertEquals("settings", (home as BanglaIntentResolution.OpenJarvisHome).panel)
    }

    @Test
    fun uiGroundingEngine_resolvesDeicticTargetWithoutPickingChrome() {
        val engine = UiGroundingEngine()
        val chromeUrl = UiElementInfo(
            id = 1,
            text = "https://example.com",
            contentDescription = "Address and search bar",
            className = "android.widget.EditText",
            viewId = "com.android.chrome:id/url_bar",
            bounds = Rect(0, 80, 900, 180),
            isClickable = true,
            isCheckable = false,
            isChecked = false,
            isEditable = true,
            isScrollable = false
        )
        val submitBtn = UiElementInfo(
            id = 2,
            text = "Confirm Order",
            contentDescription = "Confirm Order",
            className = "android.widget.Button",
            viewId = "com.shop.app:id/confirm_btn",
            bounds = Rect(120, 1200, 960, 1340),
            isClickable = true,
            isCheckable = false,
            isChecked = false,
            isEditable = false,
            isScrollable = false
        )

        val resolved = engine.resolveDeicticTarget(
            utterance = "এইটা ক্লিক করো",
            elements = listOf(chromeUrl, submitBtn),
            deicticContext = DeicticContext(activeTargetLabel = "Confirm Order")
        )
        assertNotNull(resolved)
        assertEquals(2, resolved?.id)

        val ignoredNonDeictic = engine.resolveDeicticTarget(
            utterance = "খবর কী আজকে?",
            elements = listOf(chromeUrl, submitBtn)
        )
        assertNull(ignoredNonDeictic)
    }
}
