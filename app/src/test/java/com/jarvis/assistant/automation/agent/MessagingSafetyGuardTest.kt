package com.jarvis.assistant.automation.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MessagingSafetyGuardTest {

    @Test
    fun openOnlyMessagingGoalBlocksUnsolicitedComposerTyping() {
        val result = MessagingSafetyGuard.evaluateMessagingType(
            taskGoal = "হোয়াটসঅ্যাপে রহিমের চ্যাট খোলো",
            typedText = "Hi Rahim, how are you?",
            recipientOnlyField = false,
            submitRequested = true,
            stopControlActive = false,
            headerLabels = listOf("Rahim")
        )
        assertFalse(result.authorized)
        assertFalse(result.shouldAutoSubmit)
        assertEquals(MessagingSafetyGuard.Mode.BLOCKED, result.mode)
        assertTrue(result.refusalMessage.contains("Stopped before typing"))
    }

    @Test
    fun silentLiteralMessageAuthorizesTypingAndHonorsExplicitSubmitFlagOnly() {
        val draftOnly = MessagingSafetyGuard.evaluateMessagingType(
            taskGoal = "Silently type a message to Rahul",
            typedText = "I am in a meeting, call you back at 6",
            recipientOnlyField = false,
            submitRequested = false,
            stopControlActive = false,
            headerLabels = listOf("Rahul Das")
        )
        assertTrue(draftOnly.authorized)
        assertFalse(draftOnly.shouldAutoSubmit)
        assertEquals(MessagingSafetyGuard.Mode.VERBATIM_OR_DICTATED, draftOnly.mode)

        val explicitSend = MessagingSafetyGuard.evaluateMessagingType(
            taskGoal = "সাইলেন্টলি রহিমকে মেসেজ পাঠাও",
            typedText = "আসছি",
            recipientOnlyField = false,
            submitRequested = true,
            stopControlActive = false,
            headerLabels = listOf("Rahim")
        )
        assertTrue(explicitSend.authorized)
        assertTrue(explicitSend.shouldAutoSubmit)
        assertEquals(MessagingSafetyGuard.Mode.VERBATIM_OR_DICTATED, explicitSend.mode)
    }

    @Test
    fun explicitReplyIntentSwitchesToExplicitReplyMode() {
        val reply = MessagingSafetyGuard.evaluateMessagingType(
            taskGoal = "Reply to his last message on WhatsApp",
            typedText = "Sure, sounds good!",
            recipientOnlyField = false,
            submitRequested = true,
            stopControlActive = false,
            headerLabels = listOf("Tariq")
        )
        assertTrue(reply.authorized)
        assertTrue(reply.shouldAutoSubmit)
        assertEquals(MessagingSafetyGuard.Mode.EXPLICIT_REPLY, reply.mode)
    }

    @Test
    fun recipientHeaderMismatchBlocksTypingToWrongChat() {
        val mismatch = MessagingSafetyGuard.evaluateMessagingType(
            taskGoal = "Send hello to Rahul on WhatsApp",
            typedText = "Hello",
            recipientOnlyField = false,
            submitRequested = true,
            stopControlActive = false,
            headerLabels = listOf("Siam Ahmed", "online")
        )
        assertFalse(mismatch.authorized)
        assertFalse(mismatch.shouldAutoSubmit)
        assertEquals(MessagingSafetyGuard.Mode.BLOCKED, mismatch.mode)
        assertTrue(mismatch.refusalMessage.contains("Recipient mismatch guard"))
    }

    @Test
    fun accidentalCallAndDeleteTapsAreBlockedUnlessExplicitlyRequested() {
        val accidentalAudioCall = MessagingSafetyGuard.evaluateMessagingClick(
            taskGoal = "Open WhatsApp chat with Nadia",
            targetLabel = "Voice call",
            description = "Audio call"
        )
        assertFalse(accidentalAudioCall.allowed)
        assertTrue(accidentalAudioCall.refusalMessage.contains("Blocked accidental call"))

        val accidentalDelete = MessagingSafetyGuard.evaluateMessagingClick(
            taskGoal = "Send hello to Nadia",
            targetLabel = "Delete for everyone",
            description = null
        )
        assertFalse(accidentalDelete.allowed)
        assertTrue(accidentalDelete.refusalMessage.contains("Blocked sensitive action"))

        val intentionalCall = MessagingSafetyGuard.evaluateMessagingClick(
            taskGoal = "Call Nadia on WhatsApp",
            targetLabel = "Voice call",
            description = null
        )
        assertTrue(intentionalCall.allowed)
    }
}
