package com.jarvis.assistant.ui.video

import android.app.Dialog
import android.content.Context
import android.view.Gravity
import android.view.ViewGroup
import android.view.Window
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.google.android.material.button.MaterialButton
import com.jarvis.assistant.automation.video.motion.CameraMotionType
import com.jarvis.assistant.automation.video.motion.FrameRateOption
import com.jarvis.assistant.automation.video.motion.LocalMediaCodecRenderEngine
import com.jarvis.assistant.automation.video.motion.MotionGraphicsEngine
import com.jarvis.assistant.automation.video.motion.MotionProjectBundle
import com.jarvis.assistant.automation.video.motion.ParticlePreset
import com.jarvis.assistant.automation.video.motion.PlatformExportManager
import com.jarvis.assistant.automation.video.motion.ResolutionPreset
import com.jarvis.assistant.automation.video.motion.StoryboardScene
import com.jarvis.assistant.automation.video.motion.TextAnimationStyle
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.jarvis.assistant.automation.video.motion.TransitionType15
import com.jarvis.assistant.automation.video.motion.VectorOverlayType
import com.jarvis.assistant.automation.video.motion.VideoErrorRecord
import com.jarvis.assistant.automation.video.motion.VisualEffectType
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Modular Studio Dialogs for Scene/Layer Editing, Fullscreen Interactive Preview,
 * Approved Asset Overwrite Confirmation, and Verified MP4 Export Options.
 */
object MotionStudioDialogs {

    fun showSceneEditorDialog(
        context: Context,
        scene: StoryboardScene,
        canDelete: Boolean,
        onSave: (StoryboardScene) -> Unit,
        onDuplicate: (StoryboardScene) -> Unit,
        onDelete: (StoryboardScene) -> Unit
    ) {
        val scroll = ScrollView(context)
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 32, 48, 24)
        }
        scroll.addView(root)

        fun label(text: String) = TextView(context).apply {
            this.text = text
            textSize = 12f
            setPadding(0, 16, 0, 4)
        }

        val etHeadline = EditText(context).apply { setText(scene.onScreenHeadline) }
        val etSubtext = EditText(context).apply { setText(scene.onScreenSubtext) }
        val etVoice = EditText(context).apply {
            setText(scene.voiceoverText)
            minLines = 2
        }
        val etDuration = EditText(context).apply {
            setText(((scene.durationMs / 1000.0).toInt().coerceAtLeast(2)).toString())
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
        }

        val spCamera = Spinner(context).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, CameraMotionType.entries.map { it.name })
            setSelection(CameraMotionType.entries.indexOf(scene.cameraMotion).coerceAtLeast(0))
        }
        val spTransition = Spinner(context).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, TransitionType15.entries.map { it.displayName })
            setSelection(TransitionType15.entries.indexOf(scene.transitionSpec.type).coerceAtLeast(0))
        }
        val spTextAnim = Spinner(context).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, TextAnimationStyle.entries.map { it.displayName })
            setSelection(TextAnimationStyle.entries.indexOf(scene.textAnimationStyle).coerceAtLeast(0))
        }
        val spParticle = Spinner(context).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, ParticlePreset.entries.map { it.displayName })
            setSelection(ParticlePreset.entries.indexOf(scene.particlePreset).coerceAtLeast(0))
        }
        val spVector = Spinner(context).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, VectorOverlayType.entries.map { it.displayName })
            setSelection(VectorOverlayType.entries.indexOf(scene.vectorOverlay).coerceAtLeast(0))
        }
        val swCaptions = Switch(context).apply {
            text = "Show Subtitles / Captions"
            isChecked = scene.showCaptions
        }

        // Core VFX Checkboxes
        val vfxCandidates = listOf(
            VisualEffectType.GLOW_NEON,
            VisualEffectType.BLOOM,
            VisualEffectType.LENS_FLARE,
            VisualEffectType.CHROMATIC_ABERRATION,
            VisualEffectType.SCANLINES,
            VisualEffectType.VIGNETTE
        )
        val vfxBoxes = vfxCandidates.map { fx ->
            CheckBox(context).apply {
                text = fx.displayName
                isChecked = scene.vfxEffects.contains(fx)
            }
        }

        // Layer Visibility Toggles
        val layerBoxes = scene.layers.map { layer ->
            CheckBox(context).apply {
                text = "Layer: ${layer.name}"
                isChecked = layer.visible
            }
        }

        root.addView(label("Headline"))
        root.addView(etHeadline)
        root.addView(label("Subtext"))
        root.addView(etSubtext)
        root.addView(label("Voiceover Narration"))
        root.addView(etVoice)
        root.addView(label("Duration (seconds)"))
        root.addView(etDuration)
        root.addView(label("Camera Motion"))
        root.addView(spCamera)
        root.addView(label("Transition (15 Presets)"))
        root.addView(spTransition)
        root.addView(label("Kinetic Text Animation"))
        root.addView(spTextAnim)
        root.addView(label("Particle Preset"))
        root.addView(spParticle)
        root.addView(label("Vector / HUD Overlay"))
        root.addView(spVector)
        root.addView(swCaptions)

        root.addView(label("Visual Effects (VFX)"))
        vfxBoxes.forEach { root.addView(it) }

        if (layerBoxes.isNotEmpty()) {
            root.addView(label("Scene Layer Visibility"))
            layerBoxes.forEach { root.addView(it) }
        }

        val builder = AlertDialog.Builder(context)
            .setTitle("Edit ${scene.sceneId} — ${scene.title}")
            .setView(scroll)
            .setPositiveButton("Apply Changes") { _, _ ->
                scene.onScreenHeadline = etHeadline.text.toString().trim().ifBlank { scene.onScreenHeadline }
                scene.onScreenSubtext = etSubtext.text.toString().trim()
                scene.voiceoverText = etVoice.text.toString().trim()
                val sec = etDuration.text.toString().toLongOrNull()?.coerceIn(2L, 45L) ?: (scene.durationMs / 1000L)
                scene.durationMs = sec * 1000L
                scene.cameraMotion = CameraMotionType.entries[spCamera.selectedItemPosition]
                scene.transitionSpec = scene.transitionSpec.copy(type = TransitionType15.entries[spTransition.selectedItemPosition])
                scene.transition = scene.transitionSpec.type.toLegacy()
                scene.textAnimationStyle = TextAnimationStyle.entries[spTextAnim.selectedItemPosition]
                scene.particlePreset = ParticlePreset.entries[spParticle.selectedItemPosition]
                scene.vectorOverlay = VectorOverlayType.entries[spVector.selectedItemPosition]
                scene.showCaptions = swCaptions.isChecked
                scene.vfxEffects = vfxCandidates.filterIndexed { idx, _ -> vfxBoxes[idx].isChecked }
                scene.layers.forEachIndexed { idx, layer ->
                    if (idx < layerBoxes.size) layer.visible = layerBoxes[idx].isChecked
                }
                onSave(scene)
            }
            .setNeutralButton("Duplicate") { _, _ -> onDuplicate(scene) }

        if (canDelete) {
            builder.setNegativeButton("Delete") { _, _ -> onDelete(scene) }
        } else {
            builder.setNegativeButton("Cancel", null)
        }
        builder.show()
    }

    fun showApprovedOverwriteDialog(
        context: Context,
        assetTitle: String,
        onConfirm: () -> Unit
    ) {
        AlertDialog.Builder(context)
            .setTitle("Replace Approved Asset?")
            .setMessage("'$assetTitle' is already approved for production. Replacing it will overwrite the approved file and require re-approval.")
            .setPositiveButton("Replace Anyway") { _, _ -> onConfirm() }
            .setNegativeButton("Keep Approved", null)
            .show()
    }

    fun showVerifiedExportDialog(
        context: Context,
        caps: LocalMediaCodecRenderEngine.EncoderCapabilities,
        defaultPreset: ResolutionPreset,
        defaultFps: FrameRateOption,
        onExportConfirmed: (ResolutionPreset, FrameRateOption, PlatformExportManager.ExportDestination) -> Unit
    ) {
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 28, 48, 16)
        }

        val info = TextView(context).apply {
            val maxStr = if (caps.supports4k) "4K UHD Supported" else "Hardware Max: 1080p Full HD"
            text = "Hardware Probe: ${caps.maxVideoWidth}x${caps.maxVideoHeight} ($maxStr) • AAC Audio: ${if (caps.supportsAac) "Ready" else "Unsupported"}"
            textSize = 12f
            setPadding(0, 0, 0, 16)
        }
        root.addView(info)

        val resGroup = RadioGroup(context)
        val presets = listOf(ResolutionPreset.HD_720P, ResolutionPreset.FHD_1080P, ResolutionPreset.UHD_4K)
        presets.forEach { preset ->
            val rb = RadioButton(context).apply {
                text = if (preset == ResolutionPreset.UHD_4K && !caps.supports4k) {
                    "${preset.label} (Auto-falls back to 1080p on this chip)"
                } else {
                    preset.label
                }
                id = preset.ordinal + 100
                isChecked = preset == defaultPreset
            }
            resGroup.addView(rb)
        }
        root.addView(TextView(context).apply { text = "Resolution"; textSize = 13f })
        root.addView(resGroup)

        val fpsGroup = RadioGroup(context).apply { setPadding(0, 14, 0, 0) }
        FrameRateOption.entries.forEach { fps ->
            fpsGroup.addView(RadioButton(context).apply {
                text = fps.label
                id = fps.ordinal + 200
                isChecked = fps == defaultFps
            })
        }
        root.addView(TextView(context).apply { text = "Frame Rate"; textSize = 13f; setPadding(0, 12, 0, 0) })
        root.addView(fpsGroup)

        val destGroup = RadioGroup(context).apply { setPadding(0, 14, 0, 0) }
        PlatformExportManager.ExportDestination.entries.forEachIndexed { idx, dest ->
            destGroup.addView(RadioButton(context).apply {
                text = dest.label
                id = idx + 300
                isChecked = idx == 0
            })
        }
        root.addView(TextView(context).apply { text = "Export Folder"; textSize = 13f; setPadding(0, 12, 0, 0) })
        root.addView(destGroup)

        AlertDialog.Builder(context)
            .setTitle("Export Final MP4")
            .setView(root)
            .setPositiveButton("Render & Verify MP4") { _, _ ->
                val selPreset = presets[(resGroup.checkedRadioButtonId - 100).coerceIn(0, presets.lastIndex)]
                val selFps = FrameRateOption.entries[(fpsGroup.checkedRadioButtonId - 200).coerceIn(0, FrameRateOption.entries.lastIndex)]
                val selDest = PlatformExportManager.ExportDestination.entries[(destGroup.checkedRadioButtonId - 300).coerceIn(0, 1)]
                onExportConfirmed(selPreset, selFps, selDest)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    fun showFullscreenPreviewDialog(
        context: Context,
        bundle: MotionProjectBundle,
        graphicsEngine: MotionGraphicsEngine,
        startMs: Long
    ) {
        val dialog = Dialog(context, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(android.graphics.Color.parseColor("#020617"))
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }

        val previewView = MotionTimelinePreviewView(context).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val seekBar = SeekBar(context)
        val controls = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(24, 12, 24, 24)
        }
        val btnPlayPause = MaterialButton(context).apply { text = "Pause" }
        val btnClose = MaterialButton(context).apply { text = "Close" }

        controls.addView(btnPlayPause)
        controls.addView(seekBar, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = 16
            marginEnd = 16
        })
        controls.addView(btnClose)

        container.addView(previewView)
        container.addView(controls)
        dialog.setContentView(container)

        val totalMs = bundle.scenes.sumOf { it.durationMs }.coerceAtLeast(1000L)
        seekBar.max = totalMs.toInt()
        previewView.setBundle(bundle, graphicsEngine)
        previewView.seekToMs(startMs)
        previewView.play()

        var tracking = false
        previewView.playbackListener = object : MotionTimelinePreviewView.PlaybackListener {
            override fun onProgress(currentMs: Long, totalMs: Long, sceneIndex: Int, isPlaying: Boolean) {
                if (!tracking) seekBar.progress = currentMs.toInt()
                btnPlayPause.text = if (isPlaying) "Pause" else "Play"
            }
        }
        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                if (fromUser) previewView.seekToMs(p.toLong())
            }
            override fun onStartTrackingTouch(sb: SeekBar?) { tracking = true }
            override fun onStopTrackingTouch(sb: SeekBar?) { tracking = false }
        })
        btnPlayPause.setOnClickListener {
            if (previewView.isCurrentlyPlaying()) previewView.pause() else previewView.play()
        }
        btnClose.setOnClickListener {
            previewView.release()
            dialog.dismiss()
        }
        dialog.setOnDismissListener { previewView.release() }
        dialog.show()
    }

    fun showErrorHistoryModal(
        context: Context,
        errors: List<VideoErrorRecord>,
        onCopyReport: (VideoErrorRecord) -> Unit,
        onFixWithJarvis: (VideoErrorRecord) -> Unit,
        onClearAll: () -> Unit
    ) {
        val sheet = BottomSheetDialog(context)
        val density = context.resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0B1220"))
            setPadding(dp(18), dp(18), dp(18), dp(22))
        }

        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(10))
        }
        val titleCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(context).apply {
            text = "Saved Video Error History (${errors.size})"
            setTextColor(Color.WHITE)
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
        })
        titleCol.addView(TextView(context).apply {
            text = "কপি করে পাঠাতে পারেন অথবা ১ ক্লিকে 'Fix with Jarvis' দিয়ে ঠিক করুন"
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 11.5f
        })
        headerRow.addView(titleCol)

        if (errors.isNotEmpty()) {
            headerRow.addView(MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = "Clear"
                minimumHeight = dp(48)
                setTextColor(Color.parseColor("#F87171"))
                setOnClickListener {
                    onClearAll()
                    sheet.dismiss()
                }
            })
        }
        root.addView(headerRow)

        val scroll = ScrollView(context).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val listCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(listCol)
        root.addView(scroll)

        if (errors.isEmpty()) {
            listCol.addView(TextView(context).apply {
                text = "কোনো ভিডিও এরর এখনো রেকর্ড হয়নি। সব কিছু ঠিকঠাক চলছে!"
                setTextColor(Color.parseColor("#CBD5E1"))
                textSize = 13f
                setPadding(dp(8), dp(24), dp(8), dp(24))
                gravity = Gravity.CENTER
            })
        } else {
            val fmt = SimpleDateFormat("dd MMM, hh:mm a", Locale.US)
            errors.forEach { rec ->
                val cardBg = GradientDrawable().apply {
                    setColor(Color.parseColor("#111C31"))
                    cornerRadius = dp(14).toFloat()
                    setStroke(
                        dp(1),
                        when {
                            rec.isResolved -> Color.parseColor("#10B981")
                            rec.isWarningFallback -> Color.parseColor("#F59E0B")
                            else -> Color.parseColor("#EF4444")
                        }
                    )
                }
                val card = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    background = cardBg
                    setPadding(dp(14), dp(12), dp(14), dp(12))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(12) }
                }

                val statusBadge = when {
                    rec.isResolved -> "FIXED"
                    rec.isWarningFallback -> "AUTO-FALLBACK"
                    else -> "FAILED"
                }
                val statusColor = when {
                    rec.isResolved -> "#34D399"
                    rec.isWarningFallback -> "#FBBF24"
                    else -> "#F87171"
                }

                card.addView(TextView(context).apply {
                    text = "[$statusBadge] ${rec.stageName} • ${rec.progressPercent}% • ${fmt.format(Date(rec.timestampMs))}"
                    setTextColor(Color.parseColor(statusColor))
                    textSize = 11f
                    setTypeface(null, Typeface.BOLD)
                })
                card.addView(TextView(context).apply {
                    text = rec.topic.ifBlank { "Untitled Video" }
                    setTextColor(Color.WHITE)
                    textSize = 13.5f
                    setTypeface(null, Typeface.BOLD)
                    maxLines = 2
                    setPadding(0, dp(4), 0, dp(2))
                })
                card.addView(TextView(context).apply {
                    text = rec.userMessageBn
                    setTextColor(Color.parseColor("#E2E8F0"))
                    textSize = 12f
                    setPadding(0, 0, 0, dp(4))
                })
                card.addView(TextView(context).apply {
                    text = "Cause: ${rec.technicalSummary.take(180)} | Model: ${rec.modelUsed.ifBlank { "N/A" }}"
                    setTextColor(Color.parseColor("#94A3B8"))
                    textSize = 11f
                    setPadding(0, 0, 0, dp(8))
                })
                if (rec.isResolved && rec.resolutionNote.isNotBlank()) {
                    card.addView(TextView(context).apply {
                        text = "Applied Fix: ${rec.resolutionNote}"
                        setTextColor(Color.parseColor("#6EE7B7"))
                        textSize = 11f
                        setPadding(0, 0, 0, dp(8))
                    })
                }

                val btnRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.END
                }
                val btnCopy = MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                    text = "Copy"
                    minimumHeight = dp(48)
                    setTextColor(Color.parseColor("#E2E8F0"))
                    setOnClickListener { onCopyReport(rec) }
                }
                val btnFix = MaterialButton(context).apply {
                    text = if (rec.isResolved) "Re-Run" else "Fix with Jarvis"
                    minimumHeight = dp(48)
                    setOnClickListener {
                        sheet.dismiss()
                        onFixWithJarvis(rec)
                    }
                }
                btnRow.addView(btnCopy, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(8) })
                btnRow.addView(btnFix)
                card.addView(btnRow)
                listCol.addView(card)
            }
        }

        sheet.setContentView(root)
        sheet.show()
    }
}
