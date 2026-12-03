package com.jarvis.assistant.ui.settings

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.media.MediaPlayer
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.R
import com.jarvis.assistant.databinding.ActivityDiagnosticsBinding
import com.jarvis.assistant.databinding.ItemDiagnosticEventBinding
import com.jarvis.assistant.diagnostics.AutonomousLearningManager
import com.jarvis.assistant.diagnostics.DiagnosticCategory
import com.jarvis.assistant.diagnostics.DiagnosticsReportFormatter
import com.jarvis.assistant.diagnostics.JarvisDiagnosticEntry
import com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger
import com.jarvis.assistant.diagnostics.LearnedPatternEntry
import com.jarvis.assistant.diagnostics.VoiceTurnAudioStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

class DiagnosticsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityDiagnosticsBinding
    private val appPrefs by lazy { (application as JarvisApp).preferences }
    private var voicePlayer: MediaPlayer? = null
    private var playingEntryId: String? = null
    private var playbackPositionMs: Int = 0
    private var playbackDurationMs: Int = 0
    private var isPlaybackActive: Boolean = false
    private var playbackTickerJob: Job? = null

    private val adapter = DiagnosticEventAdapter(
        onToggleVoicePlayback = { entry -> toggleVoiceClipPlayback(entry) },
        onSeekVoicePlayback = { entry, progressMs -> seekVoiceClipPlayback(entry, progressMs) },
        playbackStateProvider = { entryId ->
            if (playingEntryId == entryId) {
                Triple(isPlaybackActive, playbackPositionMs, playbackDurationMs)
            } else {
                null
            }
        }
    )

    private var customStartMs: Long? = null
    private var customEndMs: Long? = null
    private var customRelativeMinutes: Int = 25
    private var activePreset: DiagnosticsReportFormatter.TimeWindowPreset =
        DiagnosticsReportFormatter.TimeWindowPreset.ALL
    private var selectedCategory: DiagnosticCategory? = null
    private var retriesOnly: Boolean = false
    private var searchQuery: String = ""

    private var currentFiltered: List<JarvisDiagnosticEntry> = emptyList()
    private var currentHints: List<String> = emptyList()
    private val categoryChips = mutableMapOf<Int, DiagnosticCategory?>()
    private var renderJob: Job? = null
    private var copyReportJob: Job? = null

    private val pickerLabelFmt = SimpleDateFormat("MMM dd HH:mm", Locale.US)
    private val diagPrefs by lazy { getSharedPreferences("jarvis_diag_prefs", Context.MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        com.jarvis.assistant.util.ThemeManager.applyTheme(this)
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivityDiagnosticsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        com.jarvis.assistant.util.ThemeManager.applyDynamicBackground(binding.root)
        JarvisDiagnosticsLogger.initialize(this)
        AutonomousLearningManager.initialize(this)

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            binding.topBar.updatePadding(top = sysBars.top + dp(10))
            binding.layoutBottomActions.updatePadding(bottom = sysBars.bottom + dp(8))
            v.updatePadding(left = sysBars.left, right = sysBars.right)
            insets
        }

        setupViews()
        setupListeners()
        observeEvents()
    }

    private fun setupViews() {
        binding.rvDiagnosticEvents.layoutManager = LinearLayoutManager(this)
        binding.rvDiagnosticEvents.adapter = adapter

        binding.switchDiagnosticsRec.isChecked = JarvisDiagnosticsLogger.isEnabled
        updateRecordingLabel(JarvisDiagnosticsLogger.isEnabled)

        // Category chips
        val allChipId = View.generateViewId()
        val allChip = Chip(this).apply {
            id = allChipId
            text = "All"
            isCheckable = true
            isChecked = true
            minHeight = dp(48)
        }
        binding.chipGroupCategories.addView(allChip)
        categoryChips[allChipId] = null

        for (cat in DiagnosticCategory.entries) {
            val cid = View.generateViewId()
            val chip = Chip(this).apply {
                id = cid
                text = cat.label
                isCheckable = true
                minHeight = dp(48)
            }
            binding.chipGroupCategories.addView(chip)
            categoryChips[cid] = cat
        }
        customRelativeMinutes = diagPrefs.getInt("custom_relative_minutes", 25).coerceIn(1, 7 * 24 * 60)
        val retentionDays = appPrefs.voiceDiagRetentionDays
        binding.chipRetention3d.isChecked = retentionDays == 3
        binding.chipRetention7d.isChecked = retentionDays != 3
        updateCustomRelativeChipText()
        updateDateButtonsText()
    }

    private fun setupListeners() {
        binding.btnBack.setOnClickListener { finish() }

        binding.switchDiagnosticsRec.setOnCheckedChangeListener { _, isChecked ->
            JarvisDiagnosticsLogger.isEnabled = isChecked
            updateRecordingLabel(isChecked)
            Toast.makeText(
                this,
                if (isChecked) "A-to-Z Diagnostic Recording ON" else "Diagnostic Recording PAUSED",
                Toast.LENGTH_SHORT
            ).show()
        }

        binding.chipPreset10m.setOnClickListener {
            if (binding.chipPreset10m.isChecked) selectPreset(DiagnosticsReportFormatter.TimeWindowPreset.LAST_10M)
        }
        binding.chipPreset10m.setOnLongClickListener {
            showCustomRelativeDurationDialog()
            true
        }
        binding.chipPreset1h.setOnClickListener {
            if (binding.chipPreset1h.isChecked) selectPreset(DiagnosticsReportFormatter.TimeWindowPreset.LAST_1H)
        }
        binding.chipPresetCustomRelative.setOnClickListener {
            showCustomRelativeDurationDialog()
        }
        binding.chipPresetToday.setOnClickListener {
            if (binding.chipPresetToday.isChecked) selectPreset(DiagnosticsReportFormatter.TimeWindowPreset.TODAY)
        }
        binding.chipPresetAll.setOnClickListener {
            if (binding.chipPresetAll.isChecked) selectPreset(DiagnosticsReportFormatter.TimeWindowPreset.ALL)
        }

        binding.chipRetriesOnly.setOnCheckedChangeListener { _, checked ->
            retriesOnly = checked
            recomputeAndRender()
        }

        binding.btnFromTime.setOnClickListener {
            val seedMs = resolveEffectiveRange().first ?: (System.currentTimeMillis() - 3600_000L)
            showTimeOrDateTimePicker(title = "Select Start Window", initialMs = seedMs) { pickedMs ->
                activePreset = DiagnosticsReportFormatter.TimeWindowPreset.CUSTOM
                binding.chipGroupTimePresets.clearCheck()
                customStartMs = pickedMs
                if (customEndMs != null && customEndMs!! < pickedMs) {
                    customEndMs = null
                }
                updateDateButtonsText()
                recomputeAndRender()
            }
        }

        binding.btnToTime.setOnClickListener {
            val seedMs = resolveEffectiveRange().second ?: System.currentTimeMillis()
            showTimeOrDateTimePicker(title = "Select End Window", initialMs = seedMs) { pickedMs ->
                activePreset = DiagnosticsReportFormatter.TimeWindowPreset.CUSTOM
                binding.chipGroupTimePresets.clearCheck()
                customEndMs = pickedMs
                updateDateButtonsText()
                recomputeAndRender()
            }
        }

        binding.etSearchQuery.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                searchQuery = s?.toString().orEmpty()
                recomputeAndRender(debounceMs = 150L)
            }
        })

        binding.chipGroupCategories.setOnCheckedStateChangeListener { _, checkedIds ->
            val firstId = checkedIds.firstOrNull()
            selectedCategory = if (firstId != null) categoryChips[firstId] else null
            recomputeAndRender()
        }

        binding.chipGroupVoiceRetention.setOnCheckedStateChangeListener { _, checkedIds ->
            val checkedId = checkedIds.firstOrNull() ?: return@setOnCheckedStateChangeListener
            val days = if (checkedId == R.id.chipRetention3d) 3 else 7
            if (appPrefs.voiceDiagRetentionDays != days) {
                appPrefs.voiceDiagRetentionDays = days
                JarvisDiagnosticsLogger.applyRetentionCleanup(days)
                Toast.makeText(
                    this,
                    "Voice clips auto-delete after $days days",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        binding.tvHintsBanner.setOnClickListener {
            showFullHintsDialog()
        }

        binding.tvLearnedRulesBanner.setOnClickListener {
            showLearnedPatternsDialog()
        }

        binding.btnCopyReport.setOnClickListener {
            copyDeveloperReport()
        }

        binding.btnCopyLearnedRules.setOnClickListener {
            copyLearnedRulesOneClick()
        }

        binding.btnDownloadReport.setOnClickListener {
            showDownloadFormatDialog()
        }

        binding.btnClearLogs.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle("Clear Diagnostic History?")
                .setMessage("This will permanently erase all saved A-to-Z diagnostic logs from this device.")
                .setPositiveButton("Clear Logs Only") { _, _ ->
                    JarvisDiagnosticsLogger.clearAll()
                    Toast.makeText(this, "Diagnostic logs cleared", Toast.LENGTH_SHORT).show()
                }
                .setNeutralButton("Clear Logs & Rules") { _, _ ->
                    JarvisDiagnosticsLogger.clearAll()
                    AutonomousLearningManager.clearAll()
                    Toast.makeText(this, "Diagnostic logs and learned rules cleared", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    private fun selectPreset(preset: DiagnosticsReportFormatter.TimeWindowPreset) {
        activePreset = preset
        customStartMs = null
        customEndMs = null
        updateDateButtonsText()
        recomputeAndRender()
    }

    private fun resolveEffectiveRange(nowMs: Long = System.currentTimeMillis()): Pair<Long?, Long?> {
        return DiagnosticsReportFormatter.computeEffectiveRange(
            preset = activePreset,
            nowMs = nowMs,
            customRelativeMinutes = customRelativeMinutes,
            customStartMs = customStartMs,
            customEndMs = customEndMs
        )
    }

    private fun updateCustomRelativeChipText() {
        val label = DiagnosticsReportFormatter.formatRelativeDurationShort(customRelativeMinutes)
        binding.chipPresetCustomRelative.text = "Last $label"
    }

    private fun describeActiveWindowLabel(): String = when (activePreset) {
        DiagnosticsReportFormatter.TimeWindowPreset.LAST_10M -> "Last 10m -> Now"
        DiagnosticsReportFormatter.TimeWindowPreset.LAST_1H -> "Last 1h -> Now"
        DiagnosticsReportFormatter.TimeWindowPreset.CUSTOM_RELATIVE ->
            "Last ${DiagnosticsReportFormatter.formatRelativeDurationShort(customRelativeMinutes)} -> Now"
        DiagnosticsReportFormatter.TimeWindowPreset.TODAY -> "Today -> Now"
        DiagnosticsReportFormatter.TimeWindowPreset.ALL -> "All Time"
        DiagnosticsReportFormatter.TimeWindowPreset.CUSTOM -> {
            val s = customStartMs?.let { pickerLabelFmt.format(Date(it)) } ?: "Start"
            val e = customEndMs?.let { pickerLabelFmt.format(Date(it)) } ?: "Now"
            "$s -> $e"
        }
    }

    private fun updateDateButtonsText() {
        val (s, e) = resolveEffectiveRange()
        binding.btnFromTime.text = s?.let { "From: ${pickerLabelFmt.format(Date(it))}" } ?: "From: Start"
        binding.btnToTime.text = if (activePreset == DiagnosticsReportFormatter.TimeWindowPreset.CUSTOM && e != null) {
            "To: ${pickerLabelFmt.format(Date(e))}"
        } else {
            "To: Now"
        }
    }

    private fun updateRecordingLabel(enabled: Boolean) {
        binding.tvRecordingState.text = if (enabled) "REC ON" else "PAUSED"
        binding.tvRecordingState.setTextColor(
            Color.parseColor(if (enabled) "#10B981" else "#F59E0B")
        )
    }

    private fun observeEvents() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    JarvisDiagnosticsLogger.eventsFlow.collect {
                        recomputeAndRender(debounceMs = 120L)
                    }
                }
                launch {
                    AutonomousLearningManager.patternsFlow.collect { patterns ->
                        renderLearnedPatternsBanner(patterns)
                    }
                }
            }
        }
        renderLearnedPatternsBanner(AutonomousLearningManager.getLearnedPatterns())
    }

    private fun renderLearnedPatternsBanner(patterns: List<LearnedPatternEntry>) {
        if (patterns.isEmpty()) {
            binding.tvLearnedRulesBanner.text =
                "Autonomous Memory: 0 learned patterns (Tap to view/copy diagnostics.json)"
        } else {
            val latest = patterns.first()
            binding.tvLearnedRulesBanner.text =
                "Learned Patterns (${patterns.size}) • Latest: ${latest.triggerPattern} [${latest.source}] — Tap to inspect"
        }
    }

    private data class ComputedDiagnosticsUi(
        val filtered: List<JarvisDiagnosticEntry>,
        val retryCount: Int,
        val hints: List<String>,
        val displayList: List<JarvisDiagnosticEntry>,
        val diffResult: DiffUtil.DiffResult?
    )

    private fun recomputeAndRender(debounceMs: Long = 0L) {
        renderJob?.cancel()
        val all = JarvisDiagnosticsLogger.eventsFlow.value
        val (startMs, endMs) = resolveEffectiveRange()
        val category = selectedCategory
        val onlyRetries = retriesOnly
        val query = searchQuery
        val oldItems = adapter.currentItems()

        renderJob = lifecycleScope.launch {
            if (debounceMs > 0L) {
                delay(debounceMs)
            }
            val computed = withContext(Dispatchers.Default) {
                val filtered = DiagnosticsReportFormatter.filterEvents(
                    events = all,
                    startMs = startMs,
                    endMs = endMs,
                    category = category,
                    retriesOnly = onlyRetries,
                    query = query
                )
                val retryCount = filtered.count { it.isRetryOrFailure() }
                val hints = DiagnosticsReportFormatter.detectOptimizationHints(filtered)
                val displayList = filtered.asReversed().take(400)
                val diffResult = if (oldItems.isEmpty()) {
                    null
                } else {
                    DiffUtil.calculateDiff(DiagnosticDiffCallback(oldItems, displayList))
                }
                ComputedDiagnosticsUi(
                    filtered = filtered,
                    retryCount = retryCount,
                    hints = hints,
                    displayList = displayList,
                    diffResult = diffResult
                )
            }
            ensureActive()

            currentFiltered = computed.filtered
            currentHints = computed.hints

            binding.tvKpiEvents.text = computed.filtered.size.toString()
            binding.tvKpiRetries.text = computed.retryCount.toString()
            binding.tvKpiHints.text = computed.hints.size.toString()

            if (computed.hints.isNotEmpty()) {
                binding.tvHintsBanner.visibility = View.VISIBLE
                binding.tvHintsBanner.text =
                    "Optimization Hint (${computed.hints.size}): ${computed.hints.first()} (Tap for all)"
            } else {
                binding.tvHintsBanner.visibility = View.GONE
            }

            if (computed.diffResult != null) {
                adapter.applyDiffResult(computed.displayList, computed.diffResult)
            } else {
                adapter.submitListDirect(computed.displayList)
            }

            val isEmpty = computed.displayList.isEmpty()
            binding.tvEmptyState.visibility = if (isEmpty) View.VISIBLE else View.GONE
            binding.rvDiagnosticEvents.visibility = if (isEmpty) View.GONE else View.VISIBLE
        }
    }

    private fun showTimeOrDateTimePicker(
        title: String,
        initialMs: Long,
        onPicked: (Long) -> Unit
    ) {
        val options = arrayOf(
            "Time Only (Keep Date)",
            "Pick Date & Time"
        )
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setItems(options) { _, which ->
                if (which == 0) {
                    pickTimeOnly(initialMs, onPicked)
                } else {
                    pickDateTime(initialMs, onPicked)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun pickTimeOnly(initialMs: Long, onPicked: (Long) -> Unit) {
        val cal = Calendar.getInstance().apply { timeInMillis = initialMs }
        TimePickerDialog(
            this,
            { _, hour, minute ->
                cal.set(Calendar.HOUR_OF_DAY, hour)
                cal.set(Calendar.MINUTE, minute)
                cal.set(Calendar.SECOND, 0)
                cal.set(Calendar.MILLISECOND, 0)
                onPicked(cal.timeInMillis)
            },
            cal.get(Calendar.HOUR_OF_DAY),
            cal.get(Calendar.MINUTE),
            true
        ).show()
    }

    private fun pickDateTime(initialMs: Long, onPicked: (Long) -> Unit) {
        val cal = Calendar.getInstance().apply { timeInMillis = initialMs }
        DatePickerDialog(
            this,
            { _, year, month, day ->
                cal.set(Calendar.YEAR, year)
                cal.set(Calendar.MONTH, month)
                cal.set(Calendar.DAY_OF_MONTH, day)
                TimePickerDialog(
                    this,
                    { _, hour, minute ->
                        cal.set(Calendar.HOUR_OF_DAY, hour)
                        cal.set(Calendar.MINUTE, minute)
                        cal.set(Calendar.SECOND, 0)
                        cal.set(Calendar.MILLISECOND, 0)
                        onPicked(cal.timeInMillis)
                    },
                    cal.get(Calendar.HOUR_OF_DAY),
                    cal.get(Calendar.MINUTE),
                    true
                ).show()
            },
            cal.get(Calendar.YEAR),
            cal.get(Calendar.MONTH),
            cal.get(Calendar.DAY_OF_MONTH)
        ).show()
    }

    private fun showCustomRelativeDurationDialog() {
        val container = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
        }
        val subtitle = TextView(this).apply {
            text = "Choose how far back from NOW to inspect and copy logs:"
            textSize = 12.5f
            setPadding(0, 0, 0, dp(10))
        }
        container.addView(subtitle)

        val quickRow = com.google.android.material.chip.ChipGroup(this)
        val presets = listOf(5 to "5m", 15 to "15m", 25 to "25m", 30 to "30m", 45 to "45m", 120 to "2h", 360 to "6h", 720 to "12h")
        val rowInputs = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            setPadding(0, dp(12), 0, dp(4))
        }
        val etHours = android.widget.EditText(this).apply {
            hint = "Hours"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText((customRelativeMinutes / 60).toString())
            layoutParams = android.widget.LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                marginEnd = dp(8)
            }
        }
        val etMinutes = android.widget.EditText(this).apply {
            hint = "Minutes"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText((customRelativeMinutes % 60).toString())
            layoutParams = android.widget.LinearLayout.LayoutParams(0, dp(48), 1f)
        }
        rowInputs.addView(etHours)
        rowInputs.addView(etMinutes)

        var activeDialog: androidx.appcompat.app.AlertDialog? = null
        presets.forEach { (mins, label) ->
            val c = Chip(this).apply {
                text = "Last $label"
                minHeight = dp(48)
                setOnClickListener {
                    applyCustomRelativeMinutes(mins)
                    activeDialog?.dismiss()
                }
            }
            quickRow.addView(c)
        }
        container.addView(quickRow)
        container.addView(rowInputs)

        activeDialog = MaterialAlertDialogBuilder(this)
            .setTitle("Custom Time Window -> Now")
            .setView(container)
            .setPositiveButton("Apply Window") { _, _ ->
                val hrs = etHours.text?.toString()?.toIntOrNull()?.coerceIn(0, 168) ?: 0
                val mins = etMinutes.text?.toString()?.toIntOrNull()?.coerceIn(0, 59) ?: 0
                val total = (hrs * 60 + mins).coerceAtLeast(1)
                applyCustomRelativeMinutes(total)
            }
            .setNegativeButton("Cancel") { _, _ ->
                // Restore previous checked preset if user cancelled
                when (activePreset) {
                    DiagnosticsReportFormatter.TimeWindowPreset.LAST_10M -> binding.chipPreset10m.isChecked = true
                    DiagnosticsReportFormatter.TimeWindowPreset.LAST_1H -> binding.chipPreset1h.isChecked = true
                    DiagnosticsReportFormatter.TimeWindowPreset.TODAY -> binding.chipPresetToday.isChecked = true
                    DiagnosticsReportFormatter.TimeWindowPreset.ALL -> binding.chipPresetAll.isChecked = true
                    DiagnosticsReportFormatter.TimeWindowPreset.CUSTOM_RELATIVE -> binding.chipPresetCustomRelative.isChecked = true
                    DiagnosticsReportFormatter.TimeWindowPreset.CUSTOM -> binding.chipGroupTimePresets.clearCheck()
                }
            }
            .show()
    }

    private fun applyCustomRelativeMinutes(totalMinutes: Int) {
        customRelativeMinutes = totalMinutes.coerceIn(1, 7 * 24 * 60)
        diagPrefs.edit().putInt("custom_relative_minutes", customRelativeMinutes).apply()
        updateCustomRelativeChipText()
        binding.chipPresetCustomRelative.isChecked = true
        selectPreset(DiagnosticsReportFormatter.TimeWindowPreset.CUSTOM_RELATIVE)
    }

    private fun showFullHintsDialog() {
        val body = if (currentHints.isEmpty()) {
            "No recurring retry/latency optimization hints detected in the selected window."
        } else {
            currentHints.mapIndexed { i, h -> "${i + 1}. $h" }.joinToString("\n\n")
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Auto-Detected Optimization & Shortcut Hints")
            .setMessage(body)
            .setPositiveButton("Close", null)
            .setNeutralButton("Copy Hints") { _, _ ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("JARVIS Optimization Hints", body))
                Toast.makeText(this, "Optimization hints copied", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun copyLearnedRulesOneClick() {
        val patterns = AutonomousLearningManager.getLearnedPatterns()
        val payload = AutonomousLearningManager.buildDeveloperStaticFixPayload()
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText("JARVIS diagnostics.json & Static Rules", payload))
        Toast.makeText(
            this,
            "Copied diagnostics.json & static rules (${patterns.size} patterns)",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun showLearnedPatternsDialog() {
        val patterns = AutonomousLearningManager.getLearnedPatterns()
        val body = if (patterns.isEmpty()) {
            "No autonomous web or recovery patterns have been recorded yet.\n\nWhen JARVIS researches an unknown web question or recovers from a new UI screen blocker, the learned pattern and copy-ready static Kotlin rule will appear here and in diagnostics.json."
        } else {
            patterns.mapIndexed { idx, p ->
                "${idx + 1}. [${p.intentCategory}] hits=${p.successCount} via ${p.source}\n" +
                    "Trigger: ${p.triggerPattern}\n" +
                    "Target: ${p.appOrDomain}\n" +
                    "Method: ${p.resolvedMethod}\n" +
                    "Static Rule:\n${p.staticRuleSnippet}"
            }.joinToString("\n\n--------------------\n\n")
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Autonomous Learned Memory (${patterns.size})")
            .setMessage(body)
            .setPositiveButton("Copy Static + JSON") { _, _ ->
                copyLearnedRulesOneClick()
            }
            .setNeutralButton("Copy diagnostics.json Only") { _, _ ->
                val jsonOnly = AutonomousLearningManager.readDiagnosticsJsonText()
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("JARVIS diagnostics.json", jsonOnly))
                Toast.makeText(this, "Copied raw diagnostics.json", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun copyDeveloperReport() {
        copyReportJob?.cancel()
        val nowMs = System.currentTimeMillis()
        val (startMs, endMs) = resolveEffectiveRange(nowMs)
        val allSnapshot = JarvisDiagnosticsLogger.eventsFlow.value
        val category = selectedCategory
        val onlyRetries = retriesOnly
        val query = searchQuery
        val windowLabel = describeActiveWindowLabel()

        copyReportJob = lifecycleScope.launch {
            val (strictFiltered, hints, report) = withContext(Dispatchers.Default) {
                val filtered = DiagnosticsReportFormatter.filterEvents(
                    events = allSnapshot,
                    startMs = startMs,
                    endMs = endMs,
                    category = category,
                    retriesOnly = onlyRetries,
                    query = query
                )
                val computedHints = DiagnosticsReportFormatter.detectOptimizationHints(filtered)
                val pkgInfo = runCatching { packageManager.getPackageInfo(packageName, 0) }.getOrNull()
                val text = DiagnosticsReportFormatter.buildDeveloperReport(
                    events = filtered,
                    startMs = startMs,
                    endMs = endMs,
                    appVersion = pkgInfo?.versionName ?: "3.1",
                    deviceSummary = "${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE})"
                )
                Triple(filtered, computedHints, text)
            }
            currentFiltered = strictFiltered
            currentHints = hints
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("JARVIS A-to-Z Diagnostic Report", report))
            Toast.makeText(
                this@DiagnosticsActivity,
                "Copied ${strictFiltered.size} events ($windowLabel, ${hints.size} hints)",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun showDownloadFormatDialog() {
        if (currentFiltered.isEmpty()) {
            Toast.makeText(this, "No filtered events to export", Toast.LENGTH_SHORT).show()
            return
        }
        val items = arrayOf(
            "Developer Report (.txt) — Human-readable A-to-Z + Optimization Hints",
            "Structured Telemetry (.json) — Full JSON trace + metadata"
        )
        MaterialAlertDialogBuilder(this)
            .setTitle("Export Filtered Diagnostics (${currentFiltered.size} events)")
            .setItems(items) { _, which ->
                val asJson = (which == 1)
                exportReport(asJson)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun exportReport(asJson: Boolean) {
        val nowMs = System.currentTimeMillis()
        val (startMs, endMs) = resolveEffectiveRange(nowMs)
        val allSnapshot = JarvisDiagnosticsLogger.eventsFlow.value
        val category = selectedCategory
        val onlyRetries = retriesOnly
        val query = searchQuery
        lifecycleScope.launch {
            val strictFiltered = withContext(Dispatchers.Default) {
                DiagnosticsReportFormatter.filterEvents(
                    events = allSnapshot,
                    startMs = startMs,
                    endMs = endMs,
                    category = category,
                    retriesOnly = onlyRetries,
                    query = query
                )
            }
            val res = withContext(Dispatchers.IO) {
                JarvisDiagnosticsLogger.exportReportToDownloads(
                    context = this@DiagnosticsActivity,
                    events = strictFiltered,
                    startMs = startMs,
                    endMs = endMs,
                    asJson = asJson
                )
            }
            res.onSuccess { exported ->
                val msg = "Saved ${exported.fileName} (${exported.eventCount} events) to ${exported.displayPath}"
                MaterialAlertDialogBuilder(this@DiagnosticsActivity)
                    .setTitle("Diagnostic Report Downloaded")
                    .setMessage(msg)
                    .setPositiveButton("OK", null)
                    .apply {
                        if (!exported.uriString.isNullOrBlank()) {
                            setNeutralButton("Share") { _, _ ->
                                val share = Intent(Intent.ACTION_SEND).apply {
                                    type = if (asJson) "application/json" else "text/plain"
                                    putExtra(Intent.EXTRA_STREAM, android.net.Uri.parse(exported.uriString))
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                startActivity(Intent.createChooser(share, "Share JARVIS Diagnostics"))
                            }
                        }
                    }
                    .show()
            }.onFailure { err ->
                Toast.makeText(this@DiagnosticsActivity, "Export failed: ${err.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onStop() {
        super.onStop()
        stopVoicePlayback()
    }

    override fun onDestroy() {
        stopVoicePlayback()
        super.onDestroy()
    }

    private fun toggleVoiceClipPlayback(entry: JarvisDiagnosticEntry) {
        val path = entry.audioFilePath
        if (path.isBlank() || !File(path).exists()) {
            Toast.makeText(this, "Voice clip expired or unavailable", Toast.LENGTH_SHORT).show()
            return
        }
        val activePlayer = voicePlayer
        if (playingEntryId == entry.id && activePlayer != null) {
            if (isPlaybackActive) {
                runCatching { activePlayer.pause() }
                isPlaybackActive = false
                playbackPositionMs = runCatching { activePlayer.currentPosition }.getOrDefault(playbackPositionMs)
                playbackTickerJob?.cancel()
            } else {
                runCatching { activePlayer.start() }
                isPlaybackActive = true
                startPlaybackTicker()
            }
            adapter.notifyDataSetChanged()
            return
        }

        stopVoicePlayback()
        try {
            val mp = MediaPlayer().apply {
                setDataSource(path)
                prepare()
                setOnCompletionListener {
                    stopVoicePlayback()
                }
                start()
            }
            voicePlayer = mp
            playingEntryId = entry.id
            playbackDurationMs = mp.duration.coerceAtLeast(entry.audioDurationMs.toInt().coerceAtLeast(100))
            playbackPositionMs = 0
            isPlaybackActive = true
            startPlaybackTicker()
            adapter.notifyDataSetChanged()
        } catch (e: Exception) {
            stopVoicePlayback()
            Toast.makeText(this, "Unable to play audio: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun seekVoiceClipPlayback(entry: JarvisDiagnosticEntry, progressMs: Int) {
        if (playingEntryId != entry.id) return
        val mp = voicePlayer ?: return
        runCatching {
            val clamped = progressMs.coerceIn(0, playbackDurationMs.coerceAtLeast(1))
            mp.seekTo(clamped)
            playbackPositionMs = clamped
            adapter.notifyDataSetChanged()
        }
    }

    private fun startPlaybackTicker() {
        playbackTickerJob?.cancel()
        playbackTickerJob = lifecycleScope.launch {
            while (isActive && isPlaybackActive) {
                val mp = voicePlayer ?: break
                val pos = runCatching { mp.currentPosition }.getOrNull() ?: break
                playbackPositionMs = pos
                adapter.notifyDataSetChanged()
                delay(120L)
            }
        }
    }

    private fun stopVoicePlayback() {
        playbackTickerJob?.cancel()
        playbackTickerJob = null
        val mp = voicePlayer
        voicePlayer = null
        playingEntryId = null
        playbackPositionMs = 0
        playbackDurationMs = 0
        isPlaybackActive = false
        runCatching {
            if (mp?.isPlaying == true) mp.stop()
            mp?.release()
        }
        adapter.notifyDataSetChanged()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private class DiagnosticDiffCallback(
        private val oldItems: List<JarvisDiagnosticEntry>,
        private val newItems: List<JarvisDiagnosticEntry>
    ) : DiffUtil.Callback() {
        override fun getOldListSize(): Int = oldItems.size
        override fun getNewListSize(): Int = newItems.size
        override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean =
            oldItems[oldItemPosition].id == newItems[newItemPosition].id
        override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean =
            oldItems[oldItemPosition] == newItems[newItemPosition]
    }

    private class DiagnosticEventAdapter(
        private val onToggleVoicePlayback: (JarvisDiagnosticEntry) -> Unit,
        private val onSeekVoicePlayback: (JarvisDiagnosticEntry, Int) -> Unit,
        private val playbackStateProvider: (String) -> Triple<Boolean, Int, Int>?
    ) : RecyclerView.Adapter<DiagnosticEventAdapter.Holder>() {
        private var items: List<JarvisDiagnosticEntry> = emptyList()
        private val expandedEntryIds = mutableSetOf<String>()

        fun currentItems(): List<JarvisDiagnosticEntry> = items

        fun submitListDirect(newItems: List<JarvisDiagnosticEntry>) {
            items = newItems
            notifyDataSetChanged()
        }

        fun applyDiffResult(newItems: List<JarvisDiagnosticEntry>, diffResult: DiffUtil.DiffResult) {
            items = newItems
            diffResult.dispatchUpdatesTo(this)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val binding = ItemDiagnosticEventBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return Holder(binding)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val entry = items[position]
            holder.bind(
                item = entry,
                isExpanded = expandedEntryIds.contains(entry.id),
                onToggleExpand = { id ->
                    if (!expandedEntryIds.add(id)) expandedEntryIds.remove(id)
                    val pos = items.indexOfFirst { it.id == id }
                    if (pos >= 0) notifyItemChanged(pos)
                },
                onToggleVoicePlayback = onToggleVoicePlayback,
                onSeekVoicePlayback = onSeekVoicePlayback,
                playbackState = playbackStateProvider(entry.id)
            )
        }

        class Holder(private val b: ItemDiagnosticEventBinding) : RecyclerView.ViewHolder(b.root) {
            fun bind(
                item: JarvisDiagnosticEntry,
                isExpanded: Boolean,
                onToggleExpand: (String) -> Unit,
                onToggleVoicePlayback: (JarvisDiagnosticEntry) -> Unit,
                onSeekVoicePlayback: (JarvisDiagnosticEntry, Int) -> Unit,
                playbackState: Triple<Boolean, Int, Int>?
            ) {
                val badgeColor = runCatching { Color.parseColor(item.category.badgeHex) }.getOrDefault(Color.parseColor("#38BDF8"))
                b.tvCategoryBadge.text = item.category.label
                b.tvCategoryBadge.setTextColor(badgeColor)
                b.tvCategoryBadge.backgroundTintList = ColorStateList.valueOf(Color.argb(38, Color.red(badgeColor), Color.green(badgeColor), Color.blue(badgeColor)))

                if (item.verified != null || item.attemptNumber > 1) {
                    b.tvStatusPill.visibility = View.VISIBLE
                    when {
                        item.verified == true -> {
                            b.tvStatusPill.text = if (item.attemptNumber > 1) "OK #${item.attemptNumber}" else "OK"
                            b.tvStatusPill.setTextColor(Color.parseColor("#10B981"))
                        }
                        item.attemptNumber > 1 -> {
                            b.tvStatusPill.text = "RETRY #${item.attemptNumber}"
                            b.tvStatusPill.setTextColor(Color.parseColor("#F59E0B"))
                        }
                        else -> {
                            b.tvStatusPill.text = "FAILED"
                            b.tvStatusPill.setTextColor(Color.parseColor("#EF4444"))
                        }
                    }
                } else {
                    b.tvStatusPill.visibility = View.GONE
                }

                b.tvTimestamp.text = DiagnosticsReportFormatter.formatShortTime(item.timestampMs)
                b.tvActionTitle.text = if (item.target.isNotBlank()) "${item.action} -> ${item.target}" else item.action

                if (item.taskName.isNotBlank()) {
                    b.tvTaskName.visibility = View.VISIBLE
                    b.tvTaskName.text = "Task: ${item.taskName}"
                } else {
                    b.tvTaskName.visibility = View.GONE
                }

                val metaParts = buildList {
                    if (item.stage.isNotBlank()) add("where:${item.stage}")
                    if (item.waitReason.isNotBlank()) add("why:${item.waitReason}")
                    if (item.hasNormCoords() || item.hasPhysCoords()) {
                        add("norm(${item.normX},${item.normY})->px(${item.physX},${item.physY})")
                    }
                    if (item.packageName.isNotBlank()) add(item.packageName)
                    if (item.modelOrProvider.isNotBlank()) add(item.modelOrProvider)
                    if (item.durationMs > 0L) add("${item.durationMs}ms")
                }
                if (metaParts.isNotEmpty()) {
                    b.tvMetaLine.visibility = View.VISIBLE
                    b.tvMetaLine.text = metaParts.joinToString(" • ")
                } else {
                    b.tvMetaLine.visibility = View.GONE
                }

                if (item.detail.isNotBlank()) {
                    b.tvDetail.visibility = View.VISIBLE
                    b.tvDetail.text = item.detail
                    val isLongVoiceTranscript = item.detail.length > 260 &&
                        (item.category == DiagnosticCategory.VOICE_INPUT || item.category == DiagnosticCategory.VOICE_RESPONSE)
                    if (isLongVoiceTranscript) {
                        b.tvDetail.maxLines = if (isExpanded) Int.MAX_VALUE else 5
                        b.tvTranscriptExpand.visibility = View.VISIBLE
                        b.tvTranscriptExpand.text = if (isExpanded) "Collapse transcript" else "Show full transcript (${item.detail.length} chars)"
                        b.tvTranscriptExpand.setOnClickListener { onToggleExpand(item.id) }
                    } else {
                        b.tvDetail.maxLines = Int.MAX_VALUE
                        b.tvTranscriptExpand.visibility = View.GONE
                        b.tvTranscriptExpand.setOnClickListener(null)
                    }
                } else {
                    b.tvDetail.visibility = View.GONE
                    b.tvTranscriptExpand.visibility = View.GONE
                    b.tvTranscriptExpand.setOnClickListener(null)
                }

                val hasClip = item.category == DiagnosticCategory.VOICE_INPUT && item.hasAudioClip()
                if (hasClip) {
                    b.layoutVoiceAudioBar.visibility = View.VISIBLE
                    val isPlaying = playbackState?.first == true
                    val posMs = playbackState?.second ?: 0
                    val durMs = (playbackState?.third ?: item.audioDurationMs.toInt()).coerceAtLeast(100)
                    b.btnPlayPauseVoice.setImageResource(
                        if (isPlaying) R.drawable.ic_voice_pause else R.drawable.ic_voice_play
                    )
                    b.btnPlayPauseVoice.contentDescription =
                        if (isPlaying) "Pause voice turn" else "Play voice turn"
                    b.btnPlayPauseVoice.setOnClickListener { onToggleVoicePlayback(item) }

                    b.seekVoiceProgress.setOnSeekBarChangeListener(null)
                    b.seekVoiceProgress.max = durMs
                    b.seekVoiceProgress.progress = posMs.coerceIn(0, durMs)
                    b.seekVoiceProgress.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                        override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                            if (fromUser) onSeekVoicePlayback(item, progress)
                        }
                        override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                        override fun onStopTrackingTouch(seekBar: SeekBar?) {}
                    })

                    val totalLabel = VoiceTurnAudioStore.formatDurationLabel(durMs.toLong())
                    b.tvVoiceDuration.text = if (playbackState != null) {
                        "${VoiceTurnAudioStore.formatDurationLabel(posMs.toLong())} / $totalLabel"
                    } else {
                        totalLabel
                    }
                } else {
                    b.layoutVoiceAudioBar.visibility = View.GONE
                    b.btnPlayPauseVoice.setOnClickListener(null)
                    b.seekVoiceProgress.setOnSeekBarChangeListener(null)
                }
            }
        }
    }
}
