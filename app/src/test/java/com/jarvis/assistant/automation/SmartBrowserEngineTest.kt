package com.jarvis.assistant.automation

import com.jarvis.assistant.handover.CaptchaDetector
import com.jarvis.assistant.handover.CaptchaKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SmartBrowserEngineTest {

    @Test
    fun `state machine transitions cleanly across lifecycle and handover`() {
        val fsm = AutomationStateMachine(clock = { 1000L })
        assertEquals(BrowserAutomationState.IDLE, fsm.current.state)

        fsm.startWorkflow("https://example.com/step1", "Download file")
        assertEquals(BrowserAutomationState.NAVIGATING, fsm.current.state)
        assertTrue(fsm.current.isAutomationActive)

        fsm.transitionTo(
            BrowserAutomationState.WAITING_TIMER,
            statusMessage = "Waiting timer (5s)...",
            remainingTimerSec = 5
        )
        assertEquals(BrowserAutomationState.WAITING_TIMER, fsm.current.state)
        assertEquals(5, fsm.current.remainingTimerSec)

        fsm.transitionTo(
            BrowserAutomationState.HANDOVER_REQUIRED,
            statusMessage = "Paused for captcha"
        )
        assertEquals(BrowserAutomationState.HANDOVER_REQUIRED, fsm.current.state)
        assertTrue(fsm.current.isPausedByUser)
        assertFalse(fsm.current.cursor.visible)

        fsm.transitionTo(BrowserAutomationState.RESUMING)
        assertEquals(BrowserAutomationState.RESUMING, fsm.current.state)
        assertFalse(fsm.current.isPausedByUser)

        fsm.transitionTo(BrowserAutomationState.COMPLETED)
        assertEquals(BrowserAutomationState.COMPLETED, fsm.current.state)
        assertFalse(fsm.current.isAutomationActive)
    }

    @Test
    fun `element coordinate mapper converts CSS viewport rect into pixel coordinates`() {
        val rect = DomElementRect(
            leftCss = 100f,
            topCss = 200f,
            widthCss = 160f,
            heightCss = 40f,
            viewportWidthCss = 360f,
            viewportHeightCss = 720f,
            visualScale = 1f,
            visualOffsetLeftCss = 0f,
            visualOffsetTopCss = 0f
        )

        val mapped = ElementCoordinateMapper.mapCssRectToViewPixels(
            domRect = rect,
            viewWidthPx = 1080,
            viewHeightPx = 2160
        )

        // Center CSS = (180, 220); 3x ratio -> (540, 660)
        assertEquals(540f, mapped.centerX, 0.5f)
        assertEquals(660f, mapped.centerY, 0.5f)
        assertTrue(mapped.isInViewport)
    }

    @Test
    fun `timer detector parses countdown strings and disabled buttons`() {
        assertEquals(12, TimerDetector.parseSeconds("00:12"))
        assertEquals(8, TimerDetector.parseSeconds("Please wait 8 seconds"))
        assertEquals(5, TimerDetector.parseSeconds("Wait 5s before clicking"))
        assertNull(TimerDetector.parseSeconds("Continue to site"))

        val dom = DomInspectionSnapshot(
            timerHints = listOf("Link ready in 7s")
        )
        val result = TimerDetector.detectFromDom(dom)
        assertTrue(result.hasActiveTimer)
        assertEquals(7, result.remainingSeconds)
    }

    @Test
    fun `captcha detector distinguishes google oauth turnstile and recaptcha`() {
        val recaptcha = CaptchaDetector.detect(
            "https://example.com/verify",
            DomInspectionSnapshot(hasRecaptcha = true)
        )
        assertTrue(recaptcha.detected)
        assertEquals(CaptchaKind.RECAPTCHA, recaptcha.kind)

        val oauth = CaptchaDetector.detect(
            "https://accounts.google.com/v3/signin",
            DomInspectionSnapshot()
        )
        assertTrue(oauth.detected)
        assertEquals(CaptchaKind.GOOGLE_OAUTH, oauth.kind)

        val turnstile = CaptchaDetector.detect(
            "https://challenges.cloudflare.com/cdn-cgi/challenge",
            DomInspectionSnapshot()
        )
        assertTrue(turnstile.detected)
        assertEquals(CaptchaKind.CLOUDFLARE_TURNSTILE, turnstile.kind)
    }

    @Test
    fun `ad navigation handler blocks ad popups and finds safe back target`() {
        val handler = AdNavigationHandler()
        handler.recordNavigation("https://example.com/article")
        handler.recordNavigation("https://doubleclick.net/popunder?id=99")

        assertEquals(
            NavigationDecision.BLOCK_AD_REDIRECT,
            handler.evaluateTopLevelNavigation(
                currentUrl = "https://example.com/article",
                targetUrl = "https://popads.net/ad",
                isRedirect = true,
                hasUserGesture = false
            )
        )
        assertEquals(
            NavigationDecision.HANDOVER_OAUTH,
            handler.evaluateTopLevelNavigation(
                currentUrl = "https://example.com/login",
                targetUrl = "https://accounts.google.com/o/oauth2/auth",
                isRedirect = false,
                hasUserGesture = true
            )
        )
        assertFalse(
            handler.shouldAllowPopupWindow(
                currentUrl = "https://example.com/article",
                targetHintUrl = "https://propellerads.com/redirect",
                isUserGesture = true
            )
        )
        assertNotNull(handler.findSafeBackTarget("https://doubleclick.net/popunder?id=99"))
        assertEquals(
            "https://example.com/article",
            handler.findSafeBackTarget("https://doubleclick.net/popunder?id=99")
        )
    }
}
