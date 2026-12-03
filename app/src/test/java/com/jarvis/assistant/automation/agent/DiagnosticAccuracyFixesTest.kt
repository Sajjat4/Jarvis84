package com.jarvis.assistant.automation.agent

import com.jarvis.assistant.automation.accessibility.RecentsCardMatcher
import com.jarvis.assistant.automation.accessibility.RecentsNodeCandidate
import com.jarvis.assistant.automation.command.CommandParser
import com.jarvis.assistant.automation.intelligence.AppAliasResolver
import com.jarvis.assistant.automation.intelligence.AppResolutionResult
import com.jarvis.assistant.data.appintelligence.InstalledAppRecord
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class DiagnosticAccuracyFixesTest {

    @Before
    fun setUp() {
        AgentTaskEngine.resetForSession()
    }

    @After
    fun tearDown() {
        AgentTaskEngine.resetForSession()
    }

    @Test
    fun messagingSafetyGuardAllowsBanglishAndHinglishQuestions() {
        val banglish = MessagingSafetyGuard.evaluateMessagingType(
            taskGoal = "Jigesh karava so re nava jalsa dekhna.",
            typedText = "Tumi ki aaj office jabe?",
            recipientOnlyField = false,
            submitRequested = true,
            stopControlActive = false,
            headerLabels = listOf("Nava")
        )
        assertTrue(banglish.authorized)
        assertTrue(banglish.shouldAutoSubmit)

        val hinglish = MessagingSafetyGuard.evaluateMessagingType(
            taskGoal = "Bore chala jiges kar aaj bhi na ki",
            typedText = "Aaj asbi naki?",
            recipientOnlyField = false,
            submitRequested = true,
            stopControlActive = false,
            headerLabels = listOf("Rahul")
        )
        assertTrue(hinglish.authorized)

        val bengaliApology = MessagingSafetyGuard.evaluateMessagingType(
            taskGoal = "ওর কাছে ক্ষমা চাও যে আমি ভুল করেছি",
            typedText = "দুঃখিত ভাই, আমি ভুল করেছিলাম",
            recipientOnlyField = false,
            submitRequested = false,
            stopControlActive = false
        )
        assertTrue(bengaliApology.authorized)
        assertFalse(bengaliApology.shouldAutoSubmit)
    }

    @Test
    fun autonomousTaskCoordinatorDoesNotMisclassifyPlayItAsMediaPlayback() {
        val goal = "Volume 50% karo aur Play It app open karo"
        assertEquals("playit", AutonomousTaskCoordinator.expectedPackageForTask(goal))

        val (ok, reason) = AutonomousTaskCoordinator.verifyGoalCompletion(
            goal = goal,
            foregroundPackage = "com.playit.videoplayer",
            expectedPackage = "playit",
            elementLabels = listOf("Video", "Music", "Folder"),
            nonEditableLabels = listOf("Video", "Music", "Folder"),
            screenSummary = "PLAYit Home",
            verifiedActionsCount = 1,
            hasAnyCompletedStep = true,
            lastActionVerified = true
        )
        assertTrue("Expected Play It open task to verify cleanly, got: $reason", ok)
    }

    @Test
    fun autonomousTaskCoordinatorIgnoresConversationalParticlesOnOpenApp() {
        val (ok, reason) = AutonomousTaskCoordinator.verifyGoalCompletion(
            goal = "Chrome open karo to bhai.",
            foregroundPackage = "com.android.chrome",
            expectedPackage = "chrome",
            elementLabels = listOf("Search or type URL"),
            nonEditableLabels = listOf("New tab"),
            screenSummary = "Chrome",
            verifiedActionsCount = 1,
            hasAnyCompletedStep = true,
            lastActionVerified = true
        )
        assertTrue("Expected Chrome open with 'to bhai' particle to pass, got: $reason", ok)
    }

    @Test
    fun commandParserRecognizesHinglishAndBengaliStopAndStopAllPhrases() {
        val singleStops = listOf(
            "automation band karo",
            "oita bondho koro",
            "Bandh"
        )
        for (phrase in singleStops) {
            assertTrue("Expected stop match for '$phrase'", CommandParser.isStopAutomationPhrase(phrase))
        }

        val stopAlls = listOf(
            "Shop automation band karo",
            "সব অটোমেশন বন্ধ করেন",
            "Sab process band karo",
            "Sob automation bondho koro",
            "সকল অটোমেশন বন্ধ করো"
        )
        for (phrase in stopAlls) {
            assertTrue("Expected stop match for '$phrase'", CommandParser.isStopAutomationPhrase(phrase))
            assertTrue("Expected stop-all match for '$phrase'", CommandParser.isStopAllAutomationPhrase(phrase))
        }
    }

    @Test
    fun appAliasResolverResolvesPlayItPlateSnaptubeAndJarvee() {
        val installed = listOf(
            InstalledAppRecord(
                packageName = "com.playit.videoplayer",
                appName = "PLAYit",
                normalizedName = "playit",
                aliases = AppAliasResolver.buildAliasesForApp("PLAYit", "com.playit.videoplayer"),
                isInstalled = true,
                isLaunchable = true
            ),
            InstalledAppRecord(
                packageName = "com.snaptube.premium",
                appName = "Snaptube",
                normalizedName = "snaptube",
                aliases = AppAliasResolver.buildAliasesForApp("Snaptube", "com.snaptube.premium"),
                isInstalled = true,
                isLaunchable = true
            ),
            InstalledAppRecord(
                packageName = "com.aistudio.jarvis.higqec",
                appName = "JARVIS",
                normalizedName = "jarvis",
                aliases = AppAliasResolver.buildAliasesForApp("JARVIS", "com.aistudio.jarvis.higqec"),
                isInstalled = true,
                isLaunchable = true
            )
        )

        val plateRes = AppAliasResolver.resolveInstalled("plate", installed)
        assertTrue(plateRes is AppResolutionResult.AliasMatch || plateRes is AppResolutionResult.ExactMatch)
        assertEquals(
            "com.playit.videoplayer",
            when (plateRes) {
                is AppResolutionResult.AliasMatch -> plateRes.record.packageName
                is AppResolutionResult.ExactMatch -> plateRes.record.packageName
                else -> ""
            }
        )

        val jarveeRes = AppAliasResolver.resolveInstalled("Open Jarvee app", installed)
        assertTrue(jarveeRes is AppResolutionResult.AliasMatch || jarveeRes is AppResolutionResult.ExactMatch)
        assertEquals(
            "com.aistudio.jarvis.higqec",
            when (jarveeRes) {
                is AppResolutionResult.AliasMatch -> jarveeRes.record.packageName
                is AppResolutionResult.ExactMatch -> jarveeRes.record.packageName
                else -> ""
            }
        )
    }

    @Test
    fun recentsCardMatcherFindsMiuiClearAllButton() {
        val nodes = listOf(
            RecentsNodeCandidate(
                index = 0,
                label = "YouTube",
                contentDescription = "YouTube",
                viewId = "com.miui.home:id/task_view",
                packageName = "com.miui.home",
                left = 80,
                top = 300,
                right = 900,
                bottom = 1600,
                isClickable = true,
                supportsDismissAction = true
            ),
            RecentsNodeCandidate(
                index = 1,
                label = "",
                contentDescription = "Clear all Recents",
                viewId = "com.miui.home:id/clearAnimView",
                packageName = "com.miui.home",
                left = 460,
                top = 2050,
                right = 620,
                bottom = 2210,
                isClickable = true,
                supportsDismissAction = false
            )
        )
        assertTrue(RecentsCardMatcher.isLikelyRecentsScreen(nodes))
        val clearBtn = RecentsCardMatcher.findClearAllButton(nodes)
        assertNotNull(clearBtn)
        assertEquals("com.miui.home:id/clearAnimView", clearBtn?.viewId)
    }

    @Test
    fun agentTaskEngineCapsStackDepthAndSkipsPlaceholders() {
        AgentTaskEngine.begin("Complete click_ui_element automation task", forceNew = true)
        assertNull(AgentTaskEngine.pushActiveTask("noise burst"))
        assertEquals(0, AgentTaskEngine.pausedStackDepth.value)

        listOf("Task 1", "Task 2", "Task 3", "Task 4", "Task 5").forEach { goal ->
            AgentTaskEngine.begin(goal, forceNew = true)
            AgentTaskEngine.pushActiveTask("pause")
        }
        assertTrue(AgentTaskEngine.pausedStackDepth.value <= 3)
        assertEquals("Task 5", AgentTaskEngine.peekPausedTask()?.goal)
    }
}
