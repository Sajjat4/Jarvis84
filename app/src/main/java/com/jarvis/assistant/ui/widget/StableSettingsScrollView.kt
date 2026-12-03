package com.jarvis.assistant.ui.widget

import android.content.Context
import android.graphics.Rect
import android.util.AttributeSet
import android.view.View
import android.widget.ScrollView

/**
 * ScrollView for the Settings screen that preserves the user's scroll position
 * across active-session status updates, relayouts, size changes, and focus changes.
 */
class StableSettingsScrollView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = android.R.attr.scrollViewStyle
) : ScrollView(context, attrs, defStyleAttr) {

    private var inRelayoutGuard = false

    override fun computeScrollDeltaToGetChildRectOnScreen(rect: Rect?): Int {
        return 0
    }

    override fun requestChildRectangleOnScreen(
        child: View,
        rectangle: Rect,
        immediate: Boolean
    ): Boolean {
        return false
    }

    override fun requestChildFocus(child: View?, focused: View?) {
        val preservedY = scrollY
        super.requestChildFocus(child, focused)
        if (preservedY > 0) {
            val targetY = preservedY.coerceIn(0, maxScrollAmountPx())
            if (scrollY != targetY) {
                super.scrollTo(scrollX, targetY)
            }
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val preservedY = scrollY
        inRelayoutGuard = true
        try {
            super.onSizeChanged(w, h, oldw, oldh)
        } finally {
            inRelayoutGuard = false
        }
        if (preservedY > 0) {
            val targetY = preservedY.coerceIn(0, maxScrollAmountPx())
            if (scrollY != targetY) {
                super.scrollTo(scrollX, targetY)
            }
        }
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val preservedY = scrollY
        inRelayoutGuard = true
        try {
            super.onLayout(changed, l, t, r, b)
        } finally {
            inRelayoutGuard = false
        }
        if (preservedY > 0) {
            val targetY = preservedY.coerceIn(0, maxScrollAmountPx())
            if (scrollY != targetY) {
                super.scrollTo(scrollX, targetY)
            }
        }
    }

    override fun scrollTo(x: Int, y: Int) {
        if (inRelayoutGuard && scrollY > 0) {
            val maxY = maxScrollAmountPx()
            if (y < scrollY.coerceAtMost(maxY)) {
                return
            }
        }
        super.scrollTo(x, y)
    }

    private fun maxScrollAmountPx(): Int {
        val child = if (childCount > 0) getChildAt(0) else null
        val contentHeight = child?.height ?: 0
        val viewportHeight = (height - paddingTop - paddingBottom).coerceAtLeast(0)
        return (contentHeight - viewportHeight).coerceAtLeast(0)
    }
}
