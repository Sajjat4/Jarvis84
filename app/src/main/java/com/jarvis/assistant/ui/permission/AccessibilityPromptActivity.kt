package com.jarvis.assistant.ui.permission

import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import com.jarvis.assistant.R
import com.jarvis.assistant.automation.accessibility.AccessibilityPromptCoordinator
import com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService
import java.lang.ref.WeakReference

/**
 * Translucent animated popup guiding the user to enable Jarvis Accessibility Service
 * when a screen-automation action needs it, then auto-dismissing when enabled.
 */
class AccessibilityPromptActivity : ComponentActivity() {

    companion object {
        private const val EXTRA_TASK_DESC = "extra_task_desc"

        @Volatile
        private var activeRef: WeakReference<AccessibilityPromptActivity>? = null

        fun start(context: Context, taskDescription: String) {
            val intent = Intent(context, AccessibilityPromptActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra(EXTRA_TASK_DESC, taskDescription)
            }
            context.startActivity(intent)
        }

        fun dismissIfOpen() {
            activeRef?.get()?.let { activity ->
                if (!activity.isFinishing && !activity.isDestroyed) {
                    activity.finish()
                }
            }
        }
    }

    private var pulseAnimator: AnimatorSet? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        activeRef = WeakReference(this)

        if (JarvisAccessibilityService.isEnabled()) {
            finish()
            return
        }

        val taskDesc = intent.getStringExtra(EXTRA_TASK_DESC)
            ?: AccessibilityPromptCoordinator.peekPendingDescription()
            ?: "স্ক্রিন অটোমেশন ও অ্যাড কন্ট্রোল"

        setContentView(buildAnimatedPromptView(taskDesc))
    }

    override fun onResume() {
        super.onResume()
        if (JarvisAccessibilityService.isEnabled()) {
            finish()
        }
    }

    override fun onDestroy() {
        pulseAnimator?.cancel()
        pulseAnimator = null
        if (activeRef?.get() === this) {
            activeRef = null
        }
        super.onDestroy()
    }

    private fun buildAnimatedPromptView(taskDescription: String): View {
        val density = resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        val rootBackdrop = FrameLayout(this).apply {
            setBackgroundColor(Color.argb(150, 0, 0, 0))
            setPadding(dp(24), dp(24), dp(24), dp(24))
            setOnClickListener {
                AccessibilityPromptCoordinator.clearPendingTask()
                finish()
            }
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(26), dp(24), dp(24))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0F172A"))
                cornerRadius = dp(26).toFloat()
                setStroke(dp(1), Color.parseColor("#334155"))
            }
            elevation = dp(18).toFloat()
            isClickable = true
            isFocusable = true
        }

        val iconContainer = FrameLayout(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.parseColor("#2F6BFF"), Color.parseColor("#8B5CF6"))
            ).apply {
                shape = GradientDrawable.OVAL
            }
        }
        val iconView = ImageView(this).apply {
            setImageResource(R.drawable.ic_sparkle)
            setColorFilter(Color.WHITE)
            contentDescription = "Accessibility Permission"
            setPadding(dp(18), dp(18), dp(18), dp(18))
        }
        iconContainer.addView(iconView, FrameLayout.LayoutParams(dp(72), dp(72)))
        card.addView(iconContainer, LinearLayout.LayoutParams(dp(72), dp(72)).apply {
            bottomMargin = dp(18)
        })

        val titleView = TextView(this).apply {
            text = "অ্যাক্সেসিবিলিটি পারমিশন প্রয়োজন"
            setTextColor(Color.parseColor("#F8FAFC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            gravity = Gravity.CENTER
        }
        card.addView(titleView, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(8) })

        val subtitleView = TextView(this).apply {
            text = "এই কাজটি অটোমেটিকভাবে করার জন্য Settings থেকে JARVIS Accessibility চালু করুন। চালু করার সাথে সাথেই আমি নিজে থেকে কাজটি আবার শুরু করবো।"
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setLineSpacing(dp(3).toFloat(), 1f)
            gravity = Gravity.CENTER
        }
        card.addView(subtitleView, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(16) })

        val pendingBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1E293B"))
                cornerRadius = dp(14).toFloat()
            }
        }
        val pendingBadge = ImageView(this).apply {
            setImageResource(R.drawable.ic_verified_badge)
            setColorFilter(Color.parseColor("#60A5FA"))
            contentDescription = "Pending Task"
        }
        pendingBox.addView(pendingBadge, LinearLayout.LayoutParams(dp(20), dp(20)).apply {
            marginEnd = dp(10)
        })
        val pendingText = TextView(this).apply {
            text = "অপেক্ষমান কাজ: $taskDescription"
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
        }
        pendingBox.addView(pendingText, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        card.addView(pendingBox, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(20) })

        val enableBtn = TextView(this).apply {
            text = "সেটিংস খুলে চালু করুন"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            gravity = Gravity.CENTER
            minimumHeight = dp(52)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#2F6BFF"))
                cornerRadius = dp(16).toFloat()
            }
            isClickable = true
            isFocusable = true
            setOnClickListener {
                try {
                    AccessibilityPromptCoordinator.startWatcher(applicationContext)
                    Toast.makeText(
                        this@AccessibilityPromptActivity,
                        "Installed Services / Downloaded Apps থেকে JARVIS চালু করুন",
                        Toast.LENGTH_LONG
                    ).show()
                    val settingsIntent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(settingsIntent)
                } catch (_: Exception) {
                    Toast.makeText(
                        this@AccessibilityPromptActivity,
                        "Settings -> Accessibility থেকে JARVIS চালু করুন",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
        card.addView(enableBtn, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(52)
        ).apply { bottomMargin = dp(10) })

        val cancelBtn = TextView(this).apply {
            text = "পরে করবো"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT
            gravity = Gravity.CENTER
            minimumHeight = dp(48)
            background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), Color.parseColor("#475569"))
            }
            isClickable = true
            isFocusable = true
            setOnClickListener {
                AccessibilityPromptCoordinator.clearPendingTask()
                finish()
            }
        }
        card.addView(cancelBtn, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(48)
        ))

        val cardParams = FrameLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER
        ).apply {
            // Respect comfortable tablet max width dynamically
            val maxPx = dp(420)
            val avail = resources.displayMetrics.widthPixels - dp(48)
            if (avail > maxPx) width = maxPx
        }
        rootBackdrop.addView(card, cardParams)

        // Smooth M3-style spring entrance & breathing icon pulse
        card.alpha = 0f
        card.scaleX = 0.86f
        card.scaleY = 0.86f
        card.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(300L)
            .setInterpolator(OvershootInterpolator(1.2f))
            .start()

        val sx = ObjectAnimator.ofFloat(iconContainer, View.SCALE_X, 0.94f, 1.08f).apply {
            duration = 950L
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            interpolator = AccelerateDecelerateInterpolator()
        }
        val sy = ObjectAnimator.ofFloat(iconContainer, View.SCALE_Y, 0.94f, 1.08f).apply {
            duration = 950L
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            interpolator = AccelerateDecelerateInterpolator()
        }
        pulseAnimator = AnimatorSet().apply {
            playTogether(sx, sy)
            start()
        }

        return rootBackdrop
    }
}
