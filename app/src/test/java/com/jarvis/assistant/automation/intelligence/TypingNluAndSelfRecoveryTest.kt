package com.jarvis.assistant.automation.intelligence

import com.jarvis.assistant.automation.accessibility.SendClickGuard
import com.jarvis.assistant.automation.command.CommandParser
import com.jarvis.assistant.automation.command.JarvisCommand
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TypingNluAndSelfRecoveryTest {

    private class FakeInputProbe(
        private var focusedAfterClicks: Int = 1,
        private val rejectInjection: Boolean = false,
        private val failSubmit: Boolean = false
    ) : InputTreeProbe {
        private var focusClicks = 0
        var injectedText: String? = null
        var submitCount = 0
        var activePackage: String = "com.openai.chatgpt"

        override fun inspectReadiness(): InputReadinessSnapshot {
            val isFocused = focusClicks >= focusedAfterClicks
            return InputReadinessSnapshot(
                hasActiveWindow = true,
                activePackageName = activePackage,
                hasEditableField = true,
                isFieldFocused = isFocused,
                isUrlBar = false,
                isImeVisible = isFocused,
                currentFieldText = injectedText
            )
        }

        override fun focusEditableField(targetHintX: Float?, targetHintY: Float?): Boolean {
            focusClicks++
            return true
        }

        override fun injectText(text: String, appendMode: Boolean): Boolean {
            if (rejectInjection) return false
            injectedText = if (appendMode && !injectedText.isNullOrBlank()) {
                "${injectedText}\n$text"
            } else {
                text
            }
            return true
        }

        override fun readBackFieldText(): String? = injectedText

        override fun clickSubmitControl(): Boolean {
            if (failSubmit) return false
            submitCount++
            return true
        }
    }

    @Test
    fun test09_typingReadinessBanglaMultilineAndReadBackVerification() = runBlocking {
        val probe = FakeInputProbe(focusedAfterClicks = 1)
        val engine = SmartTypingEngine()
        val multilineBangla = "হ্যালো ভাই,\nকেমন আছো? (Test 123)!"

        val result = engine.typeAndOptionallySend(
            probe = probe,
            request = SmartTypingRequest(
                text = multilineBangla,
                mode = TypingMode.TYPE_ONLY,
                expectedPackage = "com.openai.chatgpt"
            )
        )

        assertTrue(result.success)
        assertTrue(result.textVerified)
        assertFalse(result.sendExecuted)
        assertEquals(0, probe.submitCount)
        assertTrue(SmartTypingEngine.verifyInjectedText(multilineBangla, result.readBackText))
    }

    @Test
    fun test10_typeOnlyVsExplicitSendSeparationAndDuplicateSendGuard() = runBlocking {
        var now = 10_000L
        val engine = SmartTypingEngine(timeProviderMs = { now })
        val probe = FakeInputProbe(focusedAfterClicks = 0)

        // Type-only phrase must NEVER trigger send
        val typeOnlyIntent = BanglaIntentResolver.resolve("আগে লিখে রাখো, পাঠিও না: আমি আসছি")
        assertTrue(typeOnlyIntent is BanglaIntentResolution.TypeText)
        assertEquals(TypingMode.TYPE_ONLY, (typeOnlyIntent as BanglaIntentResolution.TypeText).mode)

        val draftRes = engine.typeAndOptionallySend(
            probe,
            SmartTypingRequest(
                text = typeOnlyIntent.text,
                mode = typeOnlyIntent.mode,
                taskId = "msg-1"
            )
        )
        assertTrue(draftRes.success)
        assertFalse(draftRes.sendExecuted)
        assertEquals(0, probe.submitCount)

        // Explicit send phrase triggers submit exactly once
        val sendIntent = BanglaIntentResolver.resolve("লিখে পাঠিয়ে দাও: আমি আসছি")
        assertTrue(sendIntent is BanglaIntentResolution.TypeText)
        assertEquals(TypingMode.TYPE_AND_EXPLICIT_SEND, (sendIntent as BanglaIntentResolution.TypeText).mode)

        val sendRes1 = engine.typeAndOptionallySend(
            probe,
            SmartTypingRequest(
                text = sendIntent.text,
                mode = sendIntent.mode,
                taskId = "msg-1"
            )
        )
        assertTrue(sendRes1.success)
        assertTrue(sendRes1.sendExecuted)
        assertEquals(1, probe.submitCount)

        // Calling again immediately with same payload -> duplicate send blocked!
        now += 1_000L
        val sendRes2 = engine.typeAndOptionallySend(
            probe,
            SmartTypingRequest(
                text = sendIntent.text,
                mode = sendIntent.mode,
                taskId = "msg-1"
            )
        )
        assertTrue(sendRes2.success)
        assertFalse(sendRes2.sendExecuted)
        assertTrue(sendRes2.duplicateSendBlocked)
        assertEquals(1, probe.submitCount)
    }

    @Test
    fun test11_contextTrackingAnaphoraCorrectionAndRepeat() {
        val ctx = ConversationContextManager()
        ctx.setActiveTarget("WhatsApp", "com.whatsapp")
        ctx.setActiveTarget("ChatGPT", "com.openai.chatgpt")
        ctx.setDraftText("আজকে মিটিং কখন?", awaitingSendApproval = true)
        ctx.recordTaskStarted("open:ChatGPT")
        ctx.markCompleted("open:ChatGPT")

        // Correction -> "না না, ওটা না, আগেরটা"
        val correction = BanglaIntentResolver.resolve("না না, ওটা না, আগেরটা", ctx)
        assertTrue(correction is BanglaIntentResolution.SwitchToPreviousTarget)
        assertEquals("com.whatsapp", (correction as BanglaIntentResolution.SwitchToPreviousTarget).resolvedTarget?.packageName)

        // Anaphora on active draft -> "এটা লিখে দাও" pulls draftText from context
        val typeDraft = BanglaIntentResolver.resolve("এটা লিখে দাও", ctx)
        assertTrue(typeDraft is BanglaIntentResolution.TypeText)
        assertEquals("আজকে মিটিং কখন?", (typeDraft as BanglaIntentResolution.TypeText).text)
        assertEquals(TypingMode.TYPE_ONLY, typeDraft.mode)

        // Repeat -> "আবার করো"
        val repeat = BanglaIntentResolver.resolve("আবার করো", ctx)
        assertTrue(repeat is BanglaIntentResolution.RepeatLastTask)
        assertEquals("open:ChatGPT", (repeat as BanglaIntentResolution.RepeatLastTask).taskDescription)
    }

    @Test
    fun test12_emotionalAndFrustratedInputGuardrail() {
        val ctx = ConversationContextManager()
        ctx.setDraftText("Hello", awaitingSendApproval = true)

        val frustrated = BanglaIntentResolver.resolve("আরে ভাই, আমি তো বললাম পাঠাতে না!", ctx)
        assertTrue(frustrated is BanglaIntentResolution.EmotionalStopGuardrail)

        // Even while CommandParser is awaiting confirmation, emotional pushback must STOP, never confirm!
        val parsed = CommandParser.parse(
            input = "আরে ভাই, আমি তো বললাম পাঠাতে না!",
            isAwaitingConfirmation = true,
            contextManager = ctx
        )
        assertTrue(parsed.command is JarvisCommand.StopAutomation)
        assertEquals("EMOTIONAL_STOP_GUARDRAIL", parsed.matchedPattern)
    }

    @Test
    fun test13_immediateStopPauseAndCancel() {
        val pause = BanglaIntentResolver.resolve("একটু দাঁড়াও")
        assertTrue(pause is BanglaIntentResolution.PauseTask)
        assertTrue(CommandParser.isStopAutomationPhrase("একটু দাঁড়াও"))

        val cancel = BanglaIntentResolver.resolve("থাক, আর দরকার নেই")
        assertTrue(cancel is BanglaIntentResolution.CancelTask)
        assertTrue(CommandParser.isStopAutomationPhrase("থাক, আর দরকার নেই"))

        val parsedCancel = CommandParser.parse("থাক, আর দরকার নেই")
        assertTrue(parsedCancel.command is JarvisCommand.StopAutomation)

        val parsedPause = CommandParser.parse("একটু দাঁড়াও")
        assertTrue(parsedPause.command is JarvisCommand.PauseTask)
    }

    @Test
    fun test14_selfRecoveryLoopClassifiesRecoversReverifiesAndStopsBounded() = runBlocking {
        val manager = SelfRecoveryManager(maxRetries = 2)
        var focused = false
        var typed: String? = null

        val probe = object : InputTreeProbe {
            override fun inspectReadiness() = InputReadinessSnapshot(
                hasActiveWindow = true,
                activePackageName = "com.whatsapp",
                hasEditableField = true,
                isFieldFocused = focused,
                isUrlBar = false,
                isImeVisible = focused,
                currentFieldText = typed
            )
            override fun focusEditableField(targetHintX: Float?, targetHintY: Float?): Boolean {
                focused = true
                return true
            }
            override fun injectText(text: String, appendMode: Boolean): Boolean {
                if (!focused) return false
                typed = text
                return true
            }
            override fun readBackFieldText(): String? = typed
            override fun clickSubmitControl(): Boolean = true
        }

        val verifier = ActionVerificationManager(
            foregroundPackageProvider = { "com.whatsapp" },
            readinessProvider = { probe.inspectReadiness() }
        )

        // Scenario A: first attempt fails INPUT_NOT_FOCUSED -> recovers via REFOCUS_INPUT -> second attempt verified!
        val recoveredOutcome = manager.executeWithRecovery(
            stepName = "type_message",
            action = { _ ->
                val ok = probe.injectText("Salam", false)
                ok to typed
            },
            verify = { _ ->
                val focusCheck = verifier.verifyInputFocused()
                if (!focusCheck.verified) focusCheck else verifier.verifyTypedContent("Salam")
            },
            recover = { decision, _, _ ->
                if (decision == RecoveryDecision.REFOCUS_INPUT) {
                    probe.focusEditableField()
                } else false
            }
        )

        assertTrue(recoveredOutcome.success)
        assertTrue(recoveredOutcome.verified)
        assertEquals(2, recoveredOutcome.attempts)
        assertEquals(FailureCategory.INPUT_NOT_FOCUSED, recoveredOutcome.trace.first().failureCategory)
        assertEquals(RecoveryDecision.REFOCUS_INPUT, recoveredOutcome.trace.first().recoveryDecision)

        // Scenario B: persistent unrecoverable failure stops cleanly within maxRetries
        val failedOutcome = manager.executeWithRecovery<String>(
            stepName = "click_missing_button",
            action = { _ -> false to null },
            verify = { _ -> ActionVerificationResult(false, "UI element missing on screen") },
            recover = { _, _, _ -> false }
        )
        assertFalse(failedOutcome.success)
        assertFalse(failedOutcome.verified)
        assertEquals(3, failedOutcome.attempts) // 1 initial + 2 retries
        assertNotNull(failedOutcome.finalCategory)
    }

    @Test
    fun test15_commandParserBanglaAndLegacyRegression() {
        val bnOpen = CommandParser.parse("চ্যাটজিপিটি খোলো")
        assertTrue(bnOpen.command is JarvisCommand.OpenApp)
        assertEquals("চ্যাটজিপিটি", (bnOpen.command as JarvisCommand.OpenApp).packageName)

        val banglishOpen = CommandParser.parse("bkash chalu koro")
        assertTrue(banglishOpen.command is JarvisCommand.OpenApp)
        assertEquals("bkash", (banglishOpen.command as JarvisCommand.OpenApp).packageName)

        val enOpen = CommandParser.parse("open whatsapp")
        assertTrue(enOpen.command is JarvisCommand.OpenApp)
        assertEquals("whatsapp", (enOpen.command as JarvisCommand.OpenApp).packageName)

        val flashOn = CommandParser.parse("turn on flashlight")
        assertTrue(flashOn.command is JarvisCommand.Flash)
        assertTrue((flashOn.command as JarvisCommand.Flash).enabled)

        val typeOnlyCmd = CommandParser.parse("এটা লিখে দাও: আসসালামু আলাইকুম")
        assertTrue(typeOnlyCmd.command is JarvisCommand.SmartTypeInActiveApp)
        val typeCmd = typeOnlyCmd.command as JarvisCommand.SmartTypeInActiveApp
        assertEquals("আসসালামু আলাইকুম", typeCmd.text)
        assertEquals(TypingMode.TYPE_ONLY, typeCmd.mode)

        val sendCmd = CommandParser.parse("লিখে পাঠিয়ে দাও: আসসালামু আলাইকুম")
        assertTrue(sendCmd.command is JarvisCommand.SmartTypeInActiveApp)
        assertEquals(TypingMode.TYPE_AND_EXPLICIT_SEND, (sendCmd.command as JarvisCommand.SmartTypeInActiveApp).mode)
    }

    @Test
    fun test16_smartTypingAppendModePreservesPriorDraftAndNeverAutoSubmits() = runBlocking {
        val probe = FakeInputProbe(focusedAfterClicks = 0)
        val engine = SmartTypingEngine()

        val first = engine.typeAndOptionallySend(
            probe = probe,
            request = SmartTypingRequest(
                text = "First paragraph line",
                mode = TypingMode.TYPE_ONLY,
                appendMode = false,
                expectedPackage = "com.openai.chatgpt"
            )
        )
        assertTrue(first.success)
        assertFalse(first.sendExecuted)

        val appended = engine.typeAndOptionallySend(
            probe = probe,
            request = SmartTypingRequest(
                text = "second combined detail",
                mode = TypingMode.TYPE_ONLY,
                appendMode = true,
                expectedPackage = "com.openai.chatgpt"
            )
        )
        assertTrue(appended.success)
        assertTrue(appended.textVerified)
        assertFalse(appended.sendExecuted)
        assertEquals(0, probe.submitCount)
        assertTrue(probe.injectedText?.contains("First paragraph line") == true)
        assertTrue(probe.injectedText?.contains("second combined detail") == true)
    }

    @Test
    fun test17_sendClickGuardEnforcesAtomicSingleClickAndDebounceCooldown() {
        SendClickGuard.resetForTests()
        var clickCount = 0

        val firstAcquired = SendClickGuard.tryAcquire(targetKey = "send_submit", nowMs = 5_000L, cooldownMs = 1_200L)
        assertTrue(firstAcquired)
        assertTrue(SendClickGuard.isClickInFlight())

        // Concurrent acquisition while click is in flight is rejected atomically
        assertFalse(SendClickGuard.tryAcquire(targetKey = "send_submit", nowMs = 5_010L, cooldownMs = 1_200L))

        clickCount++
        SendClickGuard.release(targetKey = "send_submit", succeeded = true, nowMs = 5_020L)
        assertFalse(SendClickGuard.isClickInFlight())
        assertEquals(1, clickCount)

        // Rapid double-click within cooldown window is blocked
        val doubleTap = SendClickGuard.withSingleClick(targetKey = "send_submit", nowMs = 5_400L, cooldownMs = 1_200L) {
            clickCount++
            true
        }
        assertFalse(doubleTap)
        assertEquals(1, clickCount)

        // Once cooldown passes, another legitimate click is allowed
        val afterCooldown = SendClickGuard.withSingleClick(targetKey = "send_submit", nowMs = 6_300L, cooldownMs = 1_200L) {
            clickCount++
            true
        }
        assertTrue(afterCooldown)
        assertEquals(2, clickCount)
        SendClickGuard.resetForTests()
    }

    @Test
    fun test18_directTextInjectionReadyBypassesSoftKeyboardFocusWait() = runBlocking {
        var focusCalls = 0
        val directProbe = object : InputTreeProbe {
            override fun inspectReadiness() = InputReadinessSnapshot(
                hasActiveWindow = true,
                activePackageName = "com.facebook.orca",
                hasEditableField = true,
                isFieldFocused = false,
                isUrlBar = false,
                isImeVisible = false,
                currentFieldText = null,
                directTextInjectionReady = true
            )
            override fun focusEditableField(targetHintX: Float?, targetHintY: Float?): Boolean {
                focusCalls++
                return true
            }
            override fun injectText(text: String, appendMode: Boolean): Boolean = true
            override fun readBackFieldText(): String? = "Salam"
            override fun clickSubmitControl(): Boolean = true
        }

        val readiness = InputFieldReadinessDetector.awaitInputReadiness(
            probe = directProbe,
            expectedPackage = "com.facebook.orca",
            timeoutMs = 500L
        )
        assertTrue(readiness.isReadyForTyping)
        assertEquals(0, focusCalls)
    }
}
