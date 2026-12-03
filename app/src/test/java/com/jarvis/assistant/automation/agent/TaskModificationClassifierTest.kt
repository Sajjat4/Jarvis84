package com.jarvis.assistant.automation.agent

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class TaskModificationClassifierTest {

    @Before
    fun setUp() {
        AgentTaskEngine.resetForSession()
    }

    @After
    fun tearDown() {
        AgentTaskEngine.resetForSession()
    }

    @Test
    fun `detects bengali and english task modifications vs pure questions`() {
        val pausedGoal = "Send WhatsApp message to Rahul saying I am coming at 5"
        assertTrue(TaskModificationClassifier.isModificationRequest("না লিখে বরং লেখো আমি ৬ টায় আসব", pausedGoal))
        assertTrue(TaskModificationClassifier.isModificationRequest("Change the message to I will be late", pausedGoal))
        assertTrue(TaskModificationClassifier.isModificationRequest("ওটা বদলে আরেকটা দাও", pausedGoal))

        assertFalse(TaskModificationClassifier.isModificationRequest("স্ক্রিনে এখন কী লেখা আছে?", pausedGoal))
        assertFalse(TaskModificationClassifier.isModificationRequest("থামো", pausedGoal))
        assertFalse(TaskModificationClassifier.isModificationRequest("What time is it?", pausedGoal))
    }

    @Test
    fun `paused lifo task captures qa first then modification and applies both on resume`() {
        AgentTaskEngine.begin("Type essay about AI in Google Docs")
        val paused = AgentTaskEngine.pushActiveTask("User asked a mid-task question")
        assertNotNull(paused)

        // Step 1: User asks a question mid-automation -> answer recorded
        AgentTaskEngine.recordInterruptQaOnTopPausedTask(
            question = "এখানে কোন মডেল লেখা আছে?",
            answer = "এখানে জেমিনি প্রো লেখা আছে, স্যার।"
        )

        // Step 2: User requests a modification before resuming
        assertTrue(
            AgentTaskEngine.appendModificationToTopPausedTask(
                modification = "AI না লিখে বরং রোবটিক্স নিয়ে লিখো",
                answerContext = "ঠিক আছে, রিজিউম করার পর রোবটিক্স নিয়েই লিখব।"
            )
        )

        val popped = AgentTaskEngine.popAndResumeTask()
        assertNotNull(popped)
        assertTrue(popped!!.interruptingQuestionsAndAnswers.any { it.contains("কোন মডেল") })
        assertEquals(1, popped.pendingModifications.size)

        val effectiveGoal = TaskModificationClassifier.buildResumedGoal(
            originalGoal = popped!!.goal,
            modifications = popped.pendingModifications
        )
        assertTrue(effectiveGoal.contains("Updated per user"))
        assertTrue(effectiveGoal.contains("রোবটিক্স"))

        val resumePrompt = TaskModificationClassifier.buildResumedInstruction(
            originalGoal = popped.goal,
            effectiveGoal = effectiveGoal,
            modifications = popped.pendingModifications,
            interruptingQa = popped.interruptingQuestionsAndAnswers,
            screenSummary = "App: Docs"
        )
        assertTrue(resumePrompt.contains("USER REQUESTED MODIFICATIONS WHILE PAUSED"))
        assertTrue(resumePrompt.contains("Prior Q&A resolved before resuming"))
        assertTrue(resumePrompt.contains("রোবটিক্স"))
    }
}
