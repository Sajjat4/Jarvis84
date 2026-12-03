package com.jarvis.assistant.ui.settings

import android.app.Application
import android.graphics.Rect
import android.view.View
import android.view.View.MeasureSpec
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.jarvis.assistant.ui.widget.StableSettingsScrollView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SettingsScrollStabilityTest {

    @Test
    fun `stable settings scroll view retains scroll position across focus changes, text relayouts, and size updates`() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val scrollView = StableSettingsScrollView(context)
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val topButton = Button(context).apply {
            text = "Open Unified API & Permissions Hub"
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                240
            )
        }
        val spacer = View(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                1800
            )
        }
        val bottomDiagnostics = TextView(context).apply {
            text = "0 events logged"
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                200
            )
        }

        content.addView(topButton)
        content.addView(spacer)
        content.addView(bottomDiagnostics)
        scrollView.addView(content)

        fun layoutAt(width: Int, height: Int) {
            scrollView.measure(
                MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY)
            )
            scrollView.layout(0, 0, width, height)
        }

        layoutAt(1080, 800)
        scrollView.scrollTo(0, 950)
        assertEquals(950, scrollView.scrollY)

        // Simulate top child focus & rectangle-on-screen request during active session
        scrollView.requestChildFocus(topButton, topButton)
        assertFalse(scrollView.requestChildRectangleOnScreen(topButton, Rect(0, 0, 200, 200), true))
        assertEquals(950, scrollView.scrollY)

        // Simulate active session flow update mutating child TextView + parent relayout
        bottomDiagnostics.text = "47 events logged • 2 retries/issues"
        bottomDiagnostics.requestLayout()
        layoutAt(1080, 800)
        assertEquals(950, scrollView.scrollY)

        // Simulate slight size adjustment (e.g. dock/banner relayout) while scrolled down
        layoutAt(1080, 760)
        assertEquals(950, scrollView.scrollY)
    }
}
