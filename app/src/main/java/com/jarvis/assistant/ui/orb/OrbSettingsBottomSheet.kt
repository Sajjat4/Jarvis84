package com.jarvis.assistant.ui.orb

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.widget.SwitchCompat
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.jarvis.assistant.R
import com.jarvis.assistant.background.JarvisConversationService
import com.jarvis.assistant.orb.LivingOrbCoordinator
import com.jarvis.assistant.orb.OrbQualityLevel
import com.jarvis.assistant.orb.OrbSettingsSnapshot
import java.util.Locale

/**
 * Persistent Living Orb Settings bottom sheet.
 * Controls rendering quality, particle density, speeds, glow, smoothness,
 * connection lines, satellite count, audio reactivity, battery saver, and the
 * Living Orb Background Overlay mode.
 */
object OrbSettingsBottomSheet {

    fun show(context: Context, onDismissed: (() -> Unit)? = null) {
        val controller = LivingOrbCoordinator.controller
        val dialog = BottomSheetDialog(context)
        val density = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        val bgColor = resolveThemeColor(context, R.attr.themeBg, Color.parseColor("#0B1120"))
        val cardBg = resolveThemeColor(context, R.attr.themeCardBg, Color.parseColor("#111A2E"))
        val borderColor = resolveThemeColor(context, R.attr.themeCardBorder, Color.parseColor("#1E293B"))
        val textPrimary = resolveThemeColor(context, R.attr.themeTextPrimary, Color.WHITE)
        val textMuted = resolveThemeColor(context, R.attr.themeTextMuted, Color.parseColor("#94A3B8"))
        val accentColor = resolveThemeColor(context, R.attr.themeAccent, Color.parseColor("#38BDF8"))

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(24))
            background = GradientDrawable().apply {
                setColor(bgColor)
                cornerRadii = floatArrayOf(
                    dp(24).toFloat(), dp(24).toFloat(),
                    dp(24).toFloat(), dp(24).toFloat(),
                    0f, 0f, 0f, 0f
                )
            }
        }

        root.addView(View(context).apply {
            background = GradientDrawable().apply {
                setColor(borderColor)
                cornerRadius = dp(3).toFloat()
            }
        }, LinearLayout.LayoutParams(dp(40), dp(4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            bottomMargin = dp(12)
        })

        // Header
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        titleCol.addView(TextView(context).apply {
            text = "Orb Engine Settings"
            textSize = 19f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(textPrimary)
        })
        titleCol.addView(TextView(context).apply {
            text = "Balanced by default • Adaptive WebGL & overlay sync"
            textSize = 12f
            setTextColor(textMuted)
        })
        header.addView(titleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val resetBtn = MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "Reset"
            minHeight = dp(48)
            contentDescription = "Reset Living Orb engine settings to balanced defaults"
            setTextColor(accentColor)
            strokeColor = ColorStateList.valueOf(borderColor)
            setOnClickListener {
                controller.updateSettings { current ->
                    OrbSettingsSnapshot(mainOrbId = current.mainOrbId)
                }
                JarvisConversationService.refreshOverlayAvatar()
                dialog.dismiss()
                show(context, onDismissed)
            }
        }
        header.addView(resetBtn)
        root.addView(header)

        val scroll = ScrollView(context)
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(14), 0, dp(10))
        }
        scroll.addView(content)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        val snapshot = controller.stateFlow.value.settings

        fun makeCard(): LinearLayout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = GradientDrawable().apply {
                setColor(cardBg)
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), borderColor)
            }
        }.also { card ->
            content.addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(12)
            })
        }

        // Card 1: Quality Preset
        val qualityCard = makeCard()
        qualityCard.addView(TextView(context).apply {
            text = "Rendering Quality"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(textPrimary)
        })
        qualityCard.addView(TextView(context).apply {
            text = "Controls particle budget and target frame pacing across WebGL & Canvas 2D."
            textSize = 11.5f
            setTextColor(textMuted)
            setPadding(0, dp(2), 0, dp(10))
        })

        val qualityRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val qualityButtons = mutableListOf<Pair<OrbQualityLevel, MaterialButton>>()
        OrbQualityLevel.values().forEach { level ->
            val btn = MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = level.label
                textSize = 11.5f
                minHeight = dp(48)
                insetTop = 0
                insetBottom = 0
                setPadding(dp(4), 0, dp(4), 0)
                contentDescription = "Set Orb rendering quality to ${level.label}"
                setOnClickListener {
                    controller.updateSettings { it.copy(qualityLevel = level) }
                    qualityButtons.forEach { (lvl, b) ->
                        styleChipButton(b, lvl == level, accentColor, textPrimary, borderColor)
                    }
                }
            }
            qualityButtons.add(level to btn)
            styleChipButton(btn, level == snapshot.qualityLevel, accentColor, textPrimary, borderColor)
            qualityRow.addView(btn, LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                marginEnd = if (level != OrbQualityLevel.ULTRA) dp(6) else 0
            })
        }
        qualityCard.addView(qualityRow)

        // Card 2: Sliders
        val tuningCard = makeCard()
        tuningCard.addView(TextView(context).apply {
            text = "Visual Physics & Dynamics"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(textPrimary)
            setPadding(0, 0, 0, dp(6))
        })

        fun addFloatSlider(
            label: String,
            initial: Float,
            min: Float,
            max: Float,
            formatter: (Float) -> String,
            onChange: (Float) -> Unit
        ) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(6), 0, 0)
            }
            row.addView(TextView(context).apply {
                text = label
                textSize = 13f
                setTextColor(textPrimary)
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            val valTv = TextView(context).apply {
                text = formatter(initial)
                textSize = 12.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(accentColor)
            }
            row.addView(valTv)
            tuningCard.addView(row)

            val steps = 100
            val initialProg = (((initial - min) / (max - min)) * steps).toInt().coerceIn(0, steps)
            val seek = SeekBar(context).apply {
                this.max = steps
                this.progress = initialProg
                minimumHeight = dp(48)
                contentDescription = label
                progressTintList = ColorStateList.valueOf(accentColor)
                thumbTintList = ColorStateList.valueOf(accentColor)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                        val value = min + (progress.toFloat() / steps) * (max - min)
                        valTv.text = formatter(value)
                        if (fromUser) onChange(value)
                    }
                    override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                    override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
                })
            }
            tuningCard.addView(seek, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)))
        }

        fun addIntSlider(
            label: String,
            initial: Int,
            min: Int,
            max: Int,
            onChange: (Int) -> Unit
        ) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(6), 0, 0)
            }
            row.addView(TextView(context).apply {
                text = label
                textSize = 13f
                setTextColor(textPrimary)
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            val valTv = TextView(context).apply {
                text = "$initial"
                textSize = 12.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(accentColor)
            }
            row.addView(valTv)
            tuningCard.addView(row)

            val seek = SeekBar(context).apply {
                this.max = max - min
                this.progress = (initial - min).coerceIn(0, max - min)
                minimumHeight = dp(48)
                contentDescription = label
                progressTintList = ColorStateList.valueOf(accentColor)
                thumbTintList = ColorStateList.valueOf(accentColor)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                        val v = min + progress
                        valTv.text = "$v"
                        if (fromUser) onChange(v)
                    }
                    override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                    override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
                })
            }
            tuningCard.addView(seek, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)))
        }

        addIntSlider("Max Visible Satellites", snapshot.maxVisibleSatellites, 1, 4) { v ->
            controller.updateSettings { it.copy(maxVisibleSatellites = v) }
        }
        addFloatSlider("Particle Density", snapshot.particleDensity, 0.30f, 1.50f, { String.format(Locale.US, "%.0f%%", it * 100f) }) { v ->
            controller.updateSettings { it.copy(particleDensity = v) }
        }
        addFloatSlider("Rotation Speed", snapshot.rotationSpeed, 0.30f, 2.50f, { String.format(Locale.US, "%.1fx", it) }) { v ->
            controller.updateSettings { it.copy(rotationSpeed = v) }
        }
        addFloatSlider("Pulse Speed", snapshot.pulseSpeed, 0.30f, 2.50f, { String.format(Locale.US, "%.1fx", it) }) { v ->
            controller.updateSettings { it.copy(pulseSpeed = v) }
        }
        addFloatSlider("Glow Intensity", snapshot.glowIntensity, 0.25f, 2.00f, { String.format(Locale.US, "%.0f%%", it * 100f) }) { v ->
            controller.updateSettings { it.copy(glowIntensity = v) }
        }
        addFloatSlider("Animation Smoothness", snapshot.animationSmoothness, 0.40f, 1.50f, { String.format(Locale.US, "%.0f%%", it * 100f) }) { v ->
            controller.updateSettings { it.copy(animationSmoothness = v) }
        }

        // Card 3: Intelligence & Behavior Toggles
        val toggleCard = makeCard()
        toggleCard.addView(TextView(context).apply {
            text = "Intelligence, Connections & Overlay"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(textPrimary)
            setPadding(0, 0, 0, dp(4))
        })

        fun addToggle(title: String, subtitle: String, checked: Boolean, onChanged: (Boolean) -> Unit) {
            val container = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(4), 0, dp(4))
            }
            val sw = SwitchCompat(context).apply {
                text = title
                isChecked = checked
                minimumHeight = dp(48)
                textSize = 13.5f
                setTextColor(textPrimary)
                contentDescription = title
                setOnCheckedChangeListener { _, isChecked -> onChanged(isChecked) }
            }
            container.addView(sw)
            container.addView(TextView(context).apply {
                text = subtitle
                textSize = 11.5f
                setTextColor(textMuted)
                setPadding(0, 0, dp(44), dp(4))
            })
            toggleCard.addView(container)
        }

        addToggle(
            "Smart Auto-Orchestrate Satellites",
            "Automatically pair contextual satellites during Voice, Memory, Web Search, and Tool Execution.",
            snapshot.autoOrchestrateSatellites
        ) { enabled ->
            controller.updateSettings { it.copy(autoOrchestrateSatellites = enabled) }
        }

        addToggle(
            "Show Energy Connection Lines",
            "Render curved Bezier flow lines & directional packets between Main Orb, Satellites, and Knowledge Nodes.",
            snapshot.showConnections
        ) { enabled ->
            controller.updateSettings { it.copy(showConnections = enabled) }
        }

        addToggle(
            "Real-Time Audio Reactivity",
            "Synchronize particle pulse and amplitude response strictly to live mic speech and JARVIS voice output.",
            snapshot.audioReactivityEnabled
        ) { enabled ->
            controller.updateSettings { it.copy(audioReactivityEnabled = enabled) }
        }

        addToggle(
            "Ambient Background Effects",
            "Render subtle starfield haze and halo radiance behind active orbs.",
            snapshot.backgroundEffectsEnabled
        ) { enabled ->
            controller.updateSettings { it.copy(backgroundEffectsEnabled = enabled) }
        }

        addToggle(
            "Battery Saver Mode",
            "Caps FPS and reduces particle density automatically while preserving all active orb states.",
            snapshot.batterySaverMode
        ) { enabled ->
            controller.updateSettings { it.copy(batterySaverMode = enabled) }
        }

        addToggle(
            "Living Orb Background Overlay",
            "When leaving the app, hide the 2D overlay toy and float the synced 3D Living Multi-Orb across your screen.",
            snapshot.livingOrbBackgroundOverlay
        ) { enabled ->
            controller.updateSettings { it.copy(livingOrbBackgroundOverlay = enabled) }
            JarvisConversationService.refreshOverlayAvatar()
        }

        dialog.setOnDismissListener { onDismissed?.invoke() }
        dialog.setContentView(root)
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        dialog.behavior.skipCollapsed = true
        dialog.show()
    }

    private fun styleChipButton(
        btn: MaterialButton,
        selected: Boolean,
        accent: Int,
        textPrimary: Int,
        border: Int
    ) {
        if (selected) {
            btn.backgroundTintList = ColorStateList.valueOf(accent)
            btn.setTextColor(Color.WHITE)
            btn.strokeColor = ColorStateList.valueOf(accent)
        } else {
            btn.backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
            btn.setTextColor(textPrimary)
            btn.strokeColor = ColorStateList.valueOf(border)
        }
    }

    private fun resolveThemeColor(context: Context, attr: Int, fallback: Int): Int {
        val tv = TypedValue()
        return if (context.theme.resolveAttribute(attr, tv, true) && tv.data != 0) tv.data else fallback
    }
}
