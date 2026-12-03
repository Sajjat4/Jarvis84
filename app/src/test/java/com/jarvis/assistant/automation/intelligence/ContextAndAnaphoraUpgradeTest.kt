package com.jarvis.assistant.automation.intelligence

import com.jarvis.assistant.automation.command.CommandParser
import com.jarvis.assistant.automation.command.JarvisCommand
import com.jarvis.assistant.util.PromptGenerator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ContextAndAnaphoraUpgradeTest {

    @Test
    fun `tracks sliding multi-turn history and resolves anaphoric targets and topics`() {
        val ctx = ConversationContextManager()
        ctx.setActiveTarget("WhatsApp", "com.whatsapp")
        ctx.setEntityBindings(contactName = "Rahim", topic = "Quantum Neural Networks", mediaQuery = "Lo-Fi Focus")
        ctx.setDraftText("আজকে মিটিং বিকেল ৫টায়।", awaitingSendApproval = true)
        ctx.recordTurn("user", "WhatsApp-এ রহিমকে মেসেজ লেখো যে আজকে মিটিং বিকেল ৫টায়।")
        ctx.recordTurn("assistant", "ড্রাফট লিখে রেখেছি, পাঠাবো কি?")

        // Switch target and test "আগেরটা" resolves back to WhatsApp
        ctx.setActiveTarget("YouTube", "com.google.android.youtube")
        assertEquals("WhatsApp", ctx.resolveAnaphoricTarget("আগেরটা খোলো")?.appName)
        assertEquals("YouTube", ctx.resolveAnaphoricTarget("ওখানে লিখে দাও")?.appName)
        assertEquals("আজকে মিটিং বিকেল ৫টায়।", ctx.resolveReferentDraft("এটা পাঠিয়ে দাও"))
        assertEquals("Quantum Neural Networks", ctx.resolveAnaphoricTopic("এটার উপর একটা ভিডিও বানাও"))

        val summary = ctx.buildPromptContextSummary()
        assertTrue(summary.contains("Active App/Target: YouTube"))
        assertTrue(summary.contains("Previous App/Target: WhatsApp"))
        assertTrue(summary.contains("Last Contact Mentioned: Rahim"))
        assertTrue(summary.contains("Active Discussion Topic: Quantum Neural Networks"))
    }

    @Test
    fun `guards against negated and conversational phrases executing actions`() {
        val ctx = ConversationContextManager()
        ctx.setActiveTarget("YouTube", "com.google.android.youtube")

        assertEquals(BanglaIntentResolution.None, BanglaIntentResolver.resolve("ইউটিউব খুলো না", ctx))
        assertEquals(BanglaIntentResolution.None, BanglaIntentResolver.resolve("তুমি কেমন আছো?", ctx))
        assertEquals(BanglaIntentResolution.None, BanglaIntentResolver.resolve("ki khobor jarvis?", ctx))

        assertEquals(null, CommandParser.parse("why did you open chrome?").command)
        assertEquals(null, CommandParser.parse("how does quantum gravity work?").command)

        // Memory & explicit video commands remain intact
        val videoCmd = CommandParser.parse("create video about Space Tech").command
        assertTrue(videoCmd is JarvisCommand.CreateMotionVideo)
    }

    @Test
    fun `resolves type-only vs send on anaphoric target and injects context into system prompt`() {
        val ctx = ConversationContextManager()
        ctx.setActiveTarget("Telegram", "org.telegram.messenger")

        val res = BanglaIntentResolver.resolve("ওখানে লিখে দাও hello team পাঠিও না", ctx)
        assertTrue(res is BanglaIntentResolution.TypeText)
        val typed = res as BanglaIntentResolution.TypeText
        assertEquals(TypingMode.TYPE_ONLY, typed.mode)
        assertEquals("Telegram", typed.targetApp)
        assertNotNull(typed.text)

        val prompt = PromptGenerator.generateSystemPrompt(
            personality = "JARVIS",
            userName = "Boss",
            conversationContextSummary = ctx.buildPromptContextSummary()
        )
        assertTrue(prompt.contains("CONTEXT & COREFERENCE UNDERSTANDING"))
        assertTrue(prompt.contains("Active App/Target: Telegram"))
    }
}
