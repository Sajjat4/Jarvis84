package com.jarvis.assistant.ui.settings

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.R
import com.jarvis.assistant.databinding.ActivityReliabilityChecklistBinding
import com.jarvis.assistant.ui.permission.PermissionActivity
import com.jarvis.assistant.util.PermissionHelper
import com.jarvis.assistant.util.ThemeManager
import com.jarvis.assistant.wake.JarvisAssistantRoleManager
import com.jarvis.assistant.wake.OemManualStep
import com.jarvis.assistant.wake.OemReliabilityInspector
import com.jarvis.assistant.wake.ReliabilityCheckItem
import com.jarvis.assistant.wake.ReliabilityReport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ReliabilityChecklistActivity : AppCompatActivity() {

    private lateinit var binding: ActivityReliabilityChecklistBinding
    private val preferences by lazy { JarvisApp.instance.preferences }

    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeManager.applyTheme(this)
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivityReliabilityChecklistBinding.inflate(layoutInflater)
        setContentView(binding.root)
        ThemeManager.applyDynamicBackground(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.topBar.updatePadding(top = sysBars.top + dp(10))
            v.updatePadding(left = sysBars.left, right = sysBars.right, bottom = sysBars.bottom)
            insets
        }

        setupTogglesAndButtons()
        refreshReport()
    }

    override fun onResume() {
        super.onResume()
        refreshReport()
    }

    private fun setupTogglesAndButtons() {
        binding.btnBack.setOnClickListener { finish() }
        binding.btnRefreshChecks.setOnClickListener { refreshReport() }

        binding.switchAggressiveStandby.isChecked = preferences.aggressiveStandbyEnabled
        binding.switchAggressiveStandby.setOnCheckedChangeListener { _, checked ->
            preferences.aggressiveStandbyEnabled = checked
            Toast.makeText(
                this,
                if (checked) "Aggressive always-on standby enabled" else "Conservative standby mode enabled",
                Toast.LENGTH_SHORT
            ).show()
        }

        binding.switchUnlockPrivateData.isChecked = preferences.unlockForPrivateDataEnabled
        binding.switchUnlockPrivateData.setOnCheckedChangeListener { _, checked ->
            preferences.unlockForPrivateDataEnabled = checked
            Toast.makeText(
                this,
                if (checked) "Keyguard unlock required for private data" else "Quick lockscreen execution enabled",
                Toast.LENGTH_SHORT
            ).show()
        }

        binding.btnOpenWakeWordTest.setOnClickListener {
            startActivity(Intent(this, WakeWordTestActivity::class.java))
        }

        binding.btnOpenDontKillMyApp.setOnClickListener {
            if (!OemReliabilityInspector.openDontKillMyAppGuide(this)) {
                Toast.makeText(this, "Could not open browser for dontkillmyapp.com", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun refreshReport() {
        lifecycleScope.launch {
            val doneSet = preferences.getOemChecklistDoneSet()
            val report = withContext(Dispatchers.IO) {
                OemReliabilityInspector.inspect(this@ReliabilityChecklistActivity, doneSet)
            }
            renderReport(report)
        }
    }

    private fun renderReport(report: ReliabilityReport) {
        binding.tvOemFamilySubtitle.text = "Device: ${report.oemFamily.displayName}"
        binding.tvHealthScoreBadge.text = "${report.healthScore}/100"
        binding.progressHealthScore.progress = report.healthScore
        binding.tvHealthHeadline.text = report.summaryHeadline

        val scoreColor = when {
            report.healthScore >= 85 -> Color.parseColor("#10B981")
            report.healthScore >= 65 -> Color.parseColor("#F59E0B")
            else -> Color.parseColor("#EF4444")
        }
        binding.tvHealthScoreBadge.setTextColor(scoreColor)
        binding.tvOemStepsHeader.text = "OEM CHECKLIST • ${report.oemFamily.displayName.uppercase()}"

        renderSystemChecks(report.checks)
        renderManualSteps(report)
    }

    private fun renderSystemChecks(checks: List<ReliabilityCheckItem>) {
        binding.containerSystemChecks.removeAllViews()
        val primaryColor = resolveThemeAttrColor(com.jarvis.assistant.R.attr.themeTextPrimary)
        val mutedColor = resolveThemeAttrColor(com.jarvis.assistant.R.attr.themeTextMuted)
        val accentColor = resolveThemeAttrColor(com.jarvis.assistant.R.attr.themeAccent)
        val borderColor = resolveThemeAttrColor(com.jarvis.assistant.R.attr.themeCardBorder)

        checks.forEachIndexed { index, item ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(52)
                setPadding(dp(4), dp(8), dp(4), dp(8))
            }

            val dot = View(this).apply {
                val lp = LinearLayout.LayoutParams(dp(10), dp(10)).apply {
                    marginEnd = dp(12)
                }
                layoutParams = lp
                setBackgroundResource(R.drawable.bg_jarvis_mic_center)
                backgroundTintList = ColorStateList.valueOf(
                    if (item.passed) Color.parseColor("#10B981") else Color.parseColor("#F59E0B")
                )
            }

            val textCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(8)
                }
            }
            val tvTitle = TextView(this).apply {
                text = item.title
                setTextColor(primaryColor)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                paint.isFakeBoldText = true
            }
            val tvDesc = TextView(this).apply {
                text = item.description
                setTextColor(mutedColor)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            }
            textCol.addView(tvTitle)
            textCol.addView(tvDesc)

            row.addView(dot)
            row.addView(textCol)

            if (!item.passed && !item.actionLabel.isNullOrBlank()) {
                val fixBtn = MaterialButton(
                    this,
                    null,
                    com.google.android.material.R.attr.materialButtonOutlinedStyle
                ).apply {
                    text = item.actionLabel
                    minimumHeight = dp(48)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    isAllCaps = false
                    setTextColor(accentColor)
                    strokeColor = ColorStateList.valueOf(accentColor)
                    setOnClickListener { handleCheckFixAction(item.id) }
                }
                row.addView(fixBtn)
            } else {
                val okBadge = TextView(this).apply {
                    text = "OK"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    paint.isFakeBoldText = true
                    setTextColor(Color.parseColor("#10B981"))
                    setPadding(dp(8), dp(4), dp(8), dp(4))
                }
                row.addView(okBadge)
            }

            binding.containerSystemChecks.addView(row)
            if (index < checks.lastIndex) {
                binding.containerSystemChecks.addView(View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1).apply {
                        topMargin = dp(4)
                        bottomMargin = dp(4)
                    }
                    setBackgroundColor(borderColor)
                })
            }
        }
    }

    private fun renderManualSteps(report: ReliabilityReport) {
        binding.containerOemSteps.removeAllViews()
        val primaryColor = resolveThemeAttrColor(com.jarvis.assistant.R.attr.themeTextPrimary)
        val mutedColor = resolveThemeAttrColor(com.jarvis.assistant.R.attr.themeTextMuted)
        val accentColor = resolveThemeAttrColor(com.jarvis.assistant.R.attr.themeAccent)
        val borderColor = resolveThemeAttrColor(com.jarvis.assistant.R.attr.themeCardBorder)

        report.manualSteps.forEachIndexed { index, step ->
            val container = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(2), dp(6), dp(2), dp(6))
            }

            val topRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(48)
            }

            val checkBox = CheckBox(this).apply {
                isChecked = preferences.isOemChecklistDone(step.id)
                minimumWidth = dp(48)
                minimumHeight = dp(48)
                buttonTintList = ColorStateList.valueOf(accentColor)
                setOnCheckedChangeListener { _, isChecked ->
                    preferences.setOemChecklistDone(step.id, isChecked)
                    refreshScoreOnly()
                }
            }

            val textCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(4)
                }
            }
            val tvTitle = TextView(this).apply {
                text = step.title
                setTextColor(primaryColor)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                paint.isFakeBoldText = true
            }
            val tvDesc = TextView(this).apply {
                text = step.description
                setTextColor(mutedColor)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            }
            textCol.addView(tvTitle)
            textCol.addView(tvDesc)

            topRow.addView(checkBox)
            topRow.addView(textCol)
            container.addView(topRow)

            if (step.hasDeepLink) {
                val linkBtn = MaterialButton(
                    this,
                    null,
                    com.google.android.material.R.attr.materialButtonOutlinedStyle
                ).apply {
                    text = "Open OEM Setting"
                    minimumHeight = dp(48)
                    isAllCaps = false
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setTextColor(accentColor)
                    strokeColor = ColorStateList.valueOf(accentColor)
                    val lp = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        topMargin = dp(4)
                    }
                    layoutParams = lp
                    setOnClickListener {
                        if (!OemReliabilityInspector.openOemStepSettings(this@ReliabilityChecklistActivity, report.oemFamily, step.id)) {
                            Toast.makeText(this@ReliabilityChecklistActivity, "Opening App Info fallback", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                container.addView(linkBtn)
            }

            binding.containerOemSteps.addView(container)
            if (index < report.manualSteps.lastIndex) {
                binding.containerOemSteps.addView(View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1).apply {
                        topMargin = dp(6)
                        bottomMargin = dp(6)
                    }
                    setBackgroundColor(borderColor)
                })
            }
        }
    }

    private fun refreshScoreOnly() {
        lifecycleScope.launch {
            val doneSet = preferences.getOemChecklistDoneSet()
            val report = withContext(Dispatchers.IO) {
                OemReliabilityInspector.inspect(this@ReliabilityChecklistActivity, doneSet)
            }
            binding.tvHealthScoreBadge.text = "${report.healthScore}/100"
            binding.progressHealthScore.progress = report.healthScore
            binding.tvHealthHeadline.text = report.summaryHeadline
        }
    }

    private fun handleCheckFixAction(checkId: String) {
        when (checkId) {
            "check_mic" -> startActivity(Intent(this, PermissionActivity::class.java))
            "check_notifications" -> OemReliabilityInspector.openNotificationChannelSettings(this)
            "check_battery" -> PermissionHelper.requestBatteryOptimization(this)
            "check_exact_alarm" -> OemReliabilityInspector.openExactAlarmSettings(this)
            "check_overlay_fsi" -> {
                if (!PermissionHelper.hasOverlayPermission(this)) {
                    PermissionHelper.requestOverlayPermission(this)
                } else {
                    OemReliabilityInspector.openFullScreenIntentSettings(this)
                }
            }
            "check_model" -> {
                Toast.makeText(this, "Download the Offline Wake-Word Model in Settings", Toast.LENGTH_LONG).show()
                finish()
            }
            "check_assistant" -> {
                JarvisAssistantRoleManager.launchDirectAssistantSettings(this) { intent ->
                    startActivity(intent)
                }
            }
        }
    }

    private fun resolveThemeAttrColor(attrRes: Int): Int {
        val tv = TypedValue()
        return if (theme.resolveAttribute(attrRes, tv, true)) tv.data else Color.GRAY
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
