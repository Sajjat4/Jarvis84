package com.jarvis.assistant.automation.messenger

import android.graphics.Rect
import com.jarvis.assistant.automation.agent.MessagingSafetyGuard
import com.jarvis.assistant.vision.UiElementInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MessengerSmartDirectorTest {

    private val screenW = 1080
    private val screenH = 2400

    private fun rect(l: Int, t: Int, r: Int, b: Int): Rect = Rect().apply {
        left = l
        top = t
        right = r
        bottom = b
    }

    private fun node(
        id: Int = 1,
        text: String = "",
        desc: String = "",
        cls: String = "android.view.ViewGroup",
        viewId: String = "",
        l: Int = 0,
        t: Int = 0,
        r: Int = 100,
        b: Int = 100,
        clickable: Boolean = true,
        editable: Boolean = false
    ) = UiElementInfo(
        id = id,
        text = text,
        contentDescription = desc,
        className = cls,
        viewId = viewId,
        bounds = rect(l, t, r, b),
        isClickable = clickable,
        isCheckable = false,
        isChecked = false,
        isEditable = editable,
        isScrollable = false,
        isDirectlyClickable = clickable,
        isVisibleToUser = true
    )

    @Test
    fun expandedFloatingChatHeadIsUsedWithoutLaunchingFullApp() {
        val windows = listOf(
            MessengerScreenAnalyzer.WindowCandidate(
                bounds = rect(40, 220, 1040, 2100),
                isOverlayOrFloating = true,
                hasEditableComposer = true
            )
        )
        val plan = MessengerScreenAnalyzer.evaluateWindowPlan(
            foregroundPackage = "com.android.launcher3",
            messengerWindows = windows,
            screenWidth = screenW,
            screenHeight = screenH
        )
        assertTrue(plan.useExpandedFloatingWindow)
        assertNull(plan.tapBubbleBounds)
        assertFalse(plan.shouldLaunchFullApp)
    }

    @Test
    fun collapsedChatHeadBubbleTriggersBubbleTapInsteadOfFullLaunch() {
        val bubbleRect = rect(910, 620, 1070, 780)
        val windows = listOf(
            MessengerScreenAnalyzer.WindowCandidate(
                bounds = bubbleRect,
                isOverlayOrFloating = true,
                hasEditableComposer = false
            )
        )
        val plan = MessengerScreenAnalyzer.evaluateWindowPlan(
            foregroundPackage = "com.whatsapp",
            messengerWindows = windows,
            screenWidth = screenW,
            screenHeight = screenH
        )
        assertFalse(plan.useExpandedFloatingWindow)
        assertNotNull(plan.tapBubbleBounds)
        assertEquals(910, plan.tapBubbleBounds!!.left)
        assertFalse(plan.shouldLaunchFullApp)
    }

    @Test
    fun noChatHeadWindowsFallsBackToLaunchingMessenger() {
        val plan = MessengerScreenAnalyzer.evaluateWindowPlan(
            foregroundPackage = "com.android.launcher3",
            messengerWindows = emptyList(),
            screenWidth = screenW,
            screenHeight = screenH
        )
        assertFalse(plan.useExpandedFloatingWindow)
        assertNull(plan.tapBubbleBounds)
        assertTrue(plan.shouldLaunchFullApp)
    }

    @Test
    fun homeChatRowBeatsStoriesTrayTileAndRequiresNoSearchWhenVisible() {
        val elements = listOf(
            node(id = 1, text = "Chats", l = 48, t = 120, r = 240, b = 180, clickable = false),
            node(id = 2, text = "Ask Meta AI or Search", l = 40, t = 210, r = 1040, b = 310),
            // Narrow Stories tray tile near top
            node(id = 3, desc = "MD Ifat", l = 220, t = 340, r = 400, b = 520),
            // Full-width Inbox conversation row below tray
            node(
                id = 4,
                desc = "MD Ifat Shaik, MD Ifat sent a voice message., 6:31 PM",
                l = 0,
                t = 760,
                r = 1080,
                b = 930
            ),
            node(id = 5, desc = "Sakib Hasan, Okay see you tomorrow", l = 0, t = 940, r = 1080, b = 1110)
        )

        val matched = MessengerScreenAnalyzer.findDirectHomeChatMatch(
            elements = elements,
            targetName = "Ifat",
            screenWidth = screenW,
            screenHeight = screenH
        )
        assertNotNull(matched)
        assertEquals(4, matched!!.id)

        val missing = MessengerScreenAnalyzer.findDirectHomeChatMatch(
            elements = elements,
            targetName = "Zayed",
            screenWidth = screenW,
            screenHeight = screenH
        )
        assertNull(missing)
    }

    @Test
    fun chatHeaderVerificationReadsTopTitleDirectlyWithoutProfileTap() {
        val elements = listOf(
            node(id = 1, desc = "Back", l = 20, t = 90, r = 110, b = 180),
            node(id = 2, text = "MD Ifat Shaik", l = 150, t = 95, r = 560, b = 145, clickable = true),
            node(id = 3, text = "Active now", l = 150, t = 148, r = 340, b = 185, clickable = false),
            node(id = 4, desc = "Audio call", l = 740, t = 90, r = 830, b = 180),
            node(id = 5, desc = "Video call", l = 850, t = 90, r = 940, b = 180),
            node(id = 6, desc = "Conversation information", l = 960, t = 90, r = 1050, b = 180),
            node(id = 7, text = "Message", cls = "android.widget.EditText", l = 160, t = 2160, r = 840, b = 2280, editable = true)
        )

        assertTrue(MessengerScreenAnalyzer.isInsideConversationThread(elements, screenW, screenH))
        val header = MessengerScreenAnalyzer.extractChatHeaderName(elements, screenW, screenH)
        assertEquals("MD Ifat Shaik", header)
        assertTrue(MessengerScreenAnalyzer.doesRecipientMatch(header, "Ifat"))
        assertFalse(MessengerScreenAnalyzer.doesRecipientMatch(header, "Sakib"))
    }

    @Test
    fun audioAndVideoCallButtonsWorkForLabeledAndUnlabeledHeaders() {
        val labeledHeader = listOf(
            node(id = 1, desc = "Back", l = 20, t = 90, r = 110, b = 180),
            node(id = 2, desc = "Start a voice call", l = 740, t = 90, r = 830, b = 180),
            node(id = 3, desc = "Start a video call", l = 850, t = 90, r = 940, b = 180),
            node(id = 4, desc = "Info", l = 960, t = 90, r = 1050, b = 180)
        )
        assertEquals(2, MessengerScreenAnalyzer.findCallButton(labeledHeader, isVideo = false, screenWidth = screenW, screenHeight = screenH)?.id)
        assertEquals(3, MessengerScreenAnalyzer.findCallButton(labeledHeader, isVideo = true, screenWidth = screenW, screenHeight = screenH)?.id)

        val unlabeledHeader = listOf(
            node(id = 10, desc = "Back", l = 20, t = 90, r = 110, b = 180),
            node(id = 11, cls = "android.widget.ImageView", viewId = "btn_a", l = 740, t = 90, r = 830, b = 180),
            node(id = 12, cls = "android.widget.ImageView", viewId = "btn_v", l = 850, t = 90, r = 940, b = 180),
            node(id = 13, cls = "android.widget.ImageView", viewId = "btn_i", l = 960, t = 90, r = 1050, b = 180)
        )
        assertEquals(11, MessengerScreenAnalyzer.findCallButton(unlabeledHeader, isVideo = false, screenWidth = screenW, screenHeight = screenH)?.id)
        assertEquals(12, MessengerScreenAnalyzer.findCallButton(unlabeledHeader, isVideo = true, screenWidth = screenW, screenHeight = screenH)?.id)
    }

    @Test
    fun voiceMessagePlayFindsLatestClipAndTargetsLeftPlayButton() {
        val elements = listOf(
            node(id = 1, desc = "Voice message 0:08, Click to play", l = 140, t = 1200, r = 680, b = 1330),
            node(id = 2, desc = "Voice message 0:24, Click to play", l = 140, t = 1520, r = 740, b = 1650)
        )
        val target = MessengerScreenAnalyzer.findVoiceMessagePlayTarget(
            elements = elements,
            targetSnippet = null,
            screenWidth = screenW,
            screenHeight = screenH
        )
        assertNotNull(target)
        assertEquals(2, target!!.id)

        val (tapX, tapY) = MessengerScreenAnalyzer.computeVoicePlayTapPoint(target.bounds, screenW)
        // Left-side Play triangle inside wide 600px bubble -> must be near left side, well below horizontal center (440f)
        assertTrue("Expected left-side tapX < 300f, got $tapX", tapX in 152f..290f)
        assertEquals(1585f, tapY, 0.5f)
    }

    @Test
    fun swipeToReplySwipesTowardCenterAndDetectsReplyBar() {
        val incomingBubble = node(id = 1, text = "Tumi kothay acho?", l = 120, t = 1420, r = 620, b = 1520)
        val incomingTraj = MessengerScreenAnalyzer.computeSwipeToReplyTrajectory(incomingBubble.bounds, screenW)
        assertTrue("Incoming left bubble should swipe right", incomingTraj.endX > incomingTraj.startX)

        val outgoingBubble = node(id = 2, text = "Ami basay", l = 520, t = 1560, r = 980, b = 1660)
        val outgoingTraj = MessengerScreenAnalyzer.computeSwipeToReplyTrajectory(outgoingBubble.bounds, screenW)
        assertTrue("Outgoing right bubble should swipe left", outgoingTraj.endX < outgoingTraj.startX)

        val withReplyBar = listOf(
            node(id = 3, text = "Replying to MD Ifat Shaik", l = 40, t = 2040, r = 880, b = 2110),
            node(id = 4, text = "Message", cls = "android.widget.EditText", l = 160, t = 2160, r = 840, b = 2280, editable = true)
        )
        assertTrue(MessengerScreenAnalyzer.hasReplyBarVisible(withReplyBar, screenH))
        assertFalse(MessengerScreenAnalyzer.hasReplyBarVisible(listOf(incomingBubble), screenH))
    }

    @Test
    fun openMessengerSeparatesHomeOpenFromSending() {
        assertEquals(MessengerAction.OPEN_HOME, MessengerAction.fromString("open_home"))
        assertEquals(MessengerAction.OPEN_HOME, MessengerAction.fromString("open_app"))

        assertTrue(MessagingSafetyGuard.isOpenAppOnlyGoal("মেসেঞ্জার খোলো"))
        assertTrue(MessagingSafetyGuard.isOpenAppOnlyGoal("open messenger"))
        assertFalse(MessagingSafetyGuard.isOpenAppOnlyGoal("রহিমকে মেসেজ পাঠাও আমি আসছি"))
        assertFalse(MessagingSafetyGuard.isOpenAppOnlyGoal("send hello to Rahim on messenger"))
        assertFalse(MessagingSafetyGuard.isOpenAppOnlyGoal("call Ifat on messenger"))
    }

    @Test
    fun floatingChatHeadHeaderAndCallMatchingRespectWindowBounds() {
        // Expanded Chat Head window offset down to top=420..2080 (header around t=440..540)
        val floatingElements = listOf(
            node(id = 1, desc = "Back", l = 60, t = 450, r = 140, b = 530),
            node(id = 2, text = "Sajjat Hossain", l = 170, t = 455, r = 560, b = 510),
            node(id = 3, desc = "Audio call", l = 740, t = 450, r = 820, b = 530),
            node(id = 4, desc = "Video call", l = 840, t = 450, r = 920, b = 530),
            node(id = 5, desc = "Choose an emoji", l = 760, t = 1920, r = 840, b = 2000),
            node(id = 6, text = "Message", cls = "android.widget.EditText", l = 150, t = 1920, r = 740, b = 2010, editable = true)
        )

        assertTrue(MessengerScreenAnalyzer.isInsideConversationThread(floatingElements, screenW, screenH))
        assertEquals("Sajjat Hossain", MessengerScreenAnalyzer.extractChatHeaderName(floatingElements, screenW, screenH))
        assertEquals(3, MessengerScreenAnalyzer.findCallButton(floatingElements, isVideo = false, screenWidth = screenW, screenHeight = screenH)?.id)
        assertEquals(4, MessengerScreenAnalyzer.findCallButton(floatingElements, isVideo = true, screenWidth = screenW, screenHeight = screenH)?.id)
        assertEquals(6, MessengerScreenAnalyzer.findComposerInput(floatingElements, screenH)?.id)
    }

    @Test
    fun callButtonExcludesEmojiStickerAndSearchControls() {
        val trickyHeader = listOf(
            node(id = 1, desc = "Back", l = 20, t = 90, r = 110, b = 180),
            node(id = 2, desc = "Choose an emoji", viewId = "emoji_button", l = 680, t = 90, r = 760, b = 180),
            node(id = 3, desc = "Stickers", viewId = "sticker_picker", l = 770, t = 90, r = 850, b = 180),
            node(id = 4, desc = "Search", viewId = "search_btn", l = 860, t = 90, r = 940, b = 180),
            node(id = 5, desc = "Info", viewId = "info_btn", l = 950, t = 90, r = 1040, b = 180)
        )

        assertNull(MessengerScreenAnalyzer.findCallButton(trickyHeader, isVideo = false, screenWidth = screenW, screenHeight = screenH))
        assertNull(MessengerScreenAnalyzer.findCallButton(trickyHeader, isVideo = true, screenWidth = screenW, screenHeight = screenH))
    }
}
