package com.jarvis.assistant.ui.settings

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.R
import com.jarvis.assistant.databinding.ActivityWakeCallRecordingsBinding
import com.jarvis.assistant.databinding.ItemWakeCallRecordingBinding
import com.jarvis.assistant.util.ThemeManager
import com.jarvis.assistant.wake.JarvisAssistantRoleManager
import com.jarvis.assistant.wake.WakeCallAudioPlayer
import com.jarvis.assistant.wake.WakeCallCaptureRecord
import com.jarvis.assistant.wake.WakeCallOutcome
import com.jarvis.assistant.wake.WakeCallRecordingStore
import com.jarvis.assistant.wake.WakePlaybackState
import com.jarvis.assistant.wake.WakeWordRuntimeController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class WakeCallRecordingsActivity : AppCompatActivity() {

    private enum class FilterMode { ALL, MISSED, WOKE, ERRORS }

    private lateinit var binding: ActivityWakeCallRecordingsBinding
    private val preferences by lazy { JarvisApp.instance.preferences }
    private var filterMode: FilterMode = FilterMode.ALL
    private var allRecords: List<WakeCallCaptureRecord> = emptyList()
    private var playbackState: WakePlaybackState = WakePlaybackState()

    private val assistantSettingsLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        refreshLivePreconditions()
    }

    private val listAdapter = WakeCallRecordingsAdapter(
        onPlayPause = { record ->
            WakeCallAudioPlayer.playOrToggle(this, record)
        },
        onShare = { record ->
            shareWavClip(record)
        },
        onDelete = { record ->
            if (WakeCallAudioPlayer.playbackState.value.activeRecordId == record.id) {
                WakeCallAudioPlayer.stop()
            }
            WakeCallRecordingStore.deleteRecord(this, record.id)
        }
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeManager.applyTheme(this)
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivityWakeCallRecordingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        ThemeManager.applyDynamicBackground(binding.root)

        WakeCallRecordingStore.initialize(this)

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.topBar.updatePadding(top = sysBars.top + dp(10))
            v.updatePadding(left = sysBars.left, right = sysBars.right, bottom = sysBars.bottom)
            insets
        }

        setupViews()
        setupListeners()
        observeStreams()
    }

    override fun onResume() {
        super.onResume()
        refreshLivePreconditions()
    }

    override fun onStop() {
        super.onStop()
        WakeCallAudioPlayer.stop()
    }

    private fun setupViews() {
        binding.rvWakeCallRecordings.layoutManager = LinearLayoutManager(this)
        binding.rvWakeCallRecordings.adapter = listAdapter

        binding.switchSaveWakeAudio.isChecked = preferences.saveWakeWordCallAudioEnabled
        binding.switchOnlyClosedAssistant.isChecked = preferences.saveWakeAudioOnlyClosedAssistant
        binding.switchPlaybackBoost.isChecked = WakeCallAudioPlayer.playbackState.value.boostEnabled
        updateClosedOnlySubtitle(preferences.saveWakeAudioOnlyClosedAssistant)
    }

    private fun setupListeners() {
        binding.btnBack.setOnClickListener { finish() }

        binding.tvCondAssistant.setOnClickListener {
            JarvisAssistantRoleManager.launchDirectAssistantSettings(this) { intent ->
                assistantSettingsLauncher.launch(intent)
            }
        }

        binding.switchSaveWakeAudio.setOnCheckedChangeListener { _, isChecked ->
            preferences.saveWakeWordCallAudioEnabled = isChecked
            refreshLivePreconditions()
            Toast.makeText(
                this,
                if (isChecked) "Standby wake call audio capture ON" else "Standby wake call audio capture OFF",
                Toast.LENGTH_SHORT
            ).show()
        }

        binding.switchOnlyClosedAssistant.setOnCheckedChangeListener { _, isChecked ->
            preferences.saveWakeAudioOnlyClosedAssistant = isChecked
            updateClosedOnlySubtitle(isChecked)
            refreshLivePreconditions()
        }

        binding.switchPlaybackBoost.setOnCheckedChangeListener { _, isChecked ->
            WakeCallAudioPlayer.setBoostEnabled(isChecked)
        }

        binding.chipGroupOutcomeFilter.setOnCheckedStateChangeListener { _, checkedIds ->
            filterMode = when (checkedIds.firstOrNull()) {
                R.id.chipFilterMissed -> FilterMode.MISSED
                R.id.chipFilterWoke -> FilterMode.WOKE
                R.id.chipFilterErrors -> FilterMode.ERRORS
                else -> FilterMode.ALL
            }
            renderList()
        }

        binding.btnClearAll.setOnClickListener {
            if (allRecords.isEmpty()) {
                Toast.makeText(this, "No saved wake call clips to clear", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            MaterialAlertDialogBuilder(this)
                .setTitle("Clear Saved Wake Call Clips?")
                .setMessage("This will permanently delete all saved standby wake call WAV recordings and their telemetry.")
                .setPositiveButton("Clear All") { _, _ ->
                    WakeCallAudioPlayer.stop()
                    WakeCallRecordingStore.clearAll(this)
                    Toast.makeText(this, "All wake call clips deleted", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    private fun updateClosedOnlySubtitle(onlyClosed: Boolean) {
        binding.tvClosedOnlySubtitle.text = if (onlyClosed) {
            "Active: saves only when app UI is closed & JARVIS is Default Assistant"
        } else {
            "Test Mode: saves all standby calls whenever Wake Up Detection is ON"
        }
    }

    private fun refreshLivePreconditions() {
        lifecycleScope.launch {
            val roleStatus = withContext(Dispatchers.IO) {
                WakeWordRuntimeController.refreshStatus(this@WakeCallRecordingsActivity)
                JarvisAssistantRoleManager.inspectStatus(this@WakeCallRecordingsActivity)
            }
            val snap = WakeWordRuntimeController.runtimeSnapshot.value
            val isAssistant = roleStatus.isDefaultAssistant || snap.isDefaultAssistant
            val isWakeEnabled = preferences.continueListeningWhenUiClosed
            val isModelReady = snap.modelReady
            val onlyClosed = preferences.saveWakeAudioOnlyClosedAssistant

            if (isAssistant) {
                binding.tvCondAssistant.text = "Default Asst: ACTIVE"
                binding.tvCondAssistant.setTextColor(Color.parseColor("#10B981"))
                binding.tvCondAssistant.setBackgroundResource(R.drawable.bg_jarvis_status_badge_green)
            } else {
                binding.tvCondAssistant.text = "Default Asst: TAP TO SET"
                binding.tvCondAssistant.setTextColor(Color.parseColor("#F59E0B"))
                binding.tvCondAssistant.setBackgroundResource(R.drawable.bg_jarvis_status_badge)
            }

            if (isWakeEnabled) {
                binding.tvCondWakeSystem.text = "Wake System: ${snap.state.label.uppercase()}"
                binding.tvCondWakeSystem.setTextColor(Color.parseColor("#10B981"))
                binding.tvCondWakeSystem.setBackgroundResource(R.drawable.bg_jarvis_status_badge_green)
            } else {
                binding.tvCondWakeSystem.text = "Wake System: OFF"
                binding.tvCondWakeSystem.setTextColor(Color.parseColor("#EF4444"))
                binding.tvCondWakeSystem.setBackgroundResource(R.drawable.bg_jarvis_status_badge)
            }

            if (isModelReady) {
                binding.tvCondOfflineModel.text = "Offline Model: READY"
                binding.tvCondOfflineModel.setTextColor(Color.parseColor("#10B981"))
                binding.tvCondOfflineModel.setBackgroundResource(R.drawable.bg_jarvis_status_badge_green)
            } else {
                binding.tvCondOfflineModel.text = "Offline Model: MISSING"
                binding.tvCondOfflineModel.setTextColor(Color.parseColor("#EF4444"))
                binding.tvCondOfflineModel.setBackgroundResource(R.drawable.bg_jarvis_status_badge)
            }

            if (!preferences.saveWakeWordCallAudioEnabled) {
                binding.tvCondCaptureMode.text = "Capture: PAUSED"
                binding.tvCondCaptureMode.setTextColor(Color.parseColor("#EF4444"))
                binding.tvCondCaptureMode.setBackgroundResource(R.drawable.bg_jarvis_status_badge)
            } else if (onlyClosed) {
                binding.tvCondCaptureMode.text = "Scope: Closed + Asst"
                binding.tvCondCaptureMode.setTextColor(ContextCompat.getColor(this@WakeCallRecordingsActivity, R.color.accent_sapphire))
                binding.tvCondCaptureMode.setBackgroundResource(R.drawable.bg_jarvis_status_badge)
            } else {
                binding.tvCondCaptureMode.text = "Scope: All Standby"
                binding.tvCondCaptureMode.setTextColor(Color.parseColor("#10B981"))
                binding.tvCondCaptureMode.setBackgroundResource(R.drawable.bg_jarvis_status_badge_green)
            }
        }
    }

    private fun observeStreams() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    WakeCallRecordingStore.summaryFlow.collect { summary ->
                        val sizeStr = formatBytes(summary.totalStorageBytes)
                        binding.tvHeaderSubtitle.text = "${summary.totalCount} saved clips • $sizeStr"
                        binding.tvKpiMissed.text = summary.rejectedOrMissedCount.toString()
                        binding.tvKpiAccepted.text = summary.acceptedCount.toString()
                        binding.tvKpiErrors.text = summary.silencedOrErrorCount.toString()
                    }
                }
                launch {
                    combine(
                        WakeCallRecordingStore.recordsFlow,
                        WakeCallAudioPlayer.playbackState
                    ) { records, playback ->
                        records to playback
                    }.collect { (records, playback) ->
                        allRecords = records
                        playbackState = playback
                        renderList()
                    }
                }
            }
        }
    }

    private fun renderList() {
        val filtered = when (filterMode) {
            FilterMode.ALL -> allRecords
            FilterMode.MISSED -> allRecords.filter {
                val out = it.outcomeEnum()
                out == WakeCallOutcome.REJECTED || out == WakeCallOutcome.NO_PHRASE
            }
            FilterMode.WOKE -> allRecords.filter {
                val out = it.outcomeEnum()
                out == WakeCallOutcome.ACCEPTED || out == WakeCallOutcome.SYSTEM_ASSIST
            }
            FilterMode.ERRORS -> allRecords.filter {
                val out = it.outcomeEnum()
                out == WakeCallOutcome.MIC_SILENCED || out == WakeCallOutcome.ENGINE_ERROR
            }
        }

        if (filtered.isEmpty()) {
            binding.tvEmptyState.visibility = View.VISIBLE
            binding.rvWakeCallRecordings.visibility = View.GONE
        } else {
            binding.tvEmptyState.visibility = View.GONE
            binding.rvWakeCallRecordings.visibility = View.VISIBLE
        }
        listAdapter.submit(filtered, playbackState)
    }

    private fun shareWavClip(record: WakeCallCaptureRecord) {
        val wavFile = WakeCallRecordingStore.resolveAudioFile(this, record)
        if (wavFile == null) {
            Toast.makeText(this, "No WAV audio file attached to this entry", Toast.LENGTH_SHORT).show()
            return
        }
        runCatching {
            val uri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", wavFile)
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "audio/wav"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(
                    Intent.EXTRA_TEXT,
                    "JARVIS Wake Call Diagnostic: outcome=${record.outcome}, heard='${record.recognizedText}', reason=${record.reasonCode}, rawRMS=${record.rawRms}"
                )
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(shareIntent, "Share Wake Call Audio (.wav)"))
        }.onFailure {
            Toast.makeText(this, "Unable to share clip: ${it.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun formatBytes(bytes: Long): String = when {
        bytes < 1024L -> "$bytes B"
        bytes < 1024L * 1024L -> "${bytes / 1024L} KB"
        else -> String.format(Locale.US, "%.1f MB", bytes / (1024f * 1024f))
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private class WakeCallRecordingsAdapter(
        private val onPlayPause: (WakeCallCaptureRecord) -> Unit,
        private val onShare: (WakeCallCaptureRecord) -> Unit,
        private val onDelete: (WakeCallCaptureRecord) -> Unit
    ) : RecyclerView.Adapter<WakeCallRecordingsAdapter.ViewHolder>() {

        private data class RowItem(
            val record: WakeCallCaptureRecord,
            val isActive: Boolean,
            val isPlaying: Boolean,
            val positionMs: Long,
            val durationMs: Long
        )

        private var items: List<RowItem> = emptyList()
        private val timeFmt = SimpleDateFormat("MMM dd HH:mm:ss", Locale.US)

        fun submit(records: List<WakeCallCaptureRecord>, playback: WakePlaybackState) {
            val next = records.map { rec ->
                val active = playback.activeRecordId == rec.id
                RowItem(
                    record = rec,
                    isActive = active,
                    isPlaying = active && playback.isPlaying,
                    positionMs = if (active) playback.positionMs else 0L,
                    durationMs = if (active && playback.durationMs > 0L) playback.durationMs else rec.durationMs
                )
            }
            val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
                override fun getOldListSize(): Int = items.size
                override fun getNewListSize(): Int = next.size
                override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean =
                    items[oldItemPosition].record.id == next[newItemPosition].record.id

                override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean =
                    items[oldItemPosition] == next[newItemPosition]
            })
            items = next
            diff.dispatchUpdatesTo(this)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val b = ItemWakeCallRecordingBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return ViewHolder(b)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            holder.bind(items[position])
        }

        override fun getItemCount(): Int = items.size

        inner class ViewHolder(private val b: ItemWakeCallRecordingBinding) : RecyclerView.ViewHolder(b.root) {
            fun bind(row: RowItem) {
                val rec = row.record
                val ctx = b.root.context
                val outcome = rec.outcomeEnum()

                b.tvOutcomeBadge.text = outcome.label
                when (outcome) {
                    WakeCallOutcome.ACCEPTED, WakeCallOutcome.SYSTEM_ASSIST -> {
                        b.tvOutcomeBadge.setTextColor(Color.parseColor("#10B981"))
                        b.tvOutcomeBadge.setBackgroundResource(R.drawable.bg_jarvis_status_badge_green)
                    }
                    WakeCallOutcome.MIC_SILENCED, WakeCallOutcome.ENGINE_ERROR -> {
                        b.tvOutcomeBadge.setTextColor(Color.parseColor("#EF4444"))
                        b.tvOutcomeBadge.setBackgroundResource(R.drawable.bg_jarvis_status_badge)
                    }
                    WakeCallOutcome.REJECTED, WakeCallOutcome.NO_PHRASE -> {
                        b.tvOutcomeBadge.setTextColor(Color.parseColor("#F59E0B"))
                        b.tvOutcomeBadge.setBackgroundResource(R.drawable.bg_jarvis_status_badge)
                    }
                }

                b.tvSourceBadge.text = when (rec.sourceType) {
                    "SYSTEM_ASSIST" -> "ASSIST"
                    "ENGINE_ERROR" -> "ENGINE"
                    else -> "STANDBY"
                }
                b.tvTimestamp.text = timeFmt.format(Date(rec.timestampMs))

                b.tvRecognizedText.text = when {
                    outcome == WakeCallOutcome.MIC_SILENCED -> "Zero PCM Silence (Mic Muted by OS)"
                    outcome == WakeCallOutcome.ENGINE_ERROR -> "Engine Error: ${rec.reasonCode}"
                    outcome == WakeCallOutcome.SYSTEM_ASSIST -> rec.recognizedText.ifBlank { "System Digital Assistant Call" }
                    rec.recognizedText.isNotBlank() -> "Heard: \"${rec.recognizedText}\""
                    else -> "Heard: [unk] / No Wake Phrase"
                }

                b.tvDiagnosticReason.text = rec.reasonDetail

                val playable = rec.isPlayable()
                if (playable) {
                    b.layoutAudioPlayer.visibility = View.VISIBLE
                    b.layoutMetadataActions.visibility = View.GONE
                    b.btnPlayPause.setImageResource(
                        if (row.isPlaying) R.drawable.ic_voice_pause else R.drawable.ic_voice_play
                    )
                    b.btnPlayPause.contentDescription =
                        if (row.isPlaying) "Stop playback" else "Play captured audio"

                    val totalMs = row.durationMs.coerceAtLeast(1L)
                    val progress = if (row.isPlaying) {
                        ((row.positionMs * 1000L) / totalMs).toInt().coerceIn(0, 1000)
                    } else {
                        0
                    }
                    b.progressPlayback.progress = progress

                    val totalSec = String.format(Locale.US, "%.1fs", totalMs / 1000f)
                    val posSec = String.format(Locale.US, "%.1fs", row.positionMs / 1000f)
                    val kb = (rec.fileSizeBytes / 1024L).coerceAtLeast(1L)
                    val timePart = if (row.isPlaying) "$posSec / $totalSec" else totalSec
                    b.tvAudioMeta.text = "$timePart • ${kb} KB • ${rec.audioRoute.ifBlank { "Built-in Mic" }}"

                    b.btnPlayPause.setOnClickListener { onPlayPause(rec) }
                    b.btnShareWav.setOnClickListener { onShare(rec) }
                    b.btnDeleteRecord.setOnClickListener { onDelete(rec) }
                } else {
                    b.layoutAudioPlayer.visibility = View.GONE
                    b.layoutMetadataActions.visibility = View.VISIBLE
                    b.tvMetadataNote.text = "System / Engine diagnostic event (no WAV clip)"
                    b.btnDeleteMetaOnly.setOnClickListener { onDelete(rec) }
                }

                val modelTag = if (rec.isModelLoaded) {
                    rec.modelTitle.ifBlank { rec.modelId }.ifBlank { "Loaded" }
                } else {
                    "NOT_LOADED"
                }
                b.tvTelemetryMetrics.text = String.format(
                    Locale.US,
                    "rawRMS=%.4f • boostRMS=%.4f • gain=%.1fx • floor=%.4f • gate=%.4f\nconf=%.2f • sens=%s • model=%s\nclosed=%s • defAsst=%s • voiceInt=%s • screenOff=%s",
                    rec.rawRms,
                    rec.boostedRms,
                    rec.avgPreampGain,
                    rec.noiseFloor,
                    rec.gateThreshold,
                    rec.confidence,
                    rec.sensitivity,
                    modelTag,
                    if (rec.isAppClosed) "Yes" else "No",
                    if (rec.isDefaultAssistant) "Yes" else "No",
                    if (rec.isVoiceInteractionActive) "Yes" else "No",
                    if (rec.isScreenOff) "Yes" else "No"
                )
            }
        }
    }
}
