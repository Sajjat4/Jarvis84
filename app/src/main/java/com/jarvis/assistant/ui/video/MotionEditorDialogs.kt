package com.jarvis.assistant.ui.video

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.media.MediaPlayer
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.LifecycleCoroutineScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.jarvis.assistant.automation.video.motion.AnimationFamily
import com.jarvis.assistant.automation.video.motion.AssetCategory
import com.jarvis.assistant.automation.video.motion.AssetManifestItem
import com.jarvis.assistant.automation.video.motion.AssetStatus
import com.jarvis.assistant.automation.video.motion.AttributionRecord
import com.jarvis.assistant.automation.video.motion.ColorCorrectionSpec
import com.jarvis.assistant.automation.video.motion.EditorCommandHistory
import com.jarvis.assistant.automation.video.motion.KeyframeSpec
import com.jarvis.assistant.automation.video.motion.LayerBlendMode
import com.jarvis.assistant.automation.video.motion.MaskSpec
import com.jarvis.assistant.automation.video.motion.MaskType
import com.jarvis.assistant.automation.video.motion.MotionProjectBundle
import com.jarvis.assistant.automation.video.motion.SfxCategory
import com.jarvis.assistant.automation.video.motion.SfxLibraryCatalog
import com.jarvis.assistant.automation.video.motion.SfxPreset
import com.jarvis.assistant.automation.video.motion.StoryboardScene
import com.jarvis.assistant.automation.video.motion.TimelineTrackType
import com.jarvis.assistant.automation.video.motion.VfxCategory
import com.jarvis.assistant.automation.video.motion.VfxLibraryCatalog
import com.jarvis.assistant.automation.video.motion.VfxPreset
import com.jarvis.assistant.automation.video.motion.assets.AssetDownloadManager
import com.jarvis.assistant.automation.video.motion.assets.AssetProviderConfig
import com.jarvis.assistant.automation.video.motion.assets.AutonomousAssetToolRegistry
import com.jarvis.assistant.automation.video.motion.assets.ExternalAssetSearchResult
import com.jarvis.assistant.automation.video.motion.assets.ExternalMediaType
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID

/**
 * Modular Studio Pro Editor Dialogs:
 * 1. Searchable + Category-Filterable 140 SFX Preset Browser with Live Preview
 * 2. Searchable + Category-Filterable 140 VFX Preset Browser
 * 3. Non-Destructive Layer, Keyframe, Mask, Color & Track Inspector
 * 4. External Licensed Stock Media Search & Import Dialog (Pexels & Pixabay)
 * 5. Project Asset Attributions Viewer
 */
object MotionEditorDialogs {

    fun showSfxBrowserDialog(
        context: Context,
        currentPresetId: String?,
        onSelect: (SfxPreset) -> Unit
    ) {
        val density = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        var previewPlayer: MediaPlayer? = null
        fun stopPreview() {
            runCatching {
                previewPlayer?.stop()
                previewPlayer?.release()
            }
            previewPlayer = null
        }

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }

        val etSearch = EditText(context).apply {
            hint = "Search 140 SFX presets (whoosh, glitch, chime, impact)..."
            minHeight = dp(48)
        }
        root.addView(etSearch)

        val chipScroll = HorizontalScrollView(context)
        val chipGroup = ChipGroup(context).apply { isSingleSelection = true }
        val allChip = Chip(context).apply { text = "All (140)"; isCheckable = true; isChecked = true; id = 1000 }
        chipGroup.addView(allChip)
        SfxCategory.entries.forEachIndexed { idx, cat ->
            chipGroup.addView(Chip(context).apply {
                text = cat.displayName
                isCheckable = true
                id = 1001 + idx
            })
        }
        chipScroll.addView(chipGroup)
        root.addView(chipScroll)

        val scroll = ScrollView(context).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(360))
        }
        val listCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(listCol)
        root.addView(scroll)

        var selectedCategory: SfxCategory? = null
        var query = ""
        lateinit var dialog: AlertDialog

        fun rebuildList() {
            listCol.removeAllViews()
            val matches = SfxLibraryCatalog.search(query, selectedCategory)
            matches.take(50).forEach { preset ->
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(6), dp(6), dp(6), dp(6))
                }
                val infoCol = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                val isCurr = preset.id == currentPresetId
                infoCol.addView(TextView(context).apply {
                    text = if (isCurr) "✓ ${preset.name}" else preset.name
                    textSize = 13f
                    setTypeface(null, Typeface.BOLD)
                })
                infoCol.addView(TextView(context).apply {
                    text = "${preset.category.displayName} • ${preset.durationMs}ms"
                    textSize = 11f
                    alpha = 0.75f
                })
                row.addView(infoCol)

                val btnPreview = MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                    text = "Play"
                    minimumHeight = dp(48)
                    setOnClickListener {
                        stopPreview()
                        val cacheWav = File(context.cacheDir, "sfx_prev_${preset.id}.wav")
                        if (!cacheWav.exists()) {
                            SfxLibraryCatalog.synthesizePresetToWav(preset, cacheWav)
                        }
                        if (cacheWav.exists()) {
                            runCatching {
                                previewPlayer = MediaPlayer().apply {
                                    setDataSource(cacheWav.absolutePath)
                                    setOnCompletionListener { stopPreview() }
                                    prepare()
                                    start()
                                }
                            }
                        }
                    }
                }
                val btnApply = MaterialButton(context).apply {
                    text = "Use"
                    minimumHeight = dp(48)
                    setOnClickListener {
                        stopPreview()
                        onSelect(preset)
                        dialog.dismiss()
                    }
                }
                row.addView(btnPreview, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(6) })
                row.addView(btnApply)
                listCol.addView(row)
            }
        }

        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                query = s?.toString().orEmpty()
                rebuildList()
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        chipGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            val id = checkedIds.firstOrNull() ?: 1000
            selectedCategory = if (id >= 1001) SfxCategory.entries.getOrNull(id - 1001) else null
            rebuildList()
        }

        dialog = AlertDialog.Builder(context)
            .setTitle("SFX Library (140 Presets • 14 Categories)")
            .setView(root)
            .setNegativeButton("Close") { _, _ -> stopPreview() }
            .setOnDismissListener { stopPreview() }
            .create()
        rebuildList()
        dialog.show()
    }

    fun showVfxBrowserDialog(
        context: Context,
        selectedPresetIds: List<String>,
        onApply: (List<String>) -> Unit
    ) {
        val density = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }

        val etSearch = EditText(context).apply {
            hint = "Search 140 VFX presets (glow, bloom, glitch, lens flare, parallax)..."
            minHeight = dp(48)
        }
        root.addView(etSearch)

        val chipScroll = HorizontalScrollView(context)
        val chipGroup = ChipGroup(context).apply { isSingleSelection = true }
        chipGroup.addView(Chip(context).apply { text = "All (140)"; isCheckable = true; isChecked = true; id = 2000 })
        VfxCategory.entries.forEachIndexed { idx, cat ->
            chipGroup.addView(Chip(context).apply {
                text = cat.displayName
                isCheckable = true
                id = 2001 + idx
            })
        }
        chipScroll.addView(chipGroup)
        root.addView(chipScroll)

        val chosen = selectedPresetIds.toMutableSet()
        val scroll = ScrollView(context).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(360))
        }
        val listCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(listCol)
        root.addView(scroll)

        var selectedCat: VfxCategory? = null
        var query = ""

        fun rebuildList() {
            listCol.removeAllViews()
            VfxLibraryCatalog.search(query, selectedCat).take(60).forEach { preset: VfxPreset ->
                val cb = CheckBox(context).apply {
                    minHeight = dp(48)
                    text = "${preset.name} [${preset.category.displayName}] — ${preset.performanceRequirement}"
                    isChecked = preset.id in chosen
                    setOnCheckedChangeListener { _, isChecked ->
                        if (isChecked) chosen.add(preset.id) else chosen.remove(preset.id)
                    }
                }
                listCol.addView(cb)
            }
        }

        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                query = s?.toString().orEmpty()
                rebuildList()
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        chipGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            val id = checkedIds.firstOrNull() ?: 2000
            selectedCat = if (id >= 2001) VfxCategory.entries.getOrNull(id - 2001) else null
            rebuildList()
        }

        rebuildList()
        AlertDialog.Builder(context)
            .setTitle("VFX Effects Catalog (140 Presets • 20 Categories)")
            .setView(root)
            .setPositiveButton("Apply ${chosen.size} FX") { _, _ -> onApply(chosen.toList()) }
            .setNeutralButton("Clear All") { _, _ -> onApply(emptyList()) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    fun showLayerInspectorDialog(
        context: Context,
        scene: StoryboardScene,
        initialLayerId: String? = null,
        onUpdated: () -> Unit
    ) {
        if (scene.layers.isEmpty()) {
            Toast.makeText(context, "No layers in this scene", Toast.LENGTH_SHORT).show()
            return
        }
        val density = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val scroll = ScrollView(context)
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(14))
        }
        scroll.addView(root)

        fun lbl(t: String) = TextView(context).apply {
            text = t
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, dp(8), 0, dp(2))
        }

        var currentIdx = scene.layers.indexOfFirst { it.layerId == initialLayerId }.coerceAtLeast(0)
        val spLayer = Spinner(context).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, scene.layers.map { "${it.name} (${it.layerType.name})" })
            setSelection(currentIdx)
        }
        val spTrack = Spinner(context).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, TimelineTrackType.entries.map { it.displayName })
        }
        val spAnim = Spinner(context).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, AnimationFamily.entries.map { it.displayName })
        }
        val spBlend = Spinner(context).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, LayerBlendMode.entries.map { it.name })
        }
        val spMask = Spinner(context).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, MaskType.entries.map { it.displayName })
        }
        val sbOpacity = SeekBar(context).apply { max = 100 }
        val sbScale = SeekBar(context).apply { max = 250 }
        val sbRotation = SeekBar(context).apply { max = 360 }
        val sbBrightness = SeekBar(context).apply { max = 200 } // center 100 -> -1..+1
        val sbContrast = SeekBar(context).apply { max = 200 }   // 0..2
        val sbSaturation = SeekBar(context).apply { max = 200 } // 0..2
        val etChromaHex = EditText(context).apply { hint = "Optional Chroma Key Hex (e.g. #00FF00)" }
        val etStartMs = EditText(context).apply { inputType = android.text.InputType.TYPE_CLASS_NUMBER }
        val etEndMs = EditText(context).apply { inputType = android.text.InputType.TYPE_CLASS_NUMBER }
        val swVisible = Switch(context).apply { text = "Layer Visible"; minHeight = dp(48) }
        val swKeyframes = Switch(context).apply { text = "Auto In/Peak/Out Keyframes (Ease In/Out)"; minHeight = dp(48) }

        fun populateFields(idx: Int) {
            val l = scene.layers[idx]
            spTrack.setSelection(TimelineTrackType.entries.indexOf(l.trackType).coerceAtLeast(0))
            spAnim.setSelection(AnimationFamily.entries.indexOf(l.animationFamily).coerceAtLeast(0))
            spBlend.setSelection(LayerBlendMode.entries.indexOf(l.blendMode).coerceAtLeast(0))
            spMask.setSelection(MaskType.entries.indexOf(l.maskSpec.type).coerceAtLeast(0))
            sbOpacity.progress = (l.opacity * 100f).toInt().coerceIn(0, 100)
            sbScale.progress = ((l.scaleX * 100f).toInt()).coerceIn(20, 250)
            sbRotation.progress = (((l.rotationDeg % 360f) + 360f) % 360f).toInt()
            sbBrightness.progress = ((l.colorCorrection.brightness + 1f) * 100f).toInt().coerceIn(0, 200)
            sbContrast.progress = (l.colorCorrection.contrast * 100f).toInt().coerceIn(20, 200)
            sbSaturation.progress = (l.colorCorrection.saturation * 100f).toInt().coerceIn(0, 200)
            etChromaHex.setText(l.colorCorrection.chromaKeyHex.orEmpty())
            etStartMs.setText(l.startOffsetMs.toString())
            etEndMs.setText(l.endOffsetMs.toString())
            swVisible.isChecked = l.visible
            swKeyframes.isChecked = l.keyframes.isNotEmpty()
        }

        populateFields(currentIdx)
        spLayer.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: android.widget.AdapterView<*>?, v: android.view.View?, pos: Int, id: Long) {
                currentIdx = pos
                populateFields(pos)
            }
            override fun onNothingSelected(p: android.widget.AdapterView<*>?) {}
        }

        root.addView(lbl("Select Layer"))
        root.addView(spLayer)
        root.addView(swVisible)
        root.addView(lbl("Assigned Timeline Track"))
        root.addView(spTrack)
        root.addView(lbl("Start / End Offset (ms within scene ${scene.durationMs}ms)"))
        root.addView(LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(etStartMs, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(etEndMs, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        })
        root.addView(lbl("Animation Family (18 Families)"))
        root.addView(spAnim)
        root.addView(lbl("Blend Mode & Mask"))
        root.addView(spBlend)
        root.addView(spMask)
        root.addView(lbl("Opacity (0-100%)"))
        root.addView(sbOpacity)
        root.addView(lbl("Scale (20-250%)"))
        root.addView(sbScale)
        root.addView(lbl("Rotation (0-360°)"))
        root.addView(sbRotation)
        root.addView(lbl("Color Correction (Brightness / Contrast / Saturation)"))
        root.addView(sbBrightness)
        root.addView(sbContrast)
        root.addView(sbSaturation)
        root.addView(etChromaHex)
        root.addView(swKeyframes)

        val actionRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(10), 0, 0) }
        val btnDup = MaterialButton(context).apply {
            text = "Duplicate Layer"
            minimumHeight = dp(48)
        }
        val btnDel = MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "Delete Layer"
            minimumHeight = dp(48)
            setTextColor(Color.parseColor("#EF4444"))
        }
        actionRow.addView(btnDup, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
        actionRow.addView(btnDel, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(actionRow)

        val dialog = AlertDialog.Builder(context)
            .setTitle("Layer, Keyframe & Color Inspector")
            .setView(scroll)
            .setPositiveButton("Apply") { _, _ ->
                val l = scene.layers[currentIdx]
                l.visible = swVisible.isChecked
                l.opacity = (sbOpacity.progress / 100f).coerceIn(0f, 1f)
                val sc = (sbScale.progress / 100f).coerceIn(0.2f, 2.5f)
                l.scale = sc
                l.scaleX = sc
                l.scaleY = sc
                l.rotationDeg = sbRotation.progress.toFloat()
                l.animationFamily = AnimationFamily.entries[spAnim.selectedItemPosition]
                l.blendMode = LayerBlendMode.entries[spBlend.selectedItemPosition]
                l.maskSpec = MaskSpec(type = MaskType.entries[spMask.selectedItemPosition])
                l.colorCorrection = ColorCorrectionSpec(
                    brightness = ((sbBrightness.progress / 100f) - 1f).coerceIn(-1f, 1f),
                    contrast = (sbContrast.progress / 100f).coerceIn(0.2f, 2f),
                    saturation = (sbSaturation.progress / 100f).coerceIn(0f, 2f),
                    chromaKeyHex = etChromaHex.text.toString().trim().takeIf { it.startsWith("#") && it.length >= 7 }
                )
                val sMs = etStartMs.text.toString().toLongOrNull()?.coerceIn(0L, scene.durationMs - 200L) ?: 0L
                val eMs = etEndMs.text.toString().toLongOrNull()?.coerceIn(sMs + 200L, scene.durationMs) ?: scene.durationMs
                l.startOffsetMs = sMs
                l.endOffsetMs = eMs
                EditorCommandHistory.moveLayerToTrack(scene, l.layerId, TimelineTrackType.entries[spTrack.selectedItemPosition])
                if (swKeyframes.isChecked && l.keyframes.isEmpty()) {
                    l.keyframes = mutableListOf(
                        KeyframeSpec(0f, l.offsetX, l.offsetY + 0.04f, sc * 0.94f, sc * 0.94f, l.rotationDeg, 0.25f),
                        KeyframeSpec(0.5f, l.offsetX, l.offsetY, sc, sc, l.rotationDeg, l.opacity),
                        KeyframeSpec(1f, l.offsetX, l.offsetY - 0.02f, sc * 1.03f, sc * 1.03f, l.rotationDeg, l.opacity)
                    )
                } else if (!swKeyframes.isChecked) {
                    l.keyframes.clear()
                }
                scene.isRendered = false
                onUpdated()
            }
            .setNegativeButton("Cancel", null)
            .create()

        btnDup.setOnClickListener {
            val l = scene.layers[currentIdx]
            if (EditorCommandHistory.duplicateLayer(scene, l.layerId) != null) {
                onUpdated()
                dialog.dismiss()
            }
        }
        btnDel.setOnClickListener {
            val l = scene.layers[currentIdx]
            if (EditorCommandHistory.deleteLayer(scene, l.layerId)) {
                onUpdated()
                dialog.dismiss()
            } else {
                Toast.makeText(context, "At least one layer must remain in scene", Toast.LENGTH_SHORT).show()
            }
        }
        dialog.show()
    }

    fun showStockAssetSearchDialog(
        context: Context,
        bundle: MotionProjectBundle?,
        targetDir: File,
        scope: LifecycleCoroutineScope,
        onAssetImported: (AssetManifestItem?, String, AttributionRecord) -> Unit
    ) {
        val cfg = AssetProviderConfig.getInstance(context)
        val registry = AutonomousAssetToolRegistry(context)
        val downloader = AssetDownloadManager(cfg)
        val density = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }

        if (!cfg.hasAnyExternalStockKey()) {
            root.addView(TextView(context).apply {
                text = "Configure a Pexels or Pixabay API Key inside the OpenRouter AI / Providers tab first to search & download licensed stock media."
                textSize = 12f
                setTextColor(Color.parseColor("#F59E0B"))
                setPadding(0, 0, 0, dp(8))
            })
        }

        val etQuery = EditText(context).apply {
            hint = "Search Pexels & Pixabay (e.g. futuristic city, technology)..."
            minHeight = dp(48)
            setText(bundle?.metadata?.topic?.take(40) ?: "")
        }
        root.addView(etQuery)

        val spMediaType = Spinner(context).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, listOf("Stock Photo (Image)", "Stock Video (MP4 B-Roll)"))
        }
        val spTargetAsset = Spinner(context)
        val manifestTargets = bundle?.assetManifest.orEmpty()
        if (manifestTargets.isNotEmpty()) {
            spTargetAsset.adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, manifestTargets.map { "${it.sceneId}: ${it.title}" })
        } else {
            spTargetAsset.adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, listOf("Bind to Active Project"))
        }

        root.addView(spMediaType)
        root.addView(spTargetAsset)

        val btnSearch = MaterialButton(context).apply {
            text = "Search Licensed Stock Media"
            minimumHeight = dp(48)
        }
        val progressBar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = android.view.View.GONE
        }
        val tvStatus = TextView(context).apply { textSize = 11.5f; setPadding(0, dp(4), 0, dp(4)) }
        root.addView(btnSearch)
        root.addView(progressBar)
        root.addView(tvStatus)

        val scroll = ScrollView(context).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(280))
        }
        val resultsCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(resultsCol)
        root.addView(scroll)

        var cancelled = false
        val dialog = AlertDialog.Builder(context)
            .setTitle("Stock Media Search (Pexels & Pixabay)")
            .setView(root)
            .setNegativeButton("Close") { _, _ -> cancelled = true }
            .setOnDismissListener { cancelled = true }
            .create()

        btnSearch.setOnClickListener {
            val q = etQuery.text.toString().trim()
            if (q.isBlank()) return@setOnClickListener
            val mediaType = if (spMediaType.selectedItemPosition == 1) ExternalMediaType.VIDEO else ExternalMediaType.IMAGE
            val aspectOrientation = when (bundle?.metadata?.aspectRatio?.ratioString) {
                "9:16" -> "portrait"
                "1:1" -> "square"
                else -> "landscape"
            }
            tvStatus.text = "Searching Pexels & Pixabay..."
            resultsCol.removeAllViews()
            scope.launch {
                val results = registry.searchExternalMediaAcrossProviders(q, mediaType, aspectOrientation)
                tvStatus.text = if (results.isEmpty()) "No results (check API keys or search query)." else "Found ${results.size} licensed result(s):"
                results.take(15).forEach { res: ExternalAssetSearchResult ->
                    val card = LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(4), dp(6), dp(4), dp(6))
                    }
                    val info = LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    }
                    info.addView(TextView(context).apply {
                        text = "${res.title.take(38)} (${res.width}x${res.height})"
                        textSize = 12.5f
                        setTypeface(null, Typeface.BOLD)
                    })
                    info.addView(TextView(context).apply {
                        text = "${res.providerDisplayName} • ${res.creatorName} • ${res.licenseName}"
                        textSize = 10.5f
                        alpha = 0.75f
                    })
                    val btnDl = MaterialButton(context).apply {
                        text = "Import"
                        minimumHeight = dp(48)
                        setOnClickListener {
                            isEnabled = false
                            progressBar.visibility = android.view.View.VISIBLE
                            progressBar.progress = 10
                            tvStatus.text = "Downloading & verifying SHA-256..."
                            scope.launch {
                                val targetItem = manifestTargets.getOrNull(spTargetAsset.selectedItemPosition)
                                val baseName = targetItem?.assetId ?: "stock_${UUID.randomUUID().toString().take(6)}"
                                val dlRes = downloader.downloadAndValidateAsset(
                                    searchResult = res,
                                    targetDir = targetDir,
                                    baseFileName = baseName,
                                    onProgress = { p -> progressBar.post { progressBar.progress = (p * 100).toInt() } },
                                    isCancelled = { cancelled }
                                )
                                dlRes.onSuccess { downloaded ->
                                    targetItem?.apply {
                                        localFilePath = downloaded.file.absolutePath
                                        fileHashSha256 = downloaded.sha256
                                        attribution = downloaded.attribution
                                        suggestedProvider = res.providerDisplayName
                                        status = AssetStatus.READY
                                        resolutionStepUsed = "Manual Stock Import (${res.providerDisplayName})"
                                    }
                                    onAssetImported(targetItem, downloaded.file.absolutePath, downloaded.attribution)
                                    dialog.dismiss()
                                }.onFailure { err ->
                                    isEnabled = true
                                    progressBar.visibility = android.view.View.GONE
                                    tvStatus.text = "Download failed: ${err.message}"
                                }
                            }
                        }
                    }
                    card.addView(info)
                    card.addView(btnDl)
                    resultsCol.addView(card)
                }
            }
        }
        dialog.show()
    }

    fun showAttributionsDialog(context: Context, attributions: List<AttributionRecord>) {
        val msg = if (attributions.isEmpty()) {
            "No external stock attributions recorded in this project yet (only procedural/user assets used)."
        } else {
            attributions.joinToString("\n\n") { a ->
                "• ${a.provider} — Creator: ${a.creatorName}\n  License: ${a.licenseName}\n  Source: ${a.sourceUrl}"
            }
        }
        AlertDialog.Builder(context)
            .setTitle("Media License & Attributions (${attributions.size})")
            .setMessage(msg)
            .setPositiveButton("OK", null)
            .show()
    }
}
