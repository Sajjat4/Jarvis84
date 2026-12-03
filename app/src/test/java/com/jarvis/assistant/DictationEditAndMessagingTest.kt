package com.jarvis.assistant

import com.jarvis.assistant.automation.agent.MessagingSafetyGuard
import com.jarvis.assistant.automation.command.CommandParser
import com.jarvis.assistant.automation.command.JarvisCommand
import com.jarvis.assistant.automation.intelligence.BanglaIntentResolution
import com.jarvis.assistant.automation.intelligence.BanglaIntentResolver
import com.jarvis.assistant.automation.intelligence.ContextualTextEditor
import com.jarvis.assistant.automation.intelligence.EditPlanOutcome
import com.jarvis.assistant.automation.intelligence.LiveDictationController
import com.jarvis.assistant.automation.intelligence.NaturalMessageComposer
import com.jarvis.assistant.automation.intelligence.SpeechIntentCategory
import com.jarvis.assistant.automation.intelligence.SpeechIntentClassifier
import com.jarvis.assistant.automation.intelligence.TypingMode
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DictationEditAndMessagingTest {

    @Before
    fun setUp() {
        LiveDictationController.resetSession()
    }

    @After
    fun tearDown() {
        LiveDictationController.resetSession()
    }

    @Test
    fun `bounded one-shot dictation lifecycle arms on টাইপ, inserts next utterance once, and protects post-typing commands`() {
        val t0 = 10_000L
        val enter = LiveDictationController.classifyUtterance("টাইপ", nowMs = t0)
        assertTrue(enter is LiveDictationController.DictationAction.EnterArmed)
        assertEquals(LiveDictationController.DictationState.DICTATION_ARMED, LiveDictationController.dictationState.value)

        LiveDictationController.onVadSpeechStarted(t0 + 200L)
        assertEquals(LiveDictationController.DictationState.CAPTURING, LiveDictationController.dictationState.value)

        val insert = LiveDictationController.classifyUtterance("আমি আজ বিকেলে আসবো", nowMs = t0 + 900L)
        assertTrue(insert is LiveDictationController.DictationAction.InsertOneShot)
        val shot = insert as LiveDictationController.DictationAction.InsertOneShot
        assertEquals("আমি আজ বিকেলে আসবো", shot.text)
        assertEquals(LiveDictationController.DictationState.TRANSCRIBING, LiveDictationController.dictationState.value)

        assertTrue(LiveDictationController.beginInsertion(shot.sessionId))
        assertFalse("Same session cannot double-insert", LiveDictationController.beginInsertion(shot.sessionId))
        LiveDictationController.markVerifying(shot.sessionId)
        LiveDictationController.finishInsertionSession(shot.sessionId, succeeded = true)
        assertEquals(LiveDictationController.DictationState.IDLE, LiveDictationController.dictationState.value)
        assertFalse(LiveDictationController.isArmedOrCapturing())

        val protectedCommands = listOf(
            "এই লেখাটা পরিবর্তন করো",
            "শেষের শব্দটা বাদ দাও",
            "না শব্দটা বাদ দাও",
            "এটা ঠিক করো",
            "এখন থেকে এই কমান্ড ফলো করো"
        )
        for (cmd in protectedCommands) {
            assertEquals(
                "Post-dictation command '$cmd' must never enter dictation",
                LiveDictationController.DictationAction.NotHandled,
                LiveDictationController.classifyUtterance(cmd, nowMs = t0 + 2_000L)
            )
            assertTrue(SpeechIntentClassifier.isProtectedCommandNotForRawTyping(cmd))
        }
    }

    @Test
    fun `bounded dictation session expires cleanly after timeout back to IDLE`() {
        val t0 = 5_000L
        LiveDictationController.armOneShotSession(t0)
        assertTrue(LiveDictationController.isArmedOrCapturing())
        assertFalse(LiveDictationController.checkTimeout(t0 + 3_000L))
        assertTrue(LiveDictationController.checkTimeout(t0 + LiveDictationController.DEFAULT_ARMED_TIMEOUT_MS + 100L))
        assertEquals(LiveDictationController.DictationState.IDLE, LiveDictationController.dictationState.value)
    }

    @Test
    fun `intent compose লেখো extracts clean body without literal framing phrase`() {
        assertEquals(
            "আমি কাল আসব",
            NaturalMessageComposer.extractComposeWriteText("এখানে লেখো যে আমি কাল আসব")
        )
        val res = BanglaIntentResolver.resolve("এখানে লেখো যে আমি কাল আসব")
        assertTrue(res is BanglaIntentResolution.TypeText)
        val typed = res as BanglaIntentResolution.TypeText
        assertEquals("আমি কাল আসব", typed.text)
        assertEquals(TypingMode.TYPE_ONLY, typed.mode)
    }

    @Test
    fun `contextual text editor handles all 9 natural edit scenarios accurately and checks ambiguity`() {
        // 1. Delete last word
        val delLastWord = ContextualTextEditor.planEdit("আমি কাল অফিসে যাবো।", "শেষের শব্দটা কেটে দাও") as EditPlanOutcome.Ready
        assertEquals("আমি কাল অফিসে।", delLastWord.updatedText)

        // 2. Delete specific word & ambiguity detection when multiple occurrences exist
        val delNaUnique = ContextualTextEditor.planEdit("আমি কাল না যেতে পারি।", "না শব্দটা বাদ দাও") as EditPlanOutcome.Ready
        assertEquals("আমি কাল যেতে পারি।", delNaUnique.updatedText)
        assertFalse(delNaUnique.updatedText.contains(" না "))

        val delNaAmbiguous = ContextualTextEditor.planEdit("না ভাই আমি না আসবো।", "না শব্দটা বাদ দাও")
        assertTrue(delNaAmbiguous is EditPlanOutcome.Ambiguous)

        // 3. Delete last sentence
        val delLastSentence = ContextualTextEditor.planEdit(
            "প্রথম বাক্য ঠিক আছে। দ্বিতীয় বাক্যটা মুছে দাও।",
            "শেষের sentence-টা delete করো"
        ) as EditPlanOutcome.Ready
        assertEquals("প্রথম বাক্য ঠিক আছে।", delLastSentence.updatedText)

        // 4. Delete middle clause
        val delMid = ContextualTextEditor.planEdit(
            "আমি সকালে আসবো। মাঝখানে একটা জরুরি কাজ আছে। বিকেলে আবার দেখা হবে।",
            "মাঝখানের এই কথাটা বাদ দাও"
        ) as EditPlanOutcome.Ready
        assertTrue(delMid.updatedText.contains("আমি সকালে আসবো।"))
        assertTrue(delMid.updatedText.contains("বিকেলে আবার দেখা হবে।"))
        assertFalse(delMid.updatedText.contains("জরুরি কাজ"))

        // 5. Replace word ("কালকের জায়গায় আগামীকাল লিখো")
        val replaceWord = ContextualTextEditor.planEdit("আমি কালকে বাজারে যাবো", "কালকের জায়গায় আগামীকাল লিখো") as EditPlanOutcome.Ready
        assertEquals("আমি আগামীকাল বাজারে যাবো", replaceWord.updatedText)

        // 6. Spelling fix
        val fixBanglaSpell = ContextualTextEditor.planEdit("আমি আগামিকাল আসবো", "এই শব্দটার বানান ঠিক করো") as EditPlanOutcome.Ready
        assertEquals("আমি আগামীকাল আসবো", fixBanglaSpell.updatedText)

        val fixEnglishSpell = ContextualTextEditor.planEdit("See you tommorow morning", "বানান ঠিক করো") as EditPlanOutcome.Ready
        assertEquals("See you tomorrow morning", fixEnglishSpell.updatedText)

        // 7. Preserve earlier text & modify only targeted part
        val targeted = ContextualTextEditor.planEdit(
            "সোমবার মিটিং হবে সকালে।",
            "আগের লেখাটা রেখে শুধু \"সোমবার\" পরিবর্তন করে \"বুধবার\" করো"
        ) as EditPlanOutcome.Ready
        assertEquals("বুধবার মিটিং হবে সকালে।", targeted.updatedText)

        // 8. Append question at end
        val appendQ = ContextualTextEditor.planEdit("আমি ৫টায় পৌঁছাবো।", "শেষে একটা প্রশ্ন যোগ করো তুমি ফ্রি আছো তো") as EditPlanOutcome.Ready
        assertEquals("আমি ৫টায় পৌঁছাবো। তুমি ফ্রি আছো তো?", appendQ.updatedText)

        // 9. Shorten sentence
        val shortened = ContextualTextEditor.planEdit(
            "প্রথম কথা ঠিক আছে। আসলে সত্যি বলতে আমরা অনেকটা দেরি করে অফিসে পৌঁছাতে পারি।",
            "এই sentence-টা ছোট করে দাও"
        ) as EditPlanOutcome.Ready
        assertTrue(shortened.updatedText.contains("প্রথম কথা ঠিক আছে।"))
        assertTrue(shortened.updatedText.length < "প্রথম কথা ঠিক আছে। আসলে সত্যি বলতে আমরা অনেকটা দেরি করে অফিসে পৌঁছাতে পারি।".length)

        // Verify CommandParser routes edits to ContextualTextEdit rather than CancelTask ("বাদ দাও")
        val parsedEdit = CommandParser.parse("না শব্দটা বাদ দাও").command
        assertTrue(parsedEdit is JarvisCommand.ContextualTextEdit)
        val parsedCancel = CommandParser.parse("কাজটা বাদ দাও").command
        assertTrue(parsedCancel is JarvisCommand.StopAutomation)
    }

    @Test
    fun `natural message composer converts Bangla & Banglish indirect speech and safety guard enforces Bangla recipient headers`() {
        val askPlan = NaturalMessageComposer.composeMessagePlan("ওকে জিজ্ঞেস করো সে কালকে আসবে কিনা")!!
        assertEquals("তুমি কি কাল আসবে?", askPlan.composedText)
        assertTrue(askPlan.isQuestion)

        val messengerPlan = NaturalMessageComposer.composeMessagePlan("মেসেঞ্জারে বলো আজকে তার কোনো কাজ আছে কিনা")!!
        assertEquals("Messenger", messengerPlan.targetApp)
        assertEquals("আজকে তোমার কোনো কাজ আছে?", messengerPlan.composedText)

        val tellPlan = NaturalMessageComposer.composeMessagePlan("ওকে বলো আমি একটু পরে আসছি")!!
        assertEquals("আমি একটু পরে আসছি।", tellPlan.composedText)
        assertFalse(tellPlan.isQuestion)

        val banglishPlan = NaturalMessageComposer.composeMessagePlan("oke jigesh koro se kalke asbe kina")!!
        assertTrue(banglishPlan.composedText.contains("tumi ki"))
        assertTrue(banglishPlan.composedText.endsWith("?"))

        // CommandParser routes natural messaging cleanly
        val parsed = CommandParser.parse("মেসেঞ্জারে বলো আজকে তার কোনো কাজ আছে কিনা").command
        assertTrue(parsed is JarvisCommand.NaturalComposeMessage)
        assertEquals(SpeechIntentCategory.MESSAGE_COMPOSE_OR_SEND, SpeechIntentClassifier.classify("ওকে বলো আমি একটু পরে আসছি").category)

        // Unicode/Bangla recipient header safety check
        val blockedWrongHeader = MessagingSafetyGuard.evaluateMessagingType(
            taskGoal = "রহিমকে জিজ্ঞেস করো সে কাল আসবে কিনা",
            typedText = "তুমি কি কাল আসবে?",
            recipientOnlyField = false,
            submitRequested = true,
            stopControlActive = false,
            headerLabels = listOf("করিম")
        )
        assertFalse(blockedWrongHeader.authorized)

        val allowedMatchingHeader = MessagingSafetyGuard.evaluateMessagingType(
            taskGoal = "রহিমকে জিজ্ঞেস করো সে কাল আসবে কিনা",
            typedText = "তুমি কি কাল আসবে?",
            recipientOnlyField = false,
            submitRequested = true,
            stopControlActive = false,
            headerLabels = listOf("রহিম")
        )
        assertTrue(allowedMatchingHeader.authorized)
        assertNotNull(allowedMatchingHeader)
    }
}
